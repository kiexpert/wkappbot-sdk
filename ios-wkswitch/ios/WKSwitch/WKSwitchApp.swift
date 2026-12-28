import CoreBluetooth
import Foundation
import SwiftUI
import UIKit

private let configService = CBUUID(string: "B535690F-4EBD-49B3-A3E5-813B81011100")
private let savedUUID = CBUUID(string: "B535690F-4EBD-49B3-A3E5-813B81011101")
private let writeUUID = CBUUID(string: "B535690F-4EBD-49B3-A3E5-813B81011102")

final class SwitchLink: NSObject, ObservableObject, CBCentralManagerDelegate, CBPeripheralDelegate {
    @Published private(set) var candidates: [CBPeripheral] = []
    @Published private(set) var status = "장치를 찾아 연결하세요."
    @Published private(set) var saved: Mapping?
    @Published private(set) var busy = false
    @Published private(set) var available = false
    private var manager: CBCentralManager!
    #if DEBUG && targetEnvironment(simulator)
    let qa = QADevice.fromEnvironment()
    @Published private(set) var qaFound = false
    private var qaWriteAttempts = 0
    #endif
    private var target: CBPeripheral?
    private var readChar: CBCharacteristic?
    private var writeChar: CBCharacteristic?
    private var expected: Mapping?
    private var checks = 0
    private var watchdog: DispatchWorkItem?

