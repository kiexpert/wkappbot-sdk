"""Desktop companion for exact Android app-window MCP tools; no screenshot is written to disk."""

from __future__ import annotations

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
import json
import os
import struct
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


class ViewerError(RuntimeError):
    pass


TOOLS = {"a11y_windows", "a11y_snapshot", "a11y_window_click", "a11y_window_screenshot"}
MAX_RESPONSE = 1_500_000
PNG_PREFIX = bytes.fromhex("89504e470d0a1a0a0000000d49484452")


@dataclass(frozen=True)
class Window:
    package_name: str
    display_id: int
    window_id: int

    @classmethod
    def parse(cls, value):
        if not isinstance(value, dict):
            raise ViewerError("Invalid window metadata")
        package = value.get("packageName")
        display, window = value.get("displayId"), value.get("windowId")
        if not isinstance(package, str) or not package or len(package) > 210 or not all(
            type(x) is int and x >= 0 for x in (display, window)
        ):
            raise ViewerError("Invalid window metadata")
        return cls(package, display, window)

    def args(self):
        return {"packageName": self.package_name, "displayId": self.display_id, "windowId": self.window_id}


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Client:
    def __init__(self, endpoint: str, token: str):
        u = urlsplit(endpoint)
        if (u.scheme not in {"http", "https"} or not u.hostname or u.username is not None
            or u.password is not None or u.query or u.fragment or u.path != "/mcp"):
            raise ViewerError("Use an explicit HTTPS MCP endpoint or a local /mcp endpoint.")
        if u.scheme == "http" and u.hostname not in {"127.0.0.1", "::1", "localhost"}:
            raise ViewerError("An unencrypted MCP connection is allowed only on localhost.")
        if not token or any(ch.isspace() for ch in token):
            raise ViewerError("Set WKAPPBOT_MCP_TOKEN in your local environment.")
        self.endpoint, self.token = endpoint, token
        self.http = build_opener(ProxyHandler({}), NoRedirect())

    def _call(self, name, args):
        if name not in TOOLS:
            raise ViewerError("This viewer only uses exact-window tools.")
        data = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                           "params": {"name": name, "arguments": args}}).encode()
        req = Request(self.endpoint, data=data, headers={
            "Authorization": f"Bearer {self.token}", "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
        })
        try:
            with self.http.open(req, timeout=5) as response:
                raw = response.read(MAX_RESPONSE + 1)
            if len(raw) > MAX_RESPONSE:
                raise ViewerError("The response exceeded the viewer limit.")
            envelope = json.loads(raw)
        except HTTPError as exc:
            raise ViewerError(f"MCP returned HTTP {exc.code}. Check the connection and pairing.") from None
        except (URLError, TimeoutError, OSError):
            raise ViewerError("Cannot reach the paired Android MCP service.") from None
        except (ValueError, UnicodeError):
            raise ViewerError("The server did not return valid MCP JSON.") from None
        result = envelope.get("result") if isinstance(envelope, dict) else None
        content = result.get("content") if isinstance(result, dict) else None
        if not isinstance(content, list) or not content or not all(isinstance(x, dict) for x in content):
            raise ViewerError("Expected a window response; check the installed AppBot version.")
        if result.get("isError") is not False:
            # Do not echo remote response bodies or credentials in the UI.
            try:
                code = json.loads(content[0].get("text", "{}")).get("error")
            except (ValueError, TypeError, AttributeError):
                code = None
            if isinstance(code, str) and code.isascii() and code.replace("_", "").isalnum() and len(code) <= 64:
                raise ViewerError(code)
            raise ViewerError("Android refused the request.")
        return content

    @staticmethod
    def _text(content):
        try:
            value = json.loads(next(c["text"] for c in content if c.get("type") == "text"))
        except (StopIteration, KeyError, TypeError, ValueError):
            raise ViewerError("Invalid window reply.") from None
        if not isinstance(value, dict):
            raise ViewerError("Invalid window reply.")
        return value

    def windows(self):
        raw = self._text(self._call("a11y_windows", {})).get("windows")
        if not isinstance(raw, list) or len(raw) > 64:
            raise ViewerError("Invalid window list.")
        return [(Window.parse(x), x.get("focused") is True) for x in raw]

    def tree(self, key: Window):
        # a11y_window_tree is structure-only (no labels or view ids), so read the same exact window with
        # a11y_snapshot and normalise it to the node shape actionable() expects.
        value = self._text(self._call("a11y_snapshot", {
            "package": key.package_name, "displayId": key.display_id, "windowId": key.window_id,
            "compact": False, "maxNodes": 600}))
        if (value.get("ok") is not True or value.get("package") != key.package_name
                or value.get("windowId") != key.window_id or value.get("truncated") is not False
                or not isinstance(value.get("tree"), dict)):
            raise ViewerError("Window changed or its tree is incomplete. Refresh the list.")
        return _normalise(value["tree"], [600])

    def frame(self, key: Window):
        content = self._call("a11y_window_screenshot", key.args())
        meta = self._text(content)
        if Window.parse(meta) != key:
            raise ViewerError("The screenshot belongs to a different window.")
        pic = next((c for c in content if c.get("type") == "image" and c.get("mimeType") == "image/png"), None)
        data = pic.get("data") if pic else None
        if not isinstance(data, str) or len(data) > 1_050_000:
            raise ViewerError("Missing or oversized PNG frame.")
        try:
            png = base64.b64decode(data, validate=True)
        except ValueError:
            raise ViewerError("Invalid PNG frame.") from None
        if len(png) < 32 or not png.startswith(PNG_PREFIX):
            raise ViewerError("Invalid PNG frame.")
        w, h = struct.unpack(">II", png[16:24])
        if not (0 < w <= 1024 and 0 < h <= 1024) or (w, h) != (meta.get("width"), meta.get("height")):
            raise ViewerError("PNG dimensions do not match the selected window reply.")
        return data, w, h

    def click(self, key: Window, view_id: str, expected_label: str):
        # Read again immediately before any action; never replay a timeout or stale target.
        choices = actionable(self.tree(key))
        if (view_id, expected_label) not in choices:
            raise ViewerError("That exact control is no longer available.")
        result = self._text(self._call("a11y_window_click", dict(key.args(), viewId=view_id)))
        if result.get("ok") is not True or Window.parse(result) != key or result.get("viewId") != view_id:
            raise ViewerError("Android did not confirm that exact action.")


