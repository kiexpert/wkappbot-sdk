#!/usr/bin/env python3
"""audio-tokens-v2: on-device speaker fingerprint, syllable rhythm and noise/interference tokens.

Research-only prototype. It measures three lightweight, LLM-free, local-only detectors on
SYNTHETIC Korean speech (eSpeak-NG WASM ``ko`` / ``ko+whisper``, FFmpeg atempo 1..3x, and
synthetic noise), and reports the existing AppBot blocks they must feed:

  * speaker fingerprint  (lightweight MFCC statistic vector, cosine + session centering) ->
    the existing ``LiveSpeakerTurns`` / ``LiveUtteranceSpeakers`` numbering and the
    ``SavedSentenceSpeakers`` link/label lookup (anonymous memory-only ``speaker_id``).
  * syllable rhythm       (a Python port of ``WordBeatBoundaryDetector`` as the baseline, and
    envelope-nucleus / autocorrelation / modulation-spectrum refinements) -> the existing
    ``DictationLiveProgress.estimatedSyllableFrames`` / ``candidateBreaks`` fields and a
    Rank15 multi-rate gallery routing hint.
  * noise / interference token (per-20 ms-frame token: <speech> <silence> <noise_white>
    <noise_pink> <wind> <clip> <impulse> <hum> <unmeasured_crosstalk>) -> a frame mask in front
    of live preview/ASR plus the existing ``WhisperSoundCode.Hint`` review hint, never text.

The script is self-contained: with no arguments it only runs a tiny pure-Python self-test
(so a CI runner without numpy can execute it); the full synthetic experiment needs numpy,
node + espeak-ng WASM helper and ffmpeg:

    python3 audio_tokens_v2.py --run --out results-synthetic.json \
        --node /path/to/node --espeak-helper ../rank15-expansion/espeak_wasm.mjs

All numbers are synthetic-TTS host measurements, not human-speech accuracy, not phone latency.
"""
from __future__ import annotations

import argparse
import json
import math
import os
import random
import statistics
import subprocess
import sys
import time
from pathlib import Path

try:
    import numpy as np
except ImportError:  # no-arg CI self-test path on a runner without numpy
    np = None

HERE = Path(__file__).resolve().parent
SR = 16000
FRAME = 320                 # 20 ms: same frame clock as BoundedOfflineUtterance / WordBeatBoundaryDetector
MFCC_N = 400                # 25 ms
MFCC_HOP = 160              # 10 ms
SEED = 20261228
RATES = ("1", "1.5", "2", "3")
ATEMPO = {"1": "", "1.5": "atempo=1.5", "2": "atempo=2", "3": "atempo=2,atempo=1.5"}
SENTENCES = {
    "A": "오늘 날씨가 참 좋습니다",
    "B": "지금 바로 회의를 시작하겠습니다",
    "C": "안녕하세요 반갑습니다",
    "D": "빠르게 말하는 문장도 정확하게 받아씁니다",
}
# eSpeak-NG voice variants. NOT people: only synthetic timbre/pitch variants, for a proxy panel.
SPEAKERS = ("ko", "ko+m2", "ko+m4", "ko+f1", "ko+f3", "ko+f5")
SPEAKER_CAL = ("ko", "ko+m2", "ko+f1")
SPEAKER_TEST = ("ko+m4", "ko+f3", "ko+f5")
NOISE_KINDS = ("white", "pink", "wind", "hum", "impulse", "silence")
TOKEN_VOCAB = ("speech", "silence", "noise_white", "noise_pink", "wind", "clip", "impulse", "hum")
DISPLAY = {
    "speech": "<speech>", "silence": "<silence>", "noise_white": "<noise:white>",
    "noise_pink": "<noise:pink>", "wind": "<wind>", "clip": "<clip>", "impulse": "<impulse>",
    "hum": "<hum>", "crosstalk": "<crosstalk:unmeasured>",
}


def syll_count(text: str) -> int:
    return sum(1 for ch in text if "\uac00" <= ch <= "\ud7a3")


