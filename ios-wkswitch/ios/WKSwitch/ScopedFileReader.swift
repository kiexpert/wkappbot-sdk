import CryptoKit
import Foundation
import UniformTypeIdentifiers

struct FilePayload: Sendable {
    let name: String
    let type: UTType
    let data: Data
    let modifiedAt: Date?
    let sha256: String

    var preview: String? {
        guard type.conforms(to: .text) || type == .json else { return nil }
        guard String(data: data, encoding: .utf8) != nil else { return nil }
        let prefix = data.prefix(8192)
        return String(decoding: prefix, as: UTF8.self) + (prefix.count < data.count ? "\n…" : "")
    }
}

struct ScopedEntry: Identifiable, Sendable {
    let url: URL
    let isDirectory: Bool
    var id: URL { url }
    var name: String { url.lastPathComponent }
}

// Intentionally session-only; no bookmarks, networking, or modifications of originals.
actor ScopedFileReader {
    static let maxBytes = 4 * 1024 * 1024
    static let maxEntries = 500

    enum Failure: LocalizedError {
        case permission, notAllowed, unavailable, oversized
        var errorDescription: String? {
            switch self {
            case .permission: return "파일 앱에서 다시 선택해 접근을 허용하세요."
            case .notAllowed: return "선택한 범위 안의 일반 파일과 폴더만 열 수 있어요."
            case .unavailable: return "항목을 열 수 없어요. 파일 앱에서 열리는지 확인하세요."
            case .oversized: return "이 버전에서 열 수 있는 파일은 최대 4MB예요."
            }
        }
    }

    let root: URL
    let isFolder: Bool
    private let requireScope: Bool

    init(root: URL, isFolder: Bool) {
        self.root = root
        self.isFolder = isFolder
        requireScope = true
    }

    #if DEBUG && targetEnvironment(simulator)
    init(fixtureFolder: URL) {
        root = fixtureFolder
        isFolder = true
        requireScope = false
    }
    #endif

    private func withAccess<T>(_ body: () throws -> T) throws -> T {
        let hasScope = requireScope && root.startAccessingSecurityScopedResource()
        guard !requireScope || hasScope else { throw Failure.permission }
        defer { if hasScope { root.stopAccessingSecurityScopedResource() } }
        return try body()
    }

    private func checked(_ url: URL) throws -> URL {
        guard url.isFileURL, root.isFileURL else { throw Failure.notAllowed }
        let cleanRoot = root.standardizedFileURL.resolvingSymlinksInPath()
        let clean = url.standardizedFileURL.resolvingSymlinksInPath()
        let parts = clean.pathComponents
        let base = cleanRoot.pathComponents
        guard parts == base || (isFolder && parts.count > base.count && parts.starts(with: base))
        else { throw Failure.notAllowed }
        // Do not follow a link supplied by the provider.
        let info = try url.resourceValues(forKeys: [.isSymbolicLinkKey])
        guard info.isSymbolicLink != true else { throw Failure.notAllowed }
        return url
    }

    private func coordinated<T>(_ url: URL, _ body: (URL) throws -> T) throws -> T {
        var coordinationError: NSError?
        var result: Result<T, Error>?
        NSFileCoordinator().coordinate(readingItemAt: url, options: [], error: &coordinationError) { resolved in
            result = Result { try body(resolved) }
        }
        if let coordinationError { throw coordinationError }
        guard let result else { throw Failure.unavailable }
        return try result.get()
    }

    func list(_ directory: URL) throws -> ([ScopedEntry], Bool) {
        try withAccess {
            guard isFolder else { throw Failure.notAllowed }
            let directory = try checked(directory)
            return try coordinated(directory) { coordinatedURL in
                let directory = try checked(coordinatedURL)
                let keys: Set<URLResourceKey> = [.isSymbolicLinkKey, .isDirectoryKey, .isRegularFileKey]
                guard let entries = FileManager.default.enumerator(at: directory, includingPropertiesForKeys: Array(keys),
                    options: [.skipsSubdirectoryDescendants, .skipsHiddenFiles, .skipsPackageDescendants])
                else { throw Failure.unavailable }
                var rows: [ScopedEntry] = []
                for case let candidate as URL in entries {
                    guard let info = try? candidate.resourceValues(forKeys: keys),
                          info.isSymbolicLink != true, info.isDirectory == true || info.isRegularFile == true else { continue }
                    rows.append(ScopedEntry(url: candidate, isDirectory: info.isDirectory == true))
                    if rows.count > Self.maxEntries { break }
                }
                let truncated = rows.count > Self.maxEntries
                let sorted = rows.prefix(Self.maxEntries).sorted {
                    if $0.isDirectory != $1.isDirectory { return $0.isDirectory }
                    return $0.name.localizedStandardCompare($1.name) == .orderedAscending
                }
                return (sorted, truncated)
            }
        }
    }

    func read(_ target: URL) throws -> FilePayload {
        try withAccess {
            let target = try checked(target)
            return try coordinated(target) { coordinatedURL in
                let file = try checked(coordinatedURL)
                let info = try file.resourceValues(forKeys: [.isRegularFileKey, .fileSizeKey, .contentTypeKey, .contentModificationDateKey])
                guard info.isRegularFile == true else { throw Failure.notAllowed }
                if let size = info.fileSize, size > Self.maxBytes { throw Failure.oversized }
                let handle = try FileHandle(forReadingFrom: file)
                defer { try? handle.close() }
                var data = Data()
                while let block = try handle.read(upToCount: min(64 * 1024, Self.maxBytes + 1 - data.count)),
                      !block.isEmpty {
                    data.append(block)
                    if data.count > Self.maxBytes { throw Failure.oversized }
                }
                // Hash the exact bounded bytes already read. No second open or extra access.
                let digest = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
                return FilePayload(name: target.lastPathComponent,
                                   type: info.contentType ?? UTType(filenameExtension: target.pathExtension) ?? .data,
                                   data: data, modifiedAt: info.contentModificationDate, sha256: digest)
            }
        }
    }
}
