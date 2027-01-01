// Same settings as bridge.cpp final decode; compares the engine's retry rules on time, decoder steps and text.
#include "whisper.h"
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <random>
#include <string>
#include <vector>
using V = std::vector<float>;
static V wav(const std::string &p) {
    FILE *f = fopen(p.c_str(), "rb"); if (!f) { fprintf(stderr, "no %s\n", p.c_str()); exit(2); }
    std::vector<unsigned char> b(8 << 20); size_t n = fread(b.data(), 1, b.size(), f); fclose(f);
    size_t at = 12; int rate = 0, bits = 0, ch = 0;
    while (at + 8 <= n) {
        unsigned len; memcpy(&len, &b[at + 4], 4);
        if (!memcmp(&b[at], "fmt ", 4)) { memcpy(&rate, &b[at + 12], 4); ch = b[at + 10]; bits = b[at + 22]; }
        if (!memcmp(&b[at], "data", 4)) { at += 8; break; }
        at += 8 + len + (len & 1);
    }
    if (rate != 16000 || bits != 16 || ch != 1) { fprintf(stderr, "format %s %d %d %d\n", p.c_str(), rate, bits, ch); exit(2); }
    V o; for (; at + 1 < n; at += 2) { short s; memcpy(&s, &b[at], 2); o.push_back(s / 32768.f); }
    return o;
}
static V join(std::vector<V> l) { V o; for (auto &v : l) { o.insert(o.end(), v.begin(), v.end()); o.insert(o.end(), 4800, 0.f); } if (o.size() > 288000) o.resize(288000); return o; }
static V noisy(V v, float db) { double e = 0; for (float x : v) e += x * x; float a = std::sqrt(e / v.size()) * std::pow(10.f, -db / 20);
    std::mt19937 g(7); std::normal_distribution<float> d(0, a); for (auto &x : v) x += d(g); return v; }
