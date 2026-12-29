// WkShorthandNative.cs — thin C# P/Invoke bridge for the WK Shorthand C ABI and
// its opt-in NDJSON pipe (experiments/wk-shorthand-cpp, schema v1).
//
// Mirrors wk_shorthand_capi.h and wk_shorthand_pipe.h field for field.
// Native library name: "wk_shorthand" (libwk_shorthand.so / wk_shorthand.dll).
// Every exported symbol is C ABI (extern "C", CallingConvention.Cdecl).
//
// This file is a host-desktop integration helper for WKAppBot; it is NOT
// compiled by the Android app and was NOT compiled where it was authored
// (no .NET SDK in the container). Verify on Windows with `dotnet build`.
//
// Typical use (desktop dictation preview feeding the same NDJSON rows the
// Android Kotlin adapter consumes):
//
//   using var session = new WkShorthandPipeSession(nWords: 5, echoShadow: true);
//   session.Feed(pcm16kMono, count);
//   string ndjson = session.TakeRows();     // one JSON row per line
//   ...
//   string tail = session.Finish();         // flush partial hop + status "ended" row
//
// Row schema (one line, eight scalar keys, no PCM / path / text / PII):
//   {"seq":0,"ts_ms":250,"source":"wk-shorthand","kind":"syllable",
//    "track_id":"wk:syl:0","echo_suppressed":false,"tempo_delta":0.000,
//    "status":"active"}
//
// ABI 2 (additive): WkCapiEvent appends bc1..bc6 + vtl_est, and the opt-in
// fingerprint extension (wk_pipe_set_fingerprints / WkShorthandPipeSession
// fingerprints: true, default OFF) appends 12 scalar keys to every row.
//
// ABI 3 (additive): WkCapiEvent appends t0_ms + ipc + mixed_guard + aligned_residual
// (Syllable T-zero onset analysis), WkRunnerConfig appends phase0, WkRunnerStats
// appends onset_fft_count; the opt-in --phase0 pipe extension appends 4 scalar keys.
//
// ABI 4 (additive): WkRunnerConfig appends tempo_adapt (opt-in tempo-adaptive
// theta-PLL timing, default 0); no event or statistics field changes.
//
// Opt-in speaker-hint recalibration (pipe option, default OFF, no ABI change):
// wk_pipe_set_hint_calib / wk_runner_set_pipe_hint_calib / WkShorthandPipeSession
// hintCalib: true recalibrates the bc2 (low nibble) grid of speaker_hint for
// real speech/music (running-mean bc2 [-5.4, +1.0], 16 bins of 0.4).

using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;

namespace WKAppBot.Core.Dictation
{
    public enum WkCapiEventKind
    {
        Syllable = 1,
        EchoSuppressed = 2,
        Rejected = 3,
        TempoHint = 4,
    }

    /// <summary>Mirror of <c>WkCapiEvent</c> (wk_shorthand_capi.h). Layout is sequential, C default packing.</summary>
    [StructLayout(LayoutKind.Sequential)]
    public struct WkCapiEvent
    {
        public int kind;
        public int lang;
        public long id;
        public long frame;
        public double time_s;
        public double valley;
        public double period_s;
        public double rms;
        public double env;
        public int votes;
        public int bootstrap;
        public double parent_t;
        public double delay_ms;
        public double sim;
        public double wcorr;
        public double gain;
        public double env_ratio;
        public double ratio_est;
        public int direction;
        // ABI 2 (appended): opt-in fingerprint scalars from the same 8-band energies.
        public double bc1;
        public double bc2;
        public double bc3;
        public double bc4;
        public double bc5;
        public double bc6;
        public double vtl_est;
        // ABI 3 (appended): opt-in Syllable T-zero onset analysis (phase0).
        public double t0_ms;
        public double ipc;
        public double mixed_guard;
        public double aligned_residual;
    }

    /// <summary>Mirror of <c>WkRunnerConfig</c>. Fill with <see cref="WkShorthandNative.wk_config_default"/>.</summary>
    [StructLayout(LayoutKind.Sequential)]
    public struct WkRunnerConfig
    {
        public int mode_baseline;   // 0 = lattice (default), 1 = single-pass baseline
        public int n_words;         // Overlapping Lattice N (default 2)
        public int max_tracks;
        public int max_echo_tracks;
        public int min_votes;
        public int echo_shadow;
        public int collect_events;
        public double max_ttl;
        public double word_unit;
        public double valley_thr;
        public double echo_win_max;
        public double echo_wave_thr;
        public int phase0;         // ABI 3: opt-in Syllable T-zero onset FFT (default 0)
        public int tempo_adapt;    // ABI 4: opt-in tempo-adaptive theta-PLL timing (default 0)
    }

