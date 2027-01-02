# Media tools: automatic runtime-permission request

`media_list` / `media_read` (`media_images` / `media_video`) and `media_pcm_probe` (`media_audio`,
only when its owner switch is on) answer with the same `needsPermission` refusal when a runtime
permission is missing, and the call now also opens the one-tap system dialog through the existing
`perm_request` path (`DevicePerms.launchRequest` -> `PermRequestActivity`) and adds `launched`:

- `{"ok":false,"needsPermission":["media_images"],"error":"call perm_request for: media_images","launched":true}`
  — the system dialog for the first missing permission is on screen.
- `"launched":false` — nothing new was started: a request screen is already in progress (a second
  call never stacks a popup; `PermAutoRequest`), or Android refused to show it.

The whole `needsPermission` list stays in the answer; the remaining names are asked on the next
call after the current dialog closes. `PermRequestActivity.finish()`/`onDestroy()` release the
guard, and a screen that never reports back stops blocking after `PermAutoRequest.IN_FLIGHT_TTL_MS`
(120 s, e.g. an Android background activity-launch drop), so the guard cannot stick on for the
rest of the process. `perm_request` by hand still works the same way. There is no switch and no
opt-out.
