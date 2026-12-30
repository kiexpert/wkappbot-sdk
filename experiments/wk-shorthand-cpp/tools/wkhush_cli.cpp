// tools/wkhush_cli.cpp — wkhush: thin multi-platform CLI over the WK Shorthand
// C ABI (wk_shorthand_capi.cpp) + the opt-in NDJSON pipe (wk_shorthand_pipe.cpp).
//
//   wkhush --shorthand [--jsonl] [--fingerprints] [--phase0] [--tempo-adapt]
//          [--hint-calib] [--speak]
//          [--wav FILE | --raw FILE | --synth NAME | --stdin]
//          [--config NAME] [--chunk SAMPLES] [--fast]
//   wkhush --version
//   wkhush --help
//
// Default (no --jsonl): plain ASCII one-line-per-event shorthand record.
// --jsonl: the existing NDJSON pipe rows on stdout (8 scalar keys, <= 158 B).
// --fingerprints (requires --jsonl): append 12 scalar fingerprint keys.
// --hint-calib (requires --fingerprints): recalibrated bc2 grid for speaker_hint
//              (running-mean bc2 [-5.4, +1.0], 16 bins of 0.4; default OFF).
// --speak: opt-in speak hook, default OFF; writes WKHUSH_SPEAK lines to stderr
//          (and a soft BEL when stderr is a terminal) for accepted syllables.
//          stdout stays pure so `wkhush --shorthand --jsonl | jq` is safe.
//
// Exit codes: 0 stream end (EOF or Ctrl+C), 2 usage/input error (fail-closed,
// nothing on stdout), 1 runtime failure.
#include <chrono>
#include <cerrno>
#include <cmath>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#ifndef NOMINMAX
#define NOMINMAX
#endif
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#define WKHUSH_ISATTY(fd) _isatty(fd)
#else
#include <unistd.h>
#define WKHUSH_ISATTY(fd) isatty(fd)
#endif

#include "self_voice.hpp"
#include "self_voice_scenarios.hpp"
#include "synth.hpp"
#include "synth_korean.hpp"
#include "wk_shorthand_capi.h"
#include "wk_shorthand_pipe.h"

namespace {

volatile std::sig_atomic_t g_stop = 0;

void on_stop_signal(int) { g_stop = 1; }

void install_signal_handlers(bool jsonl) {
#ifndef _WIN32
    struct sigaction sa;
    std::memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_stop_signal;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;  // let a blocking read return EINTR so Ctrl+C ends a pipe stream
    sigaction(SIGINT, &sa, nullptr);
    sigaction(SIGTERM, &sa, nullptr);
    if (jsonl) {
        // Report a disconnected NDJSON consumer as an output error (EPIPE),
        // instead of silently terminating before reporting delivered rows.
        sa.sa_handler = SIG_IGN;
        sigaction(SIGPIPE, &sa, nullptr);
    }
#else
    std::signal(SIGINT, on_stop_signal);
#endif
}

#ifdef _WIN32
// The output is UTF-8 (the self-voice tag is Korean); a console shows it only under the UTF-8 code page. The page it had
// is put back on every exit: a normal one (atexit), Ctrl+Break or a closed window (the control handler), and Ctrl+C,
// where the first one lets the program finish its output and a second one kills it.
UINT g_console_cp = 0;

void restore_console_cp() {
    if (g_console_cp != 0) SetConsoleOutputCP(g_console_cp);
}

BOOL WINAPI on_console_control(DWORD event) {
    static volatile LONG stops = 0;
    if (event != CTRL_C_EVENT || InterlockedIncrement(&stops) > 1) restore_console_cp();
    return FALSE;  // the next handler still decides what the event does
}

void use_utf8_console() {
    DWORD mode = 0;
    if (!GetConsoleMode(GetStdHandle(STD_OUTPUT_HANDLE), &mode) && !GetConsoleMode(GetStdHandle(STD_ERROR_HANDLE), &mode)) return;
    const UINT before = GetConsoleOutputCP();
    if (before == CP_UTF8 || !SetConsoleOutputCP(CP_UTF8)) return;
    g_console_cp = before;
    std::atexit(restore_console_cp);
    SetConsoleCtrlHandler(on_console_control, TRUE);
}

// UTF-8 argv rebuilt from the wide Windows command line (CRT argv is ANSI code page,
// which would corrupt Korean --text on a non-Korean Windows runner).
std::vector<std::string> wide_argv_utf8() {
    std::vector<std::string> out;
    const wchar_t* cmd = GetCommandLineW();
    if (!cmd) return out;
    size_t i = 0;
    auto push_arg = [&](const std::wstring& w) {
        int n = WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(), nullptr, 0, nullptr, nullptr);
        std::string s(n > 0 ? (size_t)n : 0, '\0');
        if (n > 0) WideCharToMultiByte(CP_UTF8, 0, w.c_str(), (int)w.size(), s.data(), n, nullptr, nullptr);
        out.push_back(std::move(s));
    };
    while (cmd[i]) {
        while (cmd[i] == L' ' || cmd[i] == L'\t') ++i;
        if (!cmd[i]) break;
        std::wstring arg;
        bool inq = false;
        while (cmd[i]) {
            if (!inq && (cmd[i] == L' ' || cmd[i] == L'\t')) break;
            if (cmd[i] == L'\\') {
                size_t bs = 0;
                while (cmd[i] == L'\\') { ++bs; ++i; }
                if (cmd[i] == L'"') {
                    arg.append(bs / 2, L'\\');
                    if (bs % 2 == 1) { arg.push_back(L'"'); ++i; }
                    else { inq = !inq; ++i; }
                } else {
                    arg.append(bs, L'\\');
                }
                continue;
            }
            if (cmd[i] == L'"') { inq = !inq; ++i; continue; }
            arg.push_back(cmd[i]);
            ++i;
        }
        push_arg(arg);
    }
    return out;
}
#endif

constexpr const char* kWkhushVersion = "0.3.2";

struct Config {
    const char* name;
    int32_t baseline;
    int32_t n_words;
    int32_t echo_shadow;
};

const Config* find_config(const char* name) {
    static const Config kConfigs[] = {
        {"baseline_echo_off", 1, 2, 0},
        {"baseline_echo_on", 1, 2, 1},
        {"lattice2_echo_off", 0, 2, 0},
        {"lattice3_echo_off", 0, 3, 0},
        {"lattice5_echo_off", 0, 5, 0},
        {"lattice5_echo_on", 0, 5, 1},
    };
    for (const Config& c : kConfigs) {
        if (std::strcmp(c.name, name) == 0) return &c;
    }
    return nullptr;
}

enum class SynthKind { TrainClean, TrainTau140, VowelA170, Loop, Scenario };

bool find_synth(const std::string& name, SynthKind* out) {
    if (name == "train_clean") {
        *out = SynthKind::TrainClean;
        return true;
    }
    if (name == "train_tau140") {
        *out = SynthKind::TrainTau140;
        return true;
    }
    if (name == "vowel_a170") {
        *out = SynthKind::VowelA170;
        return true;
    }
    if (name == "loop") {
        *out = SynthKind::Loop;
        return true;
    }
    if (wk::sv::scenario::exists(name)) {
        *out = SynthKind::Scenario;
        return true;
    }
    return false;
}

