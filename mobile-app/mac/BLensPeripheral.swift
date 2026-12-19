import AVFoundation
import CoreBluetooth

/// Snapshot of the Bluetooth glasses for the UI.
struct GlassesState: Equatable, Sendable {
    enum Radio: Equatable, Sendable { case disabled, starting, off, unauthorized, unsupported, advertising, failed(String) }
    var radio = Radio.disabled
    var phones = 0                     // centrals subscribed to EVENTS
    var session = SessionCore.Status()
    var level: Float = 0               // 0...1 meter of the latest audio chunk
    var bytesPerSecond: Double = 0
    var notice: String?                // last problem worth showing (mic denied, small link…)
    var lastEnd: SessionCore.Ended?
}

/// CoreBluetooth GATT peripheral advertising as "B Lens". All state lives on `queue`.
final class BLensPeripheral: NSObject, CBPeripheralManagerDelegate, @unchecked Sendable {
    private let queue = DispatchQueue(label: "com.lenskart.bnotes.glasses.ble", qos: .userInitiated)
    private let core = SessionCore()
    private let sampleURL: URL
    private let publish: @Sendable (GlassesState) -> Void
    private var manager: CBPeripheralManager?
    private var enabled = false
    private var state = GlassesState()
    private var centrals: [UUID: CBCentral] = [:]
    private var eventSubscribers = Set<UUID>()
    private var source: GlassesSource?
    private var sourceSession = 0
    private var timer: DispatchSourceTimer?
    private var rateMark = (time: 0.0, bytes: 0)

    private let info = CBMutableCharacteristic(type: CBUUID(string: BLens.infoUUID), properties: [.read], value: nil, permissions: [.readable, .readEncryptionRequired])
    private let control = CBMutableCharacteristic(type: CBUUID(string: BLens.controlUUID), properties: [.write], value: nil, permissions: [.writeable, .writeEncryptionRequired])
    private let events = CBMutableCharacteristic(type: CBUUID(string: BLens.eventsUUID), properties: [.notify, .notifyEncryptionRequired], value: nil, permissions: [])
    private let audio = CBMutableCharacteristic(type: CBUUID(string: BLens.audioUUID), properties: [.notify, .notifyEncryptionRequired], value: nil, permissions: [])

    init(sampleURL: URL, publish: @escaping @Sendable (GlassesState) -> Void) {
        self.sampleURL = sampleURL
        self.publish = publish
        super.init()
    }

    private var now: TimeInterval { ProcessInfo.processInfo.systemUptime }

    // MARK: Controls (any thread)

    func setEnabled(_ on: Bool) {
        queue.async { [self] in
            guard on != enabled else { return }
            enabled = on
            if on {
                state.radio = .starting
                if let manager { managerReady(manager) } else {
                    manager = CBPeripheralManager(delegate: self, queue: queue)
                }
                startTimer()
            } else {
                core.macStop()
                pump()           // best effort: tell the phone before the service goes away
                core.reset()
                closeSource()
                centrals.removeAll()
                eventSubscribers.removeAll()
                manager?.stopAdvertising()
                manager?.removeAllServices()
                state.radio = .disabled
                timer?.cancel(); timer = nil
            }
            emit()
        }
    }

    func setSource(sample: Bool) {
        queue.async { [self] in core.selectedSrc = sample ? "sample" : "mic"; emit() }
    }

    func stopFromMac() {
        queue.async { [self] in core.macStop(); pump(); emit() }
    }

    // MARK: Engine

