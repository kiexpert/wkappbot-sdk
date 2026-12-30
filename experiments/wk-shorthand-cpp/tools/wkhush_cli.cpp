// tools/wkhush_cli.cpp — wkhush: thin multi-platform CLI over the WK Shorthand
// C ABI (wk_shorthand_capi.cpp) + the opt-in NDJSON pipe (wk_shorthand_pipe.cpp).
//
//   wkhush --shorthand [--jsonl] [--fingerprints] [--phase0] [--tempo-adapt]
//          [--hint-calib] [--speak]
//          [--wav FILE | --raw FILE | --synth NAME | --stdin]
//          [--config NAME] [--chunk SAMPLES] [--fast]
//   wkhush --token-spec [WORD | ortho C H V | tier NAME [HITS] | hits OFFICIAL LOCAL]
//   wkhush --version
//   wkhush --help
//
// --token-spec: offline token utility over the single-source header
//              wk_token_spec.hpp (no audio, no runner): summary + self-check,
//              Rank15 word decode, ortho 5-bit pack, tier weight / hit helpers.
//              The stream path and its output are not affected.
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
#include "wk_shorthand_capi.h"
#include "wk_shorthand_pipe.h"
#include "wk_token_spec.hpp"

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
        "  wkhush --token-spec [WORD | ortho C H V | tier NAME [HITS] | hits OFFICIAL LOCAL]\n"
        "  wkhush --version\n"
        "  wkhush --help\n"
        "\n"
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
        "  --token-spec    offline token-spec utility over wk_token_spec.hpp (no audio):\n"
        "                  no argument = spec summary + self-check; WORD (16-bit hex or\n"
        "                  decimal) = base15 / non_t0_resonance / B2_drop7_rank decode;\n"
        "                  'ortho C H V' = pack the 5-bit ortho token; 'tier NAME [HITS]'\n"
        "                  = tier weight + promoted hits; 'hits OFFICIAL LOCAL' = joined\n"
        "                  verified hit total\n"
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
    bool token_spec = false;
    std::vector<std::string> token_args;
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
    // --token-spec takes bare positional arguments (WORD / ortho C H V / tier ...).
    bool token_spec_mode = false;
    for (int i = 1; i < argc; ++i) {
        if (std::strcmp(argv[i], "--token-spec") == 0) token_spec_mode = true;
    }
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
        } else if (a == "--token-spec") {
            o->token_spec = true;
        } else if (token_spec_mode && a.rfind("--", 0) != 0) {
            o->token_args.push_back(a);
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
    if (o->token_spec) {
        if (o->shorthand || o->jsonl || o->fingerprints || o->phase0 || o->tempo_adapt || o->hint_calib ||
            o->speak || o->self_echo || o->source != Options::Source::None) {
            std::fprintf(stderr, "wkhush: --token-spec cannot be combined with stream flags\n");
            return 2;
        }
        return 0;  // the token utility validates its own arguments
    }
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

// ---- --token-spec: offline utility over wk_token_spec.hpp ------------------
// No audio is read and no runner exists in this mode, so the stream path and
// its output stay byte-identical.  Every value printed here comes from the
// inline functions of the single-source header.

bool parse_u32_arg(const char* s, std::uint32_t* out) {
    if (!s || !*s) return false;
    int base = 10;
    const char* p = s;
    if (s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) {
        base = 16;
        p = s + 2;
    }
    if (!*p) return false;
    errno = 0;
    char* end = nullptr;
    const unsigned long long v = std::strtoull(p, &end, base);
    if (end == p || *end != '\0' || errno == ERANGE || v > 0xFFFFFFFFULL) return false;
    *out = static_cast<std::uint32_t>(v);
    return true;
}

// A token word is a 16-bit value: 0x8001 / 32769 / -32767 (int16 view).
bool parse_token_word_arg(const char* s, std::uint16_t* out) {
    if (!s || !*s) return false;
    if (s[0] == '-') {
        if (s[1] == '0' && (s[2] == 'x' || s[2] == 'X')) return false;
        errno = 0;
        char* end = nullptr;
        const long long v = std::strtoll(s, &end, 10);
        if (end == s || *end != '\0' || errno == ERANGE || v < -32768 || v > -1) return false;
        *out = static_cast<std::uint16_t>(v & 0xFFFF);
        return true;
    }
    std::uint32_t v = 0;
    if (!parse_u32_arg(s, &v) || v > 0xFFFFu) return false;
    *out = static_cast<std::uint16_t>(v);
    return true;
}

bool parse_tier_arg(const char* s, Tier* out) {
    if (std::strcmp(s, "official_verified") == 0) { *out = Tier::OfficialVerified; return true; }
    if (std::strcmp(s, "local_corrected") == 0) { *out = Tier::LocalCorrected; return true; }
    if (std::strcmp(s, "local_asr") == 0) { *out = Tier::LocalAsr; return true; }
    if (std::strcmp(s, "exp_sandbox") == 0) { *out = Tier::ExpSandbox; return true; }
    return false;
}

const char* tier_name_arg(Tier t) {
    switch (t) {
        case Tier::OfficialVerified: return "official_verified";
        case Tier::LocalCorrected: return "local_corrected";
        case Tier::LocalAsr: return "local_asr";
        case Tier::ExpSandbox: return "exp_sandbox";
    }
    return "unknown";
}

// Exercises every inline function of the header against fixed expectations.
bool token_spec_selfcheck() {
    bool ok = kTokenBaseMask == 0x7FFFu && kTokenResonanceBit == 0x8000u && kTokenBaseBits == 15;
    const std::uint16_t bases[] = {0u, 1u, 0x029Cu, 0x7FFFu};
    for (const std::uint16_t b : bases) {
        for (int r = 0; r < 2; ++r) {
            const std::int16_t packed = wk_token_pack(b, r != 0);
            if (wk_token_base(packed) != b) ok = false;
            if (wk_token_is_resonance(packed) != (r != 0)) ok = false;
            if ((packed < 0) != (r != 0)) ok = false;  // int16 sign is the flag
        }
    }
    if (wk_token_drop_band0_base(0x029Cu) != 0x14E0u) ok = false;
    if (wk_token_drop_band0(0x029Cu) != 0x14E0u) ok = false;
    if (wk_token_drop_band0(0x8000u) != 0x8000u) ok = false;  // bit 15 preserved
    for (unsigned c = 0; c < 4u; ++c) {
        for (unsigned h = 0; h < 2u; ++h) {
            for (unsigned v = 0; v < 4u; ++v) {
                const std::uint8_t o = wk_ortho_pack(static_cast<std::uint8_t>(c), static_cast<std::uint8_t>(h),
                                                      static_cast<std::uint8_t>(v));
                if (o != static_cast<std::uint8_t>((c << 3) | (h << 2) | v)) ok = false;
                if (wk_ortho_coda(o) != c || wk_ortho_hell(o) != h || wk_ortho_voice(o) != v) ok = false;
            }
        }
    }
    if (wk_tier_weight(Tier::OfficialVerified) != 3u || wk_tier_weight(Tier::LocalCorrected) != 2u ||
        wk_tier_weight(Tier::LocalAsr) != 1u || wk_tier_weight(Tier::ExpSandbox) != 0u)
        ok = false;
    if (wk_total_hits(0xFFFFFFFFu, 0xFFFFFFFFu) != 0x1FFFFFFFEULL) ok = false;
    if (wk_promoted_verified_hits(Tier::ExpSandbox, 42u) != 0u) ok = false;
    if (wk_promoted_verified_hits(Tier::LocalAsr, 42u) != 0u) ok = false;
    if (wk_promoted_verified_hits(Tier::LocalCorrected, 42u) != 42u) ok = false;
    if (wk_promoted_verified_hits(Tier::OfficialVerified, 42u) != 42u) ok = false;
    return ok;
}

int token_spec_main(const std::vector<std::string>& args) {
    if (args.empty()) {
        const bool ok = token_spec_selfcheck();
        std::printf("token-spec: base_bits=%d base_mask=0x%04x resonance_bit=0x%04x\n", kTokenBaseBits,
                    static_cast<unsigned>(kTokenBaseMask), static_cast<unsigned>(kTokenResonanceBit));
        std::printf("drop7: entries=%llu sample_029c=0x%04x sample_8000=0x%04x\n",
                    static_cast<unsigned long long>(wk_token_drop7_lut().size()),
                    static_cast<unsigned>(wk_token_drop_band0(0x029Cu)),
                    static_cast<unsigned>(wk_token_drop_band0(0x8000u)));
        std::printf("ortho: layout=\"cc h vv\" pack_3_1_2=0x%02x\n",
                    static_cast<unsigned>(wk_ortho_pack(3u, 1u, 2u)));
        std::printf("tier: official_verified=%u local_corrected=%u local_asr=%u exp_sandbox=%u\n",
                    static_cast<unsigned>(wk_tier_weight(Tier::OfficialVerified)),
                    static_cast<unsigned>(wk_tier_weight(Tier::LocalCorrected)),
                    static_cast<unsigned>(wk_tier_weight(Tier::LocalAsr)),
                    static_cast<unsigned>(wk_tier_weight(Tier::ExpSandbox)));
        std::printf("hits: total_max=0x%llx promoted_exp_sandbox_42=%u\n",
                    static_cast<unsigned long long>(wk_total_hits(0xFFFFFFFFu, 0xFFFFFFFFu)),
                    static_cast<unsigned>(wk_promoted_verified_hits(Tier::ExpSandbox, 42u)));
        std::printf("selfcheck: %s\n", ok ? "ok" : "FAIL");
        return ok ? 0 : 1;
    }
    if (args[0] == "ortho") {
        if (args.size() != 4u) {
            std::fprintf(stderr, "wkhush: --token-spec ortho needs CODA HELL VOICE\n");
            return 2;
        }
        std::uint32_t c = 0, h = 0, v = 0;
        if (!parse_u32_arg(args[1].c_str(), &c) || !parse_u32_arg(args[2].c_str(), &h) ||
            !parse_u32_arg(args[3].c_str(), &v) || c > 3u || h > 1u || v > 3u) {
            std::fprintf(stderr, "wkhush: --token-spec ortho needs coda 0..3, hell 0..1, voice 0..3\n");
            return 2;
        }
        const std::uint8_t o = wk_ortho_pack(static_cast<std::uint8_t>(c), static_cast<std::uint8_t>(h),
                                              static_cast<std::uint8_t>(v));
        std::printf("ortho: coda=%u hell=%u voice=%u token=0x%02x bits=%u%u%u%u%u coda_out=%u hell_out=%u "
                    "voice_out=%u\n",
                    c, h, v, static_cast<unsigned>(o), (o >> 4) & 1u, (o >> 3) & 1u, (o >> 2) & 1u, (o >> 1) & 1u,
                    o & 1u, static_cast<unsigned>(wk_ortho_coda(o)), static_cast<unsigned>(wk_ortho_hell(o)),
                    static_cast<unsigned>(wk_ortho_voice(o)));
        return 0;
    }
    if (args[0] == "tier") {
        if (args.size() != 2u && args.size() != 3u) {
            std::fprintf(stderr, "wkhush: --token-spec tier needs NAME [HITS]\n");
            return 2;
        }
        Tier t{};
        if (!parse_tier_arg(args[1].c_str(), &t)) {
            std::fprintf(stderr, "wkhush: --token-spec tier NAME is official_verified | local_corrected | local_asr | "
                                 "exp_sandbox\n");
            return 2;
        }
        if (args.size() == 3u) {
            std::uint32_t hits = 0;
            if (!parse_u32_arg(args[2].c_str(), &hits)) {
                std::fprintf(stderr, "wkhush: --token-spec tier HITS needs 0..4294967295\n");
                return 2;
            }
            std::printf("tier: name=%s weight=%u promoted_hits=%u\n", tier_name_arg(t),
                        static_cast<unsigned>(wk_tier_weight(t)),
                        static_cast<unsigned>(wk_promoted_verified_hits(t, hits)));
        } else {
            std::printf("tier: name=%s weight=%u\n", tier_name_arg(t), static_cast<unsigned>(wk_tier_weight(t)));
        }
        return 0;
    }
    if (args[0] == "hits") {
        if (args.size() != 3u) {
            std::fprintf(stderr, "wkhush: --token-spec hits needs OFFICIAL_HITS LOCAL_HITS\n");
            return 2;
        }
        std::uint32_t official = 0, local = 0;
        if (!parse_u32_arg(args[1].c_str(), &official) || !parse_u32_arg(args[2].c_str(), &local)) {
            std::fprintf(stderr, "wkhush: --token-spec hits needs two 0..4294967295 values\n");
            return 2;
        }
        const std::uint64_t total = wk_total_hits(official, local);
        std::printf("hits: official=%u local=%u total=%llu total_hex=0x%llx\n", official, local,
                    static_cast<unsigned long long>(total), static_cast<unsigned long long>(total));
        return 0;
    }
    if (args.size() != 1u) {
        std::fprintf(stderr, "wkhush: --token-spec takes at most one WORD (or: ortho | tier | hits)\n");
        return 2;
    }
    std::uint16_t w = 0;
    if (!parse_token_word_arg(args[0].c_str(), &w)) {
        std::fprintf(stderr, "wkhush: --token-spec WORD must be a 16-bit word (0x0000..0xFFFF, 0..65535, or "
                             "-32768..-1 as int16)\n");
        return 2;
    }
    const std::uint16_t base = wk_token_base(w);
    std::printf("token: word=0x%04x base15=0x%04x resonance=%u drop7=0x%04x drop7_base=0x%04x\n",
                static_cast<unsigned>(w), static_cast<unsigned>(base),
                wk_token_is_resonance(w) ? 1u : 0u, static_cast<unsigned>(wk_token_drop_band0(w)),
                static_cast<unsigned>(wk_token_drop_band0_base(base)));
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
    if (opt.token_spec) return token_spec_main(opt.token_args);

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