std::vector<int16_t> build_synth(SynthKind kind, const std::string& name) {
    switch (kind) {
        case SynthKind::TrainClean:
            return wk::synth::make_syllable_train(24, 0.34, 1, {}, 0.22).pcm;
        case SynthKind::TrainTau140:
            return wk::synth::make_syllable_train(24, 0.34, 1, {{140.0, 0.55}}, 0.22).pcm;
        case SynthKind::VowelA170:
            return wk::synth::synth_vowel(3.2, 170.0, 'a', 103, 5.0, 0.3);
        case SynthKind::Loop:
            return wk::synth::make_syllable_train(5, 0.34, 5, {{140.0, 0.55}}, 0.24).pcm;
        case SynthKind::Scenario:
            return wk::sv::scenario::build(name).input;
    }
    return {};
}

void print_usage(FILE* f) {
    std::fprintf(
        f,
        "wkhush %s - whisper-ready shorthand stream CLI (WK Shorthand C++20 core)\n"
        "\n"
        "usage:\n"
        "  wkhush --shorthand [--jsonl] [--fingerprints] [--phase0] [--tempo-adapt]\n"
        "         [--hint-calib] [--speak] [--self-echo] [--wav FILE | --raw FILE | --synth NAME | --stdin]\n"
        "         [--config NAME] [--chunk SAMPLES] [--fast]\n"
        "  wkhush --version\n"
        "  wkhush --help\n"
        "  wkhush synth --text \"<text>\" [--out FILE.wav] [options]\n"
        "                  built-in Korean physical prompt synthesizer (see `wkhush synth --help`)\n"        "\n"
        "flags:\n"
        "  --shorthand     stream shorthand events until end of input or Ctrl+C\n"
        "  --jsonl         NDJSON rows on stdout (8 scalar keys, pipe-safe)\n"
        "  --fingerprints  opt-in scalar fingerprint keys (requires --jsonl)\n"
        "  --phase0        opt-in Syllable T-zero onset analysis: event-triggered\n"
        "                  full-band onset FFT once per confirmed syllable -> appends\n"
        "                  t0_ms, ipc, mixed_guard, aligned_residual (requires --jsonl)\n"
        "  --tempo-adapt   opt-in tempo-adaptive theta-PLL timing: scales the envelope\n"
        "                  smoothing, peak refractory and minimum gate-run windows\n"
        "                  with the tracked syllable period below the 200 ms reference\n"
        "                  (for fast speech / 1.5x-2x playback); default OFF\n"
        "  --hint-calib    opt-in speaker-hint bc2 grid recalibration: 16 bins of 0.4\n"
        "                  over running-mean bc2 [-5.4, +1.0] instead of [-12, -4]\n"
        "                  (requires --fingerprints); default OFF\n"
        "  --speak         opt-in speak hook on stderr; default OFF\n"
        "  --self-echo     detect the spoken self voice returning to the mic and tag it\n"
        "                  [wkhush 목소리] (kind self_voice, removed from user syllables);\n"
        "                  requires --speak, default OFF\n"
        "  --wav FILE      16 kHz PCM16 WAV (mono, or stereo down-mixed)\n"
        "  --raw FILE      raw s16le 16 kHz mono PCM\n"
        "  --synth NAME    train_clean | train_tau140 | vowel_a170 | loop |\n"
        "                  self_loop_060 | self_loop_140 | self_loop_250 | self_mix_alternate |\n"
        "                  self_mix_overlap | self_user_only (silent synthetic loopback)\n"
        "  --stdin         raw s16le 16 kHz mono PCM from stdin (default when piped)\n"
        "  --config NAME   lattice5_echo_on (default) | lattice5_echo_off | lattice3_echo_off |\n"
        "                  lattice2_echo_off | baseline_echo_on | baseline_echo_off\n"
        "  --chunk N       samples per feed chunk (default 1600 = 100 ms)\n"
        "  --fast          no real-time pacing for file/synth sources\n"
        "  Ctrl+C with JSONL: keep draining stdout to receive pending rows and end.\n",
        kWkhushVersion);
}

struct Options {
    bool shorthand = false;
    bool jsonl = false;
    bool fingerprints = false;
    bool phase0 = false;
    bool tempo_adapt = false;
    bool hint_calib = false;
    bool speak = false;
    bool self_echo = false;
    bool fast = false;
    bool help = false;
    bool version = false;
    enum class Source { None, Stdin, Wav, Raw, Synth };
    Source source = Source::None;
    std::string path;
    std::string synth_name = "train_clean";
    std::string config_name = "lattice5_echo_on";
    size_t chunk = 1600;
};

bool parse_uint(const char* s, unsigned long* out) {
    if (!s || !*s) return false;
    char* end = nullptr;
    const unsigned long v = std::strtoul(s, &end, 10);
    if (!end || *end != '\0') return false;
    *out = v;
    return true;
}

// Returns 0 on success, 2 on a usage error (message already on stderr).
int parse_args(int argc, char** argv, Options* o) {
    auto set_source = [o](Options::Source s, const char* path) -> bool {
        if (o->source != Options::Source::None) {
            std::fprintf(stderr, "wkhush: only one input source may be given\n");
            return false;
        }
        o->source = s;
        if (path) o->path = path;
        return true;
    };
    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        auto value = [&](const char* flag) -> const char* {
            if (i + 1 >= argc || std::strncmp(argv[i + 1], "--", 2) == 0) {
                std::fprintf(stderr, "wkhush: %s requires a value\n", flag);
                return nullptr;
            }
            return argv[++i];
        };
        if (a == "--help" || a == "-h") {
            o->help = true;
        } else if (a == "--version" || a == "-V") {
            o->version = true;
        } else if (a == "--shorthand") {
            o->shorthand = true;
        } else if (a == "--jsonl") {
            o->jsonl = true;
        } else if (a == "--fingerprints") {
            o->fingerprints = true;
        } else if (a == "--phase0") {
            o->phase0 = true;
        } else if (a == "--tempo-adapt") {
            o->tempo_adapt = true;
        } else if (a == "--hint-calib") {
            o->hint_calib = true;
        } else if (a == "--speak") {
            o->speak = true;
        } else if (a == "--self-echo") {
            o->self_echo = true;
        } else if (a == "--fast") {
            o->fast = true;
        } else if (a == "--stdin") {
            if (!set_source(Options::Source::Stdin, nullptr)) return 2;
        } else if (a == "--wav") {
            const char* v = value("--wav");
            if (!v) return 2;
            if (!set_source(Options::Source::Wav, v)) return 2;
        } else if (a == "--raw") {
            const char* v = value("--raw");
            if (!v) return 2;
            if (!set_source(Options::Source::Raw, v)) return 2;
        } else if (a == "--synth") {
            const char* v = value("--synth");
            if (!v) return 2;
            if (!set_source(Options::Source::Synth, nullptr)) return 2;
            o->synth_name = v;
        } else if (a == "--config") {
            const char* v = value("--config");
            if (!v) return 2;
            o->config_name = v;
        } else if (a == "--chunk") {
            const char* v = value("--chunk");
            if (!v) return 2;
            unsigned long n = 0;
            if (!parse_uint(v, &n) || n == 0 || n > 16000) {
                std::fprintf(stderr, "wkhush: --chunk needs 1..16000 samples\n");
                return 2;
            }
            o->chunk = (size_t)n;
        } else {
            std::fprintf(stderr, "wkhush: unknown argument (see --help)\n");  // never echoed: it can be a path
            return 2;
        }
    }
    if (o->help || o->version) return 0;
    if (!o->shorthand) {
        std::fprintf(stderr, "wkhush: --shorthand is required (see --help)\n");
        return 2;
    }
    if (o->fingerprints && !o->jsonl) {
        std::fprintf(stderr, "wkhush: --fingerprints requires --jsonl\n");
        return 2;
    }
    if (o->phase0 && !o->jsonl) {
        std::fprintf(stderr, "wkhush: --phase0 requires --jsonl\n");
        return 2;
    }
    if (o->hint_calib && !o->fingerprints) {
        std::fprintf(stderr, "wkhush: --hint-calib requires --fingerprints\n");
        return 2;
    }
    if (o->self_echo && !o->speak) {
        std::fprintf(stderr, "wkhush: --self-echo requires --speak\n");
        return 2;
    }
    if (!find_config(o->config_name.c_str())) {
        std::fprintf(stderr, "wkhush: unknown --config (see --help)\n");
        return 2;
    }
    if (o->source == Options::Source::Synth) {
        SynthKind k;
        if (!find_synth(o->synth_name, &k)) {
            std::fprintf(stderr, "wkhush: unknown --synth (see --help)\n");
            return 2;
        }
    }
    if (o->source == Options::Source::None) {
        if (WKHUSH_ISATTY(0)) {
            std::fprintf(stderr,
                         "wkhush: no audio input (use --wav, --raw, --synth, --stdin or pipe raw PCM to stdin)\n");
            return 2;
        }
        o->source = Options::Source::Stdin;
    }
    if (o->source == Options::Source::Stdin && WKHUSH_ISATTY(0)) {
        std::fprintf(stderr, "wkhush: --stdin needs a piped stream, not a terminal\n");
        return 2;
    }
    if (o->source == Options::Source::Wav || o->source == Options::Source::Raw) {
        if (o->path.empty()) {
            std::fprintf(stderr, "wkhush: missing input file path\n");
            return 2;
        }
        FILE* f = std::fopen(o->path.c_str(), "rb");
        if (!f) {
            std::fprintf(stderr, "wkhush: cannot open the input file\n");
            return 2;
        }
        std::fclose(f);
    }
    return 0;
}