    private func startTimer() {
        guard timer == nil else { return }
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 0.25, repeating: 0.25)
        t.setEventHandler { [weak self] in
            guard let self else { return }
            self.core.tick(now: self.now)
            self.pump()
            let sent = self.core.sentAudioBytes, t = self.now
            if t - self.rateMark.time >= 1 {
                self.state.bytesPerSecond = Double(sent - self.rateMark.bytes) / (t - self.rateMark.time)
                self.rateMark = (t, sent)
            }
            self.emit()
        }
        timer = t
        t.resume()
    }

    /// Applies capture effects and sends as much as the Bluetooth queue accepts.
    private func pump() {
        for effect in core.takeEffects() {
            switch effect {
            case .openCapture(let id, let src): openSource(id: id, src: src)
            case .closeCapture(let id): if id == sourceSession { closeSource() }
            }
        }
        guard let manager, manager.state == .poweredOn else { return }
        while let item = core.peek() {
            guard let central = centrals[item.central] else {
                core.unsubscribed(item.central, .events, now: now)
                core.unsubscribed(item.central, .audio, now: now)
                continue
            }
            let characteristic = item.channel == .audio ? audio : events
            // false = transmit queue full; keep the item and retry from peripheralManagerIsReady.
            guard manager.updateValue(item.data, for: characteristic, onSubscribedCentrals: [central]) else { break }
            core.pop(item)
        }
    }

    private func openSource(id: Int, src: String) {
        closeSource()
        sourceSession = id
        state.notice = nil
        if src == "sample" {
            let s = SampleSource(url: sampleURL, queue: queue,
                                 deliver: { [weak self] in self?.received($0, session: id) },
                                 ended: { [weak self] in self?.core.sourceEnded(session: id); self?.pump() })
            do { try s.start(); source = s } catch { fail(id: id, msg: error.localizedDescription) }
            return
        }
        switch AVCaptureDevice.authorizationStatus(for: .audio) {
        case .authorized:
            startMic(id: id)
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .audio) { [weak self] granted in
                guard let self else { return }
                self.queue.async {
                    guard self.core.session?.id == id else { return }
                    if granted { self.startMic(id: id) } else { self.micDenied(id: id) }
                }
            }
        default:
            micDenied(id: id)
        }
    }

    private func startMic(id: Int) {
        let queue = self.queue
        let mic = MicSource { [weak self] samples in queue.async { self?.received(samples, session: id) } }
        do { try mic.start(); source = mic } catch { fail(id: id, msg: error.localizedDescription) }
    }

    private func micDenied(id: Int) {
        fail(id: id, msg: "Microphone access is off for B-Notes Glasses.")
        state.notice = "Microphone access is off. Allow B-Notes Glasses in System Settings → Privacy & Security → Microphone."
        emit()
    }

    private func fail(id: Int, msg: String) {
        if state.notice == nil { state.notice = msg }
        core.captureFailed(session: id, msg: msg)
        pump()
    }

    private func closeSource() {
        source?.stop()
        source = nil
        sourceSession = 0
        state.level = 0
    }

    private func received(_ samples: [Int16], session id: Int) {
        guard id == sourceSession else { return }
        var peak: Int32 = 0
        for s in samples { peak = max(peak, abs(Int32(s))) }
        // Log-ish meter: -60 dBFS ... 0 dBFS -> 0 ... 1
        let db = 20 * log10(max(Float(peak) / 32768, 1e-6))
        state.level = max(0, min(1, (db + 60) / 60))
        core.append(samples, session: id)
        pump()
    }

    private func emit() {
        state.session = core.status
        state.phones = eventSubscribers.count
        state.lastEnd = core.lastEnded
        publish(state)
    }

    private func managerReady(_ manager: CBPeripheralManager) {
        guard enabled, manager.state == .poweredOn else { return }
        manager.removeAllServices()
        let service = CBMutableService(type: CBUUID(string: BLens.serviceUUID), primary: true)
        service.characteristics = [info, control, events, audio]
        manager.add(service)
    }

    // MARK: CBPeripheralManagerDelegate (on `queue`)

    func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) {
        switch peripheral.state {
        case .poweredOn:
            state.radio = .starting
            managerReady(peripheral)
        case .unauthorized: state.radio = .unauthorized
        case .unsupported: state.radio = .unsupported
        default: state.radio = .off
        }
        if peripheral.state != .poweredOn {
            centrals.removeAll()
            eventSubscribers.removeAll()
            core.allLost(now: now)
        }
        if !enabled { state.radio = .disabled }
        emit()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didAdd service: CBService, error: Error?) {
        guard enabled else { return }
        if let error { state.radio = .failed(error.localizedDescription); emit(); return }
        peripheral.startAdvertising([CBAdvertisementDataLocalNameKey: BLens.advertisedName,
                                     CBAdvertisementDataServiceUUIDsKey: [CBUUID(string: BLens.serviceUUID)]])
    }

    func peripheralManagerDidStartAdvertising(_ peripheral: CBPeripheralManager, error: Error?) {
        state.radio = error.map { .failed($0.localizedDescription) } ?? (enabled ? .advertising : .disabled)
        emit()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
        guard request.characteristic.uuid == info.uuid else { peripheral.respond(to: request, withResult: .requestNotSupported); return }
        let data = BLens.info(src: core.infoSrc)
        guard request.offset <= data.count else { peripheral.respond(to: request, withResult: .invalidOffset); return }
        request.value = data.subdata(in: request.offset..<data.count)
        peripheral.respond(to: request, withResult: .success)
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
        guard let first = requests.first else { return }
        // Validate everything first: ATT answers the whole batch with one result.
        var commands: [(BLens.Command, CBCentral)] = []
        for r in requests {
            guard r.characteristic.uuid == control.uuid, r.offset == 0 else {
                peripheral.respond(to: first, withResult: .requestNotSupported); return
            }
            switch BLens.parseCommand([UInt8](r.value ?? Data())) {
            case .success(let c): commands.append((c, r.central))
            case .failure(.tooShort): peripheral.respond(to: first, withResult: .invalidAttributeValueLength); return
            case .failure(.unknown): peripheral.respond(to: first, withResult: .requestNotSupported); return
            }
        }
        peripheral.respond(to: first, withResult: .success)
        for (command, central) in commands {
            centrals[central.identifier] = central
            let errors = core.errorCount
            core.handle(command, from: central.identifier, maxUpdateLength: central.maximumUpdateValueLength, now: now)
            if core.errorCount != errors { state.notice = core.lastError }
        }
        pump()
        emit()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didSubscribeTo characteristic: CBCharacteristic) {
        centrals[central.identifier] = central
        let channel: SessionCore.Channel = characteristic.uuid == audio.uuid ? .audio : .events
        if channel == .events { eventSubscribers.insert(central.identifier) }
        core.subscribed(central.identifier, channel)
        peripheral.setDesiredConnectionLatency(.low, for: central)
        pump()
        emit()
    }

    func peripheralManager(_ peripheral: CBPeripheralManager, central: CBCentral, didUnsubscribeFrom characteristic: CBCharacteristic) {
        let channel: SessionCore.Channel = characteristic.uuid == audio.uuid ? .audio : .events
        if channel == .events { eventSubscribers.remove(central.identifier) }
        core.unsubscribed(central.identifier, channel, now: now)
        pump()
        emit()
    }

    func peripheralManagerIsReady(toUpdateSubscribers peripheral: CBPeripheralManager) {
        pump()
    }
}