    override init() {
        super.init()
        #if DEBUG && targetEnvironment(simulator)
        if let qa {
            available = qa.mode != .offline
            if !available { status = "Bluetooth를 켜고 WKAppBot에 Bluetooth 접근을 허용하세요." }
            return
        }
        #endif
        manager = CBCentralManager(delegate: self, queue: .main)
    }
    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        available = central.state == .poweredOn
        if !available {
            cancel("Bluetooth를 켜고 WKAppBot에 Bluetooth 접근을 허용하세요.")
        }
    }
    private func deadline(_ seconds: Double, _ action: @escaping () -> Void) {
        watchdog?.cancel()
        let job = DispatchWorkItem(block: action)
        watchdog = job
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: job)
    }
    private func stopTimer() { watchdog?.cancel(); watchdog = nil }
    private func remember(_ p: CBPeripheral) {
        guard !candidates.contains(where: { $0.identifier == p.identifier }) else { return }
        candidates.append(p)
    }
    func scan() {
        guard available, !busy else { return }
        #if DEBUG && targetEnvironment(simulator)
        if let qa {
            cancel("장치를 찾는 중…")
            busy = true
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) {
                self.qaFound = qa.mode != .noDevice
                self.busy = false
                self.status = self.qaFound ? "설정할 장치를 선택하세요." : "장치가 없어요. 전원과 Bluetooth 페어링을 확인하세요."
            }
            return
        }
        #endif
        cancel("장치를 찾는 중…")
        candidates.removeAll()
        manager.retrieveConnectedPeripherals(withServices: [configService]).forEach { remember($0) }
        manager.scanForPeripherals(withServices: [configService])
        deadline(12) { [weak self] in
            guard let self else { return }
            self.manager.stopScan()
            self.status = self.candidates.isEmpty ? "장치가 없어요. 전원과 Bluetooth 페어링을 확인하세요." : "설정할 장치를 선택하세요."
        }
    }
    func centralManager(_ central: CBCentralManager, didDiscover p: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) { remember(p) }
    func open(_ p: CBPeripheral) {
        guard available, !busy, target == nil else { return }
        stopTimer()
        manager.stopScan()
        status = "설정을 읽는 중…"
        busy = true
        target = p
        p.delegate = self
        if p.state == .connected { p.discoverServices([configService]) }
        else { manager.connect(p) }
        deadline(15) { [weak self] in self?.cancel("연결 시간이 초과됐어요.") }
    }
    private func cancel(_ message: String) {
        stopTimer()
        manager?.stopScan()
        if let p = target { manager?.cancelPeripheralConnection(p) }
        #if DEBUG && targetEnvironment(simulator)
        qaFound = false
        #endif
        target = nil
        readChar = nil
        writeChar = nil
        expected = nil
        saved = nil
        busy = false
        status = message
    }
    func centralManager(_ central: CBCentralManager, didConnect p: CBPeripheral) {
        guard p === target else { return }
        p.discoverServices([configService])
    }
    func centralManager(_ central: CBCentralManager, didFailToConnect p: CBPeripheral, error: Error?) {
        if p === target { cancel("연결할 수 없어요.") }
    }
    func centralManager(_ central: CBCentralManager, didDisconnectPeripheral p: CBPeripheral, error: Error?) {
        if p === target { cancel("연결이 끊겼어요. 다시 찾아 연결하세요.") }
    }
    func peripheral(_ p: CBPeripheral, didDiscoverServices error: Error?) {
        guard p === target else { return }
        guard error == nil, let service = p.services?.first(where: { $0.uuid == configService }) else {
            cancel("WKAppBot 설정 서비스를 찾지 못했어요."); return
        }
        p.discoverCharacteristics([savedUUID, writeUUID], for: service)
    }
    func peripheral(_ p: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
        guard p === target else { return }
        guard error == nil,
              let read = service.characteristics?.first(where: { $0.uuid == savedUUID && $0.properties.contains(.read) }),
              let write = service.characteristics?.first(where: { $0.uuid == writeUUID && $0.properties.contains(.write) }) else {
            cancel("호환되지 않는 WKAppBot 펌웨어예요."); return
        }
        readChar = read
        writeChar = write
        p.readValue(for: read)
    }
    #if DEBUG && targetEnvironment(simulator)
    func openQA() {
        guard let qa, qaFound, !busy else { return }
        status = "설정을 읽는 중…"
        busy = true
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) {
            self.acceptRead(qa.read(), retry: nil)
        }
    }
    private func readQA(_ qa: QADevice) {
        acceptRead(qa.read()) { [weak self] in self?.readQA(qa) }
    }
    #endif

    private func beginSave(_ mapping: Mapping) {
        busy = true
        expected = mapping
        checks = 0
        status = "설정 버튼을 누른 채 기다려 주세요."
    }

    func save(_ mapping: Mapping) {
        guard !busy, mapping.valid, let saved, mapping != saved else { return }
        #if DEBUG && targetEnvironment(simulator)
        if let qa {
            beginSave(mapping)
            qaWriteAttempts += 1
            let outcome = qa.writeOutcome(attempt: qaWriteAttempts)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                switch outcome {
                case .reject:
                    self.readQA(qa)
                case .dropBeforeWrite:
                    self.cancel("연결이 끊겼어요. 다시 찾아 연결하세요.")
                case .acknowledge, .dropAfterWrite:
                    guard qa.write(mapping.data) else {
                        self.cancel("저장하지 못했어요.")
                        return
                    }
                    if outcome == .dropAfterWrite {
                        self.cancel("연결이 끊겼어요. 다시 찾아 연결하세요.")
                    } else {
                        self.readQA(qa)
                    }
                }
            }
            return
        }
        #endif
        guard let p = target, let write = writeChar else { return }
        beginSave(mapping)
        p.writeValue(mapping.data, for: write, type: .withResponse)
        deadline(10) { [weak self] in self?.cancel("저장을 확인하지 못했어요. 다시 연결해 값을 읽어 주세요.") }
    }
    func peripheral(_ p: CBPeripheral, didWriteValueFor c: CBCharacteristic, error: Error?) {
        guard p === target, c === writeChar, expected != nil, let read = readChar else { return }
        guard error == nil else { cancel("저장하지 못했어요. 먼저 페어링하고 설정 버튼을 누른 채 다시 시도하세요."); return }
        p.readValue(for: read)
    }
    func peripheral(_ p: CBPeripheral, didUpdateValueFor c: CBCharacteristic, error: Error?) {
        guard p === target, c === readChar else { return }
        acceptRead(error == nil ? c.value : nil) { [weak self, weak p, weak c] in
            guard let self, let p, let c, p === self.target else { return }
            p.readValue(for: c)
        }
    }
    private func acceptRead(_ data: Data?, retry: (() -> Void)?) {
        guard let data, let actual = Mapping(data: data) else {
            cancel("설정을 읽을 수 없어요. iPhone Bluetooth 설정에서 먼저 페어링해 주세요."); return
        }
        if let requested = expected, requested != actual, checks < 3, let retry {
            checks += 1
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self] in
                guard self?.expected == requested else { return }
                retry()
            }
            return
        }
        stopTimer()
        saved = actual
        if let requested = expected {
            status = requested == actual ? "장치에 저장됐어요." : "설정이 바뀌지 않았어요. 설정 버튼을 누른 채 다시 저장하세요."
        } else { status = "연결됨. 장치의 현재 설정이에요." }
        expected = nil
        busy = false
    }
}

