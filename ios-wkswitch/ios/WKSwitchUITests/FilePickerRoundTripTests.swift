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
        func label(_ value: String) -> XCUIElement? {
            let match = NSPredicate(format: "label == %@", value)
            // Files exposes a non-interactive overlay with the same label as its real buttons.
            // Typed firstMatch queries avoid unstable bound-by-index lookups of those duplicates.
            for query in [app.buttons, app.cells, app.collectionViews.otherElements, app.staticTexts] {
                let candidate = query.matching(match).firstMatch
                if candidate.exists && candidate.isHittable { return candidate }
            }
            return nil
        }
        func tap(_ labelText: String, timeout: TimeInterval = 15) {
            let deadline = Date().addingTimeInterval(timeout)
            while Date() < deadline {
                if let control = label(labelText) { control.tap(); return }
                RunLoop.current.run(until: Date().addingTimeInterval(0.2))
            }
            XCTFail("Missing native Files control: \(labelText)\n\(app.debugDescription)")
        }
        func status(_ value: String) {
            let expected = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", value)).firstMatch
            XCTAssertTrue(expected.waitForExistence(timeout: 10), app.debugDescription)
        }
        func browseToFixtureFolder() {
            if label("WKAppBot QA") != nil { tap("WKAppBot QA"); return }
            if label("WKAppBot") != nil { tap("WKAppBot"); tap("WKAppBot QA"); return }
            if label("On My iPhone") == nil, label("Browse") != nil { tap("Browse") }
            if label("On My iPhone") == nil, label("Locations") != nil { tap("Locations") }
            if label("On My iPhone") != nil { tap("On My iPhone") }
            if label("WKAppBot") != nil { tap("WKAppBot") }
            if label("WKAppBot QA") != nil { tap("WKAppBot QA") }
        }

        let files = element("files-open")
        XCTAssertTrue(files.waitForExistence(timeout: 15))
        files.tap()
        let verify = element("files-roundtrip-verify")
        XCTAssertTrue(verify.waitForExistence(timeout: 12), app.debugDescription)
        let picker = element("files-pick-file")
        picker.tap()
        XCTAssertTrue(app.navigationBars["FullDocumentManagerViewControllerNavigationBar"].waitForExistence(timeout: 18), app.debugDescription)
        tap("Cancel")
        XCTAssertTrue(picker.isHittable, app.debugDescription)
        status("파일 또는 폴더를 먼저 선택하세요.")
        XCTAssertFalse(element("files-export").exists)

        picker.tap()
        if label("wk-qa-source") == nil && label("wk-qa-source.txt") == nil {
            browseToFixtureFolder()
        }
        if label("wk-qa-source.txt") != nil { tap("wk-qa-source.txt") }
        else { tap("wk-qa-source") }
        status("파일을 열었어요.")
        let preview = element("files-preview")
        XCTAssertTrue(preview.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(preview.label.contains("WKAppBot picker fixture") ||
                      (preview.value as? String)?.contains("WKAppBot picker fixture") == true)
        let exportButton = element("files-export")
        for _ in 0..<3 where !exportButton.isHittable { app.swipeUp() }
        XCTAssertTrue(exportButton.isHittable)
        exportButton.tap()

        // Prefer the fixture folder explicitly. If Files restored that folder, source is already visible.
        if label("wk-qa-source.txt") == nil && label("wk-qa-source") == nil {
            browseToFixtureFolder()
        }
        tap("Save")
        for _ in 0..<3 where !verify.isHittable { app.swipeDown() }
        status("복사본을 저장했어요.")
        XCTAssertTrue(verify.isHittable)
        verify.tap()
        status("원본과 복사본의 바이트가 일치해요.")

        element("files-revoke").tap()
        status("선택한 파일 접근을 해제했어요.")
        XCTAssertFalse(element("files-preview").exists)
    }
}
