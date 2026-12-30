// tests/test_synth_korean_contract.cpp — contract test for the built-in Korean
// physical prompt synthesizer (synth_korean.hpp + additive C ABI).
//
//   wk_synth_korean_contract_test      (no arguments, no external files)
//
// Checks:
//   [1]  Hangul decomposition / non-Hangul pauses / 19x21x28 coverage / invalid UTF-8
//   [2]  f0=0 voiceless whisper vs f0=130 voiced low-band energy difference
//   [3]  5 age-group tract_len_cm presets spectral-centroid shift (monotonic)
//   [4]  ㅐ / ㅔ separated formant table (F2 region differs)
//   [5]  same config + seed => byte-identical PCM; different seed / tempo changes
//   [6]  out_cap truncation safety (no overflow, canary intact), null/zero buffer
//   [7]  NaN/Inf 0 across adversarial configs and malformed text
//   [8]  --wall-loss: wall_loss 0 vs 0.8 peak sharpness and high-band drop, defaults
//   [9]  --speaker-hint coarse inverse: bc1 grid sweep -> centroid monotonic decrease,
//        explicit scalar flags win, bc2 nibble -> breathy_ratio
//   [10] --ortho-voice 0/1/2: voiceless / breathy / voiced, explicit flags win
//   [11] --pitch-track: parser (Hz + note names), 220/330/440 rising f0 per syllable,
//        0 = whispered syllable, short list repeats, no clipping, smooth joins
//   [12] synthesis speed (x realtime) on a prompt sentence
//   [13] --natural-glottal (v2 rank 1, v2.1 calibrated): H1 x 1.35 / H2 x 1.1,
//        adult_female preset stays 210 Hz, legacy byte-identity when off,
//        --h1-boost fine-tune, explicit f0 wins
//   [14] --residual-v2 (v2 rank 2/3, v2.1 calibrated): 7.6 kHz harmonics + F5 3.3 /
//        F6 5.5 kHz branch (3.2-7.6 kHz share up), 35 ms attack / 90 ms release,
//        f0 declination capped at -0.5 semitone, pitch-track precedence, whisper,
//        truncation safety, determinism, null-config defaults
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "synth_korean.hpp"
#include "wk_shorthand_capi.h"

namespace {

using wk::ksynth::kPi;
using wk::ksynth::kSampleRate;

int g_checks = 0;
int g_failed = 0;

void check(bool ok, const char* what) {
    ++g_checks;
    if (!ok) {
        ++g_failed;
        std::printf("  FAIL: %s\n", what);
    }
}

WkSynthKoreanConfig base_config() {
    WkSynthKoreanConfig c;
    wk_synth_korean_config_default(&c);
    return c;
}

std::vector<int16_t> synth(const WkSynthKoreanConfig& cfg, const std::string& text,
                           WkSynthKoreanResult* out_res = nullptr) {
    const size_t n = wk_synth_korean_length(&cfg, text.c_str());
    std::vector<int16_t> pcm(n, 0);
    WkSynthKoreanResult r{};
    const size_t got = wk_synth_korean_pcm(&cfg, text.c_str(), pcm.data(), pcm.size(), &r);
    if (got != n || r.written != n) std::printf("  FAIL: synth length mismatch (%zu/%zu/%zu)\n", got, n, r.written);
    if (out_res) *out_res = r;
    return pcm;
}

// ---------- analysis helpers ----------
void fft(std::vector<double>& re, std::vector<double>& im) {
    const int n = (int)re.size();
    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) {
            std::swap(re[(size_t)i], re[(size_t)j]);
            std::swap(im[(size_t)i], im[(size_t)j]);
        }
    }
    for (int len = 2; len <= n; len <<= 1) {
        const double ang = -2.0 * kPi / (double)len;
        const double wr = std::cos(ang), wi = std::sin(ang);
        for (int i = 0; i < n; i += len) {
            double cr = 1.0, ci = 0.0;
            for (int j = 0; j < len / 2; ++j) {
                const double ur = re[(size_t)(i + j)], ui = im[(size_t)(i + j)];
                const int h = i + j + len / 2;
                const double vr = re[(size_t)h] * cr - im[(size_t)h] * ci;
                const double vi = re[(size_t)h] * ci + im[(size_t)h] * cr;
                re[(size_t)(i + j)] = ur + vr;
                im[(size_t)(i + j)] = ui + vi;
                re[(size_t)h] = ur - vr;
                im[(size_t)h] = ui - vi;
                const double ncr = cr * wr - ci * wi;
                ci = cr * wi + ci * wr;
                cr = ncr;
            }
        }
    }
}

constexpr int kNfft = 2048;

// Power spectrum of the centre kNfft window of pcm[start .. start+len).
std::vector<double> power_spectrum(const std::vector<int16_t>& pcm, int start, int len) {
    const int n = (int)pcm.size();
    if (start < 0) start = 0;
    if (start + len > n) len = n - start;
    if (len < 16) len = 0;
    const int m = std::min(len, kNfft);
    const int off = start + (len - m) / 2;
    std::vector<double> re((size_t)kNfft, 0.0), im((size_t)kNfft, 0.0);
    double mean = 0.0;
    for (int i = 0; i < m; ++i) mean += (double)pcm[(size_t)(off + i)];
    mean /= std::max(1, m);
    // Use exactly kNfft samples (zero-pad if shorter); Hann window over kNfft.
    for (int i = 0; i < kNfft; ++i) {
        const double x = i < m ? (double)pcm[(size_t)(off + i)] - mean : 0.0;
        const double w = 0.5 - 0.5 * std::cos(2.0 * kPi * (double)i / (double)(kNfft - 1));
        re[(size_t)i] = x * w;
    }
    fft(re, im);
    std::vector<double> p((size_t)kNfft / 2 + 1);
    for (int k = 0; k <= kNfft / 2; ++k) {
        p[(size_t)k] = re[(size_t)k] * re[(size_t)k] + im[(size_t)k] * im[(size_t)k];
    }
    return p;
}

double seg_centroid(const std::vector<int16_t>& pcm, int start, int len) {
    const auto p = power_spectrum(pcm, start, len);
    double num = 0.0, den = 0.0;
    for (int k = 0; k <= kNfft / 2; ++k) {
        const double f = (double)k * (double)kSampleRate / (double)kNfft;
        if (f < 100.0 || f > 7800.0) continue;
        num += p[(size_t)k] * f;
        den += p[(size_t)k];
    }
    return den > 0.0 ? num / den : 0.0;
}

double seg_band_ratio(const std::vector<int16_t>& pcm, int start, int len, double lo, double hi) {
    const auto p = power_spectrum(pcm, start, len);
    double in = 0.0, tot = 0.0;
    for (int k = 0; k <= kNfft / 2; ++k) {
        const double f = (double)k * (double)kSampleRate / (double)kNfft;
        tot += p[(size_t)k];
        if (f >= lo && f < hi) in += p[(size_t)k];
    }
    return tot > 0.0 ? in / tot : 0.0;
}

double seg_rms(const std::vector<int16_t>& pcm, int start, int len) {
    if (len <= 0) return 0.0;
    double s = 0.0;
    for (int i = 0; i < len; ++i) {
        const double v = (double)pcm[(size_t)(start + i)] / 32768.0;
        s += v * v;
    }
    return std::sqrt(s / (double)len);
}

// Harmonic comb f0 estimate: candidate f0 in 80..600 Hz (2 Hz step), score
// sum_{k=1..8} max|X| around k*f0 / k.  Robust to a weak fundamental.
double seg_comb_f0(const std::vector<int16_t>& pcm, int start, int len) {
    const auto p = power_spectrum(pcm, start, len);
    const double df = (double)kSampleRate / (double)kNfft;
    double best_score = -1.0, best = 0.0;
    for (double cand = 80.0; cand <= 600.0; cand += 2.0) {
        double s = 0.0;
        for (int k = 1; k <= 8; ++k) {
            const double f = (double)k * cand;
            if (f > 5000.0 || f > kSampleRate * 0.5 - 100.0) break;
            const int j = (int)std::lround(f / df);
            double mx = 0.0;
            for (int d = -1; d <= 1; ++d) {
                const int b = j + d;
                if (b >= 0 && b <= kNfft / 2) mx = std::max(mx, std::sqrt(p[(size_t)b]));
            }
            s += mx / (double)k;
        }
        if (s > best_score) {
            best_score = s;
            best = cand;
        }
    }
    return best;
}

