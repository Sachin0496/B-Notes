import SwiftUI
import AppKit

private let appFolder = Bundle.main.bundleURL.deletingLastPathComponent()
private let sampleURL = appFolder.appendingPathComponent("samples/three-voices.wav")

enum Transport: Hashable { case bluetooth, usb }

/// USB fallback: runs B-Notes.command and follows its stdout through BridgeStatus.
@MainActor
final class Bridge: ObservableObject {
    @Published var status = BridgeStatus.idle
    @Published var sample = false
    @Published var connection = ""
    @Published var pairingAddress = ""
    @Published var code = ""
    @Published var showSetup = false
    @Published var running = false
    @Published var installing = false
    @Published var installLines: [String] = []
    @Published var installResult: String?
    private var process: Process?
    private var lastLine = ""

    var busy: Bool { running || installing }

    /// Starts B-Notes.command and calls `line` for every output line; returns nil if it could not start.
    private func launch(_ arguments: [String], stdin: Pipe?, line: @escaping (String) -> Void,
                        done: @escaping (Int32) -> Void) -> Process? {
        let script = appFolder.appendingPathComponent("B-Notes.command")
        guard FileManager.default.fileExists(atPath: script.path) else {
            status = .failed("Keep this app next to B-Notes.command in the mobile-app folder.")
            return nil
        }
        let task = Process()
        task.executableURL = URL(fileURLWithPath: "/bin/bash")
        task.arguments = [script.path] + arguments
        task.currentDirectoryURL = appFolder
        task.standardInput = stdin ?? FileHandle.nullDevice
        let pipe = Pipe()
        task.standardOutput = pipe
        task.standardError = pipe
        do { try task.run() } catch {
            status = .failed(error.localizedDescription)
            return nil
        }
        let handle = pipe.fileHandleForReading
        Task {
            var buffer: [UInt8] = []
            do {
                for try await byte in handle.bytes {
                    if byte == 10 || byte == 13 {
                        let text = String(decoding: buffer, as: UTF8.self).trimmingCharacters(in: .whitespaces)
                        buffer.removeAll(keepingCapacity: true)
                        if !text.isEmpty { line(text) }
                    } else if buffer.count < 2048 {
                        buffer.append(byte)
                    }
                }
            } catch {
                line(error.localizedDescription)
            }
            task.waitUntilExit()
            done(task.terminationStatus)
        }
        return task
    }

    func start(pair: Bool = false) {
        guard !busy else { return }
        let input = Pipe()
        var arguments: [String] = []
        if pair {
            arguments = ["--pair", pairingAddress]
        } else {
            if !connection.isEmpty { arguments += ["--connect", connection] }
            if sample { arguments += ["--file", sampleURL.path] }
        }
        lastLine = ""
        status = .setup(pair ? "Pairing with Android…" : "Checking the USB connection…")
        running = true
        process = launch(arguments, stdin: pair ? input : nil, line: { [weak self] text in
            self?.lastLine = text
            if let phase = BridgeStatus.parse(text) { self?.status = phase }
        }, done: { [weak self] code in
            guard let self else { return }
            running = false
            process = nil
            if code != 0 {
                status = .failed(lastLine.isEmpty ? "Connect the phone with a USB cable and allow USB debugging." : lastLine)
            } else if pair {
                pairingAddress = ""
                status = .paired
            } else if case .waiting = status {
                status = .idle
            } else {
                status = .finished
            }
        })
        guard process != nil else { running = false; return }
        if pair {
            try? input.fileHandleForWriting.write(contentsOf: Data((code + "\n").utf8))
            try? input.fileHandleForWriting.close()
            code = ""
        } else {
            showSetup = false
        }
    }

    /// `B-Notes.command --install`: installs or updates the APK and models over USB, opens the app, exits.
    func install() {
        guard !busy else { return }
        installing = true
        installLines = ["Looking for the phone on USB…"]
        installResult = nil
        process = launch(["--install"], stdin: nil, line: { [weak self] text in
            guard let self else { return }
            installLines.append(text)
            if installLines.count > 4 { installLines.removeFirst(installLines.count - 4) }
        }, done: { [weak self] code in
            guard let self else { return }
            installing = false
            process = nil
            installResult = code == 0 ? "Phone app is up to date." : (installLines.last ?? "Install failed.")
            if code == 0 { installLines = [] }
        })
        if process == nil { installing = false; installLines = [] }
    }

