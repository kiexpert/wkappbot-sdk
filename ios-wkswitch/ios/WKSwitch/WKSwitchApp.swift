import CoreBluetooth
import Foundation
import SwiftUI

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
    private var target: CBPeripheral?
    private var readChar: CBCharacteristic?
    private var writeChar: CBCharacteristic?
    private var expected: Mapping?
    private var checks = 0
    private var watchdog: DispatchWorkItem?

    override init() {
        super.init()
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
        manager.stopScan()
        if let p = target { manager.cancelPeripheralConnection(p) }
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
    func save(_ mapping: Mapping) {
        guard !busy, mapping.valid, mapping != saved, let p = target, let write = writeChar else { return }
        busy = true
        expected = mapping
        checks = 0
        status = "설정 버튼을 누른 채 기다려 주세요."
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
        guard error == nil, let data = c.value, let actual = Mapping(data: data) else {
            cancel("설정을 읽을 수 없어요. iPhone Bluetooth 설정에서 먼저 페어링해 주세요."); return
        }
        if let requested = expected, requested != actual, checks < 3 {
            checks += 1
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { [weak self, weak p, weak c] in
                guard let self, let p, let c, p === self.target, self.expected == requested else { return }
                p.readValue(for: c)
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

    var body: some Scene {
        WindowGroup {
            NavigationStack {
                Form {
                    Section("연결") {
                        Text(link.status)
                        Button("WKAppBot 찾기") { link.scan() }.disabled(!link.available || link.busy)
                        ForEach(link.candidates, id: \.identifier) { device in
                            Button(device.name ?? "WKAppBot") { link.open(device) }.disabled(link.busy)
                        }
                    }
                    Section {
                        Picker("스위치 A", selection: $mapping.a) {
                            ForEach(0...9, id: \.self) { Text(String($0)).tag($0) }
                        }
                        Picker("스위치 B", selection: $mapping.b) {
                            ForEach(0...9, id: \.self) { Text(String($0)).tag($0) }
                        }
                        if !mapping.valid { Text("서로 다른 숫자를 선택하세요.") }
                        Button("장치에 저장") { link.save(mapping) }
                            .disabled(link.saved == nil || link.busy || !mapping.valid || link.saved == mapping)
                    } header: {
                        Text("스위치 키 설정")
                    } footer: {
                        Text("보드의 설정 버튼을 누른 채 저장하세요. 키를 바꾸면 iPhone의 스위치 제어에서 새 키를 등록하세요.")
                    }
                    Section("iPhone에서 동작 지정") {
                        Text("설정 → 손쉬운 사용 → 스위치 제어 → 스위치 → 새로운 스위치 추가 → 외장. A는 다음 항목으로 이동, B는 항목 선택에 연결하세요.")
                        Text("이 앱은 설정만 바꿉니다. 스위치가 보내는 입력을 iPhone이 처리합니다.")
                    }
                }
                .navigationTitle("WKAppBot 설정")
                .onReceive(link.$saved) { if let confirmed = $0 { mapping = confirmed } }
            }
        }
    }
}
