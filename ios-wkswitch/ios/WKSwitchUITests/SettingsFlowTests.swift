import XCTest

final class SettingsFlowTests: XCTestCase {
    private var app: XCUIApplication!
    private var scan: XCUIElement { app.buttons["scan-device"] }
    private var save: XCUIElement { app.buttons["save-mapping"] }
    private var fakeDevice: XCUIElement { app.buttons["device-fixture"] }

    override func setUpWithError() throws {
        continueAfterFailure = false
        app = XCUIApplication()
    }

    private func launch(_ mode: String, id: String = UUID().uuidString) {
        app.launchEnvironment = ["WKAPPBOT_QA_ID": id, "WKAPPBOT_QA_MODE": mode]
        app.launch()
        XCTAssertTrue(scan.waitForExistence(timeout: 15))
    }

    private func status(_ prefix: String, file: StaticString = #filePath, line: UInt = #line) {
        let element = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", prefix)).firstMatch
        XCTAssertTrue(element.waitForExistence(timeout: 12), "Missing state: \(prefix)", file: file, line: line)
    }

    private func connect() {
        scan.tap()
        XCTAssertTrue(fakeDevice.waitForExistence(timeout: 12))
        fakeDevice.tap()
        status("연결됨.")
        XCTAssertFalse(save.isEnabled, "An unchanged profile must not be written")
    }

    private func pick(_ axis: String, _ digit: String) {
        let identifier = "switch-" + axis.lowercased()
        let title = "스위치 " + axis
        let row = app.buttons.matching(NSPredicate(format: "identifier == %@ OR label BEGINSWITH %@", identifier, title)).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        row.tap()
        // SwiftUI can expose a picker option as a Button/Cell rather than a StaticText.
        let menu = app.navigationBars[title]
        let number = NSPredicate(format: "label == %@ OR identifier == %@", digit, digit)
        let option = app.descendants(matching: .any).matching(number).firstMatch
        XCTAssertTrue(option.waitForExistence(timeout: 10), "Missing digit \\(digit): \\(app.debugDescription)")
        option.tap()
        if !save.isHittable {
            let back = menu.exists ? menu.buttons.firstMatch : app.navigationBars.buttons.firstMatch
            if back.exists && back.isHittable { back.tap() }
        }
        XCTAssertTrue(save.waitForExistence(timeout: 10), "Picker did not return to settings")
    }

    func testColdLaunchKeepsSettingsInForeground() {
        launch("normal")
        XCTAssertEqual(app.state, .runningForeground)
        let stabilityWindow = expectation(description: "Observe the app beyond the old three-second launch smoke")
        DispatchQueue.main.asyncAfter(deadline: .now() + 5) { stabilityWindow.fulfill() }
        wait(for: [stabilityWindow], timeout: 10)
        XCTAssertEqual(app.state, .runningForeground, "WKAppBot exited after initial appearance")
        XCTAssertTrue(scan.isHittable, "The settings UI no longer responds after launch")
    }

    func testSaveReadbackAndRelaunch() {
        let id = UUID().uuidString
        launch("normal", id: id)
        connect()
        pick("A", "3")
        pick("B", "4")
        XCTAssertTrue(save.isEnabled)
        save.tap()
        status("장치에 저장됐어요.")
        app.terminate()
        launch("normal", id: id)
        connect()
        // Selecting exactly the saved pair must keep Save disabled even after a cold launch.
        pick("A", "3")
        pick("B", "4")
        XCTAssertFalse(save.isEnabled)
        pick("B", "5")
        XCTAssertTrue(save.isEnabled)
    }

    func testDuplicateKeysDisableSave() {
        launch("normal")
        connect()
        pick("A", "2")
        status("서로 다른 숫자를 선택하세요.")
        XCTAssertFalse(save.isEnabled)
        pick("A", "3")
        XCTAssertTrue(save.isEnabled)
    }

    func testRejectedWriteNeverClaimsSuccess() {
        let id = UUID().uuidString
        launch("reject", id: id)
        connect()
        pick("A", "3")
        save.tap()
        status("설정이 바뀌지 않았어요.")
        XCTAssertFalse(save.isEnabled)
        XCTAssertFalse(app.staticTexts["장치에 저장됐어요."].exists)
        app.terminate()
        launch("normal", id: id)
        connect()
        pick("A", "1")
        XCTAssertFalse(save.isEnabled)
    }

    func testDisconnectDuringSaveRequiresReconnect() {
        let id = UUID().uuidString
        launch("disconnect", id: id)
        connect()
        pick("A", "3")
        save.tap()
        status("연결이 끊겼어요.")
        XCTAssertFalse(save.isEnabled)
        XCTAssertFalse(app.staticTexts["장치에 저장됐어요."].exists)
        app.terminate()
        launch("normal", id: id)
        connect()
        pick("A", "1")
        XCTAssertFalse(save.isEnabled)
    }

    func testInvalidDeviceDataCannotBeSaved() {
        launch("corrupt")
        scan.tap()
        XCTAssertTrue(fakeDevice.waitForExistence(timeout: 10))
        fakeDevice.tap()
        status("설정을 읽을 수 없어요.")
        XCTAssertFalse(save.isEnabled)
    }

    func testCompoundWriteFaultsReconcileAndPersistAcrossRelaunch() {
        let id = UUID().uuidString
        launch("compound", id: id)
        connect()

        pick("A", "3")
        save.tap()
        status("설정이 바뀌지 않았어요.")
        XCTAssertFalse(save.isEnabled)

        pick("A", "3")
        save.tap()
        status("연결이 끊겼어요.")
        XCTAssertFalse(save.isEnabled)
        XCTAssertFalse(app.staticTexts["장치에 저장됐어요."].exists)

        connect()
        pick("A", "1")
        XCTAssertFalse(save.isEnabled, "The write dropped before commit must not change the device")

        pick("A", "5")
        pick("B", "6")
        save.tap()
        status("연결이 끊겼어요.")
        XCTAssertFalse(save.isEnabled)
        XCTAssertFalse(app.staticTexts["장치에 저장됐어요."].exists)

        connect()
        pick("A", "5")
        pick("B", "6")
        XCTAssertFalse(save.isEnabled, "Retry must reconcile the committed value without claiming the lost acknowledgement")
        pick("A", "7")
        pick("B", "8")
        save.tap()
        status("장치에 저장됐어요.")

        app.terminate()
        launch("normal", id: id)
        connect()
        pick("A", "7")
        pick("B", "8")
        XCTAssertFalse(save.isEnabled)
        pick("A", "8")
        status("서로 다른 숫자를 선택하세요.")
        XCTAssertFalse(save.isEnabled)
    }

    func testBluetoothOffAndNoDevice() {
        launch("offline")
        status("Bluetooth를 켜고")
        XCTAssertFalse(scan.isEnabled)
        XCTAssertFalse(save.isEnabled)
        app.terminate()
        launch("noDevice")
        scan.tap()
        status("장치가 없어요.")
        XCTAssertFalse(fakeDevice.exists)
        XCTAssertFalse(save.isEnabled)
    }
}
