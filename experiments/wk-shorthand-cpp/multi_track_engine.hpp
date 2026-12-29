// multi_track_engine.hpp — fan-out multi-threaded engine for N independent
// shorthand tracks (e.g. 50..100 tracks = 50 pairs of ko+en routing slots).
//
// Each track owns one LatticeRunner and one bounded SPSC ring (lock-free,
// power-of-two capacity) of 10 ms AudioChunks.  The caller thread is the single
// producer (push_hop copies one chunk into every track's ring); a pool of
// worker threads consumes its assigned subset of tracks in order.  Zero locks
// on the data path, zero allocations after construction.
#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <deque>
#include <thread>
#include <vector>

#include "lattice_runner.hpp"

namespace wk {

struct AudioChunk {
    int64_t seq = 0;
    int16_t samples[kHop] = {0};
};

class SpscRing {
public:
    static constexpr size_t kCap = 256;   // 2.56 s of 10 ms hops
    static constexpr size_t kMask = kCap - 1;

    bool try_push(const AudioChunk& c) {
        const uint64_t h = head_.load(std::memory_order_relaxed);
        const uint64_t t = tail_.load(std::memory_order_acquire);
        if (h - t >= kCap) return false;
        buf_[h & kMask] = c;
        head_.store(h + 1, std::memory_order_release);
        return true;
    }
    bool try_pop(AudioChunk& out) {
        const uint64_t t = tail_.load(std::memory_order_relaxed);
        const uint64_t h = head_.load(std::memory_order_acquire);
        if (t == h) return false;
        out = buf_[t & kMask];
        tail_.store(t + 1, std::memory_order_release);
        return true;
    }
    size_t size() const {
        const uint64_t h = head_.load(std::memory_order_acquire);
        const uint64_t t = tail_.load(std::memory_order_acquire);
        return (size_t)(h - t);
    }
    bool empty() const { return size() == 0; }

private:
    AudioChunk buf_[kCap];
    std::atomic<uint64_t> head_{0};
    std::atomic<uint64_t> tail_{0};
};

struct EngineTrack {
    int32_t lang = 0;        // 0 = ko, 1 = en, ...
    int32_t worker = 0;
    LatticeRunner runner;
    SpscRing ring;
    std::atomic<uint64_t> processed{0};
    std::atomic<uint64_t> hops_pushed{0};

    EngineTrack() = default;
    // Initialise the runner once with the real config.  Default-constructing it
    // first would run LatticeRunner(LatticeConfig{}) (collect_events=true) and
    // reserve ~3.6 MB of event vectors that init_from() cannot use.
    explicit EngineTrack(const LatticeConfig& cfg) : runner(cfg) {}
};

class MultiTrackEngine {
public:
    // cfgs[i], langs[i] describe track i; n_threads <= 0 -> hardware_concurrency.
    MultiTrackEngine(const std::vector<LatticeConfig>& cfgs, const std::vector<int32_t>& langs,
                     int n_threads = 0) {
        init_from(cfgs, langs, n_threads);
    }

    MultiTrackEngine(const LatticeConfig& cfg, int n_tracks, int n_threads = 0) {
        std::vector<LatticeConfig> cfgs((size_t)n_tracks, cfg);
        std::vector<int32_t> langs((size_t)n_tracks);
        for (int i = 0; i < n_tracks; ++i) langs[(size_t)i] = i & 1;  // 50/50 ko-en pairs
        init_from(cfgs, langs, n_threads);
    }

    ~MultiTrackEngine() { stop(); }

    void start() {
        if (started_) return;
        stop_requested_.store(false, std::memory_order_release);
        started_ = true;
        workers_.reserve((size_t)n_threads_);
        for (int w = 0; w < n_threads_; ++w) {
            workers_.emplace_back([this, w] { worker_main(w); });
        }    }