struct ChunkStream {
    FILE* f = nullptr;
    bool owned = false;
    bool ok = false;
    int channels = 1;
    std::vector<int16_t> mono;
};

// Skips n bytes in steps a 32-bit long can hold: a chunk size is an unsigned 32-bit number from the file.
bool skip_bytes(FILE* f, uint64_t n) {
    while (n > 0) {
        const uint64_t step = n < 0x40000000u ? n : 0x40000000u;
        if (std::fseek(f, (long)step, SEEK_CUR) != 0) return false;
        n -= step;
    }
    return true;
}

bool parse_wav_header(FILE* f, uint64_t* data_off, uint64_t* data_len, int* channels, std::string* err) {
    unsigned char hdr[12];
    if (std::fread(hdr, 1, 12, f) != 12 || std::memcmp(hdr, "RIFF", 4) != 0 || std::memcmp(hdr + 8, "WAVE", 4) != 0) {
        *err = "not a RIFF/WAVE file";
        return false;
    }
    bool have_fmt = false;
    int ch = 0, rate = 0, bits = 0, format = 0;
    while (true) {
        unsigned char ch_hdr[8];
        if (std::fread(ch_hdr, 1, 8, f) != 8) {
            *err = "WAV header ended before a data chunk";
            return false;
        }
        const uint32_t size = (uint32_t)ch_hdr[4] | ((uint32_t)ch_hdr[5] << 8) | ((uint32_t)ch_hdr[6] << 16) |
                              ((uint32_t)ch_hdr[7] << 24);
        if (std::memcmp(ch_hdr, "fmt ", 4) == 0) {
            unsigned char fmt[16];
            if (size < 16 || std::fread(fmt, 1, 16, f) != 16) {
                *err = "short WAV fmt chunk";
                return false;
            }
            format = (int)(fmt[0] | (fmt[1] << 8));
            ch = (int)(fmt[2] | (fmt[3] << 8));
            rate = (int)(fmt[4] | (fmt[5] << 8) | (fmt[6] << 16) | (fmt[7] << 24));
            bits = (int)(fmt[14] | (fmt[15] << 8));
            const uint32_t rest = size - 16;
            if (rest > 0 && !skip_bytes(f, (uint64_t)rest + (rest & 1))) {
                *err = "cannot skip WAV fmt extension";
                return false;
            }
            if (format != 1 || bits != 16) {
                *err = "WAV must be 16-bit PCM (fmt=1, bits=16)";
                return false;
            }
            if (rate != 16000) {
                *err = "WAV must be 16 kHz (got " + std::to_string(rate) + " Hz)";
                return false;
            }
            if (ch != 1 && ch != 2) {
                *err = "WAV must be mono or stereo";
                return false;
            }
            have_fmt = true;
        } else if (std::memcmp(ch_hdr, "data", 4) == 0) {
            if (!have_fmt) {
                *err = "WAV data chunk before fmt chunk";
                return false;
            }
            const long up = std::ftell(f);
            if (up < 0) {
                *err = "cannot locate WAV data chunk";
                return false;
            }
            *data_off = (uint64_t)up;
            *data_len = size == 0 || size == 0xFFFFFFFFu ? 0 : (uint64_t)size;
            *channels = ch;
            return true;
        } else {
            if (!skip_bytes(f, (uint64_t)size + (size & 1))) {
                *err = "cannot skip WAV chunk";
                return false;
            }
        }
    }
}

int64_t ms_of(double time_s) { return (int64_t)std::llround(time_s * 1000.0); }

void print_time(char* buf, size_t n, double time_s) {
    int64_t ms = ms_of(time_s);
    if (ms < 0) ms = 0;
    const long long mm = ms / 60000;
    const long long ss = (ms / 1000) % 60;
    const long long fff = ms % 1000;
    std::snprintf(buf, n, "%02lld:%02lld.%03lld", mm, ss, fff);
}

struct CliCtx {
    bool text = false;
    bool speak = false;
    FILE* out = stdout;
    int events = 0;
    int speak_lines = 0;
    bool has_syllable = false;
    double last_time_s = 0.0;
};

// Self-Echo Suppressor pipeline state (opt-in --self-echo):
// core events are held for kSelfHoldS so the self-voice detection can finish
// before they are classified and emitted.
constexpr double kSelfHoldS = 1.10;

struct SelfEchoCtx {
    bool enabled = false;
    bool scenario_refs = false;  // scenario preloaded its own reference markers
    CliCtx* cli = nullptr;
    WkPipe* pipe = nullptr;
    wk::sv::SelfVoiceSuppressor sv;
    std::vector<WkCapiEvent> pending;
    size_t det_tags = 0;
    int self_tags = 0;
    int self_drops = 0;
    int self_keeps = 0;
    int span_masked = 0;
    int events_out = 0;
};

void speak_hook(const WkCapiEvent* ev, CliCtx* ctx, SelfEchoCtx* sc) {
    if (!ev || ev->kind != WK_CAPI_EV_SYLLABLE) return;
    std::fprintf(stderr, "WKHUSH_SPEAK syl id=%lld t=%.3f votes=%d\n", (long long)ev->id, ev->time_s,
                 (int)ev->votes);
    ++ctx->speak_lines;
    if (WKHUSH_ISATTY(2)) {
        std::fputc('\a', stderr);  // soft cue only when stderr is a terminal
    }
    std::fflush(stderr);
    if (sc && sc->enabled && !sc->scenario_refs) {
        // The speak adapter starts playing the wkhush voice now.  Keep its
        // memory-only reference window in the ring buffer for loopback matching
        // (never written to a file; no path / PII).
        const std::vector<int16_t> tok = wk::sv::scenario::make_self_token(ev->id);
        sc->sv.add_reference(ev->id, sc->sv.stream_time_s(), tok.data(), tok.size());
    }
}