    func stop() {
        if let process, process.isRunning { process.interrupt() }
    }
}

/// Bluetooth glasses: thin MainActor mirror of BLensPeripheral.
@MainActor
final class Glasses: ObservableObject {
    @Published private(set) var state = GlassesState()
    private var peripheral: BLensPeripheral!

    init() {
        peripheral = BLensPeripheral(sampleURL: sampleURL) { [weak self] state in
            Task { @MainActor in if self?.state != state { self?.state = state } }
        }
    }

    func setEnabled(_ on: Bool) { peripheral.setEnabled(on) }
    func setSource(sample: Bool) { peripheral.setSource(sample: sample) }
    func stop() { peripheral.stopFromMac() }
    var active: Bool { state.session.phase != .idle }
}

private func clock(_ samples: Int) -> String {
    let s = samples / BLens.sampleRate
    return String(format: "%02d:%02d", s / 60, s % 60)
}

private func openSettings(_ pane: String) {
    if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?\(pane)") { NSWorkspace.shared.open(url) }
}

struct ControlWindow: View {
    @ObservedObject var bridge: Bridge
    @ObservedObject var glasses: Glasses
    @State private var transport = Transport.bluetooth
    private let amber = Color(red: 1, green: 0.71, blue: 0.22)

    private var usbDetail: (String, String, String) {
        switch bridge.status {
        case .idle:
            return ("cable.connector", "Connect your Android phone", "Plug the phone into this Mac with a USB cable and allow USB debugging.")
        case .paired:
            return ("checkmark.circle", "Phone paired", "Select Connect phone. If discovery fails, enter the connection address under Advanced.")
        case .setup(let message):
            return ("arrow.down.circle", message, "Keep the phone unlocked. First setup copies about 1.6 GB of offline models.")
        case .waiting:
            return ("iphone", "Ready on this Mac", "On the phone, choose Glasses → USB and tap Connect glasses.")
        case .starting:
            return ("waveform", "Opening audio input…", bridge.sample ? "Playing the three-voice sample." : "Allow microphone access if macOS asks.")
        case .live(let time):
            return ("waveform", time, bridge.sample ? "Streaming sample audio. The Mac microphone is off." : "Streaming the Mac microphone. Watch the transcript on your phone.")
        case .finished:
            return ("checkmark.circle", "Audio stopped", "Review the transcript, decisions and open follow-ups in B-Notes on your phone.")
        case .failed(let message):
            return ("exclamationmark.circle", "Check the connection", message)
        }
    }

    private var bleDetail: (String, String, String) {
        let st = glasses.state, s = st.session
        let what = s.src == "sample" ? "Streaming the three-voice sample. The Mac microphone is off." : "Streaming the Mac microphone to the phone."
        switch st.radio {
        case .disabled, .starting:
            return ("antenna.radiowaves.left.and.right", "Starting Bluetooth…", "If macOS asks, allow Bluetooth for B-Notes Glasses.")
        case .off:
            return ("antenna.radiowaves.left.and.right.slash", "Bluetooth is off", "Turn on Bluetooth in Control Center or System Settings → Bluetooth.")
        case .unauthorized:
            return ("lock", "Bluetooth permission needed", "Open System Settings → Privacy & Security → Bluetooth and turn on B-Notes Glasses, then reopen this app.")
        case .unsupported:
            return ("xmark.circle", "Bluetooth LE is unavailable", "This Mac can’t act as the glasses over Bluetooth. Choose USB cable instead.")
        case .failed(let message):
            return ("exclamationmark.circle", "Bluetooth problem", message)
        case .advertising:
            break
        }
        switch s.phase {
        case .live:
            return ("waveform", clock(s.producedSamples), what)
        case .reconnecting:
            return ("arrow.triangle.2.circlepath", "Reconnecting…  \(clock(s.producedSamples))", "The link dropped. The Mac keeps recording for 20 s while the phone reconnects.")
        case .finishing:
            return ("arrow.up.circle", "Sending the last audio…", "The phone writes notes when it has everything.")
        case .idle:
            break
        }
        let ready = "On the phone choose Glasses → Bluetooth and tap Connect glasses. Airplane mode is fine with Bluetooth on."
        if let end = st.lastEnd {
            let why: String
            switch end.why {
            case "end": why = "The sample finished. The phone is writing notes."
            case "mac": why = "Stopped on this Mac. The phone is writing notes."
            case "mic": why = st.notice ?? "The microphone stopped."
            case "lost": why = "The phone did not reconnect within 20 s."
            default: why = "The phone is writing notes."
            }
            return ("checkmark.circle", "Audio stopped · \(clock(end.samples))", why + (st.phones > 0 ? " Ready for the next recording." : ""))
        }
        if st.phones > 0 {
            return ("iphone", "Phone connected", "Start the recording on the phone. The Mac microphone stays off until then.")
        }
        return ("eyeglasses", "Ready as B Lens", ready)
    }

