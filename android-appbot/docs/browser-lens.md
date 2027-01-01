# Mini browser lens (`browser_lens`)

The focusless mini lens is the small translucent card in the top-right corner that shows the
page title and a magnified crop of the focused element while the agent drives the in-app
browser (`browser_*` / `cdp`) and AppBot is in the background.

## Default and opt-out

- On by default: `BrowserLensCore.DEFAULT_ENABLED = true`.
- The `browser_lens` preference key `enabled` (false) turns it off
  (`app_settings_set {"setting":"browser_lens","enabled":false}`); a turned-off lens shows nothing.
- Without the draw-over-other-apps permission every lens call is a quiet no-op.

## Active browser slots and automatic hiding

- A browser slot (1 = the SDK tab, 2..9 = numbered `cdp open --tab N` tabs) is **active** only
  while an agent browser operation is touching it: `BrowserLens.onSlotWork(slot)` is called from
  `BrowserController.evalRaw` (after its target resolved), `open` (slot 1), `openCdp` (the
  assigned slot) and `settle` of a load the agent started (`loads[v] != null`). A page the owner
  loads in the app does not make a slot active.
- A slot stays active for `BrowserLensCore.SLOT_IDLE_MS` (30 s) of monotonic
  `SystemClock.elapsedRealtime` after its last touch; another touch renews it. Closing its tab
  (`onTabClosed`) ends it at once. `LensSlotActivity` is the pure tracker (slot -> last touch).
- With **0 active slots** the card clears itself and its window is removed
  (`BrowserLensState.activeSlots` empty, `visible = false`, `reason = no-active-slot`). It does
  not come back when AppBot goes to the background: `scheduleRebuild` and `probeLatest` prune
  idle slots first, so a device sleep cannot bring an old card back.
- `canShow` requires the card's own slot to be active (`tabId in activeSlots`), so a page whose
  slot went idle (or closed) is cleared at once even while another slot is still working. A probe
  answer from a slot that is not active is ignored.
- The probe runs `WebView.evaluateJavascript(PROBE_SCRIPT)` directly, never
  `BrowserController.evalRaw`, so probing never counts as browser work.

## Other hiding and masking rules (unchanged)

- AppBot in front (`appInForeground`) hides the card; backgrounding shows it again when a slot
  is active.
- A swipe dismisses the card. The dismissed page address is remembered (`dismissedUrl`) so the
  same page stays hidden when its slot goes idle and the same address is probed again; a
  different page shows again, and tapping the card (or turning the lens off) clears it.
- Password fields, sensitive focused fields, secure windows and login / card / account-recovery
  addresses mask the card (lock badge and title or domain only, never a crop). A masked page
  never creates a crop image.
- The overlay window is `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_IN_SCREEN |
  FLAG_SECURE`; only a tap (reopen the browser tab) or a swipe is handled.
