#if DEBUG && targetEnvironment(simulator)
import Foundation

// There is no CoreBluetooth manager or network in fixture mode. Never compiled into device/release builds.
struct QADevice {
    enum Mode: String { case normal, reject, disconnect, corrupt, offline, noDevice, compound
    }
    enum WriteOutcome: Equatable { case acknowledge, reject, dropBeforeWrite, dropAfterWrite }
    func writeOutcome(attempt: Int) -> WriteOutcome {
        switch (mode, attempt) {
        case (.reject, _), (.compound, 1): return .reject
        case (.disconnect, _), (.compound, 2): return .dropBeforeWrite
        case (.compound, 3): return .dropAfterWrite
        default: return .acknowledge
        } }
    let mode: Mode
    let file: URL

    static func fromEnvironment() -> QADevice? {
        let env = ProcessInfo.processInfo.environment
        guard let raw = env["WKAPPBOT_QA_ID"], let id = UUID(uuidString: raw),
              let mode = Mode(rawValue: env["WKAPPBOT_QA_MODE"] ?? ""),
              let root = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
        else { return nil }
        let folder = root.appendingPathComponent("WKAppBot-QAFixtures", isDirectory: true)
        return QADevice(mode: mode, file: folder.appendingPathComponent(id.uuidString))
    }

    func read() -> Data? {
        if mode == .corrupt { return Data([1, 0x1e, 0x1e]) }
        if !FileManager.default.fileExists(atPath: file.path) { return Mapping().data }
        return try? Data(contentsOf: file)
    }

    func write(_ data: Data) -> Bool {
        do {
            try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: file, options: .atomic)
            return true
        } catch {
            return false
        }
    }
}
#endif
