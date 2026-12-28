# Dictation-next: reproducible host research

Source-only experiments; **not integrated into the shipped microphone or recognition path**. The current official AppBot retains its existing authorized offline endpoint recognizer and truthful progress display. No new model, microphone permission, Gradle task, automatic downloads, audio or transcript persistence, identity recognition, or IME writes are introduced here.

- [Adaptive caption preview and fair multi-stream scheduling](preview/README.md): actual host Tiny outputs, measured inference plus a virtual capture clock, independent final decode. Four already-separated streams are not four speakers separated by the app.
- [Native streaming and annotated room activity model experiments](models/README.md): strong Korean-only cases of the multilingual model, resource and bilingual limits, real-room AMI anonymous activity comparison. Quantization estimates are not measured runtime results.
- [Spatial and instrumental interference experiments](spatial/README.md): two Korean recording pairs improved in synthetic mixtures; four-source weak recovery remains held; actual AMI geometry demonstrates phase collisions and abstention requirements.
- [Volatile asynchronous capture seam](async-capture/README.md): exact SDK capture/route/archive gate host proof, explicit loss/reset and stale final rejection. No real microphone.
- [Dual-window voiced enrollment](spatial/enrollment/README.md): independent native Korean ASR comparison; known voiced introduction and abstention, no product switch.
- [Rank15 band-onset advisory](rank15-onset/README.md): synthetic Korean phrase retrieval with held-out labels, preserved canonical tokens, no human or runtime claims.
- Earlier [Nemotron diarization research](../nemotron-diarization/README.md) and [live progress verification](../../DICTATION-LIVE-PROGRESS-QA.md) remain separate.

Preserve existing confirmed final text. Do not assign a row solely because a speaker becomes louder, or show a second row when its source is uncertain. The source-and-activity prototypes must pass actual Android inference, public annotated overlap and independent speech/whisper/KO-EN accuracy tests, plus physical Fold5 ABI, memory, battery, thermal and backlog tests before activation. Use only explicit public test fixtures and scratch outputs, and never commit audio, model weights or transcripts.