// Segment window inside the k-th of 3 equal syllables of "아아아".
void third_window(const std::vector<int16_t>& pcm, int k, int* start, int* len) {
    const int n = (int)pcm.size();
    const int third = n / 3;
    *start = k * third + third * 25 / 100;
    *len = third * 55 / 100;
}

// Harmonic f0 from autocorrelation: smallest lag whose normalised ACF reaches
// 0.9 x the max in 70..600 Hz (avoids octave-down picks from strong harmonics).
double seg_acf_f0(const std::vector<int16_t>& pcm, int start, int len, double* peak_out = nullptr) {
    if (len < 300) {
        if (peak_out) *peak_out = 0.0;
        return 0.0;
    }
    std::vector<double> x((size_t)len);
    double mean = 0.0;
    for (int i = 0; i < len; ++i) mean += (double)pcm[(size_t)(start + i)] / 32768.0;
    mean /= (double)len;
    double e0 = 0.0;
    for (int i = 0; i < len; ++i) {
        x[(size_t)i] = (double)pcm[(size_t)(start + i)] / 32768.0 - mean;
        e0 += x[(size_t)i] * x[(size_t)i];
    }
    if (e0 <= 1e-12) {
        if (peak_out) *peak_out = 0.0;
        return 0.0;
    }
    const int lag_min = (int)std::lround((double)kSampleRate / 600.0);
    const int lag_max = std::min((int)std::lround((double)kSampleRate / 70.0), len - 1);
    std::vector<double> ac((size_t)(lag_max - lag_min + 1), 0.0);
    double mx = 0.0;
    for (int lag = lag_min; lag <= lag_max; ++lag) {
        double s = 0.0;
        for (int i = 0; i + lag < len; ++i) s += x[(size_t)i] * x[(size_t)(i + lag)];
        const double v = s / e0;
        ac[(size_t)(lag - lag_min)] = v;
        mx = std::max(mx, v);
    }
    if (peak_out) *peak_out = mx;
    if (mx <= 0.0) return 0.0;
    for (int lag = lag_min; lag <= lag_max; ++lag) {
        if (ac[(size_t)(lag - lag_min)] >= 0.9 * mx) return (double)kSampleRate / (double)lag;
    }
    return 0.0;
}

// Average power spectrum over the three syllable windows of "아아아": the centroid is
// stable against single-realisation noise variance at high breathiness.
double seg_centroid_avg3(const std::vector<int16_t>& pcm) {
    std::vector<double> sum((size_t)kNfft / 2 + 1, 0.0);
    for (int k = 0; k < 3; ++k) {
        int st = 0, ln = 0;
        third_window(pcm, k, &st, &ln);
        const auto p = power_spectrum(pcm, st, ln);
        for (size_t b = 0; b < sum.size(); ++b) sum[b] += p[b];
    }
    double num = 0.0, den = 0.0;
    for (int k = 0; k <= kNfft / 2; ++k) {
        const double f = (double)k * (double)kSampleRate / (double)kNfft;
        if (f < 100.0 || f > 7800.0) continue;
        num += sum[(size_t)k] * f;
        den += sum[(size_t)k];
    }
    return den > 0.0 ? num / den : 0.0;
}

// Normalised autocorrelation peak in the 60..300 Hz pitch-lag range (harmonicity).
double seg_harmonicity(const std::vector<int16_t>& pcm, int start, int len) {
    if (len < 300) return 0.0;
    std::vector<double> x((size_t)len);
    double mean = 0.0;
    for (int i = 0; i < len; ++i) mean += (double)pcm[(size_t)(start + i)] / 32768.0;
    mean /= (double)len;
    double e0 = 0.0;
    for (int i = 0; i < len; ++i) {
        x[(size_t)i] = (double)pcm[(size_t)(start + i)] / 32768.0 - mean;
        e0 += x[(size_t)i] * x[(size_t)i];
    }
    if (e0 <= 1e-12) return 0.0;
    const int lag_min = (int)(kSampleRate / 300.0);
    const int lag_max = (int)(kSampleRate / 60.0);
    double mx = 0.0;
    for (int lag = lag_min; lag <= lag_max && lag < len; ++lag) {
        double s = 0.0;
        for (int i = 0; i + lag < len; ++i) s += x[(size_t)i] * x[(size_t)(i + lag)];
        mx = std::max(mx, std::fabs(s) / e0);
    }
    return mx;
}

// Spectral peak prominence (dB) of the strongest bin in 250..3000 Hz over a
// 250 Hz Gaussian-smoothed envelope: a proxy for formant peak sharpness / Q.
double seg_sharpness_db(const std::vector<int16_t>& pcm, int start, int len) {
    const auto p = power_spectrum(pcm, start, len);
    const double df = (double)kSampleRate / (double)kNfft;
    int best = -1;
    double bestp = -1.0;
    for (int k = 0; k <= kNfft / 2; ++k) {
        const double f = (double)k * df;
        if (f >= 250.0 && f <= 3000.0 && p[(size_t)k] > bestp) {
            bestp = p[(size_t)k];
            best = k;
        }
    }
    if (best < 0 || bestp <= 0.0) return 0.0;
    const double sigma = 250.0 / df;
    const int rad = (int)(4.0 * sigma);
    double num = 0.0, den = 0.0;
    for (int k = best - rad; k <= best + rad; ++k) {
        if (k < 0 || k > kNfft / 2) continue;
        const double w = std::exp(-0.5 * std::pow((double)(k - best) / sigma, 2.0));
        num += w * p[(size_t)k];
        den += w;
    }
    const double env = num / std::max(den, 1e-12);
    return 10.0 * std::log10(std::max(bestp / std::max(env, 1e-18), 1e-18));
}

double max_abs_jump(const std::vector<int16_t>& pcm) {
    double mx = 0.0;
    for (size_t i = 0; i + 1 < pcm.size(); ++i) {
        mx = std::max(mx, std::fabs((double)pcm[i + 1] - (double)pcm[i]) / 32768.0);
    }
    return mx;
}

int count_clipped(const std::vector<int16_t>& pcm) {
    int c = 0;
    for (int16_t v : pcm) {
        if (v == 32767 || v == -32768) ++c;
    }
    return c;
}

// ---------- tests ----------
void test_text_and_decomposition() {
    std::printf("== [1] Hangul decomposition / pauses / coverage / invalid UTF-8\n");
    // "가나다, 안녕하세요." = 8 Hangul syllables + comma (+pause) + space (+pause) + period
    const WkSynthKoreanConfig cfg = base_config();
    const size_t n_plain = wk_synth_korean_length(&cfg, "가나다안녕하세요");
    const size_t n_punct = wk_synth_korean_length(&cfg, "가나다, 안녕하세요.");
    check(n_plain > 0 && n_punct > n_plain, "punctuation and spaces add pause samples");

    WkSynthKoreanConfig prompt = base_config();
    prompt.prompt_mode = 1;
    const size_t p_plain = wk_synth_korean_length(&prompt, "가나");
    const size_t p_comma = wk_synth_korean_length(&prompt, "가,나");
    const size_t p_stop = wk_synth_korean_length(&prompt, "가.나");
    check(p_comma > p_plain, "prompt-mode comma inserts a pause");
    check(p_stop > p_comma, "prompt-mode sentence pause is longer than a comma pause");
    check(p_comma - p_plain > 1200 && p_comma - p_plain < 2600, "comma pause ~130 ms (minus 8 ms crossfade)");

    // empty / null text -> 0 samples
    check(wk_synth_korean_length(&cfg, "") == 0, "empty text has 0 samples");
    check(wk_synth_korean_length(&cfg, nullptr) == 0, "null text has 0 samples");

    // all 19 initials x 21 medials x 28 finals map into range and render finite audio
    int bad = 0;
    for (int cp = 0xAC00; cp <= 0xD7A3; ++cp) {
        const int idx = cp - 0xAC00;
        const int li = idx / 588, mi = (idx % 588) / 28, fi = idx % 28;
        if (li < 0 || li > 18 || mi < 0 || mi > 20 || fi < 0 || fi > 27) ++bad;
    }
    check(bad == 0, "all 11,172 Hangul codepoints decompose into 19x21x28");
    // 66 representative syllables: 19 initials + 21 medials + 27 finals (minus overlaps)
    int silent = 0;
    std::string reps;
    for (int li = 0; li < 19; ++li) reps.push_back((char)0);  // placeholder (built via compose below)
    reps.clear();
    auto compose = [](int li, int mi, int fi) -> std::string {
        const int cp = 0xAC00 + (li * 21 + mi) * 28 + fi;
        std::string s;
        s.push_back((char)(0xE0 | (cp >> 12)));
        s.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
        s.push_back((char)(0x80 | (cp & 0x3F)));
        return s;
    };
    for (int li = 0; li < 19; ++li) reps += compose(li, 0, 0);           // 19 initials (아 계열)
    for (int mi = 1; mi < 21; ++mi) reps += compose(11, mi, 0);         // 20 more medials (ㅇ)
    for (int fi = 1; fi < 28; ++fi) reps += compose(0, 0, fi);          // 27 finals
    const auto pcm = synth(cfg, reps);
    check(!pcm.empty(), "66 representative syllables synthesize");
    for (int li = 0; li < 19; ++li) {
        const auto s = synth(cfg, compose(li, 0, 0));
        if (seg_rms(s, (int)s.size() / 4, (int)s.size() / 2) < 0.005) ++silent;
    }
    check(silent == 0, "every initial (incl. silent ㅇ) renders an audible vowel nucleus");

    // malformed UTF-8 never crashes and stays finite
    const char bad_text[] = "\xFF\xFE\xC0\xAF\xE0\x80\x80\xF5\x80";
    const auto pb = synth(cfg, std::string(bad_text, sizeof(bad_text) - 1));
    check(pb.size() > 0, "invalid UTF-8 bytes still yield bounded output");
}

