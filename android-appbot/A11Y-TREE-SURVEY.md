# AppBot a11y tree: richness vs. the PC reader (survey notes, 2026-12-08)

Scope honesty: this is a **one-screen** measurement plus a code read, not the top-apps survey the owner
asked for. The phone's active window was a chat app with a live session; driving it (home, icon taps)
risks pressing buttons in it (e.g. a Stop button was on screen), so no navigation was attempted. The
full survey needs a quiet moment on the phone, or the owner naming the apps to open.

## Measured (one screen, text content deliberately not recorded)
| metric | value |
|---|---|
| nodes | 87-96 (budget 2000, not truncated) |
| nodes with text or content-desc | 26-33 (**30-34 %**) |
| clickable nodes | 15-17, **0** without a label anywhere in their subtree |
| nodes with a view id | 2 (**~2 %**) |
| WebView nodes | 0 |
| nav-bar-like classes (TabLayout/BottomNavigation/Toolbar) | 0 (custom `View`/`Button` instead) |
| dominant classes | `View` 54, `TextView` 20, `Button` 16 |

Reading: a Compose-style app exposes mostly bare `View` containers; labels sit on the clickable
parents, ids are nearly absent. So on the phone, **label-based** addressing works (`a11y click "text"`),
**id-based** addressing (the PC's AutomationId) mostly does not.

## What the reader loses today (`AppBotA11yService.dumpTree` / `nodeToJson`)
1. Only `rootInActiveWindow`: popups, dialogs, IME and split-screen windows are not in the tree even
   though `flagRetrieveInteractiveWindows` is set (use `getWindows()`).
2. No package name per node/window, so a model cannot tell which app a node belongs to.
3. No `checked`, `selected`, `enabled`, `focused`, `visibleToUser`, `password`, `hintText`,
   `stateDescription`, `paneTitle`, `roleDescription`, or the supported-actions list.
4. Hard budget 2000 nodes / depth 32; `treeTruncated` is reported but the truncated subtree is not
   resumable.
5. `getChild(i) == null` children are skipped silently.

## Proposed reader fixes (not done in this PR)
Add the fields in (3) and a `package` per window, walk `windows` instead of only the active root, and
let `a11y tree --window N --from <id>` resume a truncated subtree. These change the tree JSON shape, so
they need a version bump and a note in the MCP docs.
