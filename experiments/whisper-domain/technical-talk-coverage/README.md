# Technical conference speech pilot (caption agreement only)

Source: Kenneth Hoste, "How to Make Package Managers Scream", FOSDEM January 31, 2026 ([official event](https://archive.fosdem.org/2026/schedule/event/DCAVDC-how_to_make_package_managers_scream/), [creator's matching YouTube presentation](https://www.youtube.com/watch?v=PBlDHlFnzGo), [official conference speaker recording consent](https://archive.fosdem.org/2026/manuals/program/speaker/)). FOSDEM's speaker manual specifies CC BY-SA consent for recordings; the event site's own text is CC BY 4.0. Treat recording under speaker-granted CC BY-SA terms. We did not retrieve any media from YouTube; used only direct conference mirror. No full video downloaded. First 61.2s VTT evidences continuous spoken presentation with no music notation; selected 17.720–61.200 seconds to avoid opening. No independent human listening/music classification or reference correction; not a known music recording, no protected music sought.

Preferred Korean creators 엔지니어TV, 잡식왕, 안될공학 had no verified suitable official speech-download authorization identified. FOSS for All Conference 2026 (2026-11-28), [official announcement](https://forum.fossforall.org/t/foss-for-all-conference-2026/226) provides 29 recordings CC BY 4.0 on YouTube; direct authorized segment source not found; no media downloaded. The English fallback is not those channels and is not a Korean tech creator accuracy test.

## Reproduce using only bounded conference prefix
Install Python 3.12, `pip install faster-whisper==1.2.1 ctranslate2==4.9.5 av==19.1.0 numpy==2.5.5`, FFmpeg 7.1.6. Model files same exact previous #1261 [Systran/faster-whisper-base](https://huggingface.co/Systran/faster-whisper-base) MIT, revision ebe41f70d5b6dfa9166e2c581c45c9c0cfc57b66, four hashes enforced by code.
```sh
mkdir -p assets
python - <<'PY'
import urllib.request,pathlib
url='https://mirrors.dotsrc.org/fosdem/2026/k1105/DCAVDC-how_to_make_package_managers_scream.av1.webm'
req=urllib.request.Request(url,headers={'Range':'bytes=0-4194303','Accept-Encoding':'identity'})
with urllib.request.urlopen(req,timeout=40) as r:
 assert r.status==206 and r.headers['Content-Range']=='bytes 0-4194303/157188312'
 b=r.read(4194305); assert len(b)==4194304
 pathlib.Path('assets/prefix.webm').write_bytes(b)
PY
curl -LfsS 'https://video.fosdem.org/2026/k1105/DCAVDC-how_to_make_package_managers_scream.vtt' -o assets/captions.vtt
ffmpeg -nostdin -hide_banner -loglevel error -i assets/prefix.webm -ss 17.720 -t 43.480 -vn -ac 1 -ar 16000 -c:a pcm_f32le assets/clip.wav
python -m unittest -v
python evaluate.py --model /path/to/pinned/model --output rerun.json
```
Digests must match. Only the licensed speech interval decoded in memory (695680 mono float32 samples); ignored assets never committed. Source 4MiB/157188312 full bytes (~2.67%). Timing scope host CPU int8, 4 threads, same multilingual base forced English, temperature0, beam1/5, VAD off, previous-text conditioning off. VTT text is automatic-looking with evident proper-noun/technical misrecognitions; it is not human-verified. We compare lowercase normalized alphanumeric English tokens (internal apostrophes retained) from exactly 10 wholly included cue intervals (137 words). Word alignment minimizes edits with ties maximizing exact matches, coverage=exact matched caption words/reference count. Caption disagreement=edits/reference count; NOT ground truth WER, CER or true coverage. Independently chosen four technical phrase types appear in official captions and are ordinary terms/title of technical talk; count exact normalized phrase presence, not all term instances or actual independently transcribed recall. No selection after ASR results.

## Results

| method | matched caption words | caption disagreement | phrase types present | decode / RTF |
|---|---:|---:|---:|---:|
| greedy | 129/137 (94.16%) | 11/137 (8.03%) | 4/4 | 2.274s / .052 |
| beam5 | 126/137 (91.97%) | 12/137 (8.76%) | 4/4 | 2.685s / .062 |

Greedy agreed more with this caption file, not necessarily more correct. Mean word probabilities .877/.893 are uncalibrated; beam5 had higher mean despite lower caption agreement. No automatic acceptance, no product validation, no 9x comparison, no Fold5 timing or natural Korean/YouTube speed claim. All raw subtitle/hypothesis text and audio excluded from Git. Report SHA256 49659d28394d0c413f405c645040db023cef56ae842bb11bf9bd68152decb358.
