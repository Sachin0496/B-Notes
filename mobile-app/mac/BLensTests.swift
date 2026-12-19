import Foundation

/// Checks the Swift blens/1 code against protocol/vectors.json and exercises SessionCore without Bluetooth.
enum BLensTests {
    nonisolated(unsafe) static var failures = 0
    nonisolated(unsafe) static var checks = 0

    static func check(_ ok: Bool, _ what: @autoclosure () -> String, line: Int = #line) {
        checks += 1
        if !ok { failures += 1; print("FAIL line \(line): \(what())") }
    }

    static func hex(_ d: Data) -> String { d.map { String(format: "%02x", $0) }.joined() }
    static func hex(_ b: [UInt8]) -> String { hex(Data(b)) }

    static func run(vectorsPath: String) {
        vectorTests(path: vectorsPath)
        jsonTests()
        sessionTests()
    }

    // MARK: Vectors

    static func vectorTests(path: String) {
        guard let data = FileManager.default.contents(atPath: path),
              let v = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            check(false, "cannot read vectors at \(path)"); return
        }
        check(v["api"] as? String == BLens.api, "api")
        check(v["sampleRate"] as? Int == BLens.sampleRate, "sampleRate")
        let uuids = v["uuids"] as? [String: String] ?? [:]
        check(uuids["service"] == BLens.serviceUUID && uuids["info"] == BLens.infoUUID && uuids["control"] == BLens.controlUUID
              && uuids["events"] == BLens.eventsUUID && uuids["audio"] == BLens.audioUUID, "uuids \(uuids)")

        let enc = v["mulawEncode"] as? [[String: Int]] ?? []
        check(enc.count == 23, "mulawEncode count")
        for e in enc {
            let pcm = Int16(e["pcm"]!), code = UInt8(e["code"]!)
            check(BLens.mulawEncode(pcm) == code, "mulawEncode(\(pcm)) = \(BLens.mulawEncode(pcm)), want \(code)")
        }
        let table = v["mulawDecodeTable"] as? [Int] ?? []
        check(table.count == 256, "decode table count")
        for (c, want) in table.enumerated() where Int(BLens.mulawDecode(UInt8(c))) != want {
            check(false, "mulawDecode(\(c)) = \(BLens.mulawDecode(UInt8(c))), want \(want)")
        }
        // Exhaustive round trip property: decode(encode(decode(c))) == decode(c).
        for c in 0...255 {
            let d = BLens.mulawDecode(UInt8(c))
            if BLens.mulawDecode(BLens.mulawEncode(d)) != d { check(false, "round trip \(c)") }
        }

        let packets = v["packets"] as? [[String: Any]] ?? []
        check(packets.count == 4, "packet count")
        for p in packets {
            let codec = BLens.Codec(rawValue: UInt8(p["codec"] as! Int))!
            let pcm = (p["pcm"] as! [Int]).map { Int16($0) }
            let got = BLens.audioPacket(codec: codec, tag: UInt8(p["tag"] as! Int),
                                        firstIndex: UInt32(p["firstIndex"] as! Int), samples: pcm[...])
            check(hex(got) == p["hex"] as! String, "packet \(p["name"]!): \(hex(got))")
        }

        let commands = Dictionary(uniqueKeysWithValues: (v["commands"] as? [[String: String]] ?? []).map { ($0["name"]!, $0["hex"]!) })
        check(hex(BLens.startCommand(tag: 7, codec: .mulaw)) == commands["start mulaw"], "start mulaw")
        check(hex(BLens.startCommand(tag: 9, codec: .pcm16, resume: true)) == commands["start pcm16 resume"], "start resume")
        check(hex(BLens.stopCommand(tag: 7)) == commands["stop"], "stop")
        check(hex(BLens.pingCommand(3)) == commands["ping"], "ping")
        func bytes(_ h: String) -> [UInt8] {
            var out: [UInt8] = []; var i = h.startIndex
            while i < h.endIndex { let j = h.index(i, offsetBy: 2); out.append(UInt8(h[i..<j], radix: 16)!); i = j }
            return out
        }
        check(BLens.parseCommand(bytes(commands["start mulaw"] ?? "")) == .success(.start(tag: 7, codec: 1, resume: false)), "parse start")
        check(BLens.parseCommand(bytes(commands["start pcm16 resume"] ?? "")) == .success(.start(tag: 9, codec: 2, resume: true)), "parse resume")
        check(BLens.parseCommand(bytes(commands["stop"] ?? "")) == .success(.stop(tag: 7)), "parse stop")
        check(BLens.parseCommand(bytes(commands["ping"] ?? "")) == .success(.ping(n: 3)), "parse ping")
        check(BLens.parseCommand([0x01, 7, 1]) == .failure(.tooShort), "short start")
        check(BLens.parseCommand([0x02]) == .failure(.tooShort), "short stop")
        check(BLens.parseCommand([]) == .failure(.tooShort), "empty")
        check(BLens.parseCommand([0x09, 1]) == .failure(.unknown), "unknown op")

