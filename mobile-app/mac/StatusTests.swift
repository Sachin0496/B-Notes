import Foundation

@main
struct StatusTests {
    static func main() {
        let check = BLensTests.check
        check(BridgeStatus.parse("Installing B-Notes…") == .setup("Installing B-Notes…"), "installing", #line)
        check(BridgeStatus.parse("On the phone choose Glasses · USB and tap Connect glasses.") == .waiting, "waiting", #line)
        check(BridgeStatus.parse("Connected to B-Notes. Starting audio input…") == .starting, "starting", #line)
        check(BridgeStatus.parse("\rListening  01:13   ·   Stop on the phone to write notes") == .live("01:13"), "live", #line)
        check(BridgeStatus.parse("adb: no devices/emulators found") == nil, "noise", #line)
        check(BridgeStatus.parse("Copying asr/encoder.int8.onnx…") == .setup("Copying speech models…"), "copying", #line)
        let vectors = CommandLine.arguments.dropFirst().first ?? "../protocol/vectors.json"
        BLensTests.run(vectorsPath: vectors)
        if BLensTests.failures > 0 {
            print("Mac tests FAILED: \(BLensTests.failures) of \(BLensTests.checks) checks")
            exit(1)
        }
        print("Mac status and blens/1 checks passed (\(BLensTests.checks) checks)")
    }
}