def _normalise(node, budget, depth=0):
    if budget[0] <= 0 or depth > 40 or not isinstance(node, dict):
        raise ViewerError("Accessibility reply exceeded the viewer limit.")
    budget[0] -= 1
    if node.get("password") is True:
        return {"redacted": True}
    children = node.get("children", [])
    if not isinstance(children, list):
        raise ViewerError("Invalid accessibility reply.")
    return {"class": node.get("class", ""), "viewId": node.get("id", ""), "text": node.get("text", ""),
            "description": node.get("desc", ""), "enabled": node.get("enabled", True) is True,
            "clickable": node.get("clickable") is True,
            "children": [_normalise(c, budget, depth + 1) for c in children]}


def actionable(root):
    stack = [root]
    counts, items = {}, []
    budget = 600
    while stack and budget:
        budget -= 1
        row = stack.pop()
        if not isinstance(row, dict) or row.get("redacted") is True:
            continue
        view_id = row.get("viewId")
        if isinstance(view_id, str) and view_id:
            counts[view_id] = counts.get(view_id, 0) + 1
            if row.get("enabled") is True and row.get("clickable") is True:
                label = row.get("text") or row.get("description")
                items.append((view_id, label[:120] if isinstance(label, str) and label else view_id))
        children = row.get("children", [])
        if not isinstance(children, list) or len(children) > 600 or len(stack) + len(children) > 600:
            raise ViewerError("Accessibility reply exceeded the viewer limit.")
        stack.extend(reversed(children))
    if stack:
        raise ViewerError("Accessibility reply exceeded the viewer limit.")
    return [item for item in items if counts[item[0]] == 1]


