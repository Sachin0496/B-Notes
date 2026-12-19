import Foundation

/// Transport-free blens/1 session state machine. Everything here runs on one serial queue
/// (the Bluetooth queue in the app, the main thread in tests). It never touches CoreBluetooth:
/// the caller feeds it commands, subscriptions, audio and time, then drains `effects` and `peek()`/`pop()`.
final class SessionCore {
    typealias Central = UUID

    enum Channel: Equatable { case events, audio }

    struct Outgoing: Equatable {
        let channel: Channel
        let central: Central
        let data: Data
        let samples: Int          // audio samples carried, 0 for events
    }

    enum Effect: Equatable {
        case openCapture(session: Int, src: String)
        case closeCapture(session: Int)
    }

    struct Session {
        let id: Int
        let tag: UInt8
        let codec: BLens.Codec
        let src: String
        var spp: Int
        var maxUpdateLength: Int
        var owner: Central?
        var lostAt: TimeInterval?
        var fifo: [Int16] = []    // unsent samples from fifoStart on
        var fifoStart = 0
        var baseIndex = 0         // session sample index of fifo[fifoStart]
        var finishing: String?    // `why` of a stopped event sent once the backlog drains
        var buffered: Int { fifo.count - fifoStart }
        var produced: Int { baseIndex + buffered }
    }

    enum Phase: Equatable { case idle, live, reconnecting, finishing }

    struct Status: Equatable {
        var phase = Phase.idle
        var owner: Central?
        var tag: UInt8 = 0
        var codec = "mulaw"
        var spp = 0
        var maxUpdateLength = 0
        var src = "mic"
        var producedSamples = 0
        var backlogSamples = 0
        var sentAudioBytes = 0
        var droppedSamples = 0
    }

    struct Ended: Equatable, Sendable {
        let tag: UInt8
        let samples: Int
        let why: String           // phone, end, mac, mic, lost (resume window expired), replaced
    }

    static let linkTooSmall = "Bluetooth link too small. Reconnect the phone."

    /// Source used for the next session and reported by INFO when idle.
    var selectedSrc = "mic"
    private(set) var session: Session?
    private(set) var events: [Outgoing] = []
    private(set) var effects: [Effect] = []
    private(set) var sentAudioBytes = 0
    private(set) var droppedSamples = 0
    private(set) var lastEnded: Ended?
    private(set) var lastError: String?
    private(set) var errorCount = 0
    private var audioSubscribers = Set<Central>()
    private var eventSubscribers = Set<Central>()
    private var nextSessionID = 1

    var infoSrc: String { session?.src ?? selectedSrc }

    func takeEffects() -> [Effect] { defer { effects.removeAll() }; return effects }

    // MARK: Subscriptions

    func subscribed(_ c: Central, _ channel: Channel) {
        if channel == .audio { audioSubscribers.insert(c) } else { eventSubscribers.insert(c) }
    }

    func unsubscribed(_ c: Central, _ channel: Channel, now: TimeInterval) {
        if channel == .audio { audioSubscribers.remove(c) } else { eventSubscribers.remove(c) }
        if channel == .events { events.removeAll { $0.central == c } }
        if session?.owner == c { lose(now: now) }
    }

    /// Bluetooth went off or reset: every central is gone.
    func allLost(now: TimeInterval) {
        audioSubscribers.removeAll(); eventSubscribers.removeAll(); events.removeAll()
        if session?.owner != nil { lose(now: now) }
    }

    private func lose(now: TimeInterval) {
        guard var s = session else { return }
        if let owner = s.owner { events.removeAll { $0.central == owner } }
        s.owner = nil
        s.lostAt = now
        session = s
    }

    // MARK: Commands

    func handle(_ command: BLens.Command, from c: Central, maxUpdateLength: Int, now: TimeInterval) {
        switch command {
        case .ping(let n):
            send(BLens.pongEvent(n), to: c)
        case .stop(let tag):
            guard let s = session, s.tag == tag else {
                if let s = session, let owner = s.owner, owner != c { send(BLens.busyEvent(), to: c); return }
                send(BLens.stoppedEvent(tag: tag, samples: 0, why: "phone"), to: c)
                return
            }
            if let owner = s.owner, owner != c { send(BLens.busyEvent(), to: c); return }
            send(BLens.stoppedEvent(tag: tag, samples: s.produced, why: "phone"), to: c)
            end(why: "phone")
        case .start(let tag, let codecByte, let resume):
            if let owner = session?.owner, owner != c { send(BLens.busyEvent(), to: c); return }
            guard tag != 0 else { send(BLens.errorEvent(tag: tag, msg: "Tag must be 1 to 255."), to: c); return }
            guard let codec = BLens.Codec(rawValue: codecByte) else {
                send(BLens.errorEvent(tag: tag, msg: "Unsupported codec."), to: c); return
            }
            guard let spp = BLens.samplesPerPacket(maxUpdateLength: maxUpdateLength, codec: codec) else {
                error(Self.linkTooSmall, tag: tag, to: c); return
            }
            if resume, var s = session, s.tag == tag, s.codec == codec {
                s.owner = c
                s.lostAt = nil
                s.spp = spp
                s.maxUpdateLength = maxUpdateLength
                session = s
                send(BLens.startedEvent(tag: tag, codec: codec, spp: spp, src: s.src, resumed: true), to: c)
                return
            }
            if session != nil { end(why: "replaced") }
            let id = nextSessionID
            nextSessionID += 1
            session = Session(id: id, tag: tag, codec: codec, src: selectedSrc, spp: spp,
                              maxUpdateLength: maxUpdateLength, owner: c)
            effects.append(.openCapture(session: id, src: selectedSrc))
            send(BLens.startedEvent(tag: tag, codec: codec, spp: spp, src: selectedSrc, resumed: false), to: c)
        }
    }

