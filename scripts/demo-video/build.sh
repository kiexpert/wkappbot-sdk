#!/usr/bin/env bash
# Builds the narrated WKAppBot SDK demo video: English speech per scene, a Playwright recording of the live public
# site held to that speech, a terminal scene that replays a REAL harness install run, captions from the recorder's own
# stamps, and one MP4 (burned-in and soft captions) plus its VTT, a JSON summary and a README preview GIF.
#   bash scripts/demo-video/build.sh
# Env: TTS_ENGINE=edge (default, neural voice, needs network, so CI) or silent (local dry run: no voice, scenes are
#      held for an estimate of the speech length); INSTALL_LOG=<file> replays that file instead of running the
#      installer (local dry run only: the installer rewires ~/.claude hooks, so it runs for real on CI runners).
# Needs: node with Playwright, ffmpeg with libx264/libass, a sans font, and edge-tts (pip install edge-tts).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../.." && pwd)"
PUB="$ROOT/docs/public"; GIF="$ROOT/docs/wkappbot-sdk-demo-preview.gif"
ENGINE="${TTS_ENGINE:-edge}"
W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
VOICE=$(node -e "console.log(require('$HERE/scenes.json').voice)")

if [ -n "${INSTALL_LOG:-}" ]; then cp "$INSTALL_LOG" "$W/installer-output.log"
else mkdir -p "$W/home"  # throwaway HOME: the installer sets a global git hooksPath that must not gate this runner's own push
  curl -fsSL https://kiexpert.github.io/wkappbot-kih/webvm/x64/harness/install.sh | HOME="$W/home" sh > "$W/installer-output.log" 2>&1 || true; fi
grep -q 'PASS 6/6' "$W/installer-output.log" || { echo "STATE install did not print PASS 6/6"; tail -20 "$W/installer-output.log"; exit 1; }

n=$(node -e "console.log(require('$HERE/scenes.json').scenes.length)")
echo "{" > "$W/dur.json"
for i in $(seq 0 $((n - 1))); do
  id=$(node -e "console.log(require('$HERE/scenes.json').scenes[$i].id)")
  node -e "process.stdout.write(require('$HERE/scenes.json').scenes[$i].text)" > "$W/$id.txt"
  if [ "$ENGINE" = silent ]; then
    words=$(wc -w < "$W/$id.txt"); secs=$(awk "BEGIN{print $words/2.6}")
    ffmpeg -v error -y -f lavfi -i anullsrc=r=48000:cl=mono -t "$secs" "$W/$id.wav"
  else
    edge-tts --voice "$VOICE" --rate="-4%" --file "$W/$id.txt" --write-media "$W/$id.mp3" >/dev/null
    ffmpeg -v error -y -i "$W/$id.mp3" -af "loudnorm=I=-16:TP=-1.5:LRA=11" -ar 48000 -ac 1 "$W/$id.wav"
  fi
  d=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$W/$id.wav")
  printf '%s"%s": %s\n' "$([ "$i" -gt 0 ] && echo ,)" "$id" "$d" >> "$W/dur.json"
done
echo "}" >> "$W/dur.json"
echo "voice engine: $ENGINE ($VOICE)"

node "$HERE/record.js" "$W" "$W/dur.json" "$W/installer-output.log"
node "$HERE/subs.js" "$W/stamps.json" "$W"

# the voice track: each clip placed at its scene's start
args=(); filt=""; k=0
for id in $(node -e "require('$W/stamps.json').scenes.forEach(s=>console.log(s.id))"); do
  start=$(node -e "console.log(Math.round(require('$W/stamps.json').scenes.find(s=>s.id==='$id').start*1000))")
  args+=(-i "$W/$id.wav"); filt+="[$k:a]aresample=48000,adelay=${start}|${start}[a$k];"; k=$((k + 1))
done
mix=""; for j in $(seq 0 $((k - 1))); do mix+="[a$j]"; done
ffmpeg -v error -y "${args[@]}" -filter_complex "${filt}${mix}amix=inputs=$k:normalize=0[v]" -map "[v]" -ac 1 "$W/voice.wav"

FONT="Noto Sans"; fc-list 2>/dev/null | grep -qi "Noto Sans" || FONT="DejaVu Sans"
ffmpeg -v error -y -i "$W/raw.webm" -i "$W/voice.wav" -i "$W/qa-video.vtt" \
  -vf "subtitles=$W/qa-video.srt:force_style='FontName=$FONT,FontSize=20,Bold=1,Outline=1,Shadow=0,MarginV=28,PrimaryColour=&H00FFFFFF,BackColour=&HA0000000,BorderStyle=4'" \
  -map 0:v -map 1:a -map 2:s -c:v libx264 -preset slow -crf 30 -pix_fmt yuv420p -c:a aac -b:a 64k -c:s mov_text \
  -metadata:s:s:0 language=eng -shortest -movflags +faststart "$PUB/wkappbot-sdk-demo.mp4"
cp "$W/qa-video.vtt" "$PUB/wkappbot-sdk-demo.vtt"
# README preview: the first 24 seconds, 640 px wide, 8 fps, one shared palette
ffmpeg -v error -y -t 24 -i "$PUB/wkappbot-sdk-demo.mp4" -vf "fps=8,scale=640:-1:flags=lanczos,split[a][b];[a]palettegen=max_colors=96[p];[b][p]paletteuse=dither=bayer:bayer_scale=4" "$GIF"
node -e "const s=require('$W/stamps.json');require('fs').writeFileSync('$PUB/wkappbot-sdk-demo.json',JSON.stringify({built:new Date().toISOString(),voice:'$ENGINE',base:s.base,length_s:s.length,page_errors:s.page_errors.length,scenes:s.scenes.map(x=>({id:x.id,start:x.start,end:x.end}))},null,1)+'\n')"
echo "STATE built wkappbot-sdk-demo.mp4 $(du -h "$PUB/wkappbot-sdk-demo.mp4" | cut -f1), $(ffprobe -v error -show_entries format=duration -of csv=p=0 "$PUB/wkappbot-sdk-demo.mp4") s, gif $(du -h "$GIF" | cut -f1)"