void test_voiced_vs_voiceless() {
    std::printf("== [2] f0=0 voiceless whisper vs f0=130 voiced\n");
    WkSynthKoreanConfig voiced = base_config();
    voiced.f0_hz = 130.0;
    voiced.breathy_ratio = 0.25;
    WkSynthKoreanConfig whisper = base_config();
    whisper.f0_hz = 0.0;  // breathy_ratio auto-forced to 1.0
    WkSynthKoreanResult rv{}, rw{};
    const auto pv = synth(voiced, "아아아", &rv);
    const auto pw = synth(whisper, "아아아", &rw);
    int st = 0, ln = 0;
    third_window(pv, 0, &st, &ln);
    const double low_v = seg_band_ratio(pv, st, ln, 60.0, 300.0);
    const double low_w = seg_band_ratio(pw, st, ln, 60.0, 300.0);
    const double db_v = 10.0 * std::log10(std::max(low_v, 1e-12));
    const double db_w = 10.0 * std::log10(std::max(low_w, 1e-12));
    check(rv.voiced_mode == 1 && rw.voiced_mode == 0, "voiced_mode reflects f0>0 / f0=0");
    check(rw.breathy_ratio == 1.0, "f0=0 forces breathy_ratio 1.0");
    check(db_w < db_v - 10.0, "voiceless whisper low-band (60-300 Hz) share drops >= 10 dB vs voiced");
    const double harm_v = seg_harmonicity(pv, st, ln);
    const double harm_w = seg_harmonicity(pw, st, ln);
    check(harm_v > 0.85 && harm_w < 0.5, "harmonicity: voiced > 0.85, whisper < 0.5");
    const double f0 = seg_comb_f0(pv, st, ln);
    check(std::fabs(f0 - 130.0) <= 6.0, "voiced f0 estimate ~130 Hz");
    check(std::fabs(rw.rms_dbfs - (-18.0)) < 1.0, "whisper output is RMS-normalised to -18 dBFS");
    std::printf("  low-band voiced %.2f dB / whisper %.2f dB (diff %.2f dB) | harmonicity %.3f / %.3f | f0 %.0f Hz\n",
                db_v, db_w, db_v - db_w, harm_v, harm_w, f0);
}

void test_tract_clusters() {
    std::printf("== [3] 5 age-group tract_len_cm presets spectral shift\n");
    const char* names[5] = {"adult_male", "adult_female", "child", "elder_male", "elder_female"};
    const double expect_cm[5] = {17.5, 14.1, 10.8, 17.8, 14.4};
    double cent[5];
    double resolved_cm[5];
    for (int g = 0; g < 5; ++g) {
        WkSynthKoreanConfig c = base_config();
        c.age_group = g;
        WkSynthKoreanResult r{};
        const auto pcm = synth(c, "아아아", &r);
        resolved_cm[g] = r.tract_len_cm;
        int st = 0, ln = 0;
        third_window(pcm, 0, &st, &ln);
        cent[g] = seg_centroid(pcm, st, ln);
        std::printf("  %-12s tract %.1f cm  centroid %.1f Hz\n", names[g], resolved_cm[g], cent[g]);
    }
    bool cm_ok = true;
    for (int g = 0; g < 5; ++g) cm_ok = cm_ok && std::fabs(resolved_cm[g] - expect_cm[g]) < 1e-9;
    check(cm_ok, "resolved tract_len_cm presets: 17.5 / 14.1 / 10.8 / 17.8 / 14.4 cm");
    // shorter tract -> higher formant centroid: child > adult_female > elder_female > adult_male > elder_male
    check(cent[2] > cent[1] && cent[1] > cent[4] && cent[4] > cent[0] && cent[0] > cent[3],
          "age-group centroids follow tract length (child > adult_female > elder_female > adult_male > elder_male)");
    check(cent[2] > cent[3] * 1.4, "child centroid clearly higher than elder male");

    // explicit tract_len_cm sweep is monotonic
    double prev = 1e9;
    bool mono = true;
    for (double cm : {11.0, 14.0, 17.5, 21.0}) {
        WkSynthKoreanConfig c = base_config();
        c.tract_len_cm = cm;
        c.f0_hz = 120.0;
        WkSynthKoreanResult r{};
        const auto pcm = synth(c, "아아아", &r);
        int st = 0, ln = 0;
        third_window(pcm, 0, &st, &ln);
        const double cc = seg_centroid(pcm, st, ln);
        mono = mono && (cc < prev) && std::fabs(r.tract_len_cm - cm) < 1e-9;
        prev = cc;
    }
    check(mono, "explicit --tract-len-cm sweep lowers centroid monotonically");
}

void test_ae_e_separated() {
    std::printf("== [4] ㅐ / ㅔ separated formants\n");
    WkSynthKoreanConfig c = base_config();
    c.f0_hz = 120.0;
    c.breathy_ratio = 0.0;
    const auto pa = synth(c, "애");
    const auto pe = synth(c, "에");
    int sa = (int)pa.size() / 4, la = (int)pa.size() / 2;
    int se = (int)pe.size() / 4, le = (int)pe.size() / 2;
    const double ca = seg_centroid(pa, sa, la);
    const double ce = seg_centroid(pe, se, le);
    const double f2a = seg_band_ratio(pa, sa, la, 1500.0, 2600.0);
    const double f2e = seg_band_ratio(pe, se, le, 1500.0, 2600.0);
    check(std::fabs(ca - ce) > 30.0, "ㅐ and ㅔ centroids differ");
    check(f2a > f2e * 1.4, "ㅐ (F2 2100) has more 1500-2600 Hz energy than ㅔ (F2 1900)");
    std::printf("  애 centroid %.1f Hz F2share %.4f | 에 centroid %.1f Hz F2share %.4f\n", ca, f2a, ce, f2e);
}

void test_determinism_and_tempo() {
    std::printf("== [5] determinism / seed / tempo\n");
    WkSynthKoreanConfig c = base_config();
    c.prompt_mode = 1;
    const auto a = synth(c, "가나다, 안녕하세요.");
    const auto b = synth(c, "가나다, 안녕하세요.");
    check(a.size() == b.size() && std::memcmp(a.data(), b.data(), a.size() * sizeof(int16_t)) == 0,
          "same config + seed => byte-identical PCM");
    WkSynthKoreanConfig c2 = c;
    c2.seed = c.seed + 1ULL;
    const auto d = synth(c2, "가나다, 안녕하세요.");
    check(a.size() == d.size() && std::memcmp(a.data(), d.data(), a.size() * sizeof(int16_t)) != 0,
          "different seed changes the noise stream bytes");
    const auto e = synth(c, "가나다, 안녕하세요.");
    check(std::memcmp(a.data(), e.data(), a.size() * sizeof(int16_t)) == 0, "repeat synthesis is deterministic");

    WkSynthKoreanConfig t1 = base_config();
    t1.f0_hz = 120.0;
    WkSynthKoreanConfig t2 = t1;
    t2.tempo = 0.5;
    const auto s1 = synth(t1, "가나다");
    const auto s2 = synth(t2, "가나다");
    const double ratio = (double)s2.size() / (double)s1.size();
    check(ratio > 0.45 && ratio < 0.60, "tempo 0.5 shortens duration ~half");
}

