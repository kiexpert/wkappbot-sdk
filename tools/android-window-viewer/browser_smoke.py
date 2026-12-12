"""Open the real browser viewer against a local simulated Android host."""
import argparse
import os

from test_browser_viewer import BrowserBoundaryTests


def run():
    from playwright.sync_api import sync_playwright, expect
    fixture = BrowserBoundaryTests()
    fixture.setUp()
    try:
        with sync_playwright() as p:
            override = os.getenv("WK_VIEWER_TEST_CHROMIUM")
            browser = p.chromium.launch(headless=True, executable_path=override)
            page = browser.new_page(viewport={"width": 1200, "height": 760})
            page.goto(fixture.pc.origin)
            expect(page.get_by_role("heading", name="Android 앱 창")).to_be_visible()
            page.get_by_role("button", name="창 목록 불러오기").click()
            expect(page.locator("#pick option")).to_have_count(2)
            page.select_option("#pick", "0")
            expect(page.get_by_role("button", name="대상 버튼")).to_be_visible()
            expect(page.locator("#frame")).to_be_visible()
            expect(page.locator("#frame")).to_have_attribute("data-decoded", "yes")
            assert fixture.mobile.clicked == 0
            with page.expect_response(lambda rsp: rsp.url.endswith("/api/view")):
                with page.expect_response(lambda rsp: rsp.url.endswith("/api/click")) as click:
                    page.get_by_role("button", name="대상 버튼").click()
            assert click.value.json()["ok"] is True and fixture.mobile.clicked == 1
            expect(page.get_by_role("button", name="대상 버튼")).to_be_visible()
            fixture.mobile.secure = True
            page.get_by_role("button", name="새로고침").click()
            expect(page.locator("#status")).to_contain_text("android_protected_window")
            expect(page.locator("#frame")).to_be_hidden()
            assert not page.locator("#frame").get_attribute("src")
            browser.close()
        print("PASS: browser selected exact window, decoded PNG, acted only on explicit button, and cleared protected frame.")
    finally:
        fixture.tearDown()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", action="store_true", help="Run with the Playwright Chromium shell installed")
    if parser.parse_args().run:
        run()
    else:
        parser.print_help()
