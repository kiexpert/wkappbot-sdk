"""Verify the actual browser → MCP → Android-emulator window route. CI fixture only."""
import argparse
import json
import os
from threading import Thread

from browser_viewer import WindowViewerServer
from viewer import Client, Window


def run(mode):
    from playwright.sync_api import expect, sync_playwright

    target = Window.parse(json.loads(os.environ["WK_VIEWER_TARGET"]))
    if target.package_name != "com.kakao.talk" or target.display_id == 0:
        raise ValueError("This smoke test requires the synthetic Kakao package fixture on a secondary display.")
    client = Client("http://127.0.0.1:8765/mcp", os.environ["WKAPPBOT_MCP_TOKEN"])
    with WindowViewerServer(client) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            with sync_playwright() as p:
                browser = p.chromium.launch(headless=True, executable_path=os.environ["WK_VIEWER_TEST_CHROMIUM"])
                page = browser.new_page(viewport={"width": 1200, "height": 760})
                page.goto(server.origin)
                with page.expect_response(lambda r: r.url.endswith("/api/windows")) as response:
                    page.get_by_role("button", name="창 목록 불러오기").click()
                candidates = response.value.json()["windows"]
                indexes = [i for i, w in enumerate(candidates) if Window.parse(w) == target]
                assert len(indexes) == 1, "The exact fixture window was not listed."
                if mode == "normal":
                    assert candidates[indexes[0]]["focused"] is False, "Fixture must not have focus."
                index = str(indexes[0])
                expect(page.locator(f'#pick option[value="{index}"]')).to_have_count(1)
                page.select_option("#pick", index)
                if mode == "secure":
                    expect(page.locator("#status")).to_contain_text("android_protected_window")
                    expect(page.locator("#frame")).to_be_hidden()
                    assert not page.locator("#frame").get_attribute("src")
                    print("PASS: real Chromium → Android MCP refused protected window pixels.")
                    return
                current = "WKAppBot window fixture changed"
                after = "WKAppBot window fixture ready"
                expect(page.get_by_role("button", name=current)).to_be_visible()
                expect(page.locator("#frame")).to_have_attribute("data-decoded", "yes")
                with page.expect_response(lambda r: r.url.endswith("/api/click")) as click:
                    page.get_by_role("button", name=current).click()
                assert click.value.json()["ok"] is True
                expect(page.get_by_role("button", name=after)).to_be_visible()
                after_windows = client.windows()
                assert (target, False) in after_windows, "Click unexpectedly moved focus or changed window."
                print("PASS: real Chromium decoded and clicked the exact non-focused Android-emulator window.")
        finally:
            server.shutdown()
            thread.join(timeout=3)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run", choices=["normal", "secure"], help="CI only; starts no Android windows")
    arg = parser.parse_args().run
    if arg:
        run(arg)
    else:
        parser.print_help()