    /// <summary>Mirror of <c>WkRunnerStats</c> (wk_shorthand_capi.h).</summary>
    [StructLayout(LayoutKind.Sequential)]
    public struct WkRunnerStats
    {
        public long raw_candidates;
        public long accepted;
        public long rejected_votes;
        public long echo_suppressed;
        public long bootstrap_accepts;
        public long expired_ttl;
        public long expired_cap;
        public long expired_echo;
        public long cap_hit_events;
        public long peak_tracks;
        public long peak_echoes;
        public long peak_total;
        public long n_theta_frames;
        public long n_tempo_hints;
        public double mean_tracks;
        public double mean_echoes;
        public double rejected_share_pct;
        public double mean_votes_accepted_nonbootstrap;
        public long theta_overflow;
        public long onset_fft_count;   // ABI 3: event-triggered full-band onset FFTs executed
    }

    /// <summary>Mirror of <c>WkPipeConfig</c>. Fill with <see cref="WkShorthandNative.wk_pipe_config_default"/>.</summary>
    [StructLayout(LayoutKind.Sequential)]
    public struct WkPipeConfig
    {
        public int emit_syllable;
        public int emit_rejected;
        public int emit_echo;
        public int emit_tempo;
        public int emit_ended;
    }

    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    public delegate void WkEventCallback(ref WkCapiEvent ev, IntPtr user);