void note_event(const WkCapiEvent* ev, CliCtx* ctx) {
    ++ctx->events;
    if (ev->time_s > ctx->last_time_s) ctx->last_time_s = ev->time_s;
    if (ev->kind == WK_CAPI_EV_SYLLABLE) ctx->has_syllable = true;
}

void print_text_event(const WkCapiEvent* ev, CliCtx* ctx) {
    char tbuf[32];
    print_time(tbuf, sizeof(tbuf), ev->time_s);
    switch (ev->kind) {
        case WK_CAPI_EV_SYLLABLE:
            std::fprintf(ctx->out, "[%s] syl #%lld votes=%d beat=%.3fs%s\n", tbuf, (long long)ev->id,
                         (int)ev->votes, ev->period_s, ev->bootstrap ? " boot" : "");
            break;
        case WK_CAPI_EV_REJECTED:
            std::fprintf(ctx->out, "[%s] rej #%lld votes=%d\n", tbuf, (long long)ev->id, (int)ev->votes);
            break;
        case WK_CAPI_EV_ECHO_SUPPRESSED:
            std::fprintf(ctx->out, "[%s] echo parent=%.3fs +%.0fms sim=%.3f\n", tbuf, ev->parent_t,
                         ev->delay_ms, ev->sim);
            break;
        case WK_CAPI_EV_TEMPO_HINT:
            std::fprintf(ctx->out, "[%s] tempo %+.3f\n", tbuf, ev->ratio_est - 1.0);
            break;
        default:
            break;
    }
}

void cli_event(const WkCapiEvent* ev, void* user) {
    if (!ev || !user) return;
    CliCtx* ctx = static_cast<CliCtx*>(user);
    note_event(ev, ctx);
    if (ctx->text) {
        print_text_event(ev, ctx);
        std::fflush(ctx->out);
    }
    if (ctx->speak) speak_hook(ev, ctx, nullptr);
}

// ---- self-echo pipeline ----------------------------------------------------
void self_emit_user_event(SelfEchoCtx* sc, const WkCapiEvent* ev) {
    ++sc->events_out;
    if (sc->pipe) wk_pipe_push_event(sc->pipe, ev);
    CliCtx* cli = sc->cli;
    if (!cli) return;
    note_event(ev, cli);
    if (cli->text) {
        print_text_event(ev, cli);
        std::fflush(cli->out);
    }
    if (cli->speak) speak_hook(ev, cli, sc);
}

void self_emit_tag(SelfEchoCtx* sc, const wk::sv::Detection& d) {
    WkCapiEvent sev{};
    sev.kind = WK_CAPI_EV_SELF_VOICE;
    sev.id = d.ref_id;
    sev.frame = -1;
    sev.time_s = std::round(d.span_start_s * 1000.0) / 1000.0;
    sev.parent_t = std::round(d.speak_onset_s * 1000.0) / 1000.0;
    sev.delay_ms = std::round(d.lag_ms * 10.0) / 10.0;
    sev.sim = std::round(d.score * 1000.0) / 1000.0;
    sev.wcorr = std::round(d.wcorr * 1000.0) / 1000.0;
    sev.gain = std::round(d.gain * 1000.0) / 1000.0;
    sev.env = std::round(d.env_corr * 1000.0) / 1000.0;
    ++sc->events_out;
    if (sc->pipe) wk_pipe_push_event(sc->pipe, &sev);
    CliCtx* cli = sc->cli;
    if (cli) {
        note_event(&sev, cli);
        if (cli->text) {
            char tbuf[32];
            print_time(tbuf, sizeof(tbuf), sev.time_s);
            std::fprintf(cli->out, "[%s] [wkhush 목소리] ref=%lld lag=%.1fms sim=%.3f wcorr=%.3f\n",
                         tbuf, (long long)sev.id, sev.delay_ms, sev.sim, sev.wcorr);
            std::fflush(cli->out);
        }
    }
    ++sc->self_tags;
}

void self_drain_tags(SelfEchoCtx* sc, double cutoff_s) {
    const std::vector<wk::sv::Detection>& dets = sc->sv.detections();
    while (sc->det_tags < dets.size() && dets[sc->det_tags].span_start_s <= cutoff_s + 1e-9) {
        self_emit_tag(sc, dets[sc->det_tags]);
        ++sc->det_tags;
    }
}

void self_handle_event(SelfEchoCtx* sc, const WkCapiEvent* ev) {
    if (ev->kind == WK_CAPI_EV_SYLLABLE) {
        const int span = sc->sv.span_at(ev->time_s);
        if (span >= 0) {
            const int d = sc->sv.classify_event(ev->time_s);
            if (d >= 0) {
                ++sc->self_drops;  // wkhush voice removed from the user syllables
                return;
            }
            ++sc->self_keeps;  // another voice overlapping the echo: keep it
        }
        self_emit_user_event(sc, ev);
        return;
    }
    if (ev->kind == WK_CAPI_EV_ECHO_SUPPRESSED || ev->kind == WK_CAPI_EV_REJECTED ||
        ev->kind == WK_CAPI_EV_TEMPO_HINT) {
        if (sc->sv.span_at(ev->time_s) >= 0) {
            ++sc->span_masked;  // covered by the self_voice tag
            return;
        }
    }
    self_emit_user_event(sc, ev);
}

void self_flush(SelfEchoCtx* sc, double cutoff_s, bool all) {
    while (!sc->pending.empty() && (all || sc->pending.front().time_s <= cutoff_s)) {
        const WkCapiEvent ev = sc->pending.front();
        sc->pending.erase(sc->pending.begin());
        self_drain_tags(sc, ev.time_s);
        self_handle_event(sc, &ev);
    }
    self_drain_tags(sc, all ? 1e30 : cutoff_s);
}

void self_raw_event(const WkCapiEvent* ev, void* user) {
    if (!ev || !user) return;
    static_cast<SelfEchoCtx*>(user)->pending.push_back(*ev);
}

struct JsonlOutput {
    uint64_t delivered_rows = 0;
    bool failed = false;
};

void jsonl_sink(const char* line, size_t len, void* user) {
    auto& out = *static_cast<JsonlOutput*>(user);
    if (out.failed) return;
    size_t offset = 0;
    // Direct writes retain the exact unwritten suffix on EINTR. stdio fflush
    // can discard buffered bytes when SIGINT interrupts a full stdout pipe.
    // A graceful stop preserves pending rows, so the consumer must keep
    // draining stdout until the ended row; closing the pipe is a failure.
    while (offset < len) {
#ifdef _WIN32
        const int n = _write(_fileno(stdout), line + offset, (unsigned int)(len - offset));
#else
        const ssize_t n = ::write(STDOUT_FILENO, line + offset, len - offset);
#endif
        if (n > 0) {
            offset += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            out.failed = true;
            g_stop = 1;
            return;
        }
    }
    ++out.delivered_rows;
}

void quiet_sink(const char* line, size_t len, void* user) {
    (void)line;
    (void)len;
    (void)user;
}

// Pace a file/synth stream to real time (16 kHz = 16 samples per ms).
void pace_to_realtime(std::chrono::steady_clock::time_point t0, uint64_t samples) {
    const auto target = std::chrono::microseconds((int64_t)((double)samples * 1000000.0 / 16000.0));
    const auto elapsed = std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now() - t0);
    if (target > elapsed) {
        std::this_thread::sleep_for(target - elapsed);
    }
}

}  // namespace