    // MARK: Audio and local events

    func append(_ samples: [Int16], session id: Int) {
        guard var s = session, s.id == id, s.finishing == nil, !samples.isEmpty else { return }
        session = nil  // keep the array uniquely referenced while mutating
        s.fifo.append(contentsOf: samples)
        let over = s.buffered - BLens.backlogSamples
        if over > 0 {
            let drop = min((over + BLens.block - 1) / BLens.block * BLens.block, s.buffered)
            s.fifoStart += drop
            s.baseIndex += drop
            droppedSamples += drop
        }
        if s.fifoStart > 64_000 {
            s.fifo.removeFirst(s.fifoStart)
            s.fifoStart = 0
        }
        session = s
    }

    /// The sample file finished: send what is left, including a final partial packet.
    func sourceEnded(session id: Int) { finish(id: id, why: "end", wholeBlocks: false) }

    func captureFailed(session id: Int, msg: String) {
        guard let s = session, s.id == id else { return }
        if let owner = s.owner { error(msg, tag: s.tag, to: owner) }
        finish(id: id, why: "mic", wholeBlocks: true)
    }

    func macStop() {
        guard let s = session else { return }
        finish(id: s.id, why: "mac", wholeBlocks: true)
    }

    private func finish(id: Int, why: String, wholeBlocks: Bool) {
        guard var s = session, s.id == id, s.finishing == nil else { return }
        effects.append(.closeCapture(session: id))
        if s.owner == nil { lastEnded = Ended(tag: s.tag, samples: s.produced, why: why); session = nil; return }   // nobody to tell
        if wholeBlocks { s.fifo.removeLast(s.buffered % BLens.block) }
        s.finishing = why
        session = s
    }

    func tick(now: TimeInterval) {
        if let s = session, s.owner == nil, let lost = s.lostAt, now - lost >= BLens.resumeWindow { end(why: "lost") }
    }

    private func end(why: String) {
        guard let s = session else { return }
        if s.finishing == nil { effects.append(.closeCapture(session: s.id)) }
        lastEnded = Ended(tag: s.tag, samples: s.produced, why: why)
        session = nil
    }

    /// Forget every session and central (Bluetooth transport switched off on the Mac).
    func reset() {
        end(why: "mac")
        audioSubscribers.removeAll(); eventSubscribers.removeAll(); events.removeAll()
    }

    private func error(_ msg: String, tag: UInt8, to c: Central) {
        lastError = msg
        errorCount += 1
        send(BLens.errorEvent(tag: tag, msg: msg), to: c)
    }

    private func send(_ data: Data, to c: Central) {
        events.append(Outgoing(channel: .events, central: c, data: data, samples: 0))
    }

    // MARK: Transmit queue

    /// Next value to notify. Call `pop` only after `updateValue` accepted it; otherwise retry later.
    func peek() -> Outgoing? {
        while let first = events.first {
            if eventSubscribers.contains(first.central) { return first }
            events.removeFirst()
        }
        guard let s = session, let owner = s.owner, audioSubscribers.contains(owner) else { return nil }
        // While finishing, flush the rest (mac/mic already trimmed it to whole blocks).
        let n = s.buffered >= s.spp ? s.spp : (s.finishing != nil ? s.buffered : 0)
        if n > 0 {
            let slice = s.fifo[s.fifoStart..<(s.fifoStart + n)]
            let data = BLens.audioPacket(codec: s.codec, tag: s.tag, firstIndex: UInt32(truncatingIfNeeded: s.baseIndex), samples: slice)
            return Outgoing(channel: .audio, central: owner, data: data, samples: n)
        }
        if let why = s.finishing, s.buffered == 0 {
            send(BLens.stoppedEvent(tag: s.tag, samples: s.produced, why: why), to: owner)
            lastEnded = Ended(tag: s.tag, samples: s.produced, why: why)
            session = nil
            return peek()
        }
        return nil
    }

    func pop(_ item: Outgoing) {
        switch item.channel {
        case .events:
            if events.first == item { events.removeFirst() }
        case .audio:
            guard var s = session, item.samples <= s.buffered else { return }
            s.fifoStart += item.samples
            s.baseIndex += item.samples
            session = s
            sentAudioBytes += item.data.count
        }
    }

    var status: Status {
        guard let s = session else {
            return Status(src: selectedSrc, sentAudioBytes: sentAudioBytes, droppedSamples: droppedSamples)
        }
        let phase: Phase = s.finishing != nil ? .finishing : (s.owner == nil ? .reconnecting : .live)
        return Status(phase: phase, owner: s.owner, tag: s.tag, codec: s.codec.name, spp: s.spp,
                      maxUpdateLength: s.maxUpdateLength, src: s.src, producedSamples: s.produced,
                      backlogSamples: s.buffered, sentAudioBytes: sentAudioBytes, droppedSamples: droppedSamples)
    }
}
