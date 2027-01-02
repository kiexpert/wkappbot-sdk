#!/usr/bin/env bash
# media_list, media_read and media_ocr on the emulator: one test picture (printed text "WK OCR 2027"), images permission granted, one page of one
# and the page after it, the photo read back by its valid MediaStore id, then the on-device recogniser on that id and in an ids batch.
# Sourced by android-appbot-mcp-check.sh (uses its mcp_tool and $PKG); run alone it has nothing to do.
if [ -z "${PKG:-}" ]; then echo "PASS: nothing to run outside the emulator check"; else
  MEDIA_PNG="$(mktemp -d)/wk-media-proof.png"
  printf '%s' 'iVBORw0KGgoAAAANSUhEUgAAAoAAAAC0AQAAAAAswqAcAAAECElEQVR42u2aMY7rNhCGP8pCVoWBVeluhZxgDxDEPEqukSo8yh6FL9Ur9whK55LFFkoga1IMRcmyJDtAmgQUYOxaIj/NDP/5KWHXCP/uUZCBGZiBGZiBGZiBGZiBGZiBGZiBGZiBGZiBGZiB/2+gqQGuxt6cbADj4GrcNlEkHGTgLO2LfxVxLyIiAUREPAcRB0ZERDoOIh2vIi2v4oE3uT8KYABaWgBcBfAJFsRy1ZtagAtXuPAFH3ztpVwpkgoQagALn3pWc/4O0IKjZQCnE56p4UADCNDBl1KAHsCDxyOIjngK2GOBv/QTgEu8D+CgxYEb9Ms+MOiPDqfRIRpdr0WMn5Di9TvAUnRIDQST6G4+aQxI9lhrKbfx+9kDDhmr72HgTDfwM3T0sbaPgb4EaI1/x8MLrcCbxHpYD3xzLeYAZxHfPAaqDH3BkVY4qYg4auVcBIRCS+A3IixwVB2uSTLkqDdqOOKAAy1ggN5goYx3t5sRdjcyxIEhDNhFAnUShH1yUfo4sl4Izc3Gp8LJqhhvgSpD0Uk9DnNIk15Su71pQoPZiNBEsdpRhrqkOusnFnd8yg99qLU7Rxlq4ma5kiFBPdAXOzUs5zJEV/jR0ZWPF0VlqMXq79NrV1ZpDegU4pIM4/hiOd9XaYEbCNVmhO2tDO+3iel8uRbvfcrtjwwzGU4iZrJDwNXphF0MWa9ht2FNX3qjKdAet2VjxY1IVtP4w9S3gY5ybPYifPDnPTcLFPg0W96gwODt7U5wt+/Hi6NafLEZQjHOUN13e6Pa1Jiu3BRjcVML268DjymuWJ+Kra25uKnSx8ao91lcwLCumHvZHGpZGAEzs7hySjL6BfpV96IE6s6JCSWUYzM5dyuTKL4m7tPhQS+noypnI1OTvQ2q4S6pRleneOr50E/nqkk07b1q9gUxOmkxtUr85WNmBofxRu6479hVb2JAJq6FT91zAXBh4TT1wniWEQrYsDDO6H2/TvuLr2IZ1CTCc8/Y3VSzEofMDC2aVxvN67lnm9gqQaePBtX0Ka5hNK/Zot0BS4qxLo0+WnaIrlB00mG2F1JvO90Y4QCNXo+t0utuEOgXtl0Kfn9zXqSsadiBHgwdFxxQyZQojlD8kxcfBzRiv2Nxf9KYmXUYUxacabgaU+8Bi8nQSzxQ883iAKPXyplV/p6qV+9EWI5Xp1YxugilnvUz67az1nqYsrZKpReaSRvt6rPdMzV0HfCDhnYa8zJzmnn89GXmKhsBJ01XtwcXJqstnnm9rRat4qGBw1SpbnooK597Xx6R2irvGA94DiyiP6V9YPt9ee3QV+Ge8/2V32T3MPk/gjIwAzMwAzMwAzMwAzMwAzMwAzMwAzMwAzMwAzPwPwv8G31Ot4MC8q+5AAAAAElFTkSuQmCC' | base64 -d > "$MEDIA_PNG"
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
  # the core is loaded here: its tools/list must hold the host media tools beside its own
  MEDIA_NAMES="$(curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' --data '{"jsonrpc":"2.0","id":1,"method":"tools/list"}' "$URL" | python3 -c 'import json,sys; print(" ".join(t["name"] for t in json.load(sys.stdin)["result"]["tools"]))')"
  for t in media_list media_read media_ocr core_status; do
    case " $MEDIA_NAMES " in *" $t "*) ;; *) echo "FAIL: tools/list does not hold $t"; exit 1 ;; esac
  done
  echo "PASS: the core-backed tools/list holds media_list, media_read and media_ocr"
  printf '%s' "$MEDIA_ONE" | grep -q '"ok":true.*wk-media-proof\.png' || { echo "FAIL: media_list did not page one picture"; exit 1; }
  MEDIA_NEXT="$(mcp_tool media_list '{"type":"image","album":"wkproof","limit":1,"offset":1}')"
  echo "media_list offset 1 -> $MEDIA_NEXT"
  printf '%s' "$MEDIA_NEXT" | grep -q '"ok":true.*"entries":\[\]' || { echo "FAIL: media_list offset 1 is not an empty page"; exit 1; }
  echo "PASS: media_list pages with limit and offset on API 34"
  # media_ocr on the same photo: the fixture carries the printed text "WK OCR 2027"
  MEDIA_ID="$(printf '%s' "$MEDIA_ONE" | python3 -c 'import json,sys; print(json.load(sys.stdin)["entries"][0]["id"])')"
  # media_read on a valid id: the bounds-only decode must not treat decodeStream's null as "not readable"
  MEDIA_READ="$(mcp_tool media_read "{\"id\":$MEDIA_ID,\"maxPx\":256}")"
  printf '%s' "$MEDIA_READ" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and d["width"]>0 and d["height"]>0 and len(d["base64"])>100, {k:(v if k!="base64" else len(v)) for k,v in d.items()}; print("PASS: media_read returned the photo for a valid MediaStore id", d["width"], "x", d["height"])' || { echo "FAIL: media_read did not return a valid id"; exit 1; }
  MEDIA_OCR="$(mcp_tool media_ocr "{\"id\":$MEDIA_ID,\"lang\":\"latin\"}")"
  echo "media_ocr -> $MEDIA_OCR"
  printf '%s' "$MEDIA_OCR" | python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["ok"] and "OCR" in d["text"].upper() and "2027" in d["text"] and d["source"].startswith("media_store:") and len(d["blocks"])>0 and d["width"]>0 and d["height"]>0, d; print("PASS: media_ocr read the text of a MediaStore photo on device:", repr(d["text"]))' || { echo "FAIL: media_ocr did not read the text in the photo"; exit 1; }
  MEDIA_BATCH="$(mcp_tool media_ocr "{\"ids\":[$MEDIA_ID],\"lang\":\"latin\"}")"
  echo "media_ocr batch -> $MEDIA_BATCH"
  printf '%s' "$MEDIA_BATCH" | python3 -c 'import json,sys; d=json.load(sys.stdin); r=d["results"][0]; assert d["ok"] and d["batch"] and d["count"]==1 and d["succeeded"]==1 and r["ok"] and "2027" in r["text"] and r["id"]>0, d; print("PASS: media_ocr ids batch read the photo")' || { echo "FAIL: media_ocr ids batch failed"; exit 1; }
fi