// ---- `wkhush synth`: built-in Korean physical prompt synthesizer --------------
// Opt-in subcommand; the existing --shorthand paths above are untouched.
namespace {

constexpr size_t kMaxSynthTextBytes = 4096;
constexpr size_t kMaxSynthSamples = 16000ULL * 600ULL;  // 10 minutes cap

void print_synth_usage(FILE* f) {
    std::fprintf(
        f,
        "wkhush synth - built-in deterministic Korean physical prompt synthesizer\n"
        "\n"
        "usage:\n"
        "  wkhush synth --text \"<UTF-8 text>\" [--out FILE.wav]\n"
        "               [--age-group adult_male|adult_female|child|elder_male|elder_female]\n"
        "               [--f0-hz HZ] [--breathy-ratio 0..1] [--tempo 0.25..4] [--tract-len-cm CM]\n"
        "               [--seed U64] [--prompt-mode] [--wall-loss 0..1]\n"
        "               [--speaker-hint 0..255] [--ortho-voice 0|1|2]\n"
        "               [--pitch-track \"220,330,440\"|\"C4,D4,E4\"]\n"
        "               [--natural-glottal] [--residual-v2] [--h1-boost X] [--h2-boost X]\n"
        "               [--f0-contour]\n"
        "\n"
        "options:\n"
        "  --text TEXT        UTF-8 Hangul prompt; Hangul syllables are auto-decomposed\n"
        "                     (19 initial x 21 medial x 28 final); non-Hangul chars become pauses\n"
        "  --out FILE.wav     write a 16 kHz mono PCM16 WAV (never commit WAV files)\n"
        "  --age-group NAME   adult_male (17.5 cm, f0 120) default | adult_female (14.1, 210) |\n"
        "                     child (10.8, 280) | elder_male (17.8, 105) | elder_female (14.4, 190)\n"
        "  --f0-hz HZ         0 = pure voiceless whisper (breathy 1.0); default = age preset\n"
        "  --breathy-ratio R  0 voiced .. 1 pure breath noise (default 0.35)\n"
        "  --tempo X          duration scale 0.25..4.0 (default 1.0)\n"
        "  --tract-len-cm CM  vocal tract length override (default by age group)\n"
        "  --seed U64         deterministic noise seed (default 20261230)\n"
        "  --prompt-mode      clean prompt listening: comma 130 ms / sentence 240 ms pauses,\n"
        "                     auto wall-loss 0.4 and clean fades\n"
        "  --wall-loss W      0..1 soft oral-wall loss: F1-weighted bandwidth widening\n"
        "                     (B1>B2>B3>B4) + 1st-order high-frequency tissue low-pass\n"
        "                     (default 0.0; prompt-mode default 0.4; explicit value wins)\n"
        "  --speaker-hint H   coarse inverse of a wkhush speaker_hint byte (0..255):\n"
        "                     bc1 nibble -> shelf / relative tract length / f0 scale,\n"
        "                     bc2 nibble -> breathy ratio (1-byte approximation, not identity)\n"
        "  --ortho-voice V    inverse of #1654 --ortho voice 2 bits: 0 voiceless whisper,\n"
        "                     1 breathy (~0.5), 2 voiced (~0.0)\n"
        "  --pitch-track LIST per-syllable f0 in Hz (\"220,330,440\") or note names\n"
        "                     (\"C4,D4,E4\", A4=440 Hz); 0 = whispered syllable; the last\n"
        "                     note repeats; 35 ms portamento joins voiced syllables\n"
        "  --natural-glottal  opt-in residual rank-1 repair: glottal H1 x 1.35 / H2 x 1.1\n"
        "                     (adult_female preset stays 210 Hz; v2.1 real-human calibration)\n"
        "  --residual-v2      opt-in residual rank-2/3 bundle (implies --natural-glottal):\n"
        "                     harmonics to 7.6 kHz, parallel F5/F6 (3.3/5.5 kHz) high-band\n"
        "                     branch with radiation pre-emphasis, attack-localized breath\n"
        "                     gating, 35 ms vowel attack / 90 ms release, natural f0\n"
        "                     declination capped at -0.5 semitone\n"
        "  --h1-boost X       fine-tune the H1 weight (0.25..4.0; default 1.35 with\n"
        "                     natural glottal; H2 follows 1 + (X-1)*0.3125 unless --h2-boost)\n"
        "  --h2-boost X       fine-tune the H2 weight (0.25..4.0; default 1.1)\n"
        "  --f0-contour       force the natural f0 declination contour on (auto-on with\n"
        "                     --residual-v2; an explicit --pitch-track always wins)\n"
        "\n"
        "Precedence: explicit --f0-hz/--breathy-ratio/--tract-len-cm > --ortho-voice >\n"
        "--speaker-hint > --age-group.  --pitch-track overrides the per-syllable f0 and\n"
        "cannot be combined with --f0-hz.  --f0-hz 0 needs --breathy-ratio 1.0 if given.\n"
        "stdout: one JSON line with samples, duration_ms, rms_dbfs, sha256 (of the int16\n"
        "little-endian PCM bytes) and voiced_mode (\"voiced\" or \"voiceless\").\n");
}

bool parse_double_full(const char* s, double* out) {
    if (!s || !*s) return false;
    char* end = nullptr;
    const double v = std::strtod(s, &end);
    if (!end || *end != '\0' || !std::isfinite(v)) return false;
    *out = v;
    return true;
}

bool parse_i64_full(const char* s, long long* out) {
    if (!s || !*s) return false;
    char* end = nullptr;
    const long long v = std::strtoll(s, &end, 10);
    if (!end || *end != '\0') return false;
    *out = v;
    return true;
}

bool parse_u64_full(const char* s, uint64_t* out) {
    if (!s || !*s || s[0] == '-') return false;
    char* end = nullptr;
    const unsigned long long v = std::strtoull(s, &end, 10);
    if (!end || *end != '\0') return false;
    *out = (uint64_t)v;
    return true;
}

const char* kAgeNames[5] = {"adult_male", "adult_female", "child", "elder_male", "elder_female"};

bool write_wav16(const char* path, const std::vector<uint8_t>& le_pcm) {
    FILE* f = std::fopen(path, "wb");
    if (!f) return false;
    const uint32_t data_size = (uint32_t)le_pcm.size();
    uint8_t hdr[44];
    auto put32 = [&](int off, uint32_t v) {
        hdr[off] = (uint8_t)(v & 0xFF);
        hdr[off + 1] = (uint8_t)((v >> 8) & 0xFF);
        hdr[off + 2] = (uint8_t)((v >> 16) & 0xFF);
        hdr[off + 3] = (uint8_t)((v >> 24) & 0xFF);
    };
    auto put16 = [&](int off, uint16_t v) {
        hdr[off] = (uint8_t)(v & 0xFF);
        hdr[off + 1] = (uint8_t)((v >> 8) & 0xFF);
    };
    std::memcpy(hdr, "RIFF", 4);
    put32(4, 36u + data_size);
    std::memcpy(hdr + 8, "WAVEfmt ", 8);
    put32(16, 16);
    put16(20, 1);       // PCM
    put16(22, 1);       // mono
    put32(24, 16000);   // sample rate
    put32(28, 32000);   // byte rate
    put16(32, 2);       // block align
    put16(34, 16);      // bits
    std::memcpy(hdr + 36, "data", 4);
    put32(40, data_size);
    bool ok = std::fwrite(hdr, 1, 44, f) == 44;
    if (ok && data_size > 0) ok = std::fwrite(le_pcm.data(), 1, data_size, f) == data_size;
    if (std::fclose(f) != 0) ok = false;
    return ok;
}

int run_synth_cli(int argc, char** argv) {
    WkSynthKoreanConfigV2 cfg2;
    wk_synth_korean_config_default_v2(&cfg2);
    WkSynthKoreanConfig& cfg = cfg2.base;
    bool help = false;
    bool has_text = false, has_out = false, has_f0 = false, has_br = false;
    bool has_tempo = false, has_tract = false, has_seed = false, has_wall = false;
    bool has_hint = false, has_ortho = false, has_pitch = false, has_age = false;
    std::string text, out_path, pitch_str, age_name;

    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        auto need = [&](const char* flag) -> const char* {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "wkhush synth: %s requires a value\n", flag);
                return nullptr;
            }
            return argv[++i];
        };
        if (a == "--help" || a == "-h") {
            help = true;
        } else if (a == "--prompt-mode") {
            cfg.prompt_mode = 1;
        } else if (a == "--text") {
            const char* v = need("--text");
            if (!v) return 2;
            text = v;
            has_text = true;
        } else if (a == "--out") {
            const char* v = need("--out");
            if (!v) return 2;
            out_path = v;
            has_out = true;
        } else if (a == "--age-group") {
            const char* v = need("--age-group");
            if (!v) return 2;
            age_name = v;
            has_age = true;
        } else if (a == "--f0-hz") {
            const char* v = need("--f0-hz");
            if (!v) return 2;
            double x = 0.0;
            if (!parse_double_full(v, &x) || x < 0.0 || x > 1500.0) {
                std::fprintf(stderr, "wkhush synth: --f0-hz needs 0..1500 Hz\n");
                return 2;
            }
            cfg.f0_hz = x;
            has_f0 = true;
        } else if (a == "--breathy-ratio") {
            const char* v = need("--breathy-ratio");
            if (!v) return 2;
            double x = 0.0;
            if (!parse_double_full(v, &x) || x < 0.0 || x > 1.0) {
                std::fprintf(stderr, "wkhush synth: --breathy-ratio needs 0..1\n");
                return 2;
            }
            cfg.breathy_ratio = x;
            has_br = true;
        } else if (a == "--tempo") {
            const char* v = need("--tempo");
            if (!v) return 2;
            double x = 0.0;
            if (!parse_double_full(v, &x) || x < 0.25 || x > 4.0) {
                std::fprintf(stderr, "wkhush synth: --tempo needs 0.25..4.0\n");
                return 2;
            }
            cfg.tempo = x;
            has_tempo = true;
        } else if (a == "--tract-len-cm") {
            const char* v = need("--tract-len-cm");
            if (!v) return 2;
            double x = 0.0;
            if (!parse_double_full(v, &x) || x < 6.0 || x > 30.0) {
                std::fprintf(stderr, "wkhush synth: --tract-len-cm needs 6..30 cm\n");
                return 2;
            }
            cfg.tract_len_cm = x;
            has_tract = true;
        } else if (a == "--seed") {
            const char* v = need("--seed");
            if (!v) return 2;
            uint64_t x = 0;
            if (!parse_u64_full(v, &x)) {
                std::fprintf(stderr, "wkhush synth: --seed needs an unsigned 64-bit integer\n");
                return 2;
            }
            cfg.seed = x;
            has_seed = true;
        } else if (a == "--wall-loss") {
            const char* v = need("--wall-loss");
            if (!v) return 2;
            double x = 0.0;
            if (!parse_double_full(v, &x) || x < 0.0 || x > 1.0) {
                std::fprintf(stderr, "wkhush synth: --wall-loss needs 0..1\n");
                return 2;
            }
            cfg.wall_loss = x;
            has_wall = true;
        } else if (a == "--speaker-hint") {
            const char* v = need("--speaker-hint");
            if (!v) return 2;
            long long x = 0;
            if (!parse_i64_full(v, &x) || x < 0 || x > 255) {
                std::fprintf(stderr, "wkhush synth: --speaker-hint needs 0..255\n");
                return 2;
            }
            cfg.speaker_hint = (int32_t)x;
            has_hint = true;
        } else if (a == "--ortho-voice") {
            const char* v = need("--ortho-voice");
            if (!v) return 2;
            long long x = 0;
            if (!parse_i64_full(v, &x) || x < 0 || x > 2) {
                std::fprintf(stderr, "wkhush synth: --ortho-voice needs 0, 1 or 2\n");
                return 2;
            }
            cfg.ortho_voice = (int32_t)x;
            has_ortho = true;
        } else if (a == "--pitch-track") {
            const char* v = need("--pitch-track");
            if (!v) return 2;
            pitch_str = v;
            has_pitch = true;
        } else if (a == "--natural-glottal") {
            cfg2.natural_glottal = 1;
        } else if (a == "--residual-v2") {
            cfg2.residual_v2 = 1;
        } else if (a == "--f0-contour") {
            cfg2.f0_contour = 1;
        } else if (a == "--h1-boost" || a == "--h2-boost") {
            const char* v = need(a.c_str());
            if (!v) return 2;
            double x = 0.0;
            if (!parse_double_full(v, &x) || x < 0.25 || x > 4.0) {
                std::fprintf(stderr, "wkhush synth: %s needs 0.25..4.0\n", a.c_str());
                return 2;
            }
            if (a == "--h1-boost") cfg2.h1_boost = x;
            else cfg2.h2_boost = x;
        } else {
            std::fprintf(stderr, "wkhush synth: unknown argument (see `wkhush synth --help`)\n");
            return 2;
        }
    }
    (void)has_seed;
    (void)has_age;
    (void)has_hint;
    (void)has_ortho;
    (void)has_tempo;
    (void)has_tract;
    (void)has_wall;
    if (help) {
        print_synth_usage(stdout);
        return 0;
    }
    if (!has_text || text.empty()) {
        std::fprintf(stderr, "wkhush synth: --text is required (see `wkhush synth --help`)\n");
        return 2;
    }
    if (text.size() > kMaxSynthTextBytes) {
        std::fprintf(stderr, "wkhush synth: --text is too long (%zu > %zu bytes)\n", text.size(), kMaxSynthTextBytes);
        return 2;
    }
    if (has_age) {
        int found = -1;
        for (int k = 0; k < 5; ++k) {
            if (age_name == kAgeNames[k]) found = k;
        }
        if (found < 0) {
            std::fprintf(stderr, "wkhush synth: unknown --age-group (see `wkhush synth --help`)\n");
            return 2;
        }
        cfg.age_group = found;
    }
    if (has_f0 && cfg.f0_hz == 0.0 && has_br && cfg.breathy_ratio != 1.0) {
        std::fprintf(stderr, "wkhush synth: --f0-hz 0 (voiceless) requires --breathy-ratio 1.0\n");
        return 2;
    }
    if (has_f0 && has_pitch) {
        std::fprintf(stderr, "wkhush synth: --pitch-track cannot be combined with --f0-hz\n");
        return 2;
    }
    std::vector<double> pitch;
    if (has_pitch) {
        size_t cap = 1;
        for (char c : pitch_str) {
            if (c == ',') ++cap;
        }
        if (cap > 1024) {
            std::fprintf(stderr, "wkhush synth: --pitch-track has too many notes (max 1024)\n");
            return 2;
        }
        pitch.assign(cap, 0.0);
        const int pc = wk::ksynth::parse_pitch_track(pitch_str.c_str(), pitch.data(), (int)cap);
        if (pc <= 0) {
            std::fprintf(stderr, "wkhush synth: --pitch-track needs Hz values or note names (e.g. 220,330 or C4,D4)\n");
            return 2;
        }
        pitch.resize((size_t)pc);
        cfg.pitch_hz = pitch.data();
        cfg.pitch_count = pc;
    }

    const size_t total = wk_synth_korean_length_v2(&cfg2, text.c_str());
    if (total == 0) {
        std::fprintf(stderr, "wkhush synth: empty synthesis\n");
        return 1;
    }
    if (total > kMaxSynthSamples) {
        std::fprintf(stderr, "wkhush synth: text is too long (%zu samples > %zu)\n", total, kMaxSynthSamples);
        return 2;
    }
    std::vector<int16_t> pcm(total, 0);
    WkSynthKoreanResult res{};
    const size_t got = wk_synth_korean_pcm_v2(&cfg2, text.c_str(), pcm.data(), pcm.size(), &res);
    if (got != total || res.written != total) {
        std::fprintf(stderr, "wkhush synth: synthesis failed\n");
        return 1;
    }
    std::vector<uint8_t> le(total * 2);
    for (size_t i = 0; i < total; ++i) {
        const uint16_t u = (uint16_t)pcm[i];
        le[2 * i] = (uint8_t)(u & 0xFF);
        le[2 * i + 1] = (uint8_t)((u >> 8) & 0xFF);
    }
    char hex[65];
    wk::ksynth::sha256_hex(le.data(), le.size(), hex);
    if (has_out) {
        if (!write_wav16(out_path.c_str(), le)) {
            std::fprintf(stderr, "wkhush synth: cannot write the WAV file\n");
            return 1;
        }
    }
    std::printf("{\"samples\":%zu,\"duration_ms\":%.2f,\"rms_dbfs\":%.2f,\"sha256\":\"%s\",\"voiced_mode\":\"%s\"}\n",
                res.samples, res.duration_ms, res.rms_dbfs, hex, res.voiced_mode ? "voiced" : "voiceless");
    return 0;
}

}  // namespace