@main struct WKSwitchApp: App {
    @StateObject private var link = SwitchLink()
    @State private var mapping = Mapping()
    @State private var showFiles = false

    var body: some Scene {
        WindowGroup {
            NavigationStack {
                Form {
                    Section("연결") {
                        Text(link.status).accessibilityIdentifier("link-status")
                        #if DEBUG && targetEnvironment(simulator)
                        if link.qaFound {
                            Button("WKAppBot 테스트 장치") { link.openQA() }
                                .disabled(link.busy)
                                .accessibilityIdentifier("device-fixture")
                        }
                        #endif
                        Button("WKAppBot 찾기") { link.scan() }
                            .disabled(!link.available || link.busy)
                            .accessibilityIdentifier("scan-device")
                            .accessibilityHint("근처에서 페어링한 WKAppBot 장치를 찾습니다.")
                        ForEach(link.candidates, id: \.identifier) { device in
                            Button(device.name ?? "WKAppBot") { link.open(device) }.disabled(link.busy)
                        }
                    }
                    Section {
                        Picker("스위치 A", selection: $mapping.a) {
                            ForEach(0...9, id: \.self) { Text(String($0)).tag($0) }
                        }
                        .pickerStyle(.navigationLink)
                        .disabled(link.busy)
                        .accessibilityIdentifier("switch-a")
                        Picker("스위치 B", selection: $mapping.b) {
                            ForEach(0...9, id: \.self) { Text(String($0)).tag($0) }
                        }
                        .pickerStyle(.navigationLink)
                        .disabled(link.busy)
                        .accessibilityIdentifier("switch-b")
                        if !mapping.valid { Text("서로 다른 숫자를 선택하세요.") }
                        Button("장치에 저장") { link.save(mapping) }
                            .disabled(link.saved == nil || link.busy || !mapping.valid || link.saved == mapping)
                            .accessibilityIdentifier("save-mapping")
                            .accessibilityHint("설정 버튼을 누른 상태에서 장치의 두 키를 바꿉니다.")
                    } header: {
                        Text("스위치 키 설정")
                    } footer: {
                        Text("보드의 설정 버튼을 누른 채 저장하세요. 키를 바꾸면 iPhone의 스위치 제어에서 새 키를 등록하세요.")
                    }
                    Section("iPhone에서 동작 지정") {
                        Text("설정 → 손쉬운 사용 → 스위치 제어 → 스위치 → 새로운 스위치 추가 → 외장. A는 다음 항목으로 이동, B는 항목 선택에 연결하세요.")
                        Text("스위치가 보내는 입력은 iPhone이 처리합니다. 스위치를 쓰는 동안 WKAppBot을 열어 둘 필요는 없어요.")
                        Text("화면을 읽으려면 설정 → 손쉬운 사용에서 VoiceOver를 켜세요.")
                    }
                }
                .navigationTitle("WKAppBot 설정")
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("WKAppBot 파일") { showFiles = true }
                            .accessibilityIdentifier("files-open")
                            .accessibilityHint("선택한 파일과 폴더를 읽고 복사본을 저장합니다.")
                    }
                }
                .navigationDestination(isPresented: $showFiles) { FileAccessPanel() }
                .onChange(of: link.status) { message in
                    if !link.busy && UIAccessibility.isVoiceOverRunning {
                        UIAccessibility.post(notification: .announcement, argument: message)
                    }
                }
                .onReceive(link.$saved) { if let confirmed = $0 { mapping = confirmed } }
            }
        }
    }
}
