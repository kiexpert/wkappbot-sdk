import XCTest

final class FilePickerRoundTripTests: XCTestCase {
    func testSystemPickerCancelThenReadAndExportExactCopy() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments = ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"]
        app.launchEnvironment = [
            "WKAPPBOT_QA_ID": UUID().uuidString,
            "WKAPPBOT_QA_MODE": "normal",
            "WKAPPBOT_QA_REAL_FILES": "1"
        ]
        app.launch()

        func element(_ id: String) -> XCUIElement {
            app.descendants(matching: .any).matching(identifier: id).firstMatch
        }
        let navigation = app.navigationBars["FullDocumentManagerViewControllerNavigationBar"]
        let fileView = app.collectionViews["File View"]
        func control(_ name: String) -> XCUIElement {
            app.buttons.matching(NSPredicate(format: "label == %@", name)).firstMatch
        }
        func item(_ name: String) -> XCUIElement {
            // Native Files puts the visible name on a noninteractive child. Tap the actual
            // collection cell (for example "WKAppBot QA, Folder"), never its text label.
            fileView.cells.matching(NSPredicate(
                format: "identifier == %@ OR identifier BEGINSWITH %@ OR label == %@ OR label BEGINSWITH %@",
                name, name + ", ", name, name + ", "
            )).firstMatch
        }
        func waitUntilTappable(_ target: XCUIElement, _ name: String, timeout: TimeInterval = 15) {
            XCTAssertTrue(target.waitForExistence(timeout: timeout), "Missing native Files control: \(name)\n\(app.debugDescription)")
            let ready = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hittable == true"), object: target)
            XCTAssertEqual(XCTWaiter.wait(for: [ready], timeout: timeout), .completed, "Not tappable: \(name)\n\(app.debugDescription)")
        }
        func tap(_ target: XCUIElement, _ name: String, timeout: TimeInterval = 15) {
            waitUntilTappable(target, name, timeout: timeout)
            target.tap()
        }
        func status(_ value: String) {
            let expected = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", value)).firstMatch
            XCTAssertTrue(expected.waitForExistence(timeout: 10), app.debugDescription)
        }
        func sourceFile() -> XCUIElement {
            // Files can hide its extension; both forms must map to an actual collection cell.
            let name = "wk-qa-source"
            return fileView.cells.matching(NSPredicate(
                format: "identifier IN %@ OR label IN %@ OR identifier BEGINSWITH %@ OR identifier BEGINSWITH %@ OR label BEGINSWITH %@ OR label BEGINSWITH %@",
                [name, name + ".txt"], [name, name + ".txt"],
                name + ", ", name + ".txt, ", name + ", ", name + ".txt, "
            )).firstMatch
        }
        func browseToFixtureFolder() {
            XCTAssertTrue(navigation.waitForExistence(timeout: 18), app.debugDescription)
            if sourceFile().exists || navigation.staticTexts["WKAppBot QA"].exists { return }
            let folder = item("WKAppBot QA")
            if !folder.exists && !item("WKAppBot").exists {
                let local = navigation.buttons["On My iPhone"].exists
                    ? navigation.buttons["On My iPhone"] : control("On My iPhone")
                if !local.exists && control("Browse").exists { tap(control("Browse"), "Browse") }
                if !local.exists && control("Locations").exists { tap(control("Locations"), "Locations") }
                tap(local, "On My iPhone")
            }
            if !folder.exists { tap(item("WKAppBot"), "WKAppBot app folder") }
            tap(folder, "WKAppBot QA fixture folder")
        }

        let files = element("files-open")
        XCTAssertTrue(files.waitForExistence(timeout: 15))
        files.tap()
        let verify = element("files-roundtrip-verify")
        XCTAssertTrue(verify.waitForExistence(timeout: 12), app.debugDescription)
        let picker = element("files-pick-file")
        picker.tap()
        XCTAssertTrue(navigation.waitForExistence(timeout: 18), app.debugDescription)
        tap(navigation.buttons["Cancel"], "Cancel")
        // The cancel tap may return before the system picker finishes dismissing.
        waitUntilTappable(picker, "File button after native picker dismissal")
        status("파일 또는 폴더를 먼저 선택하세요.")
        XCTAssertFalse(element("files-export").exists)

        picker.tap()
        browseToFixtureFolder()
        tap(sourceFile(), "wk-qa-source.txt")
        status("파일을 열었어요.")
        let preview = element("files-preview")
        XCTAssertTrue(preview.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(preview.label.contains("WKAppBot picker fixture") ||
                      (preview.value as? String)?.contains("WKAppBot picker fixture") == true)
        // Known digest independently calculated from the 49-byte UTF-8 + CRLF fixture.
        let digest = app.staticTexts.matching(NSPredicate(
            format: "identifier == %@ AND label == %@", "files-sha256",
            "SHA-256: 6c85592251d3ef307a9fed22c01f0bf9e25fe230557e16a40930cc375f47889e"
        )).firstMatch
        XCTAssertTrue(digest.waitForExistence(timeout: 10), app.debugDescription)
        let exportButton = element("files-export")
        for _ in 0..<3 where !exportButton.isHittable { app.swipeUp() }
        XCTAssertTrue(exportButton.isHittable)
        exportButton.tap()

        // Prefer the fixture folder explicitly. If Files restored that folder, source is already visible.
        browseToFixtureFolder()
        // iOS may label the final export of the temporary copy “Move”.
        // The independent oracle below still requires both original and saved copy.
        let finishExport = navigation.buttons.matching(
            NSPredicate(format: "label IN %@", ["Save", "Move"])
        ).firstMatch
        tap(finishExport, "Save or Move the exported copy")
        // Native Files accessibility proxies can outlive the sheet. Synchronize on
        // the app's actual exporter completion, then independently verify both files.
        let saved = app.staticTexts.matching(NSPredicate(
            format: "identifier == %@ AND label == %@", "files-status", "복사본을 저장했어요."
        )).firstMatch
        XCTAssertTrue(saved.waitForExistence(timeout: 20), app.debugDescription)
        for _ in 0..<3 where !verify.isHittable { app.swipeDown() }
        XCTAssertTrue(verify.isHittable)
        verify.tap()
        status("원본과 복사본의 바이트가 일치해요.")

        element("files-revoke").tap()
        status("선택한 파일 접근을 해제했어요.")
        XCTAssertFalse(element("files-preview").exists)
        XCTAssertFalse(element("files-sha256").exists)
    }
}