static V gain(V v, float db) { for (auto &x : v) x *= std::pow(10.f, db / 20); return v; }
static V music(int n) { V o(n); const float f[] = {262, 330, 392, 523}; for (int i = 0; i < n; ++i) { float t = i / 16000.f; for (float h : f) o[i] += .05f * std::sin(6.2831853f * h * (1 + (int(t * 2) % 4) * .12f) * t); } return o; }
static V plus(V a, const V &b) { for (size_t i = 0; i < a.size(); ++i) a[i] += b[i % b.size()]; return a; }
static std::vector<unsigned> letters(const std::string &s) {  // Hangul, Latin letters and digits only
    std::vector<unsigned> o;
    for (size_t i = 0; i < s.size();) {
        unsigned char c = s[i]; int len = c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4; unsigned u = len == 1 ? c : c & (0xFF >> (len + 1));
        for (int k = 1; k < len && i + k < s.size(); ++k) u = u << 6 | (s[i + k] & 0x3F);
        if (u >= 0xAC00 || (u < 128 && isalnum(u))) o.push_back(u);
        i += len;
    }
    return o;
}
static int wrong(const std::string &x, const std::string &y) {
    auto a = letters(x), b = letters(y); std::vector<int> d(b.size() + 1);
    for (size_t j = 0; j < d.size(); ++j) d[j] = j;
    for (size_t i = 1; i <= a.size(); ++i) { int up = d[0]; d[0] = i;
        for (size_t j = 1; j <= b.size(); ++j) { int old = d[j]; d[j] = std::min({d[j] + 1, d[j - 1] + 1, up + (a[i - 1] != b[j - 1])}); up = old; } }
    return d[b.size()];
}
// The app's repeat-loop test (DictationFinalLoop.hasRepeatLoop), numbers only: loop=1 when the text would be refused
// and the sentence would keep its live words, run= the most copies of one phrase found.
static std::vector<unsigned> ucs(const std::string &s) {
    std::vector<unsigned> o;
    for (size_t i = 0; i < s.size();) {
        unsigned char c = s[i]; int len = c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4; unsigned u = len == 1 ? c : c & (0xFF >> (len + 1));
        for (int k = 1; k < len && i + k < s.size(); ++k) u = u << 6 | (s[i + k] & 0x3F);
        o.push_back(u); i += len;
    }
    return o;
}
static bool loop_char(unsigned u) { return (u < 128 && isalnum(u)) || u >= 0xAC00; }
static bool hangul_char(unsigned u) { return u >= 0xAC00 && u <= 0xD7A3; }
static bool space_char(unsigned u) { return u == ' ' || u == '\t' || u == '\n' || u == '\r'; }
static std::vector<unsigned> core_of(const std::vector<unsigned> &w) {
    size_t i = 0, j = w.size();
    while (i < j && !loop_char(w[i])) i++;
    while (j > i && !loop_char(w[j - 1])) j--;
    return std::vector<unsigned>(w.begin() + i, w.begin() + j);
}
struct LoopScan {
    long audioMs; int syllables; int maxRun = 0;
    bool run(const std::vector<unsigned> &phrase, int copies, bool cut) {
        for (unsigned u : phrase) if (u < 128 && isdigit(u)) return false;
        int lettersCount = 0; for (unsigned u : phrase) if (loop_char(u)) lettersCount++;
        if (lettersCount < 2) return false;
        if (!cut && copies < 3) return false;
        if (copies > maxRun) maxRun = copies;
        if (copies >= 5) return true; // the app's REPEAT_LOOP_MIN_COPIES
        return syllables * 1000L > audioMs * 12; // the app's HUMAN_MAX_SYLLABLES_PER_SECOND
    }
};
static bool repeat_loop(const std::string &text, double audioSeconds, int &maxRun) {
    maxRun = 0;
    long audioMs = (long)(audioSeconds * 1000.0 + 0.5);
    if (audioMs <= 0) return false;
    std::vector<unsigned> all = ucs(text);
    size_t b = 0, e = all.size();
    while (b < e && space_char(all[b])) b++;
    while (e > b && space_char(all[e - 1])) e--;
    std::vector<unsigned> t(all.begin() + b, all.begin() + e);
    if (t.empty()) return false;
    int syllables = 0; for (unsigned u : t) if (hangul_char(u)) syllables++;
    LoopScan scan{audioMs, syllables};
    std::vector<std::vector<unsigned>> tokens; std::vector<unsigned> cur;
    for (unsigned u : t) { if (space_char(u)) { if (!cur.empty()) { tokens.push_back(cur); cur.clear(); } } else cur.push_back(u); }
    if (!cur.empty()) tokens.push_back(cur);
    int nt = (int)tokens.size();
    for (int start = 0; start < nt; ++start) {
        for (int block = 1; start + 2 * block <= nt; ++block) {
            int copies = 1, at = start + block;
            while (at + block <= nt) {
                bool same = true;
                for (int i = 0; i < block && same; ++i) if (core_of(tokens[at + i]) != core_of(tokens[start + i])) same = false;
                if (!same) break;
                copies++; at += block;
            }
            if (copies >= 2) {
                int restCount = nt - at; bool cut = false;
                if (restCount > 0 && restCount <= block) {
                    bool prefixOk = true;
                    for (int i = 0; i < restCount && prefixOk; ++i) {
                        auto r = core_of(tokens[at + i]), p = core_of(tokens[start + i]);
                        if (r.empty() || r.size() > p.size() || !std::equal(r.begin(), r.end(), p.begin())) prefixOk = false;
                    }
                    if (prefixOk) cut = restCount < block || core_of(tokens[at + block - 1]) != core_of(tokens[start + block - 1]);
                }
                std::vector<unsigned> phrase;
                for (int i = 0; i < block; ++i) { auto c = core_of(tokens[start + i]); phrase.insert(phrase.end(), c.begin(), c.end()); }
                if (scan.run(phrase, copies, cut)) { maxRun = scan.maxRun; return true; }
                break;
            }
        }
    }
    std::vector<unsigned> joined; for (unsigned u : t) if (!space_char(u)) joined.push_back(u);
    int n = (int)joined.size();
    for (int start = 0; start < n; ++start) {
        for (int block = 1; start + 2 * block <= n; ++block) {
            int copies = 1, at = start + block;
            while (at + block <= n && std::equal(joined.begin() + at, joined.begin() + at + block, joined.begin() + start)) { copies++; at += block; }
            if (copies >= 2) {
                int restLen = n - at;
                bool cut = restLen > 0 && restLen < block && std::equal(joined.begin() + at, joined.end(), joined.begin() + start);
                std::vector<unsigned> phrase(joined.begin() + start, joined.begin() + start + block);
                if (scan.run(phrase, copies, cut)) { maxRun = scan.maxRun; return true; }
                break;
            }
        }
    }
    maxRun = scan.maxRun; return false;
}
struct Mode { const char *name; float inc; int best; bool cap; };
struct Clip { std::string name; V pcm; int ref; };  // ref: clean clip 0..3, 4 all of them, -1 no words
int main(int argc, char **argv) {
    whisper_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    auto cp = whisper_context_default_params(); cp.use_gpu = false;
    auto *ctx = whisper_init_from_file_with_params_no_state(argv[1], cp);
    if (!ctx) return 2;
    std::string d = argv[2]; std::vector<V> c; for (int i = 0; i < 4; ++i) c.push_back(wav(d + "/" + std::to_string(i) + ".wav"));
    V all = join({c[0], c[2], c[1], c[3]});
    std::vector<Clip> set = {{"clip0", c[0], 0}, {"clip1", c[1], 1}, {"clip2", c[2], 2}, {"clip3", c[3], 3}, {"long", all, 4},
        {"long-quiet30", gain(all, -30), 4}, {"long-noise10", noisy(all, 10), 4}, {"long-noise0", noisy(all, 0), 4}, {"long-noise-5", noisy(all, -5), 4},
        {"long-music", plus(all, music(16000 * 8)), 4}, {"music-only", music(160000), -1}, {"noise-only", noisy(V(96000, 0.02f), 0), -1}};
    for (int i = 0; i < 4; ++i) {
        std::string at = "clip" + std::to_string(i);
        for (float db : {0.f, -5.f, -10.f}) set.push_back({at + "-noise" + std::to_string(int(db)), noisy(c[i], db), i});
        set.push_back({at + "-voice", plus(c[i], c[(i + 1) % 4]), i});  // another speaker as loud
    }
    const Mode modes[] = {{"five", .2f, 5, false}, {"in-app", .2f, 1, false}, {"token-limit", .2f, 1, true}, {"single", 0.0f, 1, false}};
    std::string said[4], whole;  // the clean clips as decoded today are the reference
    int part = atoi(argv[3]), parts = atoi(argv[4]);
    for (size_t k = 0; k < set.size(); ++k) if (k < 4 || (int)k % parts == part) for (auto &m : modes) {
        if (k < 4 && part && m.best != 5) continue;
        V &v = set[k].pcm; int n = v.size(); int steps = 0;
        auto p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        p.n_threads = 2; p.language = "ko"; p.no_context = true; p.no_timestamps = true;
        p.print_special = p.print_progress = p.print_realtime = p.print_timestamps = false;
        p.audio_ctx = std::min(1500, std::max(64, (n / 320 + 64 + 63) / 64 * 64));
        p.temperature_inc = m.inc; p.greedy.best_of = m.best; if (m.cap) p.max_tokens = 40 + n / 1600;
        p.logits_filter_callback = [](whisper_context *, whisper_state *, const whisper_token_data *, int, float *, void *u) { ++*static_cast<int *>(u); };
        p.logits_filter_callback_user_data = &steps;
        auto *s = whisper_init_state(ctx); auto t = std::chrono::steady_clock::now();
        int rc = whisper_full_with_state(ctx, s, p, v.data(), n);
        double sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t).count();
        std::string text; for (int i = 0; i < whisper_full_n_segments_from_state(s); ++i) text += whisper_full_get_segment_text_from_state(s, i);
        if (k < 4 && m.best == 5) { said[k] = text; if (k == 3) whole = said[0] + said[2] + said[1] + said[3]; }
        const std::string ref = set[k].ref < 0 ? std::string() : set[k].ref == 4 ? whole : said[set[k].ref];
        if (k >= 4 || !part) {
            int runCopies = 0; bool lp = repeat_loop(text, n / 16000., runCopies);
            printf("%-13s %-10s rc=%d audio=%5.1f sec=%6.2f x=%.2f steps=%4d letters=%3zu of %3zu wrong=%3d loop=%d run=%d\n", set[k].name.c_str(), m.name, rc,
                n / 16000., sec, sec / (n / 16000.), steps, letters(text).size(), letters(ref).size(), wrong(text, ref), lp ? 1 : 0, runCopies);
        }
        fflush(stdout); whisper_free_state(s);
    }
}
