"use strict";
const $ = id => document.getElementById(id);
const status = $("status"), pick = $("pick"), live = $("live"), image = $("frame"), list = $("buttons");
const nonce = document.querySelector('meta[name="wk-session"]').content;
let windows = [], key = null, generation = 0, busy = false;
image.addEventListener("load", () => {
  if (!image.hidden && image.naturalWidth > 0) image.dataset.decoded = "yes";
});
async function api(method, data = {}) {
  const r = await fetch("/api/" + method, {
    method: "POST", cache: "no-store", credentials: "same-origin",
    headers: {"Content-Type": "application/json", "X-WK-Session": nonce},
    body: JSON.stringify(data)
  });
  const x = await r.json();
  if (!r.ok) throw new Error(x.error || "창을 불러올 수 없어요.");
  return x;
}
function controls(enabled) {
  $("refresh").disabled = !enabled;
  live.disabled = !enabled;
}
function clearFrame() {
  image.hidden = true;
  delete image.dataset.decoded;
  image.removeAttribute("src");
  $("empty").hidden = false;
}
function clear() { clearFrame(); list.replaceChildren(); }
function failed(message) {
  live.checked = false;
  clear();
  status.textContent = message;
}
async function update(pixelsOnly = false) {
  if (!key || busy) return;
  const id = generation, active = key;
  busy = true;
  try {
    const data = await api(pixelsOnly ? "frame" : "view", active);
    if (id !== generation) return;
    if (Array.isArray(data.buttons)) {
      list.replaceChildren(...data.buttons.map(([viewId, label]) => {
        const li = document.createElement("li"), btn = document.createElement("button");
        btn.type = "button";
        btn.textContent = label;
        btn.addEventListener("click", () => click(active, viewId, label));
        li.append(btn);
        return li;
      }));
    }
    if (!data.png) {
      live.checked = false;
      clearFrame();
      if (["target_not_exposed", "target_changed_or_capture_revoked"].includes(data.frameError)) list.replaceChildren();
      status.textContent = "화면을 가져오지 못했어요: " + (data.frameError || "이미지가 없어요.");
      return;
    }
    image.hidden = false;
    image.src = "data:image/png;base64," + data.png;
    $("empty").hidden = true;
    status.textContent = active.packageName + " · " + data.width + "×" + data.height + " · 미리보기";
  } catch (error) { if (id === generation) failed(error.message); }
  finally { busy = false; if (id !== generation && key) update(); }
}
async function click(active, viewId, label) {
  if (busy || active !== key) return;
  const id = generation;
  busy = true;
  try {
    await api("click", {...active, viewId, label});
    if (id === generation) status.textContent = "선택한 버튼을 눌렀어요.";
  } catch (error) {
    if (id === generation) failed(error.message);
    return;
  } finally { busy = false; }
  if (key) update();
}
$("windows").addEventListener("click", async () => {
  if (busy) return;
  busy = true;
  generation++;
  key = null;
  live.checked = false;
  controls(false);
  clear();
  pick.replaceChildren(new Option("앱 창을 고르세요", ""));
  try {
    windows = (await api("windows")).windows;
    for (const [i, row] of windows.entries()) {
      pick.add(new Option(row.packageName + " · 화면 " + row.displayId + " / 창 " + row.windowId +
        (row.focused ? " · 포커스" : ""), String(i)));
    }
    status.textContent = windows.length ? "표시할 앱 창을 고르세요." : "현재 볼 수 있는 앱 창이 없어요.";
  } catch (error) { failed(error.message); }
  finally { busy = false; }
});
pick.addEventListener("change", () => {
  generation++;
  live.checked = false;
  clear();
  if (!pick.value) { key = null; controls(false); return; }
  const {packageName, displayId, windowId} = windows[Number(pick.value)];
  key = {packageName, displayId, windowId};
  controls(true);
  update();
});
$("refresh").addEventListener("click", () => update());
setInterval(() => { if (live.checked && !document.hidden) update(true); }, 2000);