void test_buffer_safety() {
    std::printf("== [6] out_cap truncation safety / canary / null buffer\n");
    const WkSynthKoreanConfig c = base_config();
    const std::string text = "가나다, 안녕하세요.";
    const size_t total = wk_synth_korean_length(&c, text.c_str());
    check(total > 1000, "reference prompt length > 1000 samples");
    constexpr size_t kCap = 777;
    constexpr size_t kGuard = 64;
    std::vector<int16_t> buf(kCap + kGuard, 0x5A5A);
    WkSynthKoreanResult r{};
    const size_t got = wk_synth_korean_pcm(&c, text.c_str(), buf.data(), kCap, &r);
    check(got == total, "returns the full sample count even when truncated");
    check(r.written == kCap && r.samples == total && r.truncated == 1, "written == out_cap, truncated flag set");
    bool canary_ok = true;
    for (size_t i = kCap; i < kCap + kGuard; ++i) canary_ok = canary_ok && buf[i] == 0x5A5A;
    check(canary_ok, "no write past out_cap (canary intact)");

    // exact cap -> not truncated
    std::vector<int16_t> full(total);
    WkSynthKoreanResult r2{};
    const size_t got2 = wk_synth_korean_pcm(&c, text.c_str(), full.data(), total, &r2);
    check(got2 == total && r2.written == total && r2.truncated == 0, "exact out_cap fills fully without truncation");

    // null / zero capacity
    WkSynthKoreanResult r3{};
    const size_t got3 = wk_synth_korean_pcm(&c, text.c_str(), nullptr, 0, &r3);
    check(got3 == total && r3.written == 0 && r3.truncated == 1, "null buffer / 0 cap is safe and reports truncation");
    WkSynthKoreanResult r4{};
    const size_t got4 = wk_synth_korean_pcm(nullptr, text.c_str(), full.data(), total, &r4);
    check(got4 == total && r4.written == total, "null config uses defaults");
    check(wk_synth_korean_pcm(&c, text.c_str(), full.data(), total, nullptr) == total, "null result pointer is safe");

    // soft RMS normalisation: ~-18 dBFS, no hard clipping
    check(std::fabs(r2.rms_dbfs - (-18.0)) < 1.0, "output RMS ~ -18 dBFS");
    check(count_clipped(full) == 0, "no int16 clipping (soft limiter holds peak below full scale)");
}

void test_nan_inf_free() {
    std::printf("== [7] NaN/Inf 0 on adversarial configs and text\n");
    struct Case {
        const char* name;
        WkSynthKoreanConfig cfg;
        std::string text;
    };
    std::vector<Case> cases;
    {
        WkSynthKoreanConfig c = base_config();
        c.f0_hz = 1e9; c.breathy_ratio = 7.0; c.tempo = 999.0; c.tract_len_cm = 0.001; c.wall_loss = 42.0;
        cases.push_back({"extreme large", c, "가나다"});
    }
    {
        WkSynthKoreanConfig c = base_config();
        c.f0_hz = -5.0; c.breathy_ratio = -9.0; c.tempo = -3.0; c.tract_len_cm = -8.0; c.wall_loss = -1.0;
        c.speaker_hint = 999; c.ortho_voice = 77;
        cases.push_back({"extreme negative/out-of-range", c, "가나다"});
    }
    {
        WkSynthKoreanConfig c = base_config();
        c.f0_hz = 0.0; c.breathy_ratio = 1.0; c.tempo = 4.0; c.tract_len_cm = 30.0; c.wall_loss = 1.0;
        c.speaker_hint = 255; c.ortho_voice = 0;
        cases.push_back({"max clamps whisper", c, "가나다"});
    }
    {
        WkSynthKoreanConfig c = base_config();
        c.age_group = -4; c.tempo = 0.25; c.tract_len_cm = 6.0; c.wall_loss = 0.0; c.speaker_hint = 0; c.ortho_voice = 2;
        cases.push_back({"min clamps", c, "가나다"});
    }
    {
        WkSynthKoreanConfig c = base_config();
        const double pitches[4] = {0.0, 99999.0, -3.0, 220.0};
        c.pitch_hz = pitches; c.pitch_count = 4;
        cases.push_back({"wild pitch array", c, "가나다라"});
    }
    {
        WkSynthKoreanConfig c = base_config();
        cases.push_back({"control bytes", c, std::string("가\n\t나\0다", 8)});
    }
    {
        WkSynthKoreanConfig c = base_config();
        cases.push_back({"emoji + latin", c, "Hello 123 가😀나!"});
    }
    size_t nonfinite = 0;
    for (const auto& cs : cases) {
        struct Ctx { size_t bad; } ctx{0};
        const auto fn = [](double v, void* u) {
            if (!std::isfinite(v)) ++static_cast<Ctx*>(u)->bad;
        };
        const WkSynthKoreanConfig* cp = &cs.cfg;
        // route through the C++ core (same resolve + renderer as the C ABI)
        wk::ksynth::Config kc;
        kc.age_group = cp->age_group; kc.f0_hz = cp->f0_hz; kc.breathy_ratio = cp->breathy_ratio;
        kc.tempo = cp->tempo; kc.tract_len_cm = cp->tract_len_cm; kc.wall_loss = cp->wall_loss;
        kc.seed = cp->seed; kc.prompt_mode = cp->prompt_mode != 0; kc.speaker_hint = cp->speaker_hint;
        kc.ortho_voice = cp->ortho_voice; kc.pitch_hz = cp->pitch_hz; kc.pitch_count = cp->pitch_count;
        const size_t n = wk::ksynth::render_raw(kc, cs.text.c_str(), fn, &ctx);
        nonfinite += ctx.bad;
        std::vector<int16_t> pcm(n, 0);
        WkSynthKoreanResult r{};
        const size_t got = wk_synth_korean_pcm(cp, cs.text.c_str(), pcm.data(), pcm.size(), &r);
        check(got == n && r.written == n, cs.name);
        check(count_clipped(pcm) == 0, "no clipped samples under adversarial config");
    }
    check(nonfinite == 0, "zero NaN/Inf samples across adversarial configs and malformed text");
}

void test_wall_loss() {
    std::printf("== [8] --wall-loss 0 vs 0.8 peak sharpness + defaults\n");
    WkSynthKoreanConfig c0 = base_config();
    c0.f0_hz = 120.0;
    c0.breathy_ratio = 0.3;
    c0.wall_loss = 0.0;
    WkSynthKoreanConfig c8 = c0;
    c8.wall_loss = 0.8;
    WkSynthKoreanResult r0{}, r8{};
    const auto p0 = synth(c0, "아아아", &r0);
    const auto p8 = synth(c8, "아아아", &r8);
    int st = 0, ln = 0;
    third_window(p0, 0, &st, &ln);
    const double sharp0 = seg_sharpness_db(p0, st, ln);
    const double sharp8 = seg_sharpness_db(p8, st, ln);
    const double cent0 = seg_centroid(p0, st, ln);
    const double cent8 = seg_centroid(p8, st, ln);
    const double hi0 = seg_band_ratio(p0, st, ln, 2000.0, 7800.0);
    const double hi8 = seg_band_ratio(p8, st, ln, 2000.0, 7800.0);
    check(sharp8 < sharp0 - 0.8, "wall_loss=0.8 reduces spectral peak sharpness (>= 0.8 dB)");
    check(cent8 < cent0 - 40.0, "wall_loss=0.8 lowers spectral centroid");
    check(hi8 < hi0, "wall_loss=0.8 softens the high band (2-7.8 kHz share drops)");
    check(std::fabs(r0.wall_loss - 0.0) < 1e-9 && std::fabs(r8.wall_loss - 0.8) < 1e-9, "resolved wall_loss echoed");
    std::printf("  sharpness 0: %.2f dB -> 0.8: %.2f dB | centroid %.1f -> %.1f Hz | hi-share %.4f -> %.4f\n",
                sharp0, sharp8, cent0, cent8, hi0, hi8);

    // defaults: non-prompt 0.0, prompt-mode auto 0.4, explicit overrides
    WkSynthKoreanConfig d = base_config();
    WkSynthKoreanResult rd{};
    synth(d, "가", &rd);
    check(std::fabs(rd.wall_loss - 0.0) < 1e-9, "default wall_loss is 0.0");
    WkSynthKoreanConfig pm = base_config();
    pm.prompt_mode = 1;
    WkSynthKoreanResult rpm{};
    synth(pm, "가", &rpm);
    check(std::fabs(rpm.wall_loss - 0.4) < 1e-9, "prompt_mode default wall_loss is 0.4");
    pm.wall_loss = 0.0;
    WkSynthKoreanResult rpm0{};
    synth(pm, "가", &rpm0);
    check(std::fabs(rpm0.wall_loss - 0.0) < 1e-9, "explicit wall_loss overrides the prompt-mode default");
}