int main(int argc, char** argv) {
#ifdef _WIN32
    // Binary mode: raw PCM on stdin must not be CRLF-translated or truncated at
    // Ctrl-Z, and NDJSON rows on stdout must keep a bare '\n' terminator.
    _setmode(_fileno(stdin), _O_BINARY);
    _setmode(_fileno(stdout), _O_BINARY);
    use_utf8_console();
#endif
    // Opt-in `wkhush synth` subcommand: built-in Korean physical prompt synthesizer.
    // The existing --shorthand CLI below is unchanged.
    if (argc > 1 && std::strcmp(argv[1], "synth") == 0) {
#ifdef _WIN32
        // CRT argv arrives in the ANSI code page; rebuild UTF-8 args from the wide
        // command line so Korean --text survives on Windows.
        std::vector<std::string> wargs = wide_argv_utf8();
        std::vector<char*> wptr;
        wptr.reserve(wargs.size());
        for (auto& s : wargs) wptr.push_back(s.data());
        if (wptr.size() >= 2) return run_synth_cli((int)wptr.size() - 1, wptr.data() + 1);
#endif
        return run_synth_cli(argc - 1, argv + 1);
    }
    Options opt;
    const int pr = parse_args(argc, argv, &opt);
    if (pr != 0) return pr;
    if (opt.help) {
        print_usage(stdout);
        return 0;
    }
    if (opt.version) {
        std::printf("wkhush %s (wk-shorthand ABI %d, pipe schema %d)\n", kWkhushVersion,
                    (int)wk_shorthand_abi_version(), (int)wk_pipe_schema_version());
        return 0;
    }

    const Config* cfg = find_config(opt.config_name.c_str());
    if (!cfg) return 2;  // already validated

    install_signal_handlers(opt.jsonl);

    WkRunnerConfig rc;
    wk_config_default(&rc);
    rc.mode_baseline = cfg->baseline;
    rc.n_words = cfg->n_words;
    rc.echo_shadow = cfg->echo_shadow;
    rc.collect_events = 1;
    rc.phase0 = opt.phase0 ? 1 : 0;
    rc.tempo_adapt = opt.tempo_adapt ? 1 : 0;

    WkRunnerHandle* h = wk_runner_create(&rc);
    if (!h) {
        std::fprintf(stderr, "wkhush: runner create failed\n");
        return 1;
    }

    CliCtx ctx;
    ctx.text = !opt.jsonl;
    ctx.speak = opt.speak;
    ctx.out = stdout;

    // The pipe is always attached: stdout rows in --jsonl mode, a quiet sink in
    // text mode (so both modes share the same stats/seq path).
    WkPipeConfig pc;
    wk_pipe_config_default(&pc);
    SelfEchoCtx sc;
    sc.enabled = opt.self_echo;
    sc.cli = &ctx;
    WkPipe* manual_pipe = nullptr;
    JsonlOutput jsonl_output;
    if (opt.self_echo) {
        // Self-echo mode: core events are buffered in the CLI so the suppressor
        // can classify them before a row is written; the pipe is driven by hand.
        manual_pipe = wk_pipe_create(&pc, opt.jsonl ? &jsonl_sink : &quiet_sink, &jsonl_output);
        if (!manual_pipe) {
            std::fprintf(stderr, "wkhush: pipe create failed\n");
            wk_runner_destroy(h);
            return 1;
        }
        wk_pipe_set_self_voice(manual_pipe, 1);
        if (opt.fingerprints) wk_pipe_set_fingerprints(manual_pipe, 1);
        if (opt.phase0) wk_pipe_set_phase0(manual_pipe, 1);
        if (opt.hint_calib) wk_pipe_set_hint_calib(manual_pipe, 1);
        sc.pipe = manual_pipe;
        wk_runner_set_callback(h, &self_raw_event, &sc);
    } else {
        if (!wk_runner_enable_pipe(h, &pc, opt.jsonl ? &jsonl_sink : &quiet_sink, &jsonl_output)) {
            std::fprintf(stderr, "wkhush: enable pipe failed\n");
            wk_runner_destroy(h);
            return 1;
        }
        if (opt.fingerprints) wk_runner_set_pipe_fingerprints(h, 1);
        if (opt.phase0) wk_runner_set_pipe_phase0(h, 1);
        if (opt.hint_calib) wk_runner_set_pipe_hint_calib(h, 1);
        if (ctx.text || ctx.speak) wk_runner_set_callback(h, &cli_event, &ctx);
    }

    // ---- source setup -----------------------------------------------------
    std::string source_desc;
    std::vector<int16_t> synth_pcm;
    bool synth_loop = false;
    bool scenario_mode = false;
    wk::sv::scenario::Scenario scenario;
    FILE* in = nullptr;
    uint64_t wav_remaining = 0;  // bytes left in the data chunk, when its size is known
    bool wav_sized = false;      // false = unknown size (0 or 0xFFFFFFFF, a streamed header): read until EOF
    int wav_channels = 1;
    const size_t chunk = opt.chunk;

    switch (opt.source) {
        case Options::Source::Synth: {
            SynthKind kind;
            find_synth(opt.synth_name, &kind);
            if (kind == SynthKind::Scenario) {
                scenario = wk::sv::scenario::build(opt.synth_name);
                synth_pcm = scenario.input;
                scenario_mode = true;
            } else {
                synth_pcm = build_synth(kind, opt.synth_name);
            }
            synth_loop = kind == SynthKind::Loop;
            source_desc = "synth:" + opt.synth_name;
            break;
        }
        case Options::Source::Raw:
            in = std::fopen(opt.path.c_str(), "rb");
            source_desc = "raw";
            break;
        case Options::Source::Wav: {
            in = std::fopen(opt.path.c_str(), "rb");
            if (in) {
                uint64_t off = 0, len = 0;
                int ch = 1;
                std::string err;
                if (!parse_wav_header(in, &off, &len, &ch, &err)) {
                    std::fprintf(stderr, "wkhush: input file: %s\n", err.c_str());
                    std::fclose(in);
                    wk_runner_destroy(h);
                    return 2;
                }
                wav_remaining = len;
                wav_sized = len != 0;
                wav_channels = ch;
                source_desc = "wav";
            }
            break;
        }
        case Options::Source::Stdin:
            in = stdin;
            source_desc = "stdin";
            break;
        case Options::Source::None:
            break;
    }
    if ((opt.source == Options::Source::Raw || opt.source == Options::Source::Wav) && !in) {
        std::fprintf(stderr, "wkhush: cannot open the input file\n");
        wk_runner_destroy(h);
        return 2;
    }
    if (opt.source == Options::Source::Raw) {
        // raw s16le: byte size is unknown up front; read until EOF
    }
    if (opt.source == Options::Source::Synth && synth_pcm.empty()) {
        std::fprintf(stderr, "wkhush: synth generation failed\n");
        wk_runner_destroy(h);
        return 1;
    }

    // Scenario mode: the silent loopback scenario already knows what wkhush
    // spoke; load those reference markers through the same memory-only ring the
    // --speak hook uses (no auto reference from accepted user syllables here).
    if (opt.self_echo && scenario_mode) {
        for (const auto& sp : scenario.speaks) {
            sc.sv.add_reference(sp.id, sp.onset_s, sp.pcm.data(), sp.pcm.size());
        }
        sc.scenario_refs = true;
    }

    // ---- stream -----------------------------------------------------------
    std::vector<int16_t> buf(chunk);
    std::vector<int16_t> wav_buf(chunk * 2);  // stereo frames = 2 samples per channel
    std::vector<int16_t> downmix;
    uint64_t fed_samples = 0;
    const bool realtime = !opt.fast && opt.source != Options::Source::Stdin;
    const auto t0 = std::chrono::steady_clock::now();

    auto feed_chunk = [&](const int16_t* pcm, size_t n) {
        wk_runner_feed(h, pcm, n);
        fed_samples += n;
        if (opt.self_echo) {
            sc.sv.feed(pcm, n);
            self_flush(&sc, sc.sv.stream_time_s() - kSelfHoldS, false);
        }
    };

    if (opt.source == Options::Source::Synth) {
        size_t off = 0;
        while (!g_stop && (synth_loop || off < synth_pcm.size())) {
            size_t n = synth_pcm.size() - off;
            if (n > chunk) n = chunk;
            feed_chunk(synth_pcm.data() + off, n);
            off += n;
            if (synth_loop && off >= synth_pcm.size()) off = 0;
            if (realtime) pace_to_realtime(t0, fed_samples);
        }
    } else if (opt.source == Options::Source::Wav) {
        const size_t frame_bytes = (size_t)wav_channels * 2;
        while (!g_stop) {
            size_t frames = chunk;
            if (wav_sized) {
                const uint64_t left_frames = wav_remaining / frame_bytes;
                if (left_frames == 0) break;
                if (frames > left_frames) frames = (size_t)left_frames;
            }
            const size_t got = std::fread(wav_buf.data(), frame_bytes, frames, in);
            if (got == 0) break;
            const size_t got_bytes = got * frame_bytes;
            if (wav_sized) {
                wav_remaining = wav_remaining > got_bytes ? wav_remaining - got_bytes : 0;
            }
            if (wav_channels == 1) {
                feed_chunk(wav_buf.data(), got);
            } else {
                downmix.resize(got);
                for (size_t i = 0; i < got; ++i) {
                    const int32_t l = wav_buf[2 * i];
                    const int32_t r = wav_buf[2 * i + 1];
                    downmix[i] = (int16_t)((l + r) / 2);
                }
                feed_chunk(downmix.data(), got);
            }
            if (realtime) pace_to_realtime(t0, fed_samples);
        }
    } else {
        // stdin (follows the producer's timing) or --raw (paced like a file)
        while (!g_stop) {
            const size_t got = std::fread(buf.data(), sizeof(int16_t), chunk, in);
            if (got == 0) break;
            feed_chunk(buf.data(), got);
            if (realtime) pace_to_realtime(t0, fed_samples);
        }
    }

    const bool stopped_by_signal = g_stop != 0;

    wk_runner_flush_partial(h);
    int ended = 0;
    if (opt.self_echo) {
        sc.sv.flush_partial();
        sc.sv.finalize_pending();
        self_flush(&sc, 0.0, true);
        ended = wk_pipe_finish(manual_pipe);
    } else {
        ended = wk_runner_finish_pipe(h);
    }

    if (ctx.text) {
        if (ctx.has_syllable || (opt.self_echo && ctx.events > 0)) {
            char tbuf[32];
            print_time(tbuf, sizeof(tbuf), ctx.last_time_s);
            std::fprintf(stdout, "[%s] end\n", tbuf);
            std::fflush(stdout);
        }
    }

    WkRunnerStats st;
    wk_runner_get_stats(h, &st);
    const WkPipe* pipe = opt.self_echo ? manual_pipe : wk_runner_pipe(h);
    const uint64_t rows = wk_pipe_rows_emitted(pipe);

    std::fprintf(stderr,
                 "wkhush: source=%s config=%s rows=%llu (syl=%lld rej=%lld echo=%lld tempo=%lld ended=%d) "
                 "audio=%.2fs stop=%s\n",
                 source_desc.c_str(), cfg->name, (unsigned long long)rows, (long long)st.accepted,
                 (long long)st.rejected_votes, (long long)st.echo_suppressed, (long long)st.n_tempo_hints,
                 ended, (double)fed_samples / 16000.0, jsonl_output.failed ? "output_error" : (stopped_by_signal ? "signal" : "eof"));
    if (opt.self_echo) {
        std::fprintf(stderr,
                     "wkhush-self: refs_added=%lld refs_in_ring=%d self_tags=%d self_drop=%d self_keep=%d "
                     "span_masked=%d feature_cand=%lld wave_rej=%lld\n",
                     (long long)sc.sv.refs_added(), sc.sv.refs_in_ring(), sc.self_tags, sc.self_drops,
                     sc.self_keeps, sc.span_masked, (long long)sc.sv.feature_candidates(),
                     (long long)sc.sv.wave_rejected());
    }
    if (opt.phase0) {
        const long long onset_fft = (long long)st.onset_fft_count;
        const long long syl = (long long)st.accepted;
        const double ratio = syl > 0 ? (double)onset_fft / (double)syl
                                     : (onset_fft == 0 ? 1.0 : 0.0);
        std::fprintf(stderr, "wkhush-phase0: onset_fft=%lld syllables=%lld ratio=%.3f\n", onset_fft, syl,
                     ratio);
    }
    WkResonanceStats rs{};
    wk_runner_get_resonance_stats(h, &rs);
    std::fprintf(stderr, "wkhush-resonance: candidates=%llu rise=%llu flux=%llu shape=%llu strict=%llu rhythm=%llu peak=%u cap=%llu\n",
                 (unsigned long long)rs.spawned, (unsigned long long)rs.rise, (unsigned long long)rs.flux,
                 (unsigned long long)rs.shape, (unsigned long long)rs.strict_shape, (unsigned long long)rs.rhythm,
                 rs.peak, (unsigned long long)rs.cap_evictions);
    if (jsonl_output.failed) {
        std::fprintf(stderr, "wkhush: stdout delivery failed: delivered=%llu produced=%llu\n",
                     (unsigned long long)jsonl_output.delivered_rows, (unsigned long long)rows);
    }
    std::fflush(stderr);

    if (in && in != stdin) std::fclose(in);
    if (manual_pipe) wk_pipe_destroy(manual_pipe);
    wk_runner_destroy(h);
    return jsonl_output.failed ? 1 : 0;
}
