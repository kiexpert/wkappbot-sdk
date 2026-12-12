import SwiftUI
import UIKit
import UniformTypeIdentifiers

struct FileAccessPanel: View {
    private enum Selection: Equatable { case file, folder }

    @State private var selection: Selection = .folder
    @State private var picking = false
    @State private var reader: ScopedFileReader?
    @State private var folders: [URL] = []
    @State private var entries: [ScopedEntry] = []
    @State private var folderFilter = ""
    @FocusState private var filterFocused: Bool
    @State private var payload: FilePayload?
    @State private var generation = UUID()
    @State private var busy = false
    @State private var status = "파일 또는 폴더를 먼저 선택하세요."
    @State private var exporting = false
    #if DEBUG && targetEnvironment(simulator)
    @State private var roundTripReady = false
    #endif

    var body: some View {
        Form {
            Section("파일 접근") {
                Button("파일 선택") { choose(.file) }
                    .accessibilityHint("파일 앱에서 열 파일 한 개를 고릅니다.")
                    .accessibilityIdentifier("files-pick-file")
                Button("폴더 선택") { choose(.folder) }
                    .accessibilityHint("선택한 폴더 아래의 항목만 탐색합니다.")
                    .accessibilityIdentifier("files-pick-folder")
                if reader != nil {
                    Button("접근 해제") { clear("선택한 파일 접근을 해제했어요.") }
                        .accessibilityIdentifier("files-revoke")
                }
                #if DEBUG && targetEnvironment(simulator)
                if roundTripReady {
                    Button("테스트 저장 파일 검증") { verifyRoundTripFixture() }
                        .accessibilityIdentifier("files-roundtrip-verify")
                }
                if QADevice.fromEnvironment() != nil &&
                    ProcessInfo.processInfo.environment["WKAPPBOT_QA_REAL_FILES"] != "1" {
                    Button("테스트 폴더 열기") { openFixture() }
                        .accessibilityIdentifier("files-fixture")
                }
                #endif
                Text(status).accessibilityIdentifier("files-status")
                if busy { ProgressView("읽는 중") }
            }
            if let directory = folders.last {
                Section(directory.lastPathComponent) {
                    if folders.count > 1 {
                        Button("상위 폴더") { openFolder(Array(folders.dropLast())) }
                            .disabled(busy)
                    }
                    TextField("이 폴더에서 이름 검색", text: $folderFilter)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .submitLabel(.done)
                        .focused($filterFocused)
                        .onSubmit { filterFocused = false }
                        .accessibilityIdentifier("files-filter")
                        .disabled(busy)
                    if !folderFilter.isEmpty {
                        Button("검색 지우기") { folderFilter = ""; filterFocused = false }
                            .accessibilityIdentifier("files-clear-filter")
                    }
                    if !folderFilter.isEmpty && filteredEntries.isEmpty {
                        Text("이 폴더에 일치하는 이름이 없어요.")
                            .accessibilityIdentifier("files-no-matches")
                    }
                    ForEach(filteredEntries) { entry in
                        Button {
                            if entry.isDirectory { openFolder(folders + [entry.url]) }
                            else { openFile(entry.url) }
                        } label: {
                            Label(entry.name, systemImage: entry.isDirectory ? "folder" : "doc")
                        }
                        .accessibilityLabel(entry.name)
                        .accessibilityIdentifier("files-item-" + entry.name)
                        .accessibilityHint(entry.isDirectory ? "폴더 열기" : "파일 내용과 복사 메뉴 열기")
                        .disabled(busy)
                    }
                }
            }
            if let payload {
                Section("파일 내용") {
                    Text(payload.name).accessibilityAddTraits(.isHeader)
                    Text(ByteCountFormatter.string(fromByteCount: Int64(payload.data.count), countStyle: .file))
                    if let edited = payload.modifiedAt {
                        Text("수정: \(edited.formatted(date: .abbreviated, time: .shortened))")
                            .accessibilityIdentifier("files-modified")
                    }
                    if let preview = payload.preview {
                        Text(preview).textSelection(.enabled)
                            .accessibilityIdentifier("files-preview")
                    } else {
                        Text("텍스트 미리보기를 지원하지 않는 파일이에요. 복사본은 저장할 수 있어요.")
                    }
                    Button("파일에 복사본 저장") { exporting = true }
                        .accessibilityHint("파일 앱을 열어 복사본의 위치를 선택합니다.")
                        .accessibilityIdentifier("files-export")
                    Text("SHA-256: \(payload.sha256)")
                        .font(.footnote.monospaced())
                        .textSelection(.enabled)
                        .accessibilityIdentifier("files-sha256")
                }
            }
        }
        .navigationTitle("WKAppBot 파일")
        #if DEBUG && targetEnvironment(simulator)
        .task { prepareRoundTripFixture() }
        #endif
        .fileImporter(isPresented: $picking,
                      allowedContentTypes: selection == .folder ? [.folder] : [.item]) { result in
            do {
                let url = try result.get()
                clear("")
                reader = ScopedFileReader(root: url, isFolder: selection == .folder)
                if selection == .folder { openFolder([url]) }
                else { openFile(url) }
            } catch { updateStatus("파일 앱에서 항목을 선택하지 못했어요.") }
        }
        .fileExporter(isPresented: $exporting,
                      document: payload.map { FileCopy(data: $0.data) },
                      contentType: payload?.type ?? .data,
                      defaultFilename: copyName) { result in
            switch result {
            case .success: updateStatus("복사본을 저장했어요.")
            case .failure: updateStatus("복사본을 저장하지 못했어요.")
            }
        }
    }