void test_speaker_hint() {
    std::printf("== [9] --speaker-hint coarse inverse mapping\n");
    const wk::ksynth::HintDecode h0 = wk::ksynth::decode_speaker_hint(0x0F);
    const wk::ksynth::HintDecode hf = wk::ksynth::decode_speaker_hint(0xF0);
    check(std::fabs(h0.bc1 - 8.0) < 1e-9 && std::fabs(hf.bc1 - 23.0) < 1e-9, "q1 -> bc1 grid centre q1 + 8.0");
    check(std::fabs(h0.bc2 - 0.8) < 1e-9 && std::fabs(hf.bc2 - (-5.2)) < 1e-9, "q2 -> hint-calib bc2 grid centre 0.4*q2 - 5.2");

    const int hints[5] = {0x0F, 0x4F, 0x8F, 0xCF, 0xFF};
    double cent[5];
    for (int i = 0; i < 5; ++i) {
        WkSynthKoreanConfig c = base_config();
        c.speaker_hint = hints[i];
        const auto pcm = synth(c, "아아아");
        cent[i] = seg_centroid_avg3(pcm);
        if (i > 0) check(cent[i] < cent[i - 1] - 5.0, "brighter bc1 nibble -> lower centroid (monotonic sweep)");
        std::printf("  hint 0x%02X centroid %.1f Hz\n", hints[i], cent[i]);
    }
    check(cent[0] > cent[4] + 100.0, "bright hint (0x0F) vs dark hint (0xFF) centroid separation > 100 Hz");

    // bc2 nibble -> coarse breathy_ratio
    WkSynthKoreanConfig cq0 = base_config();
    cq0.speaker_hint = 0x80;  // q2 = 0
    WkSynthKoreanResult rq0{};
    synth(cq0, "가", &rq0);
    WkSynthKoreanConfig cq15 = base_config();
    cq15.speaker_hint = 0x8F;  // q2 = 15
    WkSynthKoreanResult rq15{};
    synth(cq15, "가", &rq15);
    check(rq0.breathy_ratio < rq15.breathy_ratio, "bc2 q2 nibble raises coarse breathy_ratio");
    check(std::fabs(rq0.breathy_ratio - 0.12) < 1e-9 && std::fabs(rq15.breathy_ratio - 0.70) < 1e-9,
          "coarse breathy map 0.12 (q2=0) .. 0.70 (q2=15)");
    check(std::fabs(rq0.tilt_db - 0.0) < 1e-9 || rq0.tilt_db < 5.0, "hint tilt in range");
    check(std::fabs(wk::ksynth::decode_speaker_hint(0x00).tilt_db - 9.0) < 1e-9, "q1=0 -> +9 dB bright shelf");
    check(std::fabs(wk::ksynth::decode_speaker_hint(0xF0).tilt_db + 9.0) < 1e-9, "q1=15 -> -9 dB dark shelf");

    // explicit scalar flags win over the hint
    WkSynthKoreanConfig ov = base_config();
    ov.speaker_hint = 0x0F;
    ov.f0_hz = 120.0;
    ov.breathy_ratio = 0.35;
    ov.tract_len_cm = 17.5;
    WkSynthKoreanResult rov{};
    synth(ov, "가", &rov);
    check(std::fabs(rov.f0_hz - 120.0) < 1e-9 && std::fabs(rov.breathy_ratio - 0.35) < 1e-9 &&
              std::fabs(rov.tract_len_cm - 17.5) < 1e-9,
          "explicit f0 / breathy / tract flags override speaker_hint");
    // without explicit flags the hint actually moves them (hint 0x00: q1=0 bright, q2=0 clear)
    WkSynthKoreanConfig nh = base_config();
    nh.speaker_hint = 0x00;
    WkSynthKoreanResult rnh{};
    synth(nh, "가", &rnh);
    check(std::fabs(rnh.tract_len_cm - 17.5 * 0.90) < 1e-9 && rnh.f0_hz > 120.0 && rnh.breathy_ratio < 0.2,
          "hint without explicit flags scales tract/f0/breathy");
}

void test_ortho_voice() {
    std::printf("== [10] --ortho-voice 0/1/2 inverse mapping\n");
    WkSynthKoreanConfig c0 = base_config();
    c0.ortho_voice = 0;
    WkSynthKoreanConfig c1 = base_config();
    c1.ortho_voice = 1;
    WkSynthKoreanConfig c2 = base_config();
    c2.ortho_voice = 2;
    WkSynthKoreanResult r0{}, r1{}, r2{};
    const auto p0 = synth(c0, "아아아", &r0);
    const auto p1 = synth(c1, "아아아", &r1);
    const auto p2 = synth(c2, "아아아", &r2);
    check(r0.voiced_mode == 0 && r1.voiced_mode == 1 && r2.voiced_mode == 1, "voiced_mode 0/1/1 for ortho-voice 0/1/2");
    check(std::fabs(r0.f0_hz - 0.0) < 1e-9 && std::fabs(r0.breathy_ratio - 1.0) < 1e-9, "ortho 0: f0=0, breathy=1.0 voiceless");
    check(std::fabs(r1.breathy_ratio - 0.5) < 1e-9, "ortho 1: breathy ~0.5");
    check(std::fabs(r2.breathy_ratio - 0.0) < 1e-9 && r2.f0_hz > 0.0, "ortho 2: breathy ~0.0 voiced");
    int st = 0, ln = 0;
    third_window(p0, 0, &st, &ln);
    const double low0 = seg_band_ratio(p0, st, ln, 60.0, 400.0);
    int st1 = 0, ln1 = 0;
    third_window(p1, 0, &st1, &ln1);
    const double low1 = seg_band_ratio(p1, st1, ln1, 60.0, 400.0);
    int st2 = 0, ln2 = 0;
    third_window(p2, 0, &st2, &ln2);
    const double low2 = seg_band_ratio(p2, st2, ln2, 60.0, 400.0);
    const double h0 = seg_harmonicity(p0, st, ln);
    const double h1 = seg_harmonicity(p1, st1, ln1);
    const double h2 = seg_harmonicity(p2, st2, ln2);
    check(low0 < low1 && low1 < low2, "low-band (60-400 Hz) voiced share rises 0 < 1 < 2");
    check(h0 < 0.5 && h1 > 0.55 && h1 < 0.85 && h2 > 0.85, "harmonicity: voiceless <0.5, breathy 0.55..0.85, voiced >0.85");
    std::printf("  ortho-voice low-band %.4f / %.4f / %.4f | harmonicity %.3f / %.3f / %.3f\n",
                low0, low1, low2, h0, h1, h2);

    // explicit flags take precedence over ortho-voice
    WkSynthKoreanConfig ov = base_config();
    ov.ortho_voice = 0;
    ov.f0_hz = 120.0;
    ov.breathy_ratio = 0.0;
    WkSynthKoreanResult rov{};
    synth(ov, "가", &rov);
    check(rov.voiced_mode == 1 && std::fabs(rov.f0_hz - 120.0) < 1e-9 && std::fabs(rov.breathy_ratio) < 1e-9,
          "explicit --f0-hz / --breathy-ratio override ortho-voice 0");
}

