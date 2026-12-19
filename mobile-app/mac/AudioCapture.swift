import AVFoundation

/// Audio sources for the glasses. Both hand 16 kHz mono Int16 chunks to `deliver`.
protocol GlassesSource: AnyObject {
    func start() throws
    func stop()
}

enum CaptureError: LocalizedError {
    case noInput, converter, sample(String)
    var errorDescription: String? {
        switch self {
        case .noInput: return "No microphone input is available on this Mac."
        case .converter: return "The Mac microphone format is not supported."
        case .sample(let why): return why
        }
    }
}

let glassesFormat = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 16000, channels: 1, interleaved: true)!

/// Averages all channels of a float buffer into a new mono float buffer at the same rate.
private func downmix(_ buffer: AVAudioPCMBuffer, into mono: AVAudioFormat) -> AVAudioPCMBuffer? {
    let frames = Int(buffer.frameLength)
    guard let data = buffer.floatChannelData,
          let out = AVAudioPCMBuffer(pcmFormat: mono, frameCapacity: AVAudioFrameCount(max(frames, 1))) else { return nil }
    let channels = Int(buffer.format.channelCount)
    let dst = out.floatChannelData![0]
    let scale = 1 / Float(channels)
    if buffer.format.isInterleaved {
        let src = data[0]
        for i in 0..<frames {
            var sum: Float = 0
            for c in 0..<channels { sum += src[i * channels + c] }
            dst[i] = sum * scale
        }
    } else {
        for i in 0..<frames {
            var sum: Float = 0
            for c in 0..<channels { sum += data[c][i] }
            dst[i] = sum * scale
        }
    }
    out.frameLength = AVAudioFrameCount(frames)
    return out
}

/// Streaming resampler: mono float at any rate -> 16 kHz Int16. Keeps filter state between calls.
private final class Resampler {
    let mono: AVAudioFormat
    private let converter: AVAudioConverter

    init?(rate: Double) {
        guard let mono = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: rate, channels: 1, interleaved: false),
              let converter = AVAudioConverter(from: mono, to: glassesFormat) else { return nil }
        self.mono = mono
        self.converter = converter
    }

    func convert(_ input: AVAudioPCMBuffer, last: Bool = false) -> [Int16] {
        let capacity = AVAudioFrameCount(Double(input.frameLength) * 16000 / mono.sampleRate) + 64
        guard let out = AVAudioPCMBuffer(pcmFormat: glassesFormat, frameCapacity: capacity) else { return [] }
        var given = false
        var error: NSError?
        var result: [Int16] = []
        repeat {
            out.frameLength = 0
            let status = converter.convert(to: out, error: &error) { _, inputStatus in
                if given {
                    inputStatus.pointee = last ? .endOfStream : .noDataNow
                    return nil
                }
                given = true
                inputStatus.pointee = .haveData
                return input
            }
            if let p = out.int16ChannelData?[0], out.frameLength > 0 {
                result.append(contentsOf: UnsafeBufferPointer(start: p, count: Int(out.frameLength)))
            }
            if status != .haveData { break }
        } while true
        return result
    }
}

/// Mac microphone through AVAudioEngine. Conversion runs on the tap thread; `deliver` must not block.
final class MicSource: GlassesSource, @unchecked Sendable {
    private let engine = AVAudioEngine()
    private let deliver: @Sendable ([Int16]) -> Void
    private var resampler: Resampler?

    init(deliver: @escaping @Sendable ([Int16]) -> Void) { self.deliver = deliver }

    func start() throws {
        let input = engine.inputNode
        let format = input.outputFormat(forBus: 0)
        guard format.channelCount > 0, format.sampleRate > 0 else { throw CaptureError.noInput }
        guard format.commonFormat == .pcmFormatFloat32, let resampler = Resampler(rate: format.sampleRate) else {
            throw CaptureError.converter
        }
        self.resampler = resampler
        let deliver = self.deliver
        input.installTap(onBus: 0, bufferSize: AVAudioFrameCount(format.sampleRate / 10), format: format) { buffer, _ in
            guard let mono = downmix(buffer, into: resampler.mono) else { return }
            let samples = resampler.convert(mono)
            if !samples.isEmpty { deliver(samples) }
        }
        engine.prepare()
        do { try engine.start() } catch { input.removeTap(onBus: 0); throw error }
    }

    func stop() {
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
    }
}

/// Replays a WAV file in real time on `queue`, then calls `ended`.
final class SampleSource: GlassesSource {
    private let url: URL
    private let queue: DispatchQueue
    private let deliver: ([Int16]) -> Void
    private let ended: () -> Void
    private var timer: DispatchSourceTimer?

    init(url: URL, queue: DispatchQueue, deliver: @escaping ([Int16]) -> Void, ended: @escaping () -> Void) {
        self.url = url; self.queue = queue; self.deliver = deliver; self.ended = ended
    }

    static func load(_ url: URL) throws -> [Int16] {
        guard FileManager.default.fileExists(atPath: url.path) else {
            throw CaptureError.sample("Sample file missing. Keep the app next to samples/three-voices.wav.")
        }
        let file = try AVAudioFile(forReading: url)
        let format = file.processingFormat
        guard let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: AVAudioFrameCount(file.length)) else {
            throw CaptureError.sample("Sample file is empty.")
        }
        try file.read(into: buffer)
        guard let resampler = Resampler(rate: format.sampleRate), let mono = downmix(buffer, into: resampler.mono) else {
            throw CaptureError.sample("Sample file format is not supported.")
        }
        return resampler.convert(mono, last: true)
    }

    func start() throws {
        let samples = try Self.load(url)
        let begin = DispatchTime.now()
        var sent = 0
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now(), repeating: .milliseconds(20))
        t.setEventHandler { [weak self] in
            guard let self else { return }
            let elapsed = Double(DispatchTime.now().uptimeNanoseconds - begin.uptimeNanoseconds) / 1e9
            let due = min(samples.count, Int(elapsed * 16000))
            if due > sent {
                self.deliver(Array(samples[sent..<due]))
                sent = due
            }
            if sent >= samples.count {
                self.stop()
                self.ended()
            }
        }
        timer = t
        t.resume()
    }

    func stop() {
        timer?.cancel()
        timer = nil
    }
}
