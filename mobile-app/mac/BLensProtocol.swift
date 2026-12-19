import Foundation

/// blens/1 wire format. Mirrors scripts/blens.py byte for byte; protocol/vectors.json checks it.
enum BLens {
    static let api = "blens/1"
    static let sampleRate = 16000
    static let advertisedName = "B Lens"
    static let uuidSuffix = "-B1E5-4A7C-9D2F-3C8E5A1B7D90"
    static let serviceUUID = "6E4B0001" + uuidSuffix
    static let infoUUID = "6E4B0002" + uuidSuffix
    static let controlUUID = "6E4B0003" + uuidSuffix
    static let eventsUUID = "6E4B0004" + uuidSuffix
    static let audioUUID = "6E4B0005" + uuidSuffix

    static let opStart: UInt8 = 0x01
    static let opStop: UInt8 = 0x02
    static let opPing: UInt8 = 0x03
    static let flagResume: UInt8 = 0x01
    static let audioHeader = 6
    static let block = 160            // 10 ms
    static let maxSpp = 320
    static let maxEventBytes = 160
    static let resumeWindow: TimeInterval = 20
    static let backlogSamples = 20 * 16000

    static let chInfo: UInt8 = 0x49, chControl: UInt8 = 0x43, chEvent: UInt8 = 0x45, chAudio: UInt8 = 0x41

    // MARK: G.711 µ-law, no zero trap
    private static let bias = 0x84
    private static let clip = 32635

    static func mulawEncode(_ sample: Int16) -> UInt8 {
        let s = Int(sample)
        let sign = s < 0 ? 0x80 : 0
        let magnitude = min(sign != 0 ? -s : s, clip) + bias
        let top = (magnitude >> 7) & 0xFF
        let exponent = max((top == 0 ? 0 : (Int.bitWidth - top.leadingZeroBitCount)) - 1, 0)
        let mantissa = (magnitude >> (exponent + 3)) & 0x0F
        return UInt8(~(sign | (exponent << 4) | mantissa) & 0xFF)
    }

    static func mulawDecode(_ code: UInt8) -> Int16 {
        let c = Int(~code & 0xFF)
        let exponent = (c >> 4) & 0x07
        let magnitude = ((((c & 0x0F) << 3) + bias) << exponent) - bias
        return Int16(c & 0x80 != 0 ? -magnitude : magnitude)
    }

    // MARK: Codec
    enum Codec: UInt8 {
        case mulaw = 0x01, pcm16 = 0x02
        var name: String { self == .mulaw ? "mulaw" : "pcm16" }
        var bytesPerSample: Int { self == .mulaw ? 1 : 2 }
    }

    static func encode(_ codec: Codec, _ samples: ArraySlice<Int16>, into out: inout Data) {
        switch codec {
        case .mulaw:
            out.append(contentsOf: samples.map(mulawEncode))
        case .pcm16:
            out.reserveCapacity(out.count + samples.count * 2)
            for s in samples {
                let u = UInt16(bitPattern: s)
                out.append(UInt8(u & 0xFF)); out.append(UInt8(u >> 8))
            }
        }
    }

    static func audioPacket(codec: Codec, tag: UInt8, firstIndex: UInt32, samples: ArraySlice<Int16>) -> Data {
        var d = Data(capacity: audioHeader + samples.count * codec.bytesPerSample)
        d.append(codec.rawValue); d.append(tag)
        withUnsafeBytes(of: firstIndex.littleEndian) { d.append(contentsOf: $0) }
        encode(codec, samples, into: &d)
        return d
    }

    /// Samples per packet for a central, or nil when the link is too small (< 160 samples).
    /// For µ-law this is exactly the spec formula; PCM16 divides by its 2 bytes per sample.
    static func samplesPerPacket(maxUpdateLength: Int, codec: Codec) -> Int? {
        let blocks = max(maxUpdateLength - audioHeader, 0) / (block * codec.bytesPerSample)
        let spp = min(maxSpp, blocks * block)
        return spp < block ? nil : spp
    }

    // MARK: Commands
    enum Command: Equatable {
        case start(tag: UInt8, codec: UInt8, resume: Bool)
        case stop(tag: UInt8)
        case ping(n: UInt8)
    }

    enum CommandError: Error, Equatable { case unknown, tooShort }