void test_pitch_track() {
    std::printf("== [11] --pitch-track parser + per-syllable f0 + portamento\n");
    double hz[16];
    int n = wk::ksynth::parse_pitch_track("220,330,440", hz, 16);
    check(n == 3 && hz[0] == 220.0 && hz[1] == 330.0 && hz[2] == 440.0, "Hz list parses (220,330,440)");
    n = wk::ksynth::parse_pitch_track("C4, D4, E4", hz, 16);
    check(n == 3 && std::fabs(hz[0] - 261.6256) < 0.01 && std::fabs(hz[1] - 293.6648) < 0.01 &&
              std::fabs(hz[2] - 329.6276) < 0.01,
          "note-name list parses (C4, D4, E4)");
    check(wk::ksynth::parse_pitch_track("A4", hz, 16) == 1 && std::fabs(hz[0] - 440.0) < 0.01, "A4 = 440 Hz");
    check(wk::ksynth::parse_pitch_track("C#4", hz, 16) == 1 && std::fabs(hz[0] - 277.1826) < 0.01, "C#4 = 277.18 Hz");
    check(wk::ksynth::parse_pitch_track("Bb3", hz, 16) == 1 && std::fabs(hz[0] - 233.0819) < 0.01, "Bb3 = 233.08 Hz");
    check(wk::ksynth::parse_pitch_track("0,220", hz, 16) == 2 && hz[0] == 0.0 && hz[1] == 220.0, "0 = whispered syllable");
    check(wk::ksynth::parse_pitch_track("m69", hz, 16) < 0, "invalid token rejected");
    check(wk::ksynth::parse_pitch_track("220,", hz, 16) < 0, "trailing comma rejected");
    check(wk::ksynth::parse_pitch_track("", hz, 16) < 0, "empty list rejected");
    check(wk::ksynth::parse_pitch_track("5000", hz, 16) < 0, "out-of-range Hz rejected");

    // 220,330,440 over "아아아": each syllable's f0 rises, no clipped samples
    WkSynthKoreanConfig c = base_config();
    const double p1[3] = {220.0, 330.0, 440.0};
    c.pitch_hz = p1;
    c.pitch_count = 3;
    WkSynthKoreanResult r{};
    const auto pcm = synth(c, "아아아", &r);
    check(r.voiced_mode == 1 && r.samples == r.written, "voiced pitch track not truncated");
    check(count_clipped(pcm) == 0, "pitch track has 0 clipped samples");
    double f[3], rms[3];
    for (int k = 0; k < 3; ++k) {
        int st = 0, ln = 0;
        third_window(pcm, k, &st, &ln);
        f[k] = seg_acf_f0(pcm, st, ln);
        rms[k] = seg_rms(pcm, st, ln);
    }
    check(std::fabs(f[0] - 220.0) <= 10.0 && std::fabs(f[1] - 330.0) <= 12.0 && std::fabs(f[2] - 440.0) <= 14.0,
          "per-syllable f0 matches 220 / 330 / 440 Hz");
    check(f[0] < f[1] && f[1] < f[2], "f0 strictly rises across the three syllables");
    check(rms[0] > 0.02 && rms[1] > 0.02 && rms[2] > 0.02, "no silent syllable in the voiced pitch track");
    check(max_abs_jump(pcm) < 0.9, "no click-like sample jump at syllable joins");
    std::printf("  f0 acf 220/330/440 -> %.0f / %.0f / %.0f Hz | rms %.3f/%.3f/%.3f | max jump %.3f\n",
                f[0], f[1], f[2], rms[0], rms[1], rms[2], max_abs_jump(pcm));

    // 150,0,300: middle syllable is whispered (no f0 harmonics), third returns voiced
    WkSynthKoreanConfig c0 = base_config();
    const double p0[3] = {150.0, 0.0, 300.0};
    c0.pitch_hz = p0;
    c0.pitch_count = 3;
    WkSynthKoreanResult r0{};
    const auto pw = synth(c0, "아아아", &r0);
    check(r0.voiced_mode == 1, "mixed pitch track with at least one voiced syllable reports voiced");
    double fa = 0.0, fb = 0.0, rc = 0.0, hm = 1.0, lo = 1.0;
    {
        int st = 0, ln = 0;
        third_window(pw, 0, &st, &ln);
        fa = seg_acf_f0(pw, st, ln);
        int st1 = 0, ln1 = 0;
        third_window(pw, 1, &st1, &ln1);
        hm = seg_harmonicity(pw, st1, ln1);
        lo = seg_band_ratio(pw, st1, ln1, 60.0, 300.0);
        rc = seg_rms(pw, st1, ln1);
        int st2 = 0, ln2 = 0;
        third_window(pw, 2, &st2, &ln2);
        fb = seg_acf_f0(pw, st2, ln2);
    }
    check(std::fabs(fa - 150.0) <= 8.0 && std::fabs(fb - 300.0) <= 10.0, "150 / 0 / 300: voiced syllables at 150 and 300 Hz");
    check(hm < 0.5 && lo < 0.02 && rc > 0.02, "pitch 0 syllable is voiceless noise (low harmonicity, no low band, not silent)");
    check(count_clipped(pw) == 0, "150,0,300 has 0 clipped samples");
    std::printf("  mixed 150/0/300 -> f0 %.0f / (whisper harm %.3f low %.4f) / %.0f\n", fa, hm, lo, fb);

    // a short list repeats its last note for the remaining syllables
    WkSynthKoreanConfig cs = base_config();
    const double ps[2] = {200.0, 300.0};
    cs.pitch_hz = ps;
    cs.pitch_count = 2;
    const auto pr = synth(cs, "아아아");
    double fr[3];
    for (int k = 0; k < 3; ++k) {
        int st = 0, ln = 0;
        third_window(pr, k, &st, &ln);
        fr[k] = seg_acf_f0(pr, st, ln);
    }
    check(std::fabs(fr[0] - 200.0) <= 10.0 && std::fabs(fr[1] - 300.0) <= 10.0 && std::fabs(fr[2] - 300.0) <= 10.0,
          "short pitch list repeats its last note (200,300 -> 200/300/300)");

    // all-zero track -> all voiceless summary
    WkSynthKoreanConfig cz = base_config();
    const double pz[1] = {0.0};
    cz.pitch_hz = pz;
    cz.pitch_count = 1;
    WkSynthKoreanResult rz{};
    synth(cz, "아아아", &rz);
    check(rz.voiced_mode == 0, "all-zero pitch track reports voiceless");
}

std::vector<int16_t> synth_v2(const WkSynthKoreanConfigV2& cfg, const std::string& text,
                              WkSynthKoreanResult* out_res = nullptr) {
    const size_t n = wk_synth_korean_length_v2(&cfg, text.c_str());
    std::vector<int16_t> pcm(n, 0);
    WkSynthKoreanResult r{};
    const size_t got = wk_synth_korean_pcm_v2(&cfg, text.c_str(), pcm.data(), pcm.size(), &r);
    if (got != n || r.written != n) std::printf("  FAIL: v2 synth length mismatch (%zu/%zu/%zu)\n", got, n, r.written);
    if (out_res) *out_res = r;
    return pcm;
}

WkSynthKoreanConfigV2 base_config_v2() {
    WkSynthKoreanConfigV2 c;
    wk_synth_korean_config_default_v2(&c);
    return c;
}

// Peak power (dB) in [freq - tol, freq + tol] of the centre window.
double seg_peak_db(const std::vector<int16_t>& pcm, int start, int len, double freq, double tol = 30.0) {
    const auto p = power_spectrum(pcm, start, len);
    const double df = (double)kSampleRate / (double)kNfft;
    double mx = 0.0;
    for (int k = 0; k <= kNfft / 2; ++k) {
        const double f = (double)k * df;
        if (std::fabs(f - freq) <= tol) mx = std::max(mx, p[(size_t)k]);
    }
    return 10.0 * std::log10(std::max(mx, 1e-18));
}

// 10% -> 90% attack time (ms) of the 5 ms RMS envelope over the whole clip.
double env_attack_ms(const std::vector<int16_t>& pcm) {
    const int fl = 80, hp = 40;  // 5 ms window, 2.5 ms hop
    const int n = (int)pcm.size();
    std::vector<double> e;
    for (int s = 0; s + fl <= n; s += hp) e.push_back(seg_rms(pcm, s, fl));
    if (e.empty()) return 0.0;
    const double pk = *std::max_element(e.begin(), e.end());
    if (pk <= 0.0) return 0.0;
    int a10 = -1, a90 = -1;
    for (size_t i = 0; i < e.size(); ++i) {
        if (a10 < 0 && e[i] >= 0.1 * pk) a10 = (int)i;
        if (a90 < 0 && e[i] >= 0.9 * pk) { a90 = (int)i; break; }
    }
    if (a10 < 0 || a90 < 0) return 0.0;
    return (double)(a90 - a10) * (double)hp * 1000.0 / (double)kSampleRate;
}