def run_desktop(client):
    import tkinter as tk
    from tkinter import ttk

    root = tk.Tk()
    root.title("WKAppBot · Android 앱 창")
    root.geometry("1200x760")
    root.minsize(840, 540)
    pool = ThreadPoolExecutor(max_workers=1)
    status = tk.StringVar(value="창 목록을 불러오세요.")
    live = tk.BooleanVar(value=False)
    windows, buttons = [], []
    selected = None
    photo = None
    pending = None

    toolbar = ttk.Frame(root, padding=8)
    toolbar.pack(fill="x")
    picker = ttk.Combobox(toolbar, state="readonly", width=53)
    picker.pack(side="left", padx=4)
    live_check = ttk.Checkbutton(toolbar, text="미리보기 자동 새로고침 (2초)", variable=live)
    cols = ttk.Panedwindow(root, orient="horizontal")
    cols.pack(fill="both", expand=True, padx=8)
    picture = ttk.Frame(cols)
    nodes = ttk.Frame(cols, padding=8)
    cols.add(picture, weight=4)
    cols.add(nodes, weight=1)
    canvas = tk.Canvas(picture, background="#17212b", highlightthickness=0)
    scroll_y = ttk.Scrollbar(picture, orient="vertical", command=canvas.yview)
    scroll_x = ttk.Scrollbar(picture, orient="horizontal", command=canvas.xview)
    canvas.configure(xscrollcommand=scroll_x.set, yscrollcommand=scroll_y.set)
    picture.rowconfigure(0, weight=1)
    picture.columnconfigure(0, weight=1)
    canvas.grid(row=0, column=0, sticky="nsew")
    scroll_y.grid(row=0, column=1, sticky="ns")
    scroll_x.grid(row=1, column=0, sticky="ew")
    ttk.Label(nodes, text="조작할 수 있는 접근성 버튼").pack(anchor="w")
    listbox = tk.Listbox(nodes, exportselection=False, width=29)
    listbox.pack(fill="both", expand=True, pady=8)
    ttk.Label(root, textvariable=status, padding=8, wraplength=1050).pack(fill="x")

    def clear():
        nonlocal photo
        canvas.delete("all")
        photo = None
        buttons.clear()
        listbox.delete(0, "end")

    def execute(work, done, *, target=None, clear_on_error=True):
        nonlocal pending
        if pending is not None:
            return
        future = pool.submit(work)
        pending = future

        def check():
            nonlocal pending
            if not future.done():
                root.after(50, check)
                return
            pending = None
            if target is not None and target != selected:
                refresh()
                return
            try:
                done(future.result())
            except Exception as exc:
                live.set(False)
                if clear_on_error:
                    clear()
                status.set(str(exc) if isinstance(exc, ViewerError) else "창 정보를 표시할 수 없어요.")
        root.after(50, check)

    def list_windows():
        nonlocal selected
        if pending is not None:
            return
        selected = None
        live.set(False)
        clear()

        def done(value):
            windows[:] = [row[0] for row in value]
            picker.config(values=[f"{key.package_name} · 화면 {key.display_id} / 창 {key.window_id}"
                                  + (" · 포커스" if focused else "") for key, focused in value])
            picker.set("")
            status.set("표시할 앱 창을 고르세요." if value else "현재 접근성에서 볼 수 있는 앱 창이 없어요.")
        execute(client.windows, done)

    def refresh(pixels_only=False):
        key = selected
        if key is None:
            return

        def capture():
            items = None if pixels_only else actionable(client.tree(key))
            try:
                return items, client.frame(key), None
            except ViewerError as exc:
                return items, None, str(exc)

        def done(value):
            nonlocal photo
            items, image, message = value
            if items is not None:
                buttons[:] = items
                listbox.delete(0, "end")
                for _, label in items:
                    listbox.insert("end", label)
            canvas.delete("all")
            photo = None
            if image is not None:
                data, width, height = image
                photo = tk.PhotoImage(data=data, format="png")
                canvas.create_image(0, 0, anchor="nw", image=photo)
                canvas.config(scrollregion=(0, 0, width, height))
                status.set(f"{key.package_name} · {width}×{height} · 미리보기")
            else:
                live.set(False)
                status.set(f"화면을 가져오지 못했어요: {message}")
                if message in {"target_not_exposed", "target_changed_or_capture_revoked"}:
                    clear()
        execute(capture, done, target=key)

    def pick(_):
        nonlocal selected
        index = picker.current()
        selected = windows[index] if 0 <= index < len(windows) else None
        live.set(False)
        clear()
        refresh()

    def click():
        key = selected
        index = listbox.curselection()
        if key is None or not index or index[0] >= len(buttons):
            return
        view_id, label = buttons[index[0]]
        execute(lambda: client.click(key, view_id, label), lambda _: refresh(), target=key)

    def poll():
        if live.get():
            refresh(pixels_only=True)
        root.after(2000, poll)

    def close():
        live.set(False)
        clear()
        pool.shutdown(wait=False, cancel_futures=True)
        root.destroy()

    ttk.Button(toolbar, text="창 목록", command=list_windows).pack(side="left", padx=4)
    ttk.Button(toolbar, text="화면·버튼 새로고침", command=refresh).pack(side="left", padx=4)
    live_check.pack(side="left", padx=4)
    ttk.Button(nodes, text="선택한 버튼 누르기", command=click).pack(anchor="w")
    picker.bind("<<ComboboxSelected>>", pick)
    root.protocol("WM_DELETE_WINDOW", close)
    root.after(2000, poll)
    root.mainloop()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--endpoint", help="Already paired WKAppBot /mcp endpoint")
    args = parser.parse_args(argv)
    if not args.endpoint:
        parser.print_help()
        return 0
    try:
        run_desktop(Client(args.endpoint, os.environ.get("WKAPPBOT_MCP_TOKEN", "")))
    except ViewerError as exc:
        print(exc, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