    static func parseCommand(_ body: [UInt8]) -> Result<Command, CommandError> {
        guard let op = body.first else { return .failure(.tooShort) }
        switch op {
        case opStart:
            return body.count >= 4 ? .success(.start(tag: body[1], codec: body[2], resume: body[3] & flagResume != 0)) : .failure(.tooShort)
        case opStop:
            return body.count >= 2 ? .success(.stop(tag: body[1])) : .failure(.tooShort)
        case opPing:
            return body.count >= 2 ? .success(.ping(n: body[1])) : .failure(.tooShort)
        default:
            return .failure(.unknown)
        }
    }

    static func startCommand(tag: UInt8, codec: Codec, resume: Bool = false) -> [UInt8] { [opStart, tag, codec.rawValue, resume ? flagResume : 0] }
    static func stopCommand(tag: UInt8) -> [UInt8] { [opStop, tag] }
    static func pingCommand(_ n: UInt8) -> [UInt8] { [opPing, n] }

    static func streamMessage(channel: UInt8, body: Data) -> Data {
        let length = UInt16(body.count + 1)
        var d = Data([UInt8(length >> 8), UInt8(length & 0xFF), channel])
        d.append(body)
        return d
    }

    // MARK: JSON
    /// Ordered JSON value so key order matches Python's dict order in blens.py.
    enum JSON {
        case string(String), int(Int), bool(Bool), array([JSON]), object([(String, JSON)])
    }

    /// Compact UTF-8 JSON, same bytes as json.dumps(separators=(",", ":"), ensure_ascii=False).
    static func jsonBytes(_ value: JSON) -> Data {
        var s = ""
        write(value, to: &s)
        return Data(s.utf8)
    }

    private static func write(_ value: JSON, to s: inout String) {
        switch value {
        case .string(let v): quote(v, to: &s)
        case .int(let v): s += String(v)
        case .bool(let v): s += v ? "true" : "false"
        case .array(let items):
            s += "["
            for (i, item) in items.enumerated() { if i > 0 { s += "," }; write(item, to: &s) }
            s += "]"
        case .object(let pairs):
            s += "{"
            for (i, (k, v)) in pairs.enumerated() { if i > 0 { s += "," }; quote(k, to: &s); s += ":"; write(v, to: &s) }
            s += "}"
        }
    }

    private static func quote(_ v: String, to s: inout String) {
        s += "\""
        for u in v.unicodeScalars {
            switch u {
            case "\"": s += "\\\""
            case "\\": s += "\\\\"
            case "\n": s += "\\n"
            case "\r": s += "\\r"
            case "\t": s += "\\t"
            case "\u{08}": s += "\\b"
            case "\u{0C}": s += "\\f"
            default:
                if u.value < 0x20 { s += String(format: "\\u%04x", u.value) } else { s.unicodeScalars.append(u) }
            }
        }
        s += "\""
    }

    // MARK: Messages
    static func info(src: String) -> Data {
        jsonBytes(.object([
            ("api", .string(api)), ("name", .string(advertisedName)), ("model", .string("Mac emulator")),
            ("fw", .string("1.0.0")), ("rate", .int(sampleRate)),
            ("codecs", .array([.string("mulaw"), .string("pcm16")])), ("src", .string(src)),
        ]))
    }

    static func startedEvent(tag: UInt8, codec: Codec, spp: Int, src: String, resumed: Bool) -> Data {
        jsonBytes(.object([("e", .string("started")), ("tag", .int(Int(tag))), ("codec", .string(codec.name)),
                           ("spp", .int(spp)), ("src", .string(src)), ("resumed", .bool(resumed))]))
    }

    static func stoppedEvent(tag: UInt8, samples: Int, why: String) -> Data {
        jsonBytes(.object([("e", .string("stopped")), ("tag", .int(Int(tag))), ("samples", .int(samples)), ("why", .string(why))]))
    }

    /// Error event, shortening `msg` so the event never exceeds 160 bytes.
    static func errorEvent(tag: UInt8, msg: String) -> Data {
        var m = msg
        while true {
            let d = jsonBytes(.object([("e", .string("error")), ("tag", .int(Int(tag))), ("msg", .string(m))]))
            if d.count <= maxEventBytes || m.isEmpty { return d }
            m.removeLast()
        }
    }

    static func busyEvent() -> Data { jsonBytes(.object([("e", .string("busy"))])) }
    static func pongEvent(_ n: UInt8) -> Data { jsonBytes(.object([("e", .string("pong")), ("n", .int(Int(n)))])) }
}
