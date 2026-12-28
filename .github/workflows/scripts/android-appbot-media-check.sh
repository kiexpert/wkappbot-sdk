#!/usr/bin/env bash
# media_list on the emulator: one test picture, images permission granted, one page of one and the page after it.
# Sourced by android-appbot-mcp-check.sh (uses its mcp_tool and $PKG); run alone it has nothing to do.
if [ -z "${PKG:-}" ]; then echo "PASS: nothing to run outside the emulator check"; else
  MEDIA_PNG="$(mktemp -d)/wk-media-proof.png"
  printf '%s' 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhWmsGQAAAABJRU5ErkJggg==' | base64 -d > "$MEDIA_PNG"
  adb shell pm grant "$PKG" android.permission.READ_MEDIA_IMAGES
  adb shell mkdir -p /sdcard/Pictures/wkproof
  adb push "$MEDIA_PNG" /sdcard/Pictures/wkproof/wk-media-proof.png >/dev/null
  adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Pictures/wkproof/wk-media-proof.png >/dev/null
  for i in $(seq 1 20); do
    MEDIA_ONE="$(mcp_tool media_list '{"type":"image","album":"wkproof","limit":1}')"
    case "$MEDIA_ONE" in *wk-media-proof*|*'"ok":false'*) break ;; esac
    sleep 1
  done
  echo "media_list -> $MEDIA_ONE"
  # the core is loaded here: its tools/list must hold the two host tools beside its own
  MEDIA_NAMES="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' "$URL" | python3 -c 'import json,sys; print(" ".join(t["name"] for t in json.load(sys.stdin)["result"]["tools"]))')"
  for t in media_list media_read core_status; do
    case " $MEDIA_NAMES " in *" $t "*) ;; *) echo "FAIL: tools/list does not hold $t"; exit 1 ;; esac
  done
  echo "PASS: the core-backed tools/list holds media_list and media_read"
  printf '%s' "$MEDIA_ONE" | grep -q '"ok":true.*wk-media-proof\.png' || { echo "FAIL: media_list did not page one picture"; exit 1; }
  MEDIA_NEXT="$(mcp_tool media_list '{"type":"image","album":"wkproof","limit":1,"offset":1}')"
  echo "media_list offset 1 -> $MEDIA_NEXT"
  printf '%s' "$MEDIA_NEXT" | grep -q '"ok":true.*"entries":\[\]' || { echo "FAIL: media_list offset 1 is not an empty page"; exit 1; }
  echo "PASS: media_list pages with limit and offset on API 34"
fi