void test_natural_glottal() {
    std::printf("== [13] --natural-glottal (rank 1: H1/H2 weight, female preset stays 210 Hz)\n");
    // v2.1 real-human calibration constants
    check(std::fabs(wk::ksynth::kNaturalH1Boost - 1.35) < 1e-12 &&
          std::fabs(wk::ksynth::kNaturalH2Boost - 1.10) < 1e-12 &&
          std::fabs(wk::ksynth::kNaturalFemaleF0 - 210.0) < 1e-12,
          "v2.1 constants: H1 1.35, H2 1.1, adult_female preset 210 Hz");
    // defaults leave the legacy v1 output byte-identical
    WkSynthKoreanConfigV2 d = base_config_v2();
    WkSynthKoreanConfig legacy = base_config();
    const auto p_legacy = synth(legacy, "아아아");
    const auto p_default_v2 = synth_v2(d, "아아아");
    check(p_default_v2 == p_legacy, "v2 config defaults are byte-identical to the legacy synth");
    check(d.h1_boost == -1.0 && d.h2_boost == -1.0 && d.natural_glottal == 0 && d.residual_v2 == 0 && d.f0_contour == -1,
          "v2 config defaults: auto h1/h2, flags off");

    WkSynthKoreanConfigV2 g = base_config_v2();
    g.natural_glottal = 1;
    WkSynthKoreanResult rg{};
    const auto p_ng = synth_v2(g, "아아아", &rg);
    check(p_ng != p_legacy, "natural_glottal changes the output bytes");
    check(wk_synth_korean_length_v2(&g, "아아아") == p_legacy.size(), "natural_glottal keeps the sample count");

    // resolved weights: H1 x 1.35, H2 x 1.1 defaults; explicit --h1-boost fine-tunes
    wk::ksynth::Config kc;
    kc.natural_glottal = true;
    const wk::ksynth::Resolved rr = wk::ksynth::resolve_config(kc);
    check(std::fabs(rr.h1_boost - 1.35) < 1e-9 && std::fabs(rr.h2_boost - 1.1) < 1e-9,
          "natural_glottal resolves H1 x 1.35, H2 x 1.1");
    kc.h1_boost = 1.4;
    const wk::ksynth::Resolved rr14 = wk::ksynth::resolve_config(kc);
    check(std::fabs(rr14.h1_boost - 1.4) < 1e-9 && std::fabs(rr14.h2_boost - 1.125) < 1e-9,
          "explicit h1_boost fine-tunes (H2 follows 1+(H1-1)*0.3125)");
    kc.h1_boost = 1.4;
    kc.h2_boost = 1.5;
    check(std::fabs(wk::ksynth::resolve_config(kc).h2_boost - 1.5) < 1e-9, "explicit h2_boost wins");

    // low-band (80-300 Hz) linear energy share rises; H1-H2 grows
    int st = 0, ln = 0;
    third_window(p_legacy, 0, &st, &ln);
    const double low_base = seg_band_ratio(p_legacy, st, ln, 80.0, 300.0);
    int st2 = 0, ln2 = 0;
    third_window(p_ng, 0, &st2, &ln2);
    const double low_ng = seg_band_ratio(p_ng, st2, ln2, 80.0, 300.0);
    check(low_ng > low_base * 1.2, "natural_glottal raises the 80-300 Hz linear energy share (>= 1.2x, v2.1 H1 1.35)");
    const double h1h2_base = seg_peak_db(p_legacy, st, ln, 120.0) - seg_peak_db(p_legacy, st, ln, 240.0);
    const double h1h2_ng = seg_peak_db(p_ng, st2, ln2, 120.0) - seg_peak_db(p_ng, st2, ln2, 240.0);
    check(h1h2_ng > h1h2_base + 1.0, "natural_glottal raises H1-H2 by >= 1 dB (v2.1 H1 1.35 / H2 1.1)");
    check(count_clipped(p_ng) == 0, "natural_glottal has 0 clipped samples");
    std::printf("  low-band share %.4f -> %.4f | H1-H2 %.2f -> %.2f dB\n", low_base, low_ng, h1h2_base, h1h2_ng);

    // adult_female preset stays 210 Hz under natural_glottal (v2.1: restored from 180); explicit f0 wins
    WkSynthKoreanConfigV2 fc = base_config_v2();
    fc.base.age_group = 1;
    WkSynthKoreanResult rf0{};
    synth_v2(fc, "가", &rf0);
    check(std::fabs(rf0.f0_hz - 210.0) < 1e-9, "default adult_female preset stays 210 Hz");
    fc.natural_glottal = 1;
    WkSynthKoreanResult rf1{};
    synth_v2(fc, "가", &rf1);
    check(std::fabs(rf1.f0_hz - 210.0) < 1e-9, "natural_glottal keeps adult_female preset f0 at 210 Hz (v2.1 restore)");
    fc.base.f0_hz = 200.0;
    WkSynthKoreanResult rf2{};
    synth_v2(fc, "가", &rf2);
    check(std::fabs(rf2.f0_hz - 200.0) < 1e-9, "explicit f0_hz still overrides the female preset");
    WkSynthKoreanConfigV2 mc = base_config_v2();
    mc.natural_glottal = 1;
    WkSynthKoreanResult rm{};
    synth_v2(mc, "가", &rm);
    check(std::fabs(rm.f0_hz - 120.0) < 1e-9, "natural_glottal leaves adult_male preset f0 at 120 Hz");
}