    // Drain all rings, join workers.
    void stop() {
        if (!started_) return;
        stop_requested_.store(true, std::memory_order_release);
        for (auto& th : workers_) {
            if (th.joinable()) th.join();
        }
        workers_.clear();
        started_ = false;
    }

    // Fan out one 10 ms hop (160 int16) to every track. Blocks (yield) if a ring
    // is temporarily full so no audio is dropped.
    void push_hop(const int16_t* hop, size_t offset = 0) {
        AudioChunk c;
        c.seq = seq_++;
        std::memcpy(c.samples, hop + offset, (size_t)kHop * sizeof(int16_t));
        for (auto& t : tracks_) {
            while (!t.ring.try_push(c)) {
                push_backpressure_.fetch_add(1, std::memory_order_relaxed);
                std::this_thread::yield();
            }
            t.hops_pushed.fetch_add(1, std::memory_order_release);
        }
        hops_fanned_.fetch_add(1, std::memory_order_relaxed);
    }

    size_t track_count() const { return tracks_.size(); }
    int thread_count() const { return n_threads_; }
    EngineTrack& track(size_t i) { return tracks_[i]; }
    const EngineTrack& track(size_t i) const { return tracks_[i]; }
    uint64_t hops_fanned() const { return hops_fanned_.load(); }
    uint64_t backpressure() const { return push_backpressure_.load(); }
    bool idle() const {
        for (const auto& t : tracks_) {
            if (!t.ring.empty()) return false;
            if (t.processed.load(std::memory_order_acquire) < t.hops_pushed.load(std::memory_order_acquire)) return false;
        }
        return true;
    }
    // Wait until every pushed hop has been processed by its track.
    void drain() {
        while (!idle()) std::this_thread::yield();
    }

private:
    void init_from(const std::vector<LatticeConfig>& cfgs, const std::vector<int32_t>& langs, int n_threads) {
        const size_t n = cfgs.size();
        unsigned hw = std::thread::hardware_concurrency();
        if (hw == 0) hw = 1;
        n_threads_ = n_threads > 0 ? n_threads : (int)hw;
        if ((size_t)n_threads_ > n) n_threads_ = (int)(n > 0 ? n : 1);
        if (n_threads_ < 1) n_threads_ = 1;
        for (size_t i = 0; i < n; ++i) {
            tracks_.emplace_back(cfgs[i]);
            EngineTrack& t = tracks_.back();
            t.lang = i < langs.size() ? langs[i] : (int32_t)(i & 1);
            t.worker = (int32_t)(i % (size_t)n_threads_);
            t.runner.set_lang(t.lang);
        }
        worker_tracks_.assign((size_t)n_threads_, {});
        for (size_t i = 0; i < n; ++i) worker_tracks_[(size_t)tracks_[i].worker].push_back(i);
    }

    void worker_main(int wid) {
        const std::vector<size_t>& mine = worker_tracks_[(size_t)wid];
        AudioChunk chunk;
        for (;;) {
            bool did_work = false;
            for (size_t idx : mine) {
                EngineTrack& t = tracks_[idx];
                while (t.ring.try_pop(chunk)) {
                    t.runner.step(chunk.samples, 0);
                    t.processed.fetch_add(1, std::memory_order_release);
                    did_work = true;
                }
            }
            if (stop_requested_.load(std::memory_order_acquire)) {
                bool all_empty = true;
                for (size_t idx : mine) {
                    if (!tracks_[idx].ring.empty()) { all_empty = false; break; }
                }
                if (all_empty) break;
            }
            if (!did_work) std::this_thread::yield();
        }
    }

    std::deque<EngineTrack> tracks_;
    std::vector<std::vector<size_t>> worker_tracks_;
    int n_threads_ = 1;
    bool started_ = false;
    std::atomic<bool> stop_requested_{false};
    std::vector<std::thread> workers_;
    uint64_t seq_ = 0;
    std::atomic<uint64_t> hops_fanned_{0};
    std::atomic<uint64_t> push_backpressure_{0};
};

}  // namespace wk
