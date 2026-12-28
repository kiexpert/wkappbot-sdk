// tools/pipe_dump.cpp — replay one 16 kHz mono int16 raw file through the C ABI
// with the opt-in NDJSON pipe attached (schema v1).
//
//   wk_pipe_dump --raw <file.raw> [--config <name>] [--chunk <samples>] [--out <file.ndjson>]
//
// Configs: baseline_echo_off | baseline_echo_on | lattice2_echo_off |
//          lattice3_echo_off | lattice5_echo_off | lattice5_echo_on
//          (default: lattice5_echo_on)
// The NDJSON rows go to stdout, or to --out when given.  A one-line summary
// goes to stderr: rows emitted, per-kind counts, hops processed.
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <cstdlib>
#include <string>
#include <vector>

#include "wk_shorthand_pipe.h"

namespace {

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

bool load_raw(const std::string& path, std::vector<int16_t>& out) {
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) return false;
    out.clear();
    int16_t buf[4096];
    size_t n;
    while ((n = std::fread(buf, sizeof(int16_t), 4096, f)) > 0) out.insert(out.end(), buf, buf + n);
    std::fclose(f);
    return !out.empty();
}

struct FileSink {
    FILE* f = nullptr;
    size_t bytes = 0;
    size_t lines = 0;
};

void file_sink(const char* line, size_t len, void* user) {
    FileSink* s = static_cast<FileSink*>(user);
    if (!s || !s->f) return;
    std::fwrite(line, 1, len, s->f);
    s->bytes += len;
    ++s->lines;
}

}  // namespace

int main(int argc, char** argv) {
    std::string raw_path;
    std::string out_path;
    std::string config_name = "lattice5_echo_on";
    size_t chunk = 4096;

    for (int i = 1; i < argc; ++i) {
        const std::string a = argv[i];
        if (a == "--raw" && i + 1 < argc) {
            raw_path = argv[++i];
        } else if (a == "--out" && i + 1 < argc) {
            out_path = argv[++i];
        } else if (a == "--config" && i + 1 < argc) {
            config_name = argv[++i];
        } else if (a == "--chunk" && i + 1 < argc) {
            long v = std::atol(argv[++i]);
            if (v > 0) chunk = (size_t)v;
        } else {
            std::fprintf(stderr,
                         "usage: wk_pipe_dump --raw <file.raw> [--config <name>] [--chunk <samples>] "
                         "[--out <file.ndjson>]\n");
            return 2;
        }
    }
    if (raw_path.empty()) {
        std::fprintf(stderr,
                     "usage: wk_pipe_dump --raw <file.raw> [--config <name>] [--chunk <samples>] "
                     "[--out <file.ndjson>]\n");
        return 2;
    }
    const Config* cfg = find_config(config_name.c_str());
    if (!cfg) {
        std::fprintf(stderr, "pipe_dump: unknown config %s\n", config_name.c_str());
        return 2;
    }
    std::vector<int16_t> pcm;
    if (!load_raw(raw_path, pcm)) {
        std::fprintf(stderr, "pipe_dump: cannot read %s\n", raw_path.c_str());
        return 2;
    }

    WkRunnerConfig rc;
    wk_config_default(&rc);
    rc.mode_baseline = cfg->baseline;
    rc.n_words = cfg->n_words;
    rc.echo_shadow = cfg->echo_shadow;
    rc.collect_events = 1;

    WkRunnerHandle* h = wk_runner_create(&rc);
    if (!h) {
        std::fprintf(stderr, "pipe_dump: runner create failed\n");
        return 1;
    }

    FileSink fs;
    if (!out_path.empty()) {
        fs.f = std::fopen(out_path.c_str(), "wb");
        if (!fs.f) {
            std::fprintf(stderr, "pipe_dump: cannot write %s\n", out_path.c_str());
            wk_runner_destroy(h);
            return 2;
        }
    }
    WkPipeConfig pc;
    wk_pipe_config_default(&pc);
    if (!wk_runner_enable_pipe(h, &pc, fs.f ? &file_sink : nullptr, fs.f ? &fs : nullptr)) {
        std::fprintf(stderr, "pipe_dump: enable pipe failed\n");
        if (fs.f) std::fclose(fs.f);
        wk_runner_destroy(h);
        return 1;
    }

    size_t hops = 0;
    for (size_t off = 0; off < pcm.size(); off += chunk) {
        const size_t n = (pcm.size() - off < chunk) ? (pcm.size() - off) : chunk;
        hops += wk_runner_feed(h, pcm.data() + off, n);
    }
    hops += (size_t)wk_runner_flush_partial(h);
    wk_runner_finish_pipe(h);

    WkRunnerStats st;
    wk_runner_get_stats(h, &st);
    const WkPipe* pipe = wk_runner_pipe(h);
    const uint64_t emitted = wk_pipe_rows_emitted(pipe);
    const uint64_t filtered = wk_pipe_rows_filtered(pipe);

    if (fs.f) {
        std::fclose(fs.f);
        std::fprintf(stderr,
                     "pipe_dump: config=%s samples=%zu hops=%zu rows=%llu (filtered=%llu) -> %s (%zu bytes)\n",
                     cfg->name, pcm.size(), hops, (unsigned long long)emitted, (unsigned long long)filtered,
                     out_path.c_str(), fs.bytes);
    } else {
        std::fprintf(stderr, "pipe_dump: config=%s samples=%zu hops=%zu rows=%llu (filtered=%llu) -> stdout\n",
                     cfg->name, pcm.size(), hops, (unsigned long long)emitted, (unsigned long long)filtered);
    }
    wk_runner_destroy(h);
    return 0;
}