    /// <summary>Receives one complete NDJSON line (including '\n') per native call.</summary>
    [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
    public delegate void WkPipeSink(IntPtr line, nuint len, IntPtr user);

    /// <summary>Raw P/Invoke surface: one method per extern "C" symbol.</summary>
    public static class WkShorthandNative
    {
        public const string Lib = "wk_shorthand";
        public const int AbiVersion = 4;
        public const int PipeSchemaVersion = 1;
        public const string PipeSourceId = "wk-shorthand";

        // ---- lifecycle -----------------------------------------------------
        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_config_default(out WkRunnerConfig cfg);

        [DllImport(Lib, EntryPoint = "wk_runner_create", CallingConvention = CallingConvention.Cdecl)]
        private static extern IntPtr wk_runner_create_ptr(ref WkRunnerConfig cfg);

        [DllImport(Lib, EntryPoint = "wk_runner_create", CallingConvention = CallingConvention.Cdecl)]
        private static extern IntPtr wk_runner_create_default_ptr(IntPtr cfg);

        /// <summary>Create a runner with the given config.</summary>
        public static IntPtr wk_runner_create(ref WkRunnerConfig cfg) => wk_runner_create_ptr(ref cfg);

        /// <summary>Create a runner with library defaults (NULL config).</summary>
        public static IntPtr wk_runner_create_default() => wk_runner_create_default_ptr(IntPtr.Zero);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_runner_destroy(IntPtr h);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_runner_reset(IntPtr h, IntPtr cfg);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_runner_set_callback(IntPtr h, WkEventCallback cb, IntPtr user);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_runner_set_lang(IntPtr h, int lang);

        // ---- streaming -----------------------------------------------------
        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern nuint wk_runner_feed(IntPtr h, short[] pcm, nuint n_samples);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_runner_flush_partial(IntPtr h);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_runner_get_stats(IntPtr h, out WkRunnerStats out_stats);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern IntPtr wk_shorthand_version();

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_shorthand_abi_version();

        // ---- opt-in NDJSON pipe (default OFF until enabled) ----------------
        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_pipe_config_default(out WkPipeConfig cfg);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern IntPtr wk_pipe_create(ref WkPipeConfig cfg, WkPipeSink sink, IntPtr user);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_pipe_destroy(IntPtr p);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_pipe_set_sink(IntPtr p, WkPipeSink sink, IntPtr user);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_pipe_reset(IntPtr p);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_pipe_push_event(IntPtr p, ref WkCapiEvent ev);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_pipe_finish(IntPtr p);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern ulong wk_pipe_rows_emitted(IntPtr p);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern ulong wk_pipe_rows_filtered(IntPtr p);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_pipe_schema_version();

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern IntPtr wk_pipe_source_id();

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_pipe_set_fingerprints(IntPtr p, int enabled);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_pipe_fingerprints_enabled(IntPtr p);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_runner_set_pipe_fingerprints(IntPtr h, int enabled);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_pipe_set_hint_calib(IntPtr p, int enabled);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_pipe_hint_calib_enabled(IntPtr p);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_runner_set_pipe_hint_calib(IntPtr h, int enabled);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_runner_enable_pipe(IntPtr h, ref WkPipeConfig cfg, WkPipeSink sink, IntPtr user);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern void wk_runner_disable_pipe(IntPtr h);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern int wk_runner_finish_pipe(IntPtr h);

        [DllImport(Lib, CallingConvention = CallingConvention.Cdecl)]
        public static extern IntPtr wk_runner_pipe(IntPtr h);
    }

    /// <summary>
    /// Managed convenience session: a lattice runner (N=5 + echo shadow by default)
    /// with the NDJSON pipe enabled. Emitted lines are buffered as UTF-8 text and
    /// drained by <see cref="TakeRows"/> / <see cref="Finish"/>.
    /// The sink delegate is kept in a field so the GC cannot collect it while
    /// native code still holds the function pointer.
    /// </summary>
    public sealed class WkShorthandPipeSession : IDisposable
    {
        private IntPtr _runner;
        private readonly WkPipeSink _sink; // keep alive for the native callback
        private readonly List<string> _lines = new List<string>();
        private readonly object _gate = new object();
        private bool _finished;

        public WkShorthandPipeSession(int nWords = 5, bool echoShadow = true, bool baseline = false,
                                      bool fingerprints = false, bool hintCalib = false)
        {
            WkShorthandNative.wk_config_default(out var rc);
            rc.mode_baseline = baseline ? 1 : 0;
            rc.n_words = nWords > 0 ? nWords : 2;
            rc.echo_shadow = echoShadow ? 1 : 0;
            rc.collect_events = 1;
            _runner = WkShorthandNative.wk_runner_create(ref rc);
            if (_runner == IntPtr.Zero) throw new InvalidOperationException("wk_runner_create failed");

            WkShorthandNative.wk_pipe_config_default(out var pc);
            _sink = OnLine;
            if (WkShorthandNative.wk_runner_enable_pipe(_runner, ref pc, _sink, IntPtr.Zero) == 0)
            {
                WkShorthandNative.wk_runner_destroy(_runner);
                _runner = IntPtr.Zero;
                throw new InvalidOperationException("wk_runner_enable_pipe failed");
            }
            // Opt-in fingerprint extension (default OFF -> unchanged 8-key rows).
            if (fingerprints) WkShorthandNative.wk_runner_set_pipe_fingerprints(_runner, 1);
            // Opt-in speaker-hint bc2 grid recalibration (default OFF, needs fingerprints to show).
            if (hintCalib) WkShorthandNative.wk_runner_set_pipe_hint_calib(_runner, 1);
        }

        private void OnLine(IntPtr line, nuint len, IntPtr user)
        {
            if (line == IntPtr.Zero || len == 0) return;
            var bytes = new byte[checked((int)len)];
            Marshal.Copy(line, bytes, 0, bytes.Length);
            var text = Encoding.UTF8.GetString(bytes);
            lock (_gate) _lines.Add(text);
        }

        /// <summary>Feeds 16 kHz mono int16 samples; returns the number of 10 ms hops processed.</summary>
        public nuint Feed(short[] pcm, int count = -1)
        {
            if (_runner == IntPtr.Zero) throw new ObjectDisposedException(nameof(WkShorthandPipeSession));
            if (pcm == null) return 0;
            var n = count < 0 ? pcm.Length : Math.Min(count, pcm.Length);
            if (n <= 0) return 0;
            short[] slice = n == pcm.Length ? pcm : pcm[..n];
            return WkShorthandNative.wk_runner_feed(_runner, slice, (nuint)slice.Length);
        }

        /// <summary>Returns and clears every NDJSON row emitted since the last call.</summary>
        public string TakeRows()
        {
            lock (_gate)
            {
                if (_lines.Count == 0) return string.Empty;
                var sb = new StringBuilder();
                foreach (var l in _lines) sb.Append(l);
                _lines.Clear();
                return sb.ToString();
            }
        }

        /// <summary>Flushes the trailing partial hop, emits the status "ended" row, returns the remaining rows.</summary>
        public string Finish()
        {
            if (_runner == IntPtr.Zero || _finished) return string.Empty;
            _finished = true;
            WkShorthandNative.wk_runner_flush_partial(_runner);
            WkShorthandNative.wk_runner_finish_pipe(_runner);
            return TakeRows();
        }

        /// <summary>New stream on the same handle: runner reset + pipe seq restarts at 0.</summary>
        public void Reset()
        {
            if (_runner == IntPtr.Zero) throw new ObjectDisposedException(nameof(WkShorthandPipeSession));
            WkShorthandNative.wk_runner_reset(_runner, IntPtr.Zero);
            lock (_gate) _lines.Clear();
            _finished = false;
        }

        public void Dispose()
        {
            if (_runner != IntPtr.Zero)
            {
                WkShorthandNative.wk_runner_destroy(_runner);
                _runner = IntPtr.Zero;
            }
        }
    }
}