# ---------------------------------------------------------------------------
# Pure-Python self-test (no numpy) - also the no-argument CI path.
# ---------------------------------------------------------------------------
class WordBeatPort:
    """Line-faithful Python port of WordBeatBoundaryDetector.kt:11-95 (20 ms frames, integer math)."""

    FRAME_SAMPLES = 320
    MIN_PERIOD = 5
    MAX_PERIOD = 23
    DEFAULT_PERIOD = 10
    MIN_DIP = 2
    MIN_WORD_GAP = 4
    MAX_WORD_GAP = 12
    MAX_GAP = 16
    MIN_ACTIVITY = 8

    def __init__(self):
        self.reference_energy = 0
        self.pulse_age = 0
        self.gap_frames = 0
        self.active_frames = 0
        self.have_pulse = False
        self.cue_in_gap = False
        self.syllable_frames = self.DEFAULT_PERIOD
        self.observations = 0

    @property
    def estimated_syllable_frames(self):
        return self.syllable_frames if self.observations > 0 else None

    def observe(self, frame, voiced: bool) -> bool:
        assert len(frame) == self.FRAME_SAMPLES
        energy = sum(abs(v) for v in frame) // self.FRAME_SAMPLES
        if self.have_pulse:
            self.pulse_age = min(self.pulse_age + 1, self.MAX_PERIOD + 1)
        valley = (not voiced) or (self.reference_energy > 0 and energy * 4 <= self.reference_energy)
        if valley:
            self.gap_frames = min(self.gap_frames + 1, self.MAX_GAP)
            threshold = ((self.syllable_frames * 3 + 3) // 4)
            threshold = max(self.MIN_WORD_GAP, min(self.MAX_WORD_GAP, threshold))
            if (not self.cue_in_gap) and self.active_frames >= self.MIN_ACTIVITY and self.gap_frames >= threshold:
                self.cue_in_gap = True
                return True
            if self.gap_frames >= self.MAX_GAP and voiced and energy > 0:
                self.reference_energy = energy
            return False
        if (not self.have_pulse) or self.gap_frames >= self.MIN_DIP:
            if self.have_pulse and (not self.cue_in_gap) and self.MIN_PERIOD <= self.pulse_age <= self.MAX_PERIOD:
                if self.observations == 0:
                    self.syllable_frames = self.pulse_age
                else:
                    self.syllable_frames = (self.syllable_frames * 3 + self.pulse_age + 2) // 4
                self.observations = min(self.observations + 1, 255)
            self.have_pulse = True
            self.pulse_age = 0
        if self.cue_in_gap or self.gap_frames >= self.MAX_GAP:
            self.active_frames = 0
        self.cue_in_gap = False
        self.gap_frames = 0
        self.active_frames = min(self.active_frames + 1, self.MIN_ACTIVITY)
        if self.reference_energy == 0:
            self.reference_energy = energy
        else:
            self.reference_energy = (self.reference_energy * 7 + energy + 4) // 8
        return False

    def reset(self):
        self.__init__()


def _self_test_pure() -> int:
    """No-numpy self-test: port semantics, token vocabulary and field mapping."""
    ok = True
    # WordBeatBoundaryDetector port: a 10-frame (200 ms) pulse train yields period 10 (200 ms).
    wb = WordBeatPort()
    frame = [2000] * 320
    quiet = [0] * 320
    cues = 0
    for i in range(200):
        pulse = (i % 10 == 0)
        voiced = pulse or (i % 10 == 1)
        cues += 1 if wb.observe(frame if voiced else quiet, voiced) else 0
    if wb.estimated_syllable_frames != 10:
        print("FAIL WordBeat port period", wb.estimated_syllable_frames)
        ok = False
    # token vocabulary maps to display strings and never to lexical text
    if DISPLAY["speech"] != "<speech>" or len(TOKEN_VOCAB) != 8:
        ok = False
    # Rate -> Rank15 rate-bucket helper: period 10 frames = 200 ms = 5 syl/s -> nearest bucket 1.5x
    if rate_bucket(50.0 / 10, 4.0) != "1.5":
        print("FAIL rate_bucket")
        ok = False
    if syll_count("오늘 날씨") != 4:
        ok = False
    # Rhythm estimator on a synthetic non-numpy pulse train is skipped here (numpy path).
    print("audio_tokens_v2 self-test PASS" if ok else "audio_tokens_v2 self-test FAIL")
    return 0 if ok else 1


def rate_bucket(rate_sps, base_rate_sps):
    """Rank15 multi-rate gallery bucket for an observed syllable rate (relative to 1x base rate)."""
    if not rate_sps or not base_rate_sps or rate_sps <= 0:
        return None
    rel = rate_sps / base_rate_sps
    # boundaries are geometric means of the measured atempo multipliers 1, 1.5, 2, 3
    if rel < math.sqrt(1 * 1.5):
        return "1"
    if rel < math.sqrt(1.5 * 2):
        return "1.5"
    if rel < math.sqrt(2 * 3):
        return "2"
    return "3"


# ---------------------------------------------------------------------------
# Synthesis (eSpeak-NG WASM via node helper, FFmpeg PCM16/atempo)
# ---------------------------------------------------------------------------
def _run(args, inp=None, timeout=90):
    p = subprocess.run(args, input=inp, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    if p.returncode != 0:
        raise RuntimeError("%s failed rc=%s: %s" % (args[0], p.returncode, p.stderr.decode("utf-8", "replace")[:300]))
    return p.stdout


class Synth:
    def __init__(self, node: str, helper: str, ffmpeg: str = "ffmpeg"):
        self.node = node
        self.helper = helper
        self.ffmpeg = ffmpeg
        self.cache = {}

    def _wav(self, voice: str, text: str) -> bytes:
        return _run([self.node, self.helper, voice, text, "160", "50"])

    def pcm(self, voice: str, text: str, rate: str = "1"):
        key = (voice, text, rate)
        if key in self.cache:
            return self.cache[key]
        wav = self._wav(voice, text)
        pcm = _run([self.ffmpeg, "-nostdin", "-v", "error", "-i", "pipe:0", "-ac", "1", "-ar", str(SR),
                    "-c:a", "pcm_s16le", "-f", "s16le", "pipe:1"], inp=wav)
        if ATEMPO[rate]:
            pcm = _run([self.ffmpeg, "-nostdin", "-v", "error", "-f", "s16le", "-ar", str(SR), "-ac", "1",
                        "-i", "pipe:0", "-af", ATEMPO[rate], "-ar", str(SR), "-ac", "1",
                        "-c:a", "pcm_s16le", "-f", "s16le", "pipe:1"], inp=pcm)
        arr = np.frombuffer(pcm, dtype="<i2").astype(np.int16)
        self.cache[key] = arr
        return arr


# ---------------------------------------------------------------------------
# Synthetic noise (numpy)
# ---------------------------------------------------------------------------
def make_noise(kind: str, n: int, rng):
    if kind == "silence":
        return np.zeros(n)
    if kind == "white":
        return rng.normal(0.0, 1.0, n)
    if kind == "pink":
        w = rng.normal(0.0, 1.0, n)
        f = np.fft.rfft(w)
        freqs = np.fft.rfftfreq(n, 1.0 / SR)
        f[1:] /= np.sqrt(freqs[1:])
        y = np.fft.irfft(f, n=n)
        return y / (np.std(y) + 1e-9)
    if kind == "wind":
        w = rng.normal(0.0, 1.0, n)
        f = np.fft.rfft(w)
        freqs = np.fft.rfftfreq(n, 1.0 / SR)
        f /= (1.0 + (freqs / 350.0) ** 2) * np.sqrt(freqs + 5.0)
        y = np.fft.irfft(f, n=n)
        y /= (np.std(y) + 1e-9)
        t = np.arange(n) / SR
        mod = 1.0 + 0.45 * np.sin(2 * np.pi * 0.8 * t + 0.3) + 0.25 * np.sin(2 * np.pi * 2.3 * t + 1.1)
        y = y * mod
        return y / (np.std(y) + 1e-9)
    if kind == "hum":
        t = np.arange(n) / SR
        y = 0.6 * np.sin(2 * np.pi * 60 * t) + 0.3 * np.sin(2 * np.pi * 120 * t + 0.4) + 0.12 * np.sin(2 * np.pi * 180 * t + 1.3)
        y += 0.02 * rng.normal(0.0, 1.0, n)
        return y / (np.std(y) + 1e-9)
    if kind == "impulse":
        y = np.zeros(n)
        r = rng  # deterministic clicks every ~180-320 ms
        pos = int(0.2 * SR)
        while pos + 80 < n:
            length = 40
            y[pos:pos + length] += 1.0 * np.hanning(length) * r.choice((-1.0, 1.0))
            pos += int(r.uniform(0.16, 0.30) * SR)
        return y
    raise ValueError(kind)


def mix_snr(speech, noise, snr_db: float, rng):
    """Mix noise into speech at an active-speech RMS SNR; returns float mix in [-1,1] and scale."""
    x = speech.astype(np.float64) / 32768.0
    n = noise.astype(np.float64) if noise.dtype != np.float64 else noise
    n = n[:len(x)] if len(n) >= len(x) else np.resize(n, len(x))
    fr = x[: (len(x) // FRAME) * FRAME].reshape(-1, FRAME)
    e = np.sqrt((fr ** 2).mean(axis=1))
    active = e > max(1e-5, 0.1 * e.max())
    sm = np.repeat(active, FRAME)[: len(fr) * FRAME]
    xa = x[: len(fr) * FRAME][sm]
    na = n[: len(fr) * FRAME][sm]
    sp = math.sqrt(float((xa ** 2).mean())) if len(xa) else 1e-6
    no = math.sqrt(float((na ** 2).mean())) if len(na) else 1e-6
    scale = sp / max(no, 1e-9) * (10 ** (-snr_db / 20.0))
    mix = x + scale * n
    peak = float(np.abs(mix).max())
    if peak > 0.95:
        mix = mix * (0.95 / peak)
    return mix, scale


def clip_speech(speech, rng):
    """Hard-clip a loud copy to full scale (16-bit clipping, the <clip> token source)."""
    x = speech.astype(np.float64) / 32768.0
    peak = float(np.abs(x).max()) + 1e-9
    y = np.clip(x / peak * 3.5, -1.0, 1.0)
    return np.round(y * 32767.0).astype(np.int16)


def to_pcm(mix):
    return np.round(np.clip(mix, -1.0, 1.0) * 32767.0).astype(np.int16)


# ---------------------------------------------------------------------------
# Speaker fingerprint (MFCC mean/std + long-term tilt + F0; cosine / session centering)
# ---------------------------------------------------------------------------
_MEL_FB = None
_DCT = None


def _mfcc_tables():
    global _MEL_FB, _DCT
    if _MEL_FB is not None:
        return _MEL_FB, _DCT
    nfft = 512
    f = np.arange(nfft // 2 + 1) * SR / nfft
    mel = lambda h: 2595.0 * np.log10(1.0 + h / 700.0)
    hz = lambda m: 700.0 * (10 ** (m / 2595.0) - 1.0)
    edges = hz(np.linspace(mel(50.0), mel(7600.0), 28))
    fb = np.maximum(0.0, np.minimum((f[None, :] - edges[:-2, None]) / (edges[1:-1] - edges[:-2])[:, None],
                                    (edges[2:, None] - f[None, :]) / (edges[2:] - edges[1:-1])[:, None]))
    dct = np.cos(np.pi / 26 * (np.arange(26)[:, None] + 0.5) * np.arange(1, 13)[None, :]) * math.sqrt(2.0 / 26.0)
    _MEL_FB, _DCT = fb, dct
    return fb, dct


def _frames(x, n, hop):
    if len(x) < n:
        return np.zeros((0, n))
    return np.lib.stride_tricks.sliding_window_view(x, n)[::hop]


def _f0_frame(frame, sr=SR):
    """Normalized autocorrelation peak in 50..500 Hz; None when unvoiced (r < 0.45)."""
    x = frame - frame.mean()
    if not np.any(x):
        return None
    nfft = 1024
    f = np.fft.rfft(x, n=nfft)
    ac = np.fft.irfft(f * np.conj(f), n=nfft)
    if ac[0] <= 0:
        return None
    ac = ac / ac[0]
    lo, hi = sr // 500, sr // 50
    k = int(np.argmax(ac[lo:hi])) + lo
    return sr / k if ac[k] >= 0.45 else None


def speaker_features(pcm, kind="mfcc_tilt"):
    """Return one small vector for the utterance (float list) or None if too short.

    mfcc_meanstd: [mean(c1..c12), std(c1..c12)] L2-normalized (24-d).
    mfcc_cmvn:    utterance-level per-band z-score of log-mel before DCT, then mean/std (24-d).
    mfcc_tilt:    mfcc_meanstd + [tilt_mean, tilt_std, logf0_median, logf0_iqr] z-scored in-session later (28-d).
    """
    fb, dct = _mfcc_tables()
    x = pcm.astype(np.float64) / 32768.0
    if len(x) < MFCC_N + MFCC_HOP:
        return None
    fr = _frames(x, MFCC_N, MFCC_HOP)
    win = np.hanning(MFCC_N)
    spec = np.abs(np.fft.rfft(fr * win, n=512, axis=1)) ** 2 + 1e-12
    rms = np.sqrt((fr ** 2).mean(axis=1) + 1e-12)
    voiced = rms > max(1e-5, 0.10 * rms.max())
    if voiced.sum() < 8:
        return None
    m = np.log(np.maximum(spec @ fb.T, 1e-10))
    if kind == "mfcc_cmvn":
        v = m[voiced]
        m = (m - v.mean(axis=0)) / (v.std(axis=0) + 1e-6)
    c = m[voiced] @ dct  # (T, 12)
    vec = np.concatenate([c.mean(axis=0), c.std(axis=0)])  # 24-d
    if kind in ("mfcc_tilt", "mfcc_tilt_session"):
        # long-term average spectrum tilt (regression of log power on frequency), centroid and F0 stats
        voiced_m = m[voiced]
        freqs = np.arange(spec.shape[1]) * SR / 512.0
        lm = (np.log(spec[voiced]) @ fb.T) if False else None
        p = spec[voiced][:, 1:].mean(axis=0)
        lf = np.log(freqs[1:] + 50.0)
        coef = np.polyfit(lf, np.log(p), 1)
        cs = (spec[voiced] * freqs).sum(axis=1) / (spec[voiced].sum(axis=1) + 1e-12)
        f0s = []
        step = max(1, len(fr) // 60)
        for i in range(0, len(fr), step):
            if voiced[i]:
                v = _f0_frame(fr[i])
                if v is not None:
                    f0s.append(v)
        logf0 = np.log(f0s) if f0s else np.array([np.log(120.0)])
        extra = np.array([coef[0], coef[1], float(np.median(logf0)), float(np.percentile(logf0, 75) - np.percentile(logf0, 25))])
        vec = np.concatenate([vec, extra])
    n = float(np.linalg.norm(vec))
    return (vec / n).tolist() if n > 0 else None


def cosine(a, b):
    d = sum(x * y for x, y in zip(a, b))
    na = math.sqrt(sum(x * x for x in a))
    nb = math.sqrt(sum(y * y for y in b))
    return d / (na * nb) if na > 0 and nb > 0 else float("-inf")


def session_center(vecs):
    """PLDA-lite: subtract the session mean direction, then L2-normalize (keeps cosine scoring)."""
    if not vecs:
        return []
    d = len(vecs[0])
    mean = [statistics.fmean(v[i] for v in vecs) for i in range(d)]
    out = []
    for v in vecs:
        c = [a - b for a, b in zip(v, mean)]
        n = math.sqrt(sum(x * x for x in c)) or 1.0
        out.append([x / n for x in c])
    return out


def roc_metrics(same, diff):
    same = sorted(same)
    diff = sorted(diff)
    if not same or not diff:
        return {"pairs_same": len(same), "pairs_diff": len(diff)}
    # AUC via rank sum
    allv = sorted([(s, 1) for s in same] + [(d, 0) for d in diff])
    rank_sum = 0.0
    i = 0
    while i < len(allv):
        j = i
        while j < len(allv) and allv[j][0] == allv[i][0]:
            j += 1
        avg_rank = (i + 1 + j) / 2.0
        rank_sum += avg_rank * sum(1 for k in range(i, j) if allv[k][1] == 1)
        i = j
    auc = (rank_sum - len(same) * (len(same) + 1) / 2.0) / (len(same) * len(diff))
    # EER: sweep thresholds
    best = None
    for t in sorted(set(allv), key=lambda p: p[0]):
        thr = t[0]
        tar = sum(1 for s in same if s >= thr) / len(same)
        far = sum(1 for d in diff if d >= thr) / len(diff)
        frr = 1.0 - tar
        gap = abs(frr - far)
        if best is None or gap < best[0]:
            best = (gap, thr, tar, far)
    eer = (1.0 - best[2] + best[3]) / 2.0
    return {"pairs_same": len(same), "pairs_diff": len(diff), "auc": round(auc, 4),
            "eer": round(eer, 4), "eer_threshold": round(best[1], 4),
            "mean_same": round(statistics.fmean(same), 4), "mean_diff": round(statistics.fmean(diff), 4)}


class CampplusEmbedder:
    """The app's own speaker embedding path: sherpa-onnx SpeakerEmbeddingExtractor C API
    (dictation-stream/speaker.cpp:53-127, model = DictationCanaryModels.speaker CAM++ 28,281,165 B,
    sha256 53cab20b...574b, 192-d).  Needs the optional ``sherpa-onnx`` python wheel + the model file;
    without them this returns None and the lightweight vector is reported alone."""

    def __init__(self, model_path, sherpa_path=None):
        self.ex = None
        self.dim = 0
        if not model_path or not Path(model_path).is_file():
            return
        if sherpa_path:
            sys.path.insert(0, str(sherpa_path))
        try:
            import sherpa_onnx  # noqa: PLC0415
        except ImportError:
            return
        import hashlib
        if hashlib.sha256(Path(model_path).read_bytes()).hexdigest() != "53cab20ba8f2eb2f6e2d89ecc18e88ef3222169b61b4419cbc13666744a4574b":
            return  # a different model is not the app's speaker model
        cfg = sherpa_onnx.SpeakerEmbeddingExtractorConfig(model=str(model_path), num_threads=1, debug=False, provider="cpu")
        self.ex = sherpa_onnx.SpeakerEmbeddingExtractor(cfg)
        self.dim = int(self.ex.dim)

    def embed(self, pcm):
        if self.ex is None:
            return None
        st = self.ex.create_stream()
        st.accept_waveform(SR, (pcm.astype("float32") / 32768.0).tolist())
        st.input_finished()
        if not self.ex.is_ready(st):
            return None
        return list(map(float, self.ex.compute(st)))


# --- LiveSpeakerTurns port (LiveSpeakerRows.kt:8-61), used to test the lightweight vector in the
#     app's OWN online numbering algorithm (threshold .45, max 6). No new clustering is added. ---
class LiveSpeakerTurnsPort:
    def __init__(self, join_threshold=0.45, max_speakers=6):
        self.join_threshold = join_threshold
        self.max_speakers = max_speakers
        self.sums = []

    @staticmethod
    def _unit(v):
        n = math.sqrt(sum(x * x for x in v))
        return [x / n for x in v] if n > 0 and math.isfinite(n) else None

    def peek(self, emb, threshold=None):
        th = self.join_threshold if threshold is None else threshold
        voice = self._unit(emb)
        if voice is None:
            return None
        best = None
        best_c = float("-inf")
        for i, s in enumerate(self.sums):
            c = cosine(s, voice)
            if c > best_c:
                best_c, best = c, i
        if best is not None and best_c >= th:
            return best + 1
        if len(self.sums) < self.max_speakers:
            return len(self.sums) + 1
        return None

    def assign(self, emb):
        number = self.peek(emb)
        if number is None:
            return None
        voice = self._unit(emb)
        if number - 1 == len(self.sums):
            self.sums.append(list(voice))
        else:
            known = self.sums[number - 1]
            for i in range(len(known)):
                known[i] += voice[i]
        return number


# ---------------------------------------------------------------------------
# Syllable rhythm
# ---------------------------------------------------------------------------
def _energy_vad(pcm):
    """Simple energy VAD proxy for the synthetic panel (app uses Silero VAD)."""
    x = pcm.astype(np.float64) / 32768.0
    n = len(x) // FRAME
    if n == 0:
        return np.zeros(0, dtype=bool), np.zeros(0)
    fr = x[: n * FRAME].reshape(n, FRAME)
    rms_db = 20 * np.log10(np.sqrt((fr ** 2).mean(axis=1)) + 1e-9)
    # The synthetic clips carry no dedicated VAD annotation; use "within 25 dB of the clip peak"
    # as the voiced proxy (the app uses the Silero VAD). Absolute floor keeps digital silence out.
    voiced = rms_db > max(float(rms_db.max()) - 25.0, -55.0)
    return voiced, rms_db


def wordbeat_rate(pcm):
    """Baseline: run the WordBeatBoundaryDetector port exactly as BoundedOfflineUtterance.kt:141-168 does."""
    x = pcm.astype(np.int32)
    n = len(x) // FRAME
    voiced, _ = _energy_vad(pcm)
    wb = WordBeatPort()
    cues = 0
    for i in range(n):
        frame = x[i * FRAME:(i + 1) * FRAME].tolist()
        if wb.observe(frame, bool(voiced[i])):
            cues += 1
    est = wb.estimated_syllable_frames
    rate = (50.0 / est) if est else None
    return {"estimated_syllable_frames": est, "rate_sps": rate, "cues": cues,
            "observations": wb.observations}


def _peaks(env_db, active, min_dist, prominence):
    """Simple peak picker: local maxima of the smoothed envelope with a prominence dip on both sides."""
    n = len(env_db)
    cand = []
    for i in range(1, n - 1):
        if not active[i]:
            continue
        if env_db[i] >= env_db[i - 1] and env_db[i] > env_db[i + 1]:
            cand.append(i)
    # prominence: at least one side dips >= prominence within min_dist*3 frames
    keep = []
    for i in cand:
        lo = max(0, i - min_dist * 3)
        hi = min(n, i + min_dist * 3 + 1)
        left_dip = env_db[i] - env_db[lo:i].min() if i > lo else 0.0
        right_dip = env_db[i] - env_db[i + 1:hi].min() if i + 1 < hi else 0.0
        if left_dip >= prominence and right_dip >= prominence:
            keep.append((i, env_db[i]))
    # enforce min distance greedily by height
    keep.sort(key=lambda p: -p[1])
    chosen = []
    for i, h in keep:
        if all(abs(i - j) >= min_dist for j, _ in chosen):
            chosen.append((i, h))
    chosen.sort()
    return [i for i, _ in chosen]


def rhythm_analyze(pcm, hop_ms=10):
    """Envelope-nucleus / autocorrelation / modulation-spectrum syllable-rate estimator (20 ms+10 ms hop).

    Returns rate (syllables/sec), period in 20 ms frames, component estimates and a validity flag.
    """
    x = pcm.astype(np.float64) / 32768.0
    hop = int(SR * hop_ms / 1000)
    win = int(SR * 0.025)
    if len(x) < win + hop:
        return {"valid": False, "reason": "too_short"}
    env = np.sqrt((_frames(x, win, hop) ** 2).mean(axis=1) + 1e-12)
    env_db = 20 * np.log10(env + 1e-9)
    floor = float(np.percentile(env_db, 10))
    active = env_db > max(floor + 8.0, float(env_db.max()) - 35.0)
    active_sec = float(active.sum()) * hop / SR
    if active_sec < 0.25:
        return {"valid": False, "reason": "no_active", "rate_sps": None}
    # 1) syllable nuclei (de Jong & Wempe 2009: intensity peaks above a median threshold +
    #    a dip on both sides; voicedness is approximated by energy-active)
    min_dist = max(1, int(50 / hop_ms))
    med = float(np.median(env_db[active]))
    strong = active & (env_db > med + 0.3)
    nuclei = _peaks(env_db, strong, min_dist, prominence=1.5)
    rate_nuc = len(nuclei) / active_sec if len(nuclei) >= 2 else None
    # 2) autocorrelation of the (0-1 normalized) envelope on 20 ms frames (4..25 frame lags: 80..500 ms)
    env20 = np.sqrt((x[: (len(x) // FRAME) * FRAME].reshape(-1, FRAME) ** 2).mean(axis=1) + 1e-12)
    e = np.clip(20 * np.log10(env20 + 1e-9), -65, 0)
    vo, _ = _energy_vad(pcm)
    e = np.where(vo, e, float(np.percentile(e[vo], 10) if vo.any() else -65))
    e = e - e.mean()
    ac = np.correlate(e, e, mode="full")[len(e) - 1:]
    ac = ac / (ac[0] + 1e-12) if ac[0] > 0 else ac
    lag_lo, lag_hi = 4, 25
    if len(ac) > lag_hi + 1:
        k = int(np.argmax(ac[lag_lo:lag_hi + 1])) + lag_lo
        ac_peak = float(ac[k])
        # parabolic interpolation around k
        if 0 < k < len(ac) - 1:
            a, b, c = ac[k - 1], ac[k], ac[k + 1]
            den = a - 2 * b + c
            delta = 0.5 * (a - c) / den if abs(den) > 1e-12 else 0.0
        else:
            delta = 0.0
        period_frames_ac = k + delta
        rate_ac = 50.0 / period_frames_ac if ac_peak >= 0.12 else None
    else:
        ac_peak, period_frames_ac, rate_ac = 0.0, None, None
    # 3) modulation spectrum: peak of the 100 Hz RMS envelope FFT in 1..12 Hz (whole clip)
    n = len(env)
    nf = 1 << int(math.ceil(math.log2(max(n, 8))))
    spec = np.abs(np.fft.rfft((env - env.mean()) * np.hanning(n), n=nf)) ** 2
    f = np.fft.rfftfreq(nf, d=hop / SR)
    band = (f >= 1.0) & (f <= 12.0)
    idx = np.where(band)[0]
    if len(idx) >= 3:
        k = int(idx[np.argmax(spec[idx])])
        a, b, c = spec[k - 1], spec[k], spec[k + 1]
        den = a - 2 * b + c
        delta = 0.5 * (a - c) / den if abs(den) > 1e-12 else 0.0
        f_mod = float(f[k] + delta * (f[1] - f[0]))
        rate_mod = f_mod
    else:
        rate_mod = None
    # combined estimate: nuclei when enough nuclei exist, else autocorrelation; abstain on noise
    peakiness = float(np.percentile(env_db[active], 95) - np.percentile(env_db[active], 20))
    if rate_nuc is not None and len(nuclei) >= 3:
        rate = float(rate_nuc)
        method = "nuclei"
    elif rate_ac is not None:
        rate = float(rate_ac)
        method = "autocorr"
    elif rate_nuc is not None:
        rate = float(rate_nuc)
        method = "nuclei_low"
    else:
        rate = None
        method = "abstain"
    # spectral sanity of the active frames: speech is not broadband-flat (pink/white) and is not
    # dominated by <200 Hz (wind/hum). Blocks noise-only false rates.
    a20 = active[: len(env20)]
    low_ratio = sf_mean = None
    if a20.any():
        fr20 = x[: len(env20) * FRAME].reshape(-1, FRAME)[a20]
        sp = np.abs(np.fft.rfft(fr20 * np.hanning(FRAME), n=512, axis=1)) ** 2 + 1e-12
        fq = np.fft.rfftfreq(512, 1.0 / SR)
        low_ratio = float((sp[:, fq < 200].sum(axis=1) / sp.sum(axis=1)).mean())
        bnd = (fq >= 100) & (fq <= 7000)
        sff = np.exp(np.mean(np.log(sp[:, bnd]), axis=1)) / np.mean(sp[:, bnd], axis=1)
        sf_mean = float(np.median(sff))  # median: fricative-heavy windows must not invalidate speech
    spectral_speech_like = (low_ratio is not None and low_ratio < 0.65 and sf_mean is not None and sf_mean < 0.20)
    valid = bool(rate is not None and peakiness >= 4.0 and spectral_speech_like)
    period_frames = (50.0 / rate) if rate else None
    return {"valid": valid, "rate_sps": round(rate, 3) if rate else None,
            "low_ratio": round(low_ratio, 3) if low_ratio is not None else None,
            "sf_mean": round(sf_mean, 4) if sf_mean is not None else None,
            "rate_nuclei": round(rate_nuc, 3) if rate_nuc else None,
            "rate_autocorr": round(rate_ac, 3) if rate_ac else None,
            "rate_modulation": round(rate_mod, 3) if rate_mod else None,
            "method": method, "nuclei": len(nuclei), "active_sec": round(active_sec, 3),
            "period_frames": round(period_frames, 2) if period_frames else None,
            "ac_peak": round(ac_peak, 3), "peakiness_db": round(peakiness, 2)}


def rhythm_change_points(rate_series, hop_s):
    """Flag local rate jumps: compare the trailing 1.5 s window with the preceding 1.5 s window."""
    out = []
    w = max(2, int(round(1.5 / hop_s)))
    for i in range(2 * w, len(rate_series)):
        if any(r is None for r in rate_series[i - w:i + 1]):
            continue
        left = statistics.median(rate_series[i - 2 * w:i - w])
        right = statistics.median(rate_series[i - w:i + 1])
        if left > 0 and right / left >= 1.3:
            out.append({"at_s": round(i * hop_s, 2), "left": round(left, 2), "right": round(right, 2)})
    # collapse adjacent flags into one event
    events = []
    for p in out:
        if events and p["at_s"] - events[-1]["at_s"] <= 0.75:
            events[-1] = p
        else:
            events.append(p)
    return events


# ---------------------------------------------------------------------------
# Noise / interference token
# ---------------------------------------------------------------------------
CLIP_LEVEL = 32000


def _longest_clip_run(frames_i32):
    mask = np.abs(frames_i32) >= CLIP_LEVEL
    runs = np.zeros(mask.shape[0], dtype=np.int32)
    cur = np.zeros(mask.shape[0], dtype=np.int32)
    for j in range(mask.shape[1]):
        cur = np.where(mask[:, j], cur + 1, 0)
        runs = np.maximum(runs, cur)
    return runs


def noise_frame_features(pcm):
    """Per non-overlapping 20 ms frame features (all cheap, LLM-free, local)."""
    x = pcm.astype(np.float64) / 32768.0
    n = len(x) // FRAME
    fr = x[: n * FRAME].reshape(n, FRAME)
    pi = pcm[: n * FRAME].reshape(n, FRAME).astype(np.int32)
    win = np.hanning(FRAME)
    spec = np.abs(np.fft.rfft(fr * win, n=512, axis=1)) ** 2 + 1e-12
    freqs = np.fft.rfftfreq(512, 1.0 / SR)
    tot = spec.sum(axis=1)
    rms = np.sqrt((fr ** 2).mean(axis=1) + 1e-12)
    rms_db = 20 * np.log10(rms + 1e-9)
    zcr = (np.diff(np.signbit(fr).astype(np.int8), axis=1) != 0).sum(axis=1) / float(FRAME - 1)
    band = (freqs >= 100) & (freqs <= 7000)
    sf = np.exp(np.mean(np.log(spec[:, band]), axis=1)) / (np.mean(spec[:, band], axis=1) + 1e-12)
    low = spec[:, freqs < 200].sum(axis=1) / tot
    high = spec[:, freqs > 6000].sum(axis=1) / tot
    peakshare = spec.max(axis=1) / tot
    centroid = (spec * freqs).sum(axis=1) / tot
    crest_db = 20 * np.log10((np.abs(fr).max(axis=1) + 1e-9) / (rms + 1e-9))
    clip_run = _longest_clip_run(pi)
    # burst: share of the frame energy inside its strongest 5 ms (40-sample) window (impulse cue)
    cs = np.cumsum(np.concatenate([np.zeros((n, 1)), fr ** 2], axis=1), axis=1)
    w40 = cs[:, 40:] - cs[:, :-40] if FRAME >= 40 else np.zeros((n, 1))
    burst = w40.max(axis=1) / (cs[:, -1] + 1e-12)
    # low-band line-spectrum crest (hum is a few narrow lines; wind is smooth low-pass noise)
    lowb = (freqs >= 40) & (freqs <= 300)
    lowcrest = spec[:, lowb].max(axis=1) / (spec[:, lowb].mean(axis=1) + 1e-12)
    # harmonicity: normalized autocorrelation peak in 50..500 Hz lags
    F = np.fft.rfft(fr * win, n=1024, axis=1)
    ac = np.fft.irfft(F * np.conj(F), n=1024, axis=1)
    ac = ac / (ac[:, :1] + 1e-12)
    hnr = ac[:, 32:300].max(axis=1)
    # noise floor (causal min statistics, 2 s = 100 frames) and frame SNR
    floor = np.empty(n)
    dq = []
    for i in range(n):
        while dq and rms_db[dq[-1]] >= rms_db[i]:
            dq.pop()
        dq.append(i)
        while dq[0] < i - 100:
            dq.pop(0)
        floor[i] = rms_db[dq[0]]
    snr_db = rms_db - floor
    return {"n": n, "rms_db": rms_db, "zcr": zcr, "sf": sf, "low": low, "high": high,
            "peakshare": peakshare, "centroid": centroid, "crest_db": crest_db,
            "clip_run": clip_run, "hnr": hnr, "floor_db": floor, "snr_db": snr_db,
            "burst": burst, "lowcrest": lowcrest}


def calibrate_token_rules(feats_cal, labels_cal):
    """Learn the few rule thresholds between classes from the calibration panel only
    (midpoints of class quantiles). No test audio is used."""
    cat = {k: np.concatenate([f[k] for f in feats_cal]) for k in
           ("rms_db", "zcr", "sf", "low", "high", "crest_db", "burst", "lowcrest")}
    lab = np.asarray(labels_cal)

    def q(name, cls, p):
        v = cat[name][lab == cls]
        return float(np.percentile(v, p)) if len(v) else 0.0

    def mid(a, b):
        return 0.5 * (a + b)

    def clamp(v, lo, hi):
        return max(lo, min(hi, v))

    return {
        # flat-spectrum classes: pink above the speech flatness tail; white adds the high band
        "pink_sf": clamp(mid(q("sf", "speech", 95), q("sf", "noise_pink", 10)), 0.24, 0.32),
        "white_sf": clamp(mid(q("sf", "speech", 99), q("sf", "noise_white", 10)), 0.44, 0.50),
        "white_high": clamp(mid(q("high", "speech", 95), q("high", "noise_white", 10)), 0.09, 0.16),
        # low-band classes: wind is broad low-pass, hum sits almost entirely below 200 Hz
        "low_wind": clamp(mid(q("low", "speech", 95), q("low", "wind", 10)), 0.55, 0.70),
        "low_hum": clamp(mid(q("low", "hum", 10), q("low", "wind", 95)), 0.97, 0.99),
        "wind_zcr": clamp(mid(q("zcr", "wind", 90), q("zcr", "hum", 10)), 0.02, 0.05),
        # impulse: energy in one 5 ms burst + high crest
        "imp_burst": clamp(mid(q("burst", "speech", 99.5), q("burst", "impulse", 10)), 0.85, 0.99),
        "imp_crest": clamp(mid(q("crest_db", "speech", 95), q("crest_db", "impulse", 10)), 11.5, 13.0),
    }


def token_sequence(pcm, model=None):
    """Map every 20 ms frame to one acoustic token. Physical rules first, then the calibrated tree."""
    feat = noise_frame_features(pcm)
    n = feat["n"]
    labels = []
    m = model or {"pink_sf": 0.25, "white_sf": 0.46, "white_high": 0.13, "low_wind": 0.62,
                  "low_hum": 0.98, "wind_zcr": 0.03, "imp_burst": 0.98, "imp_crest": 13.0}
    for i in range(n):
        if feat["rms_db"][i] < -60.0:
            labels.append("silence")
            continue
        if feat["clip_run"][i] >= 2:
            labels.append("clip")
            continue
        if feat["burst"][i] >= m["imp_burst"] and feat["crest_db"][i] >= m["imp_crest"]:
            labels.append("impulse")
            continue
        if feat["low"][i] >= m["low_hum"]:
            labels.append("hum")
            continue
        if feat["low"][i] >= m["low_wind"] and feat["zcr"][i] < m["wind_zcr"]:
            labels.append("wind")
            continue
        if feat["sf"][i] >= m["white_sf"] and feat["high"][i] >= m["white_high"]:
            labels.append("noise_white")
            continue
        if feat["sf"][i] >= m["pink_sf"]:
            labels.append("noise_pink")
            continue
        labels.append("speech")
    return labels, feat


def sound_code_hint(pcm):
    """Port of WhisperSoundCode.hint() (WhisperSoundCode.kt:30-60) for a noise-clip comparison."""
    N, HOP, BANDS = 512, 160, 16
    x = pcm.astype(np.float64) / 32768.0
    if len(x) < N:
        return "NONE"
    frames = 1 + (len(x) - N) // HOP
    rms = np.array([math.sqrt(float((x[f * HOP:f * HOP + N] ** 2).mean())) for f in range(frames)])
    mx = float(rms.max())
    if mx == 0.0:
        return "SILENT" if not np.any(pcm) else "NONE"
    win = 0.5 - 0.5 * np.cos(2 * np.pi * np.arange(N) / (N - 1))
    active = lowT = highT = flatN = 0
    for f in range(frames):
        if rms[f] < 0.1 * mx or rms[f] == 0.0:
            continue
        e = np.abs(np.fft.rfft(x[f * HOP:f * HOP + N] * win)) ** 2
        hz = np.arange(len(e)) * SR / N
        total = e.sum()
        if total <= 0.0:
            continue
        active += 1
        peak = e.max()
        if peak / total >= 0.45 and e[hz < 180].sum() / total > 0.9:
            lowT += 1
        if peak / total >= 0.45 and e[hz >= 7507].sum() / total > 0.9:
            highT += 1
        lsum = np.log(np.maximum(e / total, 1e-12)).sum()
        if math.exp(lsum / (len(e))) * len(e) >= 0.4:
            flatN += 1
    if active == 0:
        return "NONE"
    if lowT / active >= 0.9:
        return "LOW_TONE"
    if highT / active >= 0.9:
        return "HIGH_TONE"
    if flatN / active >= 0.9:
        return "DIFFUSE"
    if active / frames < 0.25 and flatN / active >= 0.6:
        return "TRANSIENT"
    return "NONE"


def live_window_rms_gate(pcm):
    """Port of LiveWindowAsr.kt's clip-level gate (HEARD=15 of 20 frames >= max(quietest,1.0)*2.0)."""
    x = pcm.astype(np.float64)
    hop = 320
    n = len(x) // hop
    if n == 0:
        return False
    levels = [math.sqrt(float((x[i * hop:(i + 1) * hop] ** 2).mean())) for i in range(n)]
    quietest = min(levels) if levels else 0.0
    thr = max(quietest, 1.0) * 2.0
    recent = levels[-20:]
    return sum(1 for v in recent if v >= thr) >= 15


# ---------------------------------------------------------------------------
# Full synthetic run
# ---------------------------------------------------------------------------
def p75(vals, q):
    if not vals:
        return None
    s = sorted(vals)
    return round(s[min(len(s) - 1, int(q * len(s)))], 3)


def _pair_metrics(vec_by_clip, clips_meta, condition):
    """Pairwise same/different-voice verification scores for one condition (clean/speed/noise)."""
    same, diff = [], []
    ids = [i for i, m in enumerate(clips_meta) if m["condition"] == condition and vec_by_clip.get(i)]
    for a in range(len(ids)):
        for b in range(a + 1, len(ids)):
            i, j = ids[a], ids[b]
            c = cosine(vec_by_clip[i], vec_by_clip[j])
            if clips_meta[i]["speaker"] == clips_meta[j]["speaker"]:
                same.append(c)
            else:
                diff.append(c)
    return same, diff


def _pure_label(kind):
    return ("noise_" + kind) if kind in ("white", "pink") else kind


def run_synthetic(args):
    rng = np.random.RandomState(SEED)
    synth = Synth(args.node, args.espeak_helper, args.ffmpeg)
    out = {
        "schema": "audio-tokens-v2-synthetic-1",
        "scope": "SYNTHETIC_TTS_ONLY: eSpeak-NG WASM ko/ko+whisper, atempo 1..3x, synthetic noise; NOT human speech, NOT phone latency",
        "seed": SEED,
        "env": {"python": sys.version.split()[0], "numpy": np.__version__,
                "node": _run([args.node, "-v"]).decode().strip() if args.node else "node",
                "ffmpeg": _run([args.ffmpeg, "-version"]).decode().splitlines()[0][:80] if args.ffmpeg else "ffmpeg"},
        "sentences": {k: {"text": v, "syllables": syll_count(v)} for k, v in SENTENCES.items()},
        "speakers": list(SPEAKERS), "rates": list(RATES), "noise_kinds": list(NOISE_KINDS),
        "speaker_methods": "mfcc_meanstd, mfcc_cmvn, mfcc_tilt, mfcc_tilt_session and the app's own campplus_192 when --campplus-model is supplied",
    }
    t0 = time.time()

    # ---------------- Speaker fingerprint panel ----------------
    spk_clips = []   # dict(index, speaker, sentence, condition, rate, pcm)
    for si, voice in enumerate(SPEAKERS):
        for sent in ("A", "B"):
            base = synth.pcm(voice, SENTENCES[sent], "1")
            spk_clips.append({"speaker": voice, "sentence": sent, "condition": "clean", "rate": "1", "pcm": base})
            spk_clips.append({"speaker": voice, "sentence": sent, "condition": "speed1.5", "rate": "1.5",
                              "pcm": synth.pcm(voice, SENTENCES[sent], "1.5")})
            # white noise at 10 dB SNR (same noise band for every speaker)
            noise = make_noise("white", len(base), np.random.RandomState(SEED + 1))
            mix, _ = mix_snr(base, noise, 10.0, rng)
            spk_clips.append({"speaker": voice, "sentence": sent, "condition": "noise10dB", "rate": "1",
                              "pcm": to_pcm(mix)})
    # NOTE: eSpeak applies only ONE +modifier, so ko+m2+whisper == ko+f3+whisper (byte-identical
    # whisper voice). Speaker separation in the synthetic "whisper" condition is therefore not
    # measurable here; the real-whisper speaker panel stays an open task (see README limits).
    spk_res = {}
    cam = CampplusEmbedder(args.campplus_model, args.sherpa_path) if getattr(args, "campplus_model", None) else None
    methods = ["mfcc_meanstd", "mfcc_cmvn", "mfcc_tilt", "mfcc_tilt_session"] + (["campplus_192"] if cam and cam.ex else [])
    for kind in methods:
        vecs = {}
        times = []
        for i, c in enumerate(spk_clips):
            t = time.perf_counter()
            v = cam.embed(c["pcm"]) if kind == "campplus_192" else speaker_features(c["pcm"], kind)
            times.append((time.perf_counter() - t) * 1000.0)
            vecs[i] = v
        if kind == "mfcc_tilt_session":
            # per-condition session centering (like a PLDA-lite centering over the current session)
            for cond in sorted({c["condition"] for c in spk_clips}):
                ids = [i for i, c in enumerate(spk_clips) if c["condition"] == cond and vecs[i]]
                centered = session_center([vecs[i] for i in ids])
                for i, v in zip(ids, centered):
                    vecs[i] = v
        conds = {}
        for cond in ("clean", "speed1.5", "noise10dB"):
            same, diff = _pair_metrics(vecs, spk_clips, cond)
            m = roc_metrics(same, diff)
            m["tar@0.45"] = round(sum(1 for s in same if s >= 0.45) / len(same), 4) if same else None
            m["far@0.45"] = round(sum(1 for d in diff if d >= 0.45) / len(diff), 4) if diff else None
            m["tar@0.40"] = round(sum(1 for s in same if s >= 0.40) / len(same), 4) if same else None
            m["far@0.40"] = round(sum(1 for d in diff if d >= 0.40) / len(diff), 4) if diff else None
            conds[cond] = m
        # online numbering with the app's own LiveSpeakerTurns (threshold .45, max 6) on clean clips,
        # interleaved by sentence then speaker (first time each voice speaks sets its number)
        clean_idx = [i for i, c in enumerate(spk_clips) if c["condition"] == "clean"]
        turns = LiveSpeakerTurnsPort(0.45, 6)
        assigned = {}
        for i in clean_idx:  # files were built speaker-major; shuffle order deterministically by clip text order
            assigned[i] = turns.assign(vecs[i])
        # consistency: map number -> majority voice; count mixed numbers (false merges)
        by_num = {}
        for i, num in assigned.items():
            if num is not None:
                by_num.setdefault(num, []).append(spk_clips[i]["speaker"])
        mixed = {str(n): len(set(v)) for n, v in by_num.items() if len(set(v)) > 1}
        num_of = {i: n for i, n in assigned.items() if n is not None}
        voices_numbers = {}
        for i, n in num_of.items():
            voices_numbers.setdefault(spk_clips[i]["speaker"], set()).add(n)
        split_voices = {v: sorted(s) for v, s in voices_numbers.items() if len(s) > 1}
        spk_res[kind] = {
            "by_condition": conds,
            "online_numbering_clean": {
                "speakers_assigned": len(by_num), "max_speakers": 6, "join_threshold": 0.45,
                "mixed_numbers_false_merge": mixed, "voices_with_more_than_one_number_false_split": split_voices,
                "unassigned_clips": sum(1 for i in clean_idx if assigned.get(i) is None),
                "assignment": {str(i): assigned.get(i) for i in clean_idx},
            },
            "feature_ms_per_clip_median": round(statistics.median(times), 2),
            "feature_ms_per_clip_p95": p75(times, 0.95),
            "feature_dim": len(next(v for v in vecs.values() if v)),
        }
    out["speaker"] = {
        "note": "eSpeak voice variants are synthetic timbres, not people; pairwise verification is a proxy diagnostic only.",
        "panel_clips": len(spk_clips),
        "results": spk_res,
    }
    print("speaker done", round(time.time() - t0, 1), "s", flush=True)

    # ---------------- Rhythm panel ----------------
    rhythm_rows = []
    # true rate: syllable count / active duration (energy VAD), same active definition as the detector
    base_rates = []
    for voice in ("ko", "ko+whisper"):
        for sent in ("A", "B", "C", "D"):
            for rate in RATES:
                pcm = synth.pcm(voice, SENTENCES[sent], rate)
                voiced, rms_db = _energy_vad(pcm)
                active_sec = float(voiced.sum()) * FRAME / SR
                truth = syll_count(SENTENCES[sent]) / active_sec if active_sec > 0 else None
                wb = wordbeat_rate(pcm)
                t = time.perf_counter()
                ra = rhythm_analyze(pcm)
                ms = (time.perf_counter() - t) * 1000.0
                t = time.perf_counter()
                wordbeat_rate(pcm)
                wb_ms = (time.perf_counter() - t) * 1000.0
                if voice == "ko" and rate == "1":
                    base_rates.append(truth)
                rhythm_rows.append({
                    "voice": voice, "sentence": sent, "rate": rate, "syllables": syll_count(SENTENCES[sent]),
                    "active_sec": round(active_sec, 3), "true_rate_sps": round(truth, 3),
                    "wordbeat": {**wb, "ms": round(wb_ms, 3)},
                    "improved": {**ra, "ms": round(ms, 3)},
                    "duration_sec": round(len(pcm) / SR, 3),
                })
    base_rate = statistics.median(base_rates) if base_rates else None
    out["rhythm"] = {"base_rate_sps_1x_median": round(base_rate, 3) if base_rate else None, "rows": rhythm_rows}
    # summary by rate/voice
    summary = {}
    for rate in RATES:
        for voice in ("ko", "ko+whisper"):
            rows = [r for r in rhythm_rows if r["rate"] == rate and r["voice"] == voice]
            err_wb = [abs(r["wordbeat"]["rate_sps"] / r["true_rate_sps"] - 1.0) for r in rows
                      if r["wordbeat"]["rate_sps"] and r["true_rate_sps"]]
            err_im = [abs(r["improved"]["rate_sps"] / r["true_rate_sps"] - 1.0) for r in rows
                      if r["improved"]["rate_sps"] and r["true_rate_sps"]]
            row = {
                "n": len(rows),
                "wordbeat_valid": sum(1 for r in rows if r["wordbeat"]["rate_sps"] is not None),
                "wordbeat_MAPE": round(statistics.fmean(err_wb), 3) if err_wb else None,
                "improved_valid": sum(1 for r in rows if r["improved"]["valid"] and r["improved"]["rate_sps"]),
                "improved_MAPE": round(statistics.fmean(err_im), 3) if err_im else None,
                "improved_methods": {m: sum(1 for r in rows if r["improved"]["method"] == m)
                                     for m in sorted({r["improved"]["method"] for r in rows})},
                "wordbeat_bucket_acc": None, "improved_bucket_acc": None,
            }
            if base_rate:
                truth_rates = [r["true_rate_sps"] for r in rows]
                wb_b = sum(1 for r in rows if rate_bucket(r["wordbeat"]["rate_sps"], base_rate) == rate)
                im_b = sum(1 for r in rows if r["improved"].get("valid") and rate_bucket(r["improved"]["rate_sps"], base_rate) == rate)
                row["wordbeat_bucket_acc"] = round(wb_b / len(rows), 3)
                row["improved_bucket_acc"] = round(im_b / len(rows), 3)
            summary[f"{voice}|{rate}x"] = row
    out["rhythm"]["summary"] = summary
    # rhythm abstain on pure noise (FPR) and on silence
    noise_abstain = {}
    for kind in NOISE_KINDS:
        nz = make_noise(kind, 3 * SR, np.random.RandomState(SEED + 7)).astype(np.float64)
        nz = nz / (np.abs(nz).max() + 1e-9) * 0.3
        pcm = to_pcm(nz)
        ra = rhythm_analyze(pcm)
        wb = wordbeat_rate(pcm)
        noise_abstain[kind] = {"improved_valid": ra.get("valid"), "improved_rate": ra.get("rate_sps"),
                               "wordbeat_rate": wb["rate_sps"], "wordbeat_est_frames": wb["estimated_syllable_frames"]}
    out["rhythm"]["noise_only_abstain"] = noise_abstain
    # tempo-change detection: a long stream = 3x sentence at 1x then 3x at 2x (or 4x at 3x).
    # Window 2.0 s, hop 0.25 s; flag when median(next 4 windows) / median(prev 4 windows) >= 1.35.
    def _series(pcm, W=2.0, hop=0.25):
        rates_ = []
        for st in range(0, int((len(pcm) / SR - W) * SR), int(hop * SR)):
            ra = rhythm_analyze(pcm[st:st + int(W * SR)])
            rates_.append(ra["rate_sps"] if ra.get("rate_sps") and ra.get("valid") else None)
        return rates_

    def _changes(rates_, hop=0.25, W=2.0, thresh=1.35):
        ev = []
        for i in range(4, len(rates_) - 4):
            l = [x for x in rates_[i - 4:i] if x]
            r = [x for x in rates_[i:i + 4] if x]
            if len(l) == 4 and len(r) == 4 and statistics.median(r) / statistics.median(l) >= thresh:
                ev.append({"at_s": round(i * hop + W / 2.0, 2), "ratio": round(statistics.median(r) / statistics.median(l), 2)})
        out_ = []
        for e in ev:
            if out_ and e["at_s"] - out_[-1]["at_s"] <= 1.0:
                out_[-1] = e
            else:
                out_.append(e)
        return out_

    change_rows = []
    for sent in ("B", "D"):
        a = synth.pcm("ko", SENTENCES[sent], "1")
        for second, reps in (("2", 3), ("3", 4)):
            b = synth.pcm("ko", SENTENCES[sent], second)
            pcm = np.concatenate([np.tile(a, 3), np.tile(b, reps)])
            splice_s = len(np.tile(a, 3)) / SR
            rates_ = _series(pcm)
            events = _changes(rates_)
            hit = next((e for e in events if abs(e["at_s"] - splice_s) <= 2.0), None)
            change_rows.append({"sentence": sent, "from": "1", "to": second, "splice_s": round(splice_s, 2),
                                "events": events, "first_flag": hit,
                                "detect_latency_s": round(hit["at_s"] - splice_s, 2) if hit else None})
    fa_rows = []
    for sent in ("B", "D"):
        for rate in ("1", "2"):
            a = synth.pcm("ko", SENTENCES[sent], rate)
            rates_ = _series(np.tile(a, 4))
            fa_rows.append({"sentence": sent, "rate": rate, "events": _changes(rates_)})
    out["rhythm"]["change_detection"] = {"splices": change_rows, "constant_rate_controls": fa_rows}
    print("rhythm done", round(time.time() - t0, 1), "s", flush=True)

    # ---------------- Noise token panel ----------------
    # Calibration clips: sentences A/B, calibration voices; test: sentences C/D, held-out voices.
    cal_clips = []   # (condition, kind, pcm, frame_labels or None)
    def add_pure_noise(panel, kinds, seed_off, dur=3.0):
        for j, kind in enumerate(kinds):
            n = int(dur * SR)
            nz = make_noise(kind, n, np.random.RandomState(SEED + seed_off + j))
            nz = nz / (np.abs(nz).max() + 1e-9) * (0.3 if kind != "silence" else 0.0)
            pcm = to_pcm(nz) if kind != "silence" else np.zeros(n, dtype=np.int16)
            panel.append({"condition": "pure_" + kind, "kind": "pure", "noise_kind": kind, "pcm": pcm,
                          "labels": [_pure_label(kind)] * (n // FRAME)})

    for sent in ("A", "B"):
        for voice in SPEAKER_CAL:
            pcm = synth.pcm(voice, SENTENCES[sent], "1")
            add_labels = []
            feat = noise_frame_features(pcm)
            for i in range(feat["n"]):
                add_labels.append("speech" if feat["rms_db"][i] > max(float(feat["rms_db"].max()) - 25.0, -55.0) else "silence")
            cal_clips.append({"condition": "clean_speech", "kind": "speech", "pcm": pcm, "labels": add_labels})
            for snr in (10.0, 0.0):
                for nk in ("white", "pink"):
                    nz = make_noise(nk, len(pcm), np.random.RandomState(SEED + 20 + int(snr)))
                    mix, _ = mix_snr(pcm, nz, snr, rng)
                    mp = to_pcm(mix)
                    # frame truth: speech-dominant if the clean speech frame is active and its
                    # energy >= the scaled noise energy in that frame; noise-dominant otherwise
                    x = pcm.astype(np.float64) / 32768.0
                    sc = (snr, nk)
                    cal_clips.append({"condition": f"mix_{nk}_{int(snr)}dB", "kind": "mix", "pcm": mp,
                                      "clean": pcm, "snr": snr, "noise_kind": nk, "labels": None})
            cal_clips.append({"condition": "clip_speech", "kind": "clip", "pcm": clip_speech(pcm, rng), "labels": None})
        add_pure_noise(cal_clips, NOISE_KINDS, 30)
        # impulse included in NOISE_KINDS

    def frame_truth_labels(clip):
        feat = noise_frame_features(clip["pcm"])
        n = feat["n"]
        if clip["kind"] == "speech":
            return clip["labels"]
        if clip["kind"] == "pure":
            lab = clip["labels"]
            return ["silence" if feat["rms_db"][i] < -60.0 else lab[i] for i in range(min(n, len(lab)))]
        if clip["kind"] == "clip":
            return ["clip" if feat["clip_run"][i] >= 2 else "speech" for i in range(n)]
        # mixed: speech dominant vs noise dominant using the clean speech component in the same frame
        clean = clip["clean"].astype(np.float64) / 32768.0
        mix = clip["pcm"].astype(np.float64) / 32768.0
        m = min(len(clean), len(mix)) // FRAME
        e_s = (clean[: m * FRAME].reshape(m, FRAME) ** 2).mean(axis=1)
        e_n = np.maximum((mix[: m * FRAME].reshape(m, FRAME) ** 2).mean(axis=1) - e_s, 0.0)
        s_active = e_s > max(1e-8, 0.02 * e_s.max())
        lab = []
        for i in range(n):
            if i >= m:
                lab.append("silence")
            elif s_active[i] and e_s[i] >= e_n[i]:
                lab.append("speech")
            elif e_n[i] > 1e-8 and (e_s[i] < max(1e-8, 0.02 * e_s.max()) or e_s[i] < e_n[i]):
                lab.append(_pure_label(clip["noise_kind"]))
            else:
                lab.append("silence")
        return lab

    # calibrate on the calibration panel (labels from construction; no test audio used)
    yc = []
    feats_cal = []
    for clip in cal_clips:
        if clip["kind"] in ("mix", "clip"):
            continue  # mixed SNR is not a label source; <clip> is a physical rule
        lab = frame_truth_labels(clip)
        feat = noise_frame_features(clip["pcm"])
        feats_cal.append(feat)
        yc.extend(lab[:feat["n"]])
    model = calibrate_token_rules(feats_cal, yc)

    # test panel
    test_clips = []
    for sent in ("C", "D"):
        for voice in SPEAKER_TEST:
            pcm = synth.pcm(voice, SENTENCES[sent], "1")
            feat = noise_frame_features(pcm)
            add_labels = ["speech" if feat["rms_db"][i] > max(float(feat["rms_db"].max()) - 25.0, -55.0) else "silence"
                          for i in range(feat["n"])]
            test_clips.append({"condition": "clean_speech", "kind": "speech", "pcm": pcm, "labels": add_labels})
            for snr in (10.0, 0.0):
                for nk in ("white", "pink"):
                    nz = make_noise(nk, len(pcm), np.random.RandomState(SEED + 120 + int(snr)))
                    mix, _ = mix_snr(pcm, nz, snr, rng)
                    test_clips.append({"condition": f"mix_{nk}_{int(snr)}dB", "kind": "mix", "pcm": to_pcm(mix),
                                       "clean": pcm, "snr": snr, "noise_kind": nk, "labels": None})
            test_clips.append({"condition": "clip_speech", "kind": "clip", "pcm": clip_speech(pcm, rng), "labels": None})
        add_pure_noise(test_clips, NOISE_KINDS, 130)

    # evaluate token accuracy per condition; confusion on pure noise; gate metrics on mixes
    cond_acc = {}
    conf = {}
    gate = {}
    lat_ms = []
    hint_vs_token = {}
    rms_gate_vs_token = {}
    for clip in test_clips:
        t = time.perf_counter()
        toks, feat = token_sequence(clip["pcm"], model)
        lat_ms.append((time.perf_counter() - t) * 1000.0)
        truth = frame_truth_labels(clip)
        n = min(len(toks), len(truth))
        correct = sum(1 for i in range(n) if toks[i] == truth[i])
        c = cond_acc.setdefault(clip["condition"], {"frames": 0, "correct": 0, "speech_frames": 0, "speech_kept": 0,
                                                     "noise_frames": 0, "noise_blocked": 0})
        c["frames"] += n
        c["correct"] += correct
        for i in range(n):
            conf.setdefault(truth[i], {}).setdefault(toks[i], 0)
            conf[truth[i]][toks[i]] += 1
            if truth[i] == "speech":
                c["speech_frames"] += 1
                c["speech_kept"] += 1 if toks[i] == "speech" else 0
            elif truth[i] != "silence":
                c["noise_frames"] += 1
                c["noise_blocked"] += 1 if toks[i] != "speech" else 0
        if clip["kind"] == "pure" or clip["kind"] == "mix":
            hint = sound_code_hint(clip["pcm"])
            # same "HEARD of the last 20 frames" shape as LiveWindowAsr.kt's gate, on speech tokens
            token_gate = sum(1 for t in toks[-20:] if t == "speech") >= 15
            hint_vs_token.setdefault(clip["condition"], []).append({"hint": hint, "token_speech_fraction": round(sum(1 for t in toks if t == "speech") / max(1, len(toks)), 3)})
            rms_gate_vs_token.setdefault(clip["condition"], []).append({"rms_gate": bool(live_window_rms_gate(clip["pcm"])), "token_gate": bool(token_gate)})
    for k, c in cond_acc.items():
        c["accuracy"] = round(c["correct"] / c["frames"], 4) if c["frames"] else None
        c["speech_keep_rate"] = round(c["speech_kept"] / c["speech_frames"], 4) if c["speech_frames"] else None
        c["noise_block_rate"] = round(c["noise_blocked"] / c["noise_frames"], 4) if c["noise_frames"] else None
    out["noise_token"] = {
        "token_vocabulary": [DISPLAY[t] for t in TOKEN_VOCAB] + [DISPLAY["crosstalk"]],
        "calibration_frames": int(len(yc)), "thresholds": {"silence_dbfs": -60.0, "clip_run_samples": 2},
        "calibrated_rules": {k: round(float(v), 4) for k, v in model.items()},
        "condition_metrics": cond_acc,
        "confusion_truth_to_token": conf,
        "ms_per_clip_median": round(statistics.median(lat_ms), 2),
        "ms_per_clip_p95": p75(lat_ms, 0.95),
        "ms_per_20ms_frame_median": round(statistics.median(lat_ms) / max(1, statistics.fmean([noise_frame_features(c["pcm"])["n"] for c in test_clips])), 3),
        "sound_code_hint_vs_token": {k: {"n": len(v), "hint_counts": {h: sum(1 for x in v if x["hint"] == h) for h in sorted({x["hint"] for x in v})},
                                         "mean_token_speech_fraction": round(statistics.fmean(x["token_speech_fraction"] for x in v), 3)}
                                     for k, v in hint_vs_token.items()},
        "clip_gate_rms_vs_token": {k: {"n": len(v), "rms_gate_true": sum(1 for x in v if x["rms_gate"]),
                                       "token_gate_true": sum(1 for x in v if x["token_gate"])} for k, v in rms_gate_vs_token.items()},
        "note": "Tokens are acoustic evidence, never words. <crosstalk> needs the stereo separation lane: UNMEASURED.",
    }
    print("noise done", round(time.time() - t0, 1), "s", flush=True)

    out["elapsed_sec"] = round(time.time() - t0, 1)
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--run", action="store_true", help="run the full synthetic experiment (needs numpy/node/ffmpeg)")
    ap.add_argument("--out", type=Path, default=HERE / "results-synthetic.json")
    ap.add_argument("--node", default=os.environ.get("NODE", "node"))
    ap.add_argument("--ffmpeg", default=os.environ.get("FFMPEG", "ffmpeg"))
    ap.add_argument("--espeak-helper", default=os.environ.get("ESPEAK_HELPER", str(HERE.parent / "rank15-expansion" / "espeak_wasm.mjs")))
    ap.add_argument("--campplus-model", default=os.environ.get("CAMPLUS_MODEL", ""),
                    help="optional: the app's CAM++ onnx (sha256 53cab20b...) for a same-panel baseline")
    ap.add_argument("--sherpa-path", default=os.environ.get("SHERPA_PATH", ""), help="optional path holding the sherpa_onnx wheel")
    ap.add_argument("--calibrate-only", action="store_true", help=argparse.SUPPRESS)
    args = ap.parse_args()
    if not args.run:
        sys.exit(_self_test_pure())
    if np is None:
        print("numpy is required for --run", file=sys.stderr)
        sys.exit(2)
    res = run_synthetic(args)
    args.out.write_text(json.dumps(res, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print("wrote", args.out)


if __name__ == "__main__":
    main()