        let streams = Dictionary(uniqueKeysWithValues: (v["streamMessages"] as? [[String: String]] ?? []).map { ($0["name"]!, $0["hex"]!) })
        check(hex(BLens.streamMessage(channel: BLens.chControl, body: Data(BLens.startCommand(tag: 7, codec: .pcm16)))) == streams["control start over USB"], "stream control")
        let started = BLens.jsonBytes(.object([("e", .string("started")), ("tag", .int(7)), ("codec", .string("pcm16")),
                                                ("spp", .int(1600)), ("src", .string("mic"))]))
        check(hex(BLens.streamMessage(channel: BLens.chEvent, body: started)) == streams["event started over USB"], "stream event")
    }

    // MARK: JSON

    static func jsonTests() {
        func s(_ d: Data) -> String { String(decoding: d, as: UTF8.self) }
        check(s(BLens.info(src: "mic")) == #"{"api":"blens/1","name":"B Lens","model":"Mac emulator","fw":"1.0.0","rate":16000,"codecs":["mulaw","pcm16"],"src":"mic"}"#, "info")
        check(s(BLens.startedEvent(tag: 7, codec: .mulaw, spp: 320, src: "mic", resumed: false)) == #"{"e":"started","tag":7,"codec":"mulaw","spp":320,"src":"mic","resumed":false}"#, "started")
        check(s(BLens.stoppedEvent(tag: 7, samples: 960000, why: "phone")) == #"{"e":"stopped","tag":7,"samples":960000,"why":"phone"}"#, "stopped")
        check(s(BLens.errorEvent(tag: 7, msg: "Microphone access is off for B-Notes Glasses.")) == #"{"e":"error","tag":7,"msg":"Microphone access is off for B-Notes Glasses."}"#, "error")
        check(s(BLens.busyEvent()) == #"{"e":"busy"}"#, "busy")
        check(s(BLens.pongEvent(3)) == #"{"e":"pong","n":3}"#, "pong")
        check(s(BLens.jsonBytes(.string("a\"b\\c\nd\u{1}é/"))) == #""a\"b\\c\nd\u0001é/""#, "escapes like Python ensure_ascii=False")
        check(BLens.errorEvent(tag: 255, msg: String(repeating: "x", count: 400)).count <= 160, "error capped at 160 bytes")
        check(BLens.errorEvent(tag: 255, msg: String(repeating: "é", count: 200)).count <= 160, "error capped with multibyte")
    }

    // MARK: Session state machine

    static func sessionTests() {
        let phone = UUID(), other = UUID()
        func connected(_ c: UUID, _ core: SessionCore) { core.subscribed(c, .events); core.subscribed(c, .audio) }
        func drain(_ core: SessionCore, accept: Int = .max) -> [SessionCore.Outgoing] {
            var out: [SessionCore.Outgoing] = []
            while out.count < accept, let o = core.peek() { core.pop(o); out.append(o) }
            return out
        }
        func json(_ o: SessionCore.Outgoing) -> String { String(decoding: o.data, as: UTF8.self) }
        func index(_ o: SessionCore.Outgoing) -> UInt32 { o.data[2..<6].withUnsafeBytes { UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self)) } }
        func samples(_ n: Int) -> [Int16] { (0..<n).map { Int16(truncatingIfNeeded: $0) } }

        // spp
        check(BLens.samplesPerPacket(maxUpdateLength: 512, codec: .mulaw) == 320, "spp 512")
        check(BLens.samplesPerPacket(maxUpdateLength: 326, codec: .mulaw) == 320, "spp 326")
        check(BLens.samplesPerPacket(maxUpdateLength: 325, codec: .mulaw) == 160, "spp 325")
        check(BLens.samplesPerPacket(maxUpdateLength: 166, codec: .mulaw) == 160, "spp 166")
        check(BLens.samplesPerPacket(maxUpdateLength: 165, codec: .mulaw) == nil, "spp 165 too small")
        check(BLens.samplesPerPacket(maxUpdateLength: 20, codec: .mulaw) == nil, "spp default MTU")
        check(BLens.samplesPerPacket(maxUpdateLength: 512, codec: .pcm16) == 160, "pcm16 spp 512")
        check(BLens.samplesPerPacket(maxUpdateLength: 646, codec: .pcm16) == 320, "pcm16 spp 646")

        // START -> started, open capture; audio; STOP -> stopped
        var core = SessionCore()
        connected(phone, core)
        core.handle(.start(tag: 7, codec: 1, resume: false), from: phone, maxUpdateLength: 512, now: 0)
        check(core.takeEffects() == [.openCapture(session: 1, src: "mic")], "start opens capture")
        var out = drain(core)
        check(out.count == 1 && json(out[0]) == #"{"e":"started","tag":7,"codec":"mulaw","spp":320,"src":"mic","resumed":false}"#, "started event")
        core.append(samples(700), session: 1)
        out = drain(core)
        check(out.count == 2 && out.allSatisfy { $0.channel == .audio && $0.data.count == 326 }, "two full packets, remainder waits")
        check(out.count == 2 && index(out[0]) == 0 && index(out[1]) == 320 && out[0].data[1] == 7 && out[0].data[0] == 1, "packet headers")
        core.append(samples(1), session: 99)
        check(core.status.producedSamples == 700, "stale capture ignored")
        core.handle(.stop(tag: 7), from: phone, maxUpdateLength: 512, now: 1)
        check(core.takeEffects() == [.closeCapture(session: 1)], "stop closes capture")
        out = drain(core)
        check(out.count == 1 && json(out[0]) == #"{"e":"stopped","tag":7,"samples":700,"why":"phone"}"#, "stopped phone \(out.map(json))")
        check(core.session == nil, "idle after stop")

        // PING -> pong, works for anyone
        core.handle(.ping(n: 3), from: phone, maxUpdateLength: 512, now: 2)
        check(drain(core).map(json) == [#"{"e":"pong","n":3}"#], "pong")

        // Busy for a second central
        core = SessionCore()
        connected(phone, core); connected(other, core)
        core.handle(.start(tag: 5, codec: 1, resume: false), from: phone, maxUpdateLength: 512, now: 0)
        _ = drain(core)
        core.handle(.start(tag: 6, codec: 1, resume: false), from: other, maxUpdateLength: 512, now: 0)
        out = drain(core)
        check(out.count == 1 && out[0].central == other && json(out[0]) == #"{"e":"busy"}"#, "busy for second phone")
        check(core.session?.tag == 5 && core.session?.owner == phone, "owner unchanged")
        core.handle(.stop(tag: 5), from: other, maxUpdateLength: 512, now: 0)
        check(drain(core).map(json) == [#"{"e":"busy"}"#] && core.session != nil, "other cannot stop")

        // Link too small -> error, no session
        core = SessionCore()
        connected(phone, core)
        core.handle(.start(tag: 4, codec: 1, resume: false), from: phone, maxUpdateLength: 20, now: 0)
        out = drain(core)
        check(core.session == nil && core.takeEffects().isEmpty, "no session on small link")
        check(out.map(json) == [#"{"e":"error","tag":4,"msg":"Bluetooth link too small. Reconnect the phone."}"#], "small link error")

        // Resume within the window keeps the index
        core = SessionCore()
        connected(phone, core)
        core.handle(.start(tag: 9, codec: 1, resume: false), from: phone, maxUpdateLength: 512, now: 0)
        _ = drain(core); _ = core.takeEffects()
        core.append(samples(640), session: 1)
        _ = drain(core)
        core.unsubscribed(phone, .audio, now: 10)
        check(core.status.phase == .reconnecting, "reconnecting")
        core.append(samples(480), session: 1)  // keeps capturing while away
        check(drain(core).isEmpty, "nothing sent while away")
        let back = UUID()
        connected(back, core)
        core.tick(now: 29)
        core.handle(.start(tag: 9, codec: 1, resume: true), from: back, maxUpdateLength: 185, now: 29)
        check(core.takeEffects().isEmpty, "resume keeps capture open")
        out = drain(core)
        check(out.count == 4 && json(out[0]) == #"{"e":"started","tag":9,"codec":"mulaw","spp":160,"src":"mic","resumed":true}"#, "resumed started \(out.map(json))")
        check(out.count == 4 && index(out[1]) == 640 && index(out[2]) == 800 && index(out[3]) == 960 && out[1].central == back, "index continues")

        // Resume after the window restarts at 0
        core.unsubscribed(back, .events, now: 30)
        core.tick(now: 50)
        check(core.session == nil && core.takeEffects() == [.closeCapture(session: 1)], "window expiry closes mic")
        connected(phone, core)
        core.handle(.start(tag: 9, codec: 1, resume: true), from: phone, maxUpdateLength: 512, now: 51)
        check(core.takeEffects() == [.openCapture(session: 2, src: "mic")], "new capture")
        core.append(samples(320), session: 2)
        out = drain(core)
        check(out.count == 2 && json(out[0]).contains(#""resumed":false"#) && index(out[1]) == 0, "restart at 0")

        // Resume with an unknown tag starts a new session too; a new tag stops the old one first
        core.handle(.start(tag: 10, codec: 1, resume: true), from: phone, maxUpdateLength: 512, now: 52)
        check(core.takeEffects() == [.closeCapture(session: 2), .openCapture(session: 3, src: "mic")], "new tag replaces session")
        check(drain(core).map(json).first?.contains(#""tag":10"#) == true && core.status.producedSamples == 0, "new tag from 0")

        // Flow control: a busy queue keeps the packet
        core = SessionCore()
        connected(phone, core)
        core.handle(.start(tag: 1, codec: 2, resume: false), from: phone, maxUpdateLength: 512, now: 0)
        _ = drain(core)
        core.append(samples(320), session: 1)
        let first = core.peek()
        let again = core.peek()   // updateValue returned false: nothing popped
        check(first != nil && first == again && first!.data.count == 6 + 320, "retry yields same pcm16 packet")
        out = drain(core)
        check(out.count == 2 && index(out[0]) == 0 && index(out[1]) == 160, "nothing lost after retry")

        // Backlog cap drops the oldest whole blocks
        core = SessionCore()
        connected(phone, core)
        core.handle(.start(tag: 2, codec: 1, resume: false), from: phone, maxUpdateLength: 512, now: 0)
        _ = drain(core)
        core.append(samples(BLens.backlogSamples), session: 1)
        check(core.status.backlogSamples == BLens.backlogSamples && core.droppedSamples == 0, "full backlog kept")
        core.append(samples(100), session: 1)
        check(core.status.backlogSamples == BLens.backlogSamples + 100 - 160 && core.droppedSamples == 160, "oldest block dropped")
        let p = core.peek()!
        check(index(p) == 160 && p.data[6] == BLens.mulawEncode(160), "first packet after drop starts at 160")
        check(core.status.producedSamples == BLens.backlogSamples + 100, "produced counts dropped samples")

        // Sample file end flushes a final partial packet, then stopped end
        core = SessionCore()
        core.selectedSrc = "sample"
        connected(phone, core)
        core.handle(.start(tag: 3, codec: 1, resume: false), from: phone, maxUpdateLength: 512, now: 0)
        check(drain(core).map(json).first?.contains(#""src":"sample""#) == true && core.infoSrc == "sample", "sample source")
        core.append(samples(500), session: 1)
        core.sourceEnded(session: 1)
        check(core.takeEffects() == [.openCapture(session: 1, src: "sample"), .closeCapture(session: 1)], "end closes source")
        out = drain(core)
        check(out.count == 3 && out[1].data.count == 6 + 180 && index(out[1]) == 320, "final partial packet")
        check(out.count == 3 && json(out[2]) == #"{"e":"stopped","tag":3,"samples":500,"why":"end"}"#, "stopped end")

        // Mac stop flushes whole blocks; mic failure sends error then stopped mic
        core = SessionCore()
        connected(phone, core)
        core.handle(.start(tag: 4, codec: 1, resume: false), from: phone, maxUpdateLength: 512, now: 0)
        _ = drain(core)
        core.append(samples(500), session: 1)
        core.macStop()
        out = drain(core)
        check(out.count == 3 && out[1].samples == 160 && json(out[2]) == #"{"e":"stopped","tag":4,"samples":480,"why":"mac"}"#, "stopped mac \(out.map(json))")
        core.handle(.start(tag: 8, codec: 1, resume: false), from: phone, maxUpdateLength: 512, now: 1)
        _ = drain(core)
        core.captureFailed(session: 2, msg: "Microphone access is off for B-Notes Glasses.")
        check(drain(core).map(json) == [#"{"e":"error","tag":8,"msg":"Microphone access is off for B-Notes Glasses."}"#,
                                        #"{"e":"stopped","tag":8,"samples":0,"why":"mic"}"#], "mic failure")
        check(core.session == nil, "idle after mic failure")

        // Events to a central that is not subscribed are discarded, never block the queue
        core = SessionCore()
        core.handle(.ping(n: 1), from: other, maxUpdateLength: 512, now: 0)
        check(core.peek() == nil, "unsubscribed event dropped")
    }
}
