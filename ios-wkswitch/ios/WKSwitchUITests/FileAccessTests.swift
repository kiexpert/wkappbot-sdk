import XCTest

final class FileAccessTests: XCTestCase {
    func testScopedFolderNavigationPreviewAndRevocation() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchEnvironment = ["WKAPPBOT_QA_ID": UUID().uuidString, "WKAPPBOT_QA_MODE": "normal"]
        app.launch()

        let files = app.buttons["files-open"]
        XCTAssertTrue(app.buttons["scan-device"].waitForExistence(timeout: 15))
        for _ in 0..<3 where !files.isHittable { app.swipeUp() }
        XCTAssertTrue(files.isHittable)
        XCTAssertEqual(files.label, "WKAppBot 파일")
        files.tap()
        XCTAssertTrue(app.buttons["파일 선택"].waitForExistence(timeout: 12))
        XCTAssertTrue(app.buttons["폴더 선택"].exists)

        let fixture = app.buttons["files-fixture"]
        XCTAssertTrue(fixture.isHittable)
        fixture.tap()
        let nested = app.buttons["하위 폴더"]
        XCTAssertTrue(nested.waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["외부 링크"].exists)
        let oversized = app.buttons["too-large.bin"]
        XCTAssertTrue(oversized.exists)
        oversized.tap()
        let failure = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "최대 4MB")).firstMatch
        XCTAssertTrue(failure.waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["files-export"].exists)

        nested.tap()
        let sample = app.buttons["sample.txt"]
        XCTAssertTrue(sample.waitForExistence(timeout: 10))
        sample.tap()
        XCTAssertTrue(app.staticTexts["WKAppBot fixture text"].waitForExistence(timeout: 10))
        let exporter = app.buttons["files-export"]
        XCTAssertTrue(exporter.exists)
        XCTAssertEqual(exporter.label, "파일에 복사본 저장")

        let revoke = app.buttons["files-revoke"]
        for _ in 0..<3 where !revoke.isHittable { app.swipeDown() }
        XCTAssertTrue(revoke.isHittable)
        revoke.tap()
        XCTAssertTrue(app.staticTexts["선택한 파일 접근을 해제했어요."].waitForExistence(timeout: 10))
        XCTAssertFalse(sample.exists)
        XCTAssertFalse(exporter.exists)
        XCTAssertFalse(app.staticTexts["WKAppBot fixture text"].exists)
    }
}
