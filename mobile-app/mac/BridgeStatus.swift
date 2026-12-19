import Foundation

enum BridgeStatus: Equatable {
    case idle, paired, setup(String), waiting, starting, live(String), finished, failed(String)

    static func parse(_ line: String) -> Self? {
        let s = line.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.hasPrefix("Installing B-Notes") { return .setup(s) }
        if s.hasPrefix("Checking offline models") { return .setup("Checking phone models…") }
        if s.hasPrefix("Copying ") {
            return .setup(s.contains("llm/") ? "Copying the notes model…" : "Copying speech models…")
        }
        if s.hasPrefix("On the phone choose") { return .waiting }
        if s.hasPrefix("Connected to B-Notes") { return .starting }
        if s.hasPrefix("Listening "), let time = s.split(separator: " ").dropFirst().first {
            return .live(String(time))
        }
        return nil
    }
}