    private var detail: (String, String, String) { transport == .usb ? usbDetail : bleDetail }
    private var starting: Bool { if case .setup = bridge.status { return true }; return false }
    private var live: Bool {
        if transport == .bluetooth { return glasses.state.radio == .advertising && glasses.state.session.phase == .live }
        if case .live = bridge.status { return true }; return false
    }
    private var locked: Bool { bridge.busy || glasses.active }

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            HStack(spacing: 10) {
                Image(systemName: "eyeglasses").font(.system(size: 27)).foregroundStyle(amber)
                Text("B-Notes").font(.system(size: 22, weight: .semibold))
                Spacer()
                Label("Glasses audio", systemImage: "waveform").font(.callout).foregroundStyle(.secondary)
            }
            Picker("Link", selection: $transport) {
                Label("Bluetooth", systemImage: "antenna.radiowaves.left.and.right").tag(Transport.bluetooth)
                Label("USB cable", systemImage: "cable.connector").tag(Transport.usb)
            }.pickerStyle(.segmented).labelsHidden().disabled(locked)
            Picker("Audio source", selection: $bridge.sample) {
                Text("Mac microphone").tag(false)
                Text("Try a sample").tag(true)
            }.pickerStyle(.segmented).labelsHidden().disabled(locked)
            VStack(spacing: 10) {
                Image(systemName: detail.0).font(.system(size: 32, weight: .medium)).foregroundStyle(amber)
                Text(detail.1).font(.system(size: live ? 34 : 19, weight: .semibold)).monospacedDigit()
                Text(detail.2).font(.system(size: 14)).foregroundStyle(.secondary)
                    .multilineTextAlignment(.center).lineSpacing(3).lineLimit(4)
                if transport == .bluetooth && glasses.active { linkStats }
            }.padding(.horizontal, 20).padding(.vertical, 14).frame(maxWidth: .infinity, minHeight: 172)
                .background(.white.opacity(0.05), in: RoundedRectangle(cornerRadius: 16))
            if transport == .bluetooth, let notice = glasses.state.notice, !glasses.active || glasses.state.session.phase == .finishing {
                Label(notice, systemImage: "exclamationmark.triangle").font(.callout).foregroundStyle(amber)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if transport == .usb && !bridge.busy { wirelessSetup }
            primaryButton
            installRow
            Text("Transcription and notes run on the phone. Nothing here uses the network.").font(.callout)
                .foregroundStyle(.secondary).frame(maxWidth: .infinity).multilineTextAlignment(.center)
        }
        .padding(26).frame(width: 436)
        .background(Color(red: 0.075, green: 0.075, blue: 0.083))
        .preferredColorScheme(.dark)
        .onAppear { glasses.setSource(sample: bridge.sample); glasses.setEnabled(transport == .bluetooth) }
        .onChange(of: transport) { _, t in glasses.setEnabled(t == .bluetooth) }
        .onChange(of: bridge.sample) { _, s in glasses.setSource(sample: s) }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.willTerminateNotification)) { _ in
            bridge.stop(); glasses.stop()
        }
        .onDisappear { bridge.stop(); glasses.stop() }
    }

    private var linkStats: some View {
        let st = glasses.state, s = st.session
        return VStack(spacing: 6) {
            GeometryReader { g in
                ZStack(alignment: .leading) {
                    Capsule().fill(.white.opacity(0.08))
                    Capsule().fill(amber).frame(width: max(4, g.size.width * CGFloat(st.level)))
                        .animation(.linear(duration: 0.2), value: st.level)
                }
            }.frame(height: 6).padding(.horizontal, 30)
            Text("\(s.codec) · \(s.spp) samples/packet · MTU \(s.maxUpdateLength + 3) · \(String(format: "%.1f", st.bytesPerSecond / 1000)) kB/s · backlog \(String(format: "%.1f", Double(s.backlogSamples) / 16000)) s")
                .font(.system(size: 11)).monospacedDigit().foregroundStyle(.tertiary)
        }.padding(.top, 4)
    }

    private var wirelessSetup: some View {
        DisclosureGroup("Advanced: wireless ADB", isExpanded: $bridge.showSetup) {
            VStack(alignment: .leading, spacing: 9) {
                Text("Needs Wi-Fi. On Android, open Developer options → Wireless debugging → Pair device with pairing code.")
                    .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                HStack {
                    TextField("Pairing IP:port", text: $bridge.pairingAddress)
                    SecureField("6 digits", text: $bridge.code).frame(width: 88)
                    Button("Pair") { bridge.start(pair: true) }
                        .disabled(bridge.code.count != 6 || bridge.pairingAddress.isEmpty)
                }
                Divider()
                Text("Already paired? Enter the main screen’s IP and port. This port differs from the pairing port.")
                    .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                TextField("Connection IP:port  ·  optional", text: $bridge.connection)
            }.padding(.top, 8)
        }
    }

    @ViewBuilder private var primaryButton: some View {
        if transport == .usb {
            amberButton(bridge.running ? (starting ? "Preparing phone…" : (live ? "Stop streaming" : "Cancel")) : (bridge.sample ? "Set up sample" : "Connect phone"),
                        dim: starting || bridge.installing) {
                if bridge.running { bridge.stop() } else { bridge.start() }
            }.disabled(starting || bridge.installing)
        } else if glasses.active {
            amberButton(glasses.state.session.phase == .finishing ? "Finishing…" : "Stop", dim: glasses.state.session.phase == .finishing) {
                glasses.stop()
            }.disabled(glasses.state.session.phase == .finishing)
        } else if glasses.state.radio == .unauthorized {
            amberButton("Open Bluetooth settings", dim: false) { openSettings("Privacy_Bluetooth") }
        } else if glasses.state.lastEnd?.why == "mic", !bridge.sample {
            amberButton("Open Microphone settings", dim: false) { openSettings("Privacy_Microphone") }
        }
    }

    private func amberButton(_ title: String, dim: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title).font(.headline).frame(maxWidth: .infinity, minHeight: 42)
                .foregroundStyle(.black)
                .background(amber.opacity(dim ? 0.6 : 1), in: RoundedRectangle(cornerRadius: 10))
        }.buttonStyle(.plain)
    }

    @ViewBuilder private var installRow: some View {
        if !bridge.running {
            VStack(alignment: .leading, spacing: 4) {
                Button {
                    bridge.install()
                } label: {
                    Label(bridge.installing ? "Installing on the phone…" : "Install or update the phone app (USB)", systemImage: "arrow.down.app")
                }.buttonStyle(.link).disabled(bridge.installing || glasses.active)
                ForEach(Array(bridge.installLines.enumerated()), id: \.offset) { _, line in
                    Text(line).font(.system(size: 11)).foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle)
                }
                if let result = bridge.installResult {
                    Text(result).font(.system(size: 11)).foregroundStyle(.secondary).lineLimit(2)
                }
            }.frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
}

@main
struct GlassesApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) var delegate
    @StateObject private var bridge = Bridge()
    @StateObject private var glasses = Glasses()
    var body: some Scene {
        Window("B-Notes Glasses", id: "glasses") { ControlWindow(bridge: bridge, glasses: glasses) }
            .windowResizability(.contentSize)
    }
}