    // Search only the already-enumerated, bounded list for the current user-granted folder.
    private var filteredEntries: [ScopedEntry] {
        let query = String(folderFilter.prefix(128)).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return entries }
        return entries.filter { $0.name.localizedStandardContains(query) }
    }

    private var copyName: String {
        guard let name = payload?.name else { return "WKAppBot-copy" }
        let original = name as NSString
        let stem = original.deletingPathExtension
        return original.pathExtension.isEmpty ? name + "-copy" : stem + "-copy." + original.pathExtension
    }

    private func choose(_ kind: Selection) {
        selection = kind
        picking = true
    }

    private func updateStatus(_ value: String) {
        status = value
        if !value.isEmpty && UIAccessibility.isVoiceOverRunning {
            UIAccessibility.post(notification: .announcement, argument: value)
        }
    }

    private func clear(_ value: String) {
        // In-flight results from a previous selection must never reappear.
        generation = UUID()
        reader = nil
        folders = []
        entries = []
        folderFilter = ""
        payload = nil
        busy = false
        exporting = false
        updateStatus(value)
    }

    private func errorMessage(_ error: Error) -> String {
        (error as? ScopedFileReader.Failure)?.errorDescription ?? "항목을 가져오지 못했어요. 파일 앱에서 접근 가능한지 확인하세요."
    }

    private func openFolder(_ path: [URL]) {
        guard let reader, let folder = path.last else { return }
        let token = UUID()
        generation = token
        payload = nil
        busy = true
        Task {
            defer { if generation == token { busy = false } }
            do {
                let (newEntries, truncated) = try await reader.list(folder)
                guard generation == token else { return }
                entries = newEntries
                folderFilter = ""
                folders = path
                updateStatus(truncated ? "최대 500개 항목만 표시합니다." :
                    (newEntries.isEmpty ? "폴더가 비어 있어요." : "항목 \(newEntries.count)개를 찾았어요."))
            } catch {
                guard generation == token else { return }
                updateStatus(errorMessage(error))
            }
        }
    }

    private func openFile(_ url: URL) {
        guard let reader else { return }
        let token = UUID()
        generation = token
        payload = nil
        busy = true
        Task {
            defer { if generation == token { busy = false } }
            do {
                let loaded = try await reader.read(url)
                guard generation == token else { return }
                payload = loaded
                updateStatus("파일을 열었어요. 원본은 변경하지 않았어요.")
            } catch {
                guard generation == token else { return }
                updateStatus(errorMessage(error))
            }
        }
    }

    #if DEBUG && targetEnvironment(simulator)
    private var roundTripFolder: URL {
        URL.documentsDirectory.appendingPathComponent("WKAppBot QA", isDirectory: true)
    }

    private var roundTripBytes: Data { Data("WKAppBot picker fixture\r\n한글과 파일 복사\n".utf8) }

    private func prepareRoundTripFixture() {
        guard ProcessInfo.processInfo.environment["WKAPPBOT_QA_REAL_FILES"] == "1",
              !roundTripReady else { return }
        do {
            try FileManager.default.createDirectory(at: roundTripFolder, withIntermediateDirectories: true)
            let exported = roundTripFolder.appendingPathComponent("wk-qa-source-copy.txt")
            if FileManager.default.fileExists(atPath: exported.path) {
                try FileManager.default.removeItem(at: exported)
            }
            try roundTripBytes.write(to: roundTripFolder.appendingPathComponent("wk-qa-source.txt"), options: .atomic)
            roundTripReady = true
        } catch { updateStatus("시스템 파일 테스트 준비에 실패했어요.") }
    }

    private func verifyRoundTripFixture() {
        let original = try? Data(contentsOf: roundTripFolder.appendingPathComponent("wk-qa-source.txt"))
        let copy = try? Data(contentsOf: roundTripFolder.appendingPathComponent("wk-qa-source-copy.txt"))
        updateStatus(original == roundTripBytes && copy == original
            ? "원본과 복사본의 바이트가 일치해요."
            : "시스템 저장 검증 실패: 원본 또는 복사본이 다르거나 없어요.")
    }

    private func openFixture() {
        clear("")
        guard let qa = QADevice.fromEnvironment() else { return }
        // Fixture data is generated locally, not shared with settings or real user files.
        let group = FileManager.default.temporaryDirectory.appendingPathComponent("Files-QA-" + qa.file.lastPathComponent)
        let folder = group.appendingPathComponent("fixture", isDirectory: true)
        let nested = folder.appendingPathComponent("하위 폴더", isDirectory: true)
        do {
            try FileManager.default.createDirectory(at: nested, withIntermediateDirectories: true)
            try Data("WKAppBot fixture text".utf8).write(to: nested.appendingPathComponent("sample.txt"), options: .atomic)
            let large = folder.appendingPathComponent("too-large.bin")
            if !FileManager.default.fileExists(atPath: large.path) {
                try Data(count: ScopedFileReader.maxBytes + 1).write(to: large, options: .atomic)
            }
            let outside = group.appendingPathComponent("outside.txt")
            try Data("Non-granted fixture".utf8).write(to: outside, options: .atomic)
            let link = folder.appendingPathComponent("외부 링크")
            if !FileManager.default.fileExists(atPath: link.path) {
                try FileManager.default.createSymbolicLink(at: link, withDestinationURL: outside)
            }
            reader = ScopedFileReader(fixtureFolder: folder)
            openFolder([folder])
        } catch { updateStatus("테스트 폴더를 만들지 못했어요.") }
    }
    #endif
}

private struct FileCopy: FileDocument {
    static var readableContentTypes: [UTType] { [.data] }
    let data: Data
    init(data: Data) { self.data = data }
    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents else { throw CocoaError(.fileReadCorruptFile) }
        self.data = data
    }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: data)
    }
}