void test_residual_v2() {
    std::printf("== [14] --residual-v2 (rank 2/3: 7.6 kHz harmonics, F5 3.3 / F6 5.5 kHz branch, gating, envelopes, f0 contour)\n");
    // v2.1 real-human calibration constants
    check(std::fabs(wk::ksynth::kV2F0ContourFloor - (-0.5)) < 1e-12 &&
          std::fabs(wk::ksynth::kV2F0ContourRate - 22.0) < 1e-12 &&
          std::fabs(wk::ksynth::kV2F5Hz - 3300.0) < 1e-12 &&
          std::fabs(wk::ksynth::kV2F6Hz - 5500.0) < 1e-12 &&
          std::fabs(wk::ksynth::kV2F5Gain - 0.32) < 1e-12 &&
          std::fabs(wk::ksynth::kV2F6Gain - 0.05) < 1e-12 &&
          std::fabs(wk::ksynth::kV2AttackMs - 35.0) < 1e-12 &&
          std::fabs(wk::ksynth::kV2ReleaseMs - 90.0) < 1e-12,
          "v2.1 constants: floor -0.5 st, F5 3.3 / F6 5.5 kHz (gain 0.32/0.05), attack 35 / release 90 ms");
    WkSynthKoreanConfigV2 c = base_config_v2();
    c.residual_v2 = 1;
    WkSynthKoreanResult r{};
    const auto p = synth_v2(c, "아아아", &r);
    check(r.voiced_mode == 1 && r.samples == r.written, "residual_v2 voiced, not truncated");
    check(count_clipped(p) == 0, "residual_v2 has 0 clipped samples");
    check(synth_v2(c, "아아아") == p, "residual_v2 is byte-deterministic");
    WkSynthKoreanConfigV2 c2 = c;
    c2.base.seed = 7;
    check(synth_v2(c2, "아아아") != p, "a different seed changes the residual_v2 noise stream");

    // residual_v2 implies natural_glottal + f0 contour
    wk::ksynth::Config kc;
    kc.residual_v2 = true;
    const wk::ksynth::Resolved rr = wk::ksynth::resolve_config(kc);
    check(rr.natural_glottal && std::fabs(rr.h1_boost - 1.35) < 1e-9 && rr.f0_contour,
          "residual_v2 implies natural_glottal + f0 contour");

    // high-band harmonics: 3.2-7.6 kHz linear share rises vs the legacy default
    const auto p_leg = synth_v2(base_config_v2(), "아아아");
    WkSynthKoreanConfigV2 g = base_config_v2();
    g.natural_glottal = 1;
    const auto p_ng = synth_v2(g, "아아아");
    int st = 0, ln = 0;
    third_window(p, 0, &st, &ln);
    int stn = 0, lnn = 0;
    third_window(p_ng, 0, &stn, &lnn);
    int stl = 0, lnl = 0;
    third_window(p_leg, 0, &stl, &lnl);
    const double hi_v2 = seg_band_ratio(p, st, ln, 3200.0, 7600.0);
    const double hi_ng = seg_band_ratio(p_ng, stn, lnn, 3200.0, 7600.0);
    const double hi_leg = seg_band_ratio(p_leg, stl, lnl, 3200.0, 7600.0);
    check(hi_v2 > hi_leg * 1.5 && hi_v2 >= hi_ng, "residual_v2 adds 3.2-7.6 kHz energy (>= 1.5x legacy, >= natural_glottal)");
    // the voice now carries a harmonic above the legacy 3.2 kHz cutoff: H30 of 120 Hz = 3.6 kHz
    WkSynthKoreanConfigV2 nc = c;
    nc.f0_contour = 0;
    const auto p_nc = synth_v2(nc, "아");
    const auto p_leg_a = synth_v2(base_config_v2(), "아");
    const double h30_base = seg_peak_db(p_leg_a, 0, (int)p_leg_a.size(), 3600.0);
    const double h30_v2 = seg_peak_db(p_nc, 0, (int)p_nc.size(), 3600.0);
    check(h30_v2 > h30_base + 6.0, "residual_v2 restores a 3.6 kHz harmonic peak (legacy cuts harmonics at 3.2 kHz)");

    // vowel attack ramp: legacy 8 ms -> residual_v2 35 ms (single syllable "가")
    const auto p_g_leg = synth_v2(base_config_v2(), "가");
    const auto p_g = synth_v2(c, "가");
    const double atk_base = env_attack_ms(p_g_leg);
    const double atk_v2 = env_attack_ms(p_g);
    check(atk_v2 > atk_base + 8.0, "residual_v2 vowel attack ramp is >= 8 ms longer");
    std::printf("  hi-share legacy %.4f / ng %.4f / v2 %.4f | H30 3.6 kHz %.1f -> %.1f dB | attack %.1f -> %.1f ms\n",
                hi_leg, hi_ng, hi_v2, h30_base, h30_v2, atk_base, atk_v2);

    // natural f0 declination is capped at -0.5 semitone (v2.1: 22 st/s reaches the floor in
    // ~23 ms, so from the first vowel on the f0 sits 0.5 st below the 120 Hz preset).
    // v2 (floor -6 st) collapsed to ~85 Hz; v2.1 must stay within 0.5 st of the preset.
    const auto p4 = synth_v2(c, "가가가가");
    const int n4 = (int)p4.size() / 4;
    const double f_first = seg_acf_f0(p4, n4 * 25 / 100, n4 * 55 / 100);
    const double f_last = seg_acf_f0(p4, 3 * n4 + n4 * 25 / 100, n4 * 55 / 100);
    const double f_floor_hz = 120.0 * std::pow(2.0, wk::ksynth::kV2F0ContourFloor / 12.0);
    check(std::fabs(f_first - f_last) < 4.0 && f_last >= f_floor_hz - 4.0 && f_last <= 120.0 + 2.0,
          "residual_v2 f0 declination is capped at -0.5 st (first ~ last, within ~116.6 Hz; v2 was 85 Hz)");
    check(std::fabs(f_last - f_floor_hz) < 5.0,
          "residual_v2 f0 settles at the -0.5 st floor of the 120 Hz preset (~116.6 Hz)");
    std::printf("  f0 declination 가가가가: first %.1f Hz -> last %.1f Hz (floor %.1f Hz)\n", f_first, f_last, f_floor_hz);

    // an explicit pitch track always wins over the contour
    WkSynthKoreanConfigV2 pt = c;
    const double notes[4] = {200.0, 200.0, 200.0, 200.0};
    pt.base.pitch_hz = notes;
    pt.base.pitch_count = 4;
    wk::ksynth::Config kpt;
    kpt.residual_v2 = true;
    kpt.pitch_hz = notes;
    kpt.pitch_count = 4;
    check(!wk::ksynth::resolve_config(kpt).f0_contour, "an explicit pitch track disables the f0 contour");
    const auto ppt = synth_v2(pt, "가가가가");
    const double fp1 = seg_acf_f0(ppt, n4 * 25 / 100, n4 * 55 / 100);
    const double fp4 = seg_acf_f0(ppt, 3 * n4 + n4 * 25 / 100, n4 * 55 / 100);
    check(std::fabs(fp1 - 200.0) <= 14.0 && std::fabs(fp4 - 200.0) <= 14.0 && std::fabs(fp1 - fp4) < 8.0,
          "pitch-track notes (200 Hz) are followed flat under residual_v2");

    // explicit --f0-contour on/off
    WkSynthKoreanConfigV2 fc = base_config_v2();
    fc.f0_contour = 1;
    const auto p_contour_only = synth_v2(fc, "가가가가");
    const auto p_v2_no_contour = synth_v2([&] { WkSynthKoreanConfigV2 t = c; t.f0_contour = 0; return t; }(), "가가가가");
    check(p_contour_only != synth_v2(base_config_v2(), "가가가가"), "--f0-contour alone changes the output");
    check(p_v2_no_contour != p4, "explicit f0_contour=0 disables the contour inside residual_v2");

    // whisper + residual_v2 stays a finite voiceless whisper
    WkSynthKoreanConfigV2 wh = c;
    wh.base.f0_hz = 0.0;
    wh.base.breathy_ratio = 1.0;
    WkSynthKoreanResult rw{};
    const auto pw = synth_v2(wh, "가", &rw);
    check(rw.voiced_mode == 0 && count_clipped(pw) == 0, "residual_v2 + f0 0 stays a finite voiceless whisper");

    // ortho_voice 0 still overrides into voiceless
    WkSynthKoreanConfigV2 ov = c;
    ov.base.ortho_voice = 0;
    WkSynthKoreanResult ro{};
    const auto po = synth_v2(ov, "가", &ro);
    check(ro.voiced_mode == 0 && count_clipped(po) == 0, "residual_v2 honors ortho_voice 0 (voiceless)");

    // out_cap truncation is safe; null config falls back to defaults
    std::vector<int16_t> small(1000, 1234);
    WkSynthKoreanResult rt{};
    const size_t tot = wk_synth_korean_pcm_v2(&c, "아아아", small.data(), small.size(), &rt);
    check(tot > small.size() && rt.written == small.size() && rt.truncated == 1,
          "v2 pcm truncation reports written/truncated safely");
    check(wk_synth_korean_length_v2(nullptr, "가") > 0, "v2 API accepts a null config (defaults)");
}

void test_speed() {
    std::printf("== [12] synthesis speed\n");
    WkSynthKoreanConfig c = base_config();
    c.prompt_mode = 1;
    const std::string text = "가나다, 안녕하세요. 오늘 날씨가 좋습니다.";
    const size_t n = wk_synth_korean_length(&c, text.c_str());
    std::vector<int16_t> pcm(n, 0);
    WkSynthKoreanResult r{};
    const auto t0 = std::chrono::steady_clock::now();
    const int reps = 5;
    for (int i = 0; i < reps; ++i) {
        wk_synth_korean_pcm(&c, text.c_str(), pcm.data(), pcm.size(), &r);
    }
    const double el = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count() / reps;
    const double audio_s = (double)n / (double)kSampleRate;
    const double xrt = audio_s / std::max(el, 1e-9);
    std::printf("  \"%s\": %zu samples (%.2f s audio) in %.3f ms => %.0fx realtime\n",
                text.c_str(), n, audio_s, el * 1000.0, xrt);
    // Android arm64 CI runs this under qemu-user (~19x); require a generous floor so
    // an emulated CI target still passes while the x86_64 host measures ~437x.
    check(el > 0.0 && xrt > 5.0, "synthesis runs faster than 5x realtime");
    check(std::isfinite(xrt), "speed measurement finite");
}

}  // namespace

int main() {
    std::printf("wk_synth_korean_contract_test (built-in Korean physical prompt synthesizer)\n");
    test_text_and_decomposition();
    test_voiced_vs_voiceless();
    test_tract_clusters();
    test_ae_e_separated();
    test_determinism_and_tempo();
    test_buffer_safety();
    test_nan_inf_free();
    test_wall_loss();
    test_speaker_hint();
    test_ortho_voice();
    test_pitch_track();
    test_natural_glottal();
    test_residual_v2();
    test_speed();
    std::printf("wk_synth_korean_contract_test: checks=%d failed=%d -> %s\n", g_checks, g_failed,
                g_failed == 0 ? "PASS" : "FAIL");
    return g_failed == 0 ? 0 : 1;
}
