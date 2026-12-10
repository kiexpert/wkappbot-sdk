import XCTest

final class FileAccessTests: XCTestCase {
    func testScopedFolderNavigationPreviewAndRevocation() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchEnvironment = ["WKAPPBOT_QA_ID": UUID().uuidString, "WKAPPBOT_QA_MODE": "normal"]
        app.launch()

        func element(_ id: String) -> XCUIElement {
            app.descendants(matching: .any).matching(identifier: id).firstMatch
        }
        func assertStatus(_ phrase: String, file: StaticString = #filePath, line: UInt = #line) {
            let status = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", phrase)).firstMatch
            XCTAssertTrue(status.waitForExistence(timeout: 10), app.debugDescription, file: file, line: line)
        }

        let files = element("files-open")
        XCTAssertTrue(app.buttons["scan-device"].waitForExistence(timeout: 15))
        for _ in 0..<3 where !files.isHittable { app.swipeUp() }
        XCTAssertTrue(files.isHittable)
        XCTAssertEqual(files.label, "WKAppBot 파일")
        files.tap()
        let chooseFile = element("files-pick-file")
        XCTAssertTrue(chooseFile.waitForExistence(timeout: 12), app.debugDescription)
        XCTAssertEqual(chooseFile.label, "파일 선택")
        XCTAssertEqual(element("files-pick-folder").label, "폴더 선택")

        let fixture = element("files-fixture")
        XCTAssertTrue(fixture.isHittable)
        fixture.tap()
        let nested = element("files-item-하위 폴더")
        XCTAssertTrue(nested.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(element("files-item-외부 링크").exists)
        let filter = app.textFields["files-filter"]
        XCTAssertTrue(filter.waitForExistence(timeout: 10))
        filter.tap()
        filter.typeText("not-present\n")
        XCTAssertTrue(element("files-no-matches").waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertFalse(nested.exists)
        element("files-clear-filter").tap()
        XCTAssertTrue(nested.waitForExistence(timeout: 10))
        let oversized = element("files-item-too-large.bin")
        XCTAssertTrue(oversized.exists)
        oversized.tap()
        assertStatus("최대 4MB")
        XCTAssertFalse(element("files-export").exists)

        nested.tap()
        let sample = element("files-item-sample.txt")
        XCTAssertTrue(sample.waitForExistence(timeout: 10), app.debugDescription)
        sample.tap()
        let preview = element("files-preview")
        let exporter = element("files-export")
        for _ in 0..<3 where !exporter.isHittable { app.swipeUp() }
        XCTAssertTrue(preview.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(preview.label.contains("WKAppBot fixture text") ||
                      (preview.value as? String)?.contains("WKAppBot fixture text") == true)
        XCTAssertTrue(exporter.isHittable)
        XCTAssertEqual(exporter.label, "파일에 복사본 저장")
        XCTAssertTrue(element("files-modified").exists)

        let revoke = element("files-revoke")
        for _ in 0..<3 where !revoke.isHittable { app.swipeDown() }
        XCTAssertTrue(revoke.isHittable)
        revoke.tap()
        assertStatus("선택한 파일 접근을 해제했어요.")
        XCTAssertFalse(sample.exists)
        XCTAssertFalse(exporter.exists)
        XCTAssertFalse(preview.exists)
        XCTAssertFalse(element("files-filter").exists)
        XCTAssertFalse(element("files-modified").exists)
    }
}
