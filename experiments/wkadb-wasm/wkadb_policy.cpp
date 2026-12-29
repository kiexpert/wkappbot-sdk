// wkadb_policy.cpp -- wkadb guest policy + command builder (wk_host/0, ABI v0)
// Ported 1:1 from android-appbot WkadbPolicy.kt (PR #1470/#1478) into a
// wasm32-freestanding guest: pure computation, ZERO imports, no clock/socket/fs.
// Build: ./build.sh (zig c++ -std=c++20 -Os -target wasm32-freestanding -nostdlib -fno-exceptions -fno-rtti -s\
//        -Wl,--gc-sections -Wl,--no-entry -Wl,--export=... -o wkadb_policy.wasm wkadb_policy.cpp)
// ABI: host writes a `k=v\n` request into wk_inbuf(), calls wk_call(op, in_len),
// then reads the JSON response at wk_outbuf()[0..ret).

typedef unsigned char u8;
typedef unsigned int u32;
typedef long long i64;

// ---- constants (WkadbPolicy.kt) -------------------------------------------------
constexpr int MIN_SDK = 33;
constexpr int SHELL_UID = 2000;
constexpr int MAX_DISPLAYS = 1;
constexpr int MIN_DIMENSION = 480, MAX_DIMENSION = 2560, DEFAULT_WIDTH = 1080, DEFAULT_HEIGHT = 1920;
constexpr int MIN_DPI = 120, MAX_DPI = 640, DEFAULT_DPI = 420;
constexpr int MIN_TTL_SEC = 30, DEFAULT_TTL_SEC = 300, MAX_TTL_SEC = 900;

constexpr int FLAG_PUBLIC = 1 << 0;
constexpr int FLAG_PRESENTATION = 1 << 1;
constexpr int FLAG_SECURE = 1 << 2;
constexpr int FLAG_OWN_CONTENT_ONLY = 1 << 3;
constexpr int FLAG_AUTO_MIRROR = 1 << 4;
constexpr int FLAG_SUPPORTS_TOUCH = 1 << 6;
constexpr int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
constexpr int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
constexpr int FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9;
constexpr int FLAG_TRUSTED = 1 << 10;
constexpr int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
constexpr int FLAG_ALWAYS_UNLOCKED = 1 << 12;
constexpr int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
constexpr int FLAG_OWN_FOCUS = 1 << 14;

constexpr int FORBIDDEN_FLAGS = FLAG_PRESENTATION | FLAG_SECURE | FLAG_AUTO_MIRROR |
                               FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS | FLAG_ALWAYS_UNLOCKED;
constexpr int BASE_FLAGS = FLAG_PUBLIC | FLAG_SUPPORTS_TOUCH | FLAG_OWN_CONTENT_ONLY |
                           FLAG_ROTATES_WITH_CONTENT | FLAG_DESTROY_CONTENT_ON_REMOVAL |
                           FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_TOUCH_FEEDBACK_DISABLED;

constexpr const char* OPT_IN_PATH = "AppBot \xED\x99\x88" " > \xEA\xB3\xA0\xEA\xB8\x89 \xEC\x84\xA4\xEC\xA0\x95 > \xEA\xB0\x9C\xEB\xB0\x9C\xED\x88\xB4 > wkadb";
constexpr const char* FINANCE_ADVICE = "\xEA\xB8\x88\xEC\x9C\xB5 \xEC\x95\xB1\xEC\x9D\x84 \xEC\x93\xB0\xEA\xB8\xB0 \xEC\xA0\x84\xEC\x97\x90 wkadb \xEC\x8A\xA4\xEC\x9C\x84\xEC\xB9\x98\xEB\xA5\xBC \xED\x95\x9C \xEB\xB2\x88 \xEB\x88\x8C\xEB\x9F\xAC \xEB\x81\x84\xEC\x84\xB8\xEC\x9A\x94.";
constexpr const char* RECOVERY_SHIZUKU = "Wi-Fi \xEC\x97\xB0\xEA\xB2\xB0 \xE2\x86\x92 Shizuku \xEC\x95\xB1 \xEC\x97\xB4\xEA\xB8\xB0 \xE2\x86\x92 Start (\xEB\xAC\xB4\xEC\x84\xA0 \xEB\x94\x94\xEB\xB2\x84\xEA\xB9\x85). \xEB\x8B\xA4\xEC\x8B\x9C \xED\x8E\x98\xEC\x96\xB4\xEB\xA7\x81\xED\x95\xA0 \xED\x95\x84\xEC\x9A\x94 \xEC\x97\x86\xEC\x9D\x8C.";
constexpr const char* RECOVERY_WIRELESS_ADB = "\xEA\xB0\x9C\xEB\xB0\x9C\xEC\x9E\x90 \xEC\x98\xB5\xEC\x85\x98 \xE2\x86\x92 \xEB\xAC\xB4\xEC\x84\xA0 \xEB\x94\x94\xEB\xB2\x84\xEA\xB9\x85\xEC\x9D\x84 \xEC\xBC\x9C \xEC\xA3\xBC\xEC\x84\xB8\xEC\x9A\x94. \xED\x8E\x98\xEC\x96\xB4\xEB\xA7\x81\xEC\x9D\x80 \xEC\x9C\xA0\xEC\xA7\x80\xEB\x90\x98\xEC\x96\xB4 \xEC\x83\x88 \xED\x8F\xAC\xED\x8A\xB8\xEB\xA5\xBC \xEC\x9E\x90\xEB\x8F\x99\xEC\x9C\xBC\xEB\xA1\x9C \xEC\xB0\xBE\xEC\x95\x84 \xEB\x8B\xA4\xEC\x8B\x9C \xEC\x97\xB0\xEA\xB2\xB0\xED\x95\xB4\xEC\x9A\x94.";

enum Op : int {
    OP_STATUS = 1,
    OP_CREATE_REQUEST = 2,
    OP_CREATE = 3,
    OP_LAUNCH = 4,
    OP_INPUT_ARGV = 5,
    OP_DISPLAY_FLAGS = 6,
    OP_IS_LOOPBACK = 7,
    OP_LOOPBACK_ENDPOINT = 8,
    OP_LOOKS_FINANCIAL = 9,
    OP_MAY_ENABLE = 10,
    OP_MAY_DISABLE = 11,
    OP_STATE = 12,
    OP_LAUNCH_AFTER_FOCUS = 13,
    OP_REBOOT_STATUS = 14,
    OP_BOOT_CHANGED = 15,
    OP_ADB_HEADER = 16,
    OP_PHONE_FOCUS_STOLEN = 17,
    OP_RESOLVE_LAUNCH_DISPLAY = 18,
};

static char g_in[8192];
static char g_out[16384];

// ---- tiny string helpers ---------------------------------------------------------
static int slen(const char* s) { int n = 0; while (s[n]) ++n; return n; }
static bool seq(const char* a, int n, const char* b) {
    for (int i = 0; i < n; ++i) if (b[i] == 0 || a[i] != b[i]) return false;
    return b[n] == 0;
}
static bool parse_int(const char* s, int n, int* out) {
    if (n <= 0) return false;
    int i = 0; bool neg = false;
    if (s[0] == '-') { neg = true; i = 1; if (n == 1) return false; }
    i64 v = 0;
    for (; i < n; ++i) {
        if (s[i] < '0' || s[i] > '9') return false;
        v = v * 10 + (s[i] - '0');
        if (v > 2147483648LL) return false;
    }
    if (neg) v = -v;
    if (v < -2147483648LL || v > 2147483647LL) return false;
    *out = (int)v;
    return true;
}

// ---- JSON writer -----------------------------------------------------------------
struct W {
    char* p; int cap; int n;
    W(char* buf, int c) : p(buf), cap(c), n(0) {}
    void ch(char c) { if (n < cap) p[n++] = c; }
    void s(const char* str) { while (*str) ch(*str++); }
    void jstr(const char* v, int len) {
        ch('"');
        for (int i = 0; i < len; ++i) {
            unsigned char c = (unsigned char)v[i];
            if (c == '"' || c == '\\') { ch('\\'); ch((char)c); }
            else if (c == '\n') { s("\\n"); }
            else if (c == '\r') { s("\\r"); }
            else if (c == '\t') { s("\\t"); }
            else if (c < 0x20) { ch('?'); }
            else ch((char)c);
        }
        ch('"');
    }
    void jstr(const char* v) { jstr(v, slen(v)); }
    void qnum(i64 v) { ch('"'); num(v); ch('"'); }
    void num(i64 v) {
        char t[24]; int k = 0;
        if (v < 0) { ch('-'); v = -v; }
        if (v == 0) { ch('0'); return; }
        while (v > 0) { t[k++] = (char)('0' + (v % 10)); v /= 10; }
        while (k > 0) ch(t[--k]);
    }
    void sep() {
        if (n > 0) {
            char c = p[n - 1];
            if (c != '{' && c != '[' && c != ',') ch(',');
        }
    }
    void key(const char* k) { sep(); jstr(k); ch(':'); }
    void kstr(const char* k, const char* v) { key(k); jstr(v); }
    void kstrn(const char* k, const char* v, int len) { key(k); jstr(v, len); }
    void knum(const char* k, i64 v) { key(k); num(v); }
    void kbool(const char* k, bool v) { key(k); s(v ? "true" : "false"); }
    void knull(const char* k) { key(k); s("null"); }
    void kstrOrNull(const char* k, const char* v, int len, bool present) {
        key(k);
        if (present) jstr(v, len); else s("null");
    }
};

// ---- request parsing (`k=v` lines) -----------------------------------------------
struct KV {
    const char* key; int klen;
    const char* val; int vlen;
};
static bool next_line(const char* in, int in_len, int& pos, KV& kv) {
    while (pos < in_len) {
        int start = pos;
        while (pos < in_len && in[pos] != '\n') ++pos;
        int end = pos;
        if (pos < in_len) ++pos;
        if (end > start && in[end - 1] == '\r') --end;
        int eq = -1;
        for (int i = start; i < end; ++i) if (in[i] == '=') { eq = i; break; }
        if (eq < 0) continue;
        kv.key = in + start; kv.klen = eq - start;
        kv.val = in + eq + 1; kv.vlen = end - eq - 1;
        return true;
    }
    return false;
}
static bool get_val(const char* in, int in_len, const char* key, const char*& out, int& out_len) {
    int pos = 0; KV kv;
    int kl = slen(key);
    while (next_line(in, in_len, pos, kv)) {
        if (kv.klen == kl) {
            bool same = true;
            for (int i = 0; i < kl; ++i) if (kv.key[i] != key[i]) { same = false; break; }
            if (same) { out = kv.val; out_len = kv.vlen; return true; }
        }
    }
    return false;
}
static int get_int(const char* in, int in_len, const char* key, int def) {
    const char* v; int n;
    if (!get_val(in, in_len, key, v, n)) return def;
    int r;
    if (!parse_int(v, n, &r)) return def;
    return r;
}
static bool get_bool(const char* in, int in_len, const char* key, bool def = false) {
    return get_int(in, in_len, key, def ? 1 : 0) != 0;
}
static bool get_str(const char* in, int in_len, const char* key, const char*& v, int& n) {
    return get_val(in, in_len, key, v, n);
}

// ---- policy functions (ported from WkadbPolicy.kt) -------------------------------
static int display_flags(int sdk) {
    if (sdk < MIN_SDK) return -1;
    return sdk >= 34 ? (BASE_FLAGS | FLAG_OWN_FOCUS) : BASE_FLAGS;
}
static void write_flag_names(W& w, int sdk) {
    w.ch('[');
    if (sdk >= MIN_SDK) {
        const char* names[] = {"PUBLIC","SUPPORTS_TOUCH","OWN_CONTENT_ONLY","ROTATES_WITH_CONTENT",
            "DESTROY_CONTENT_ON_REMOVAL","TRUSTED","OWN_DISPLAY_GROUP","TOUCH_FEEDBACK_DISABLED",
            "OWN_FOCUS"};
        int count = sdk >= 34 ? 9 : 8;
        for (int i = 0; i < count; ++i) { if (i) w.ch(','); w.jstr(names[i]); }
    }
    w.ch(']');
}
static bool is_loopback(const char* h, int n) {
    if (h == nullptr || n <= 0) return false;
    if (seq(h, n, "127.0.0.1")) return true;
    if (seq(h, n, "::1")) return true;
    if (n == 9) {
        const char* lo = "localhost";
        for (int i = 0; i < 9; ++i) {
            char c = h[i];
            if (c >= 'A' && c <= 'Z') c = (char)(c - 'A' + 'a');
            if (c != lo[i]) return false;
        }
        return true;
    }
    return false;
}
static const char* FINANCE_PACKAGES[] = {
    "com.ki\x77" "oom", "com.kakaobank", "com.kbstar", "com.shinhan", "com.wooribank", "com.hanabank",
    "com.truefriend", "viva.republica.toss", "com.tossbank",
    "com.kbcard", "com.shinhancard", "com.hyundaicard", "com.samsungcard", "com.lottecard", "com.bccard",
    "com.nh.smartbanking", "com.nh.allonebank", "com.ibk", "com.kbankapp", "com.epost.psf.smartbanking",
    "com.miraeasset", "com.nhqv",
};
static const char* FINANCE_WORDS[] = {
    "\xEC\x9D\x80\xED\x96\x89",             // bank
    "\xEB\xB1\x85\xED\x81\xAC",             // bank
    "\xEC\xA6\x9D\xEA\xB6\x8C",             // securities
    "\xEC\xB9\xB4\xEB\x93\x9C",             // card
    "\xEA\xB8\x88\xEC\x9C\xB5",             // finance
    "bank", "securities", "card", "finance",
};
static int ascii_lower_copy(const char* src, int len, char* dst, int cap) {
    int n = 0;
    for (int i = 0; i < len && n < cap - 1; ++i) {
        char c = src[i];
        if (c >= 'A' && c <= 'Z') c = (char)(c - 'A' + 'a');
        dst[n++] = c;
    }
    dst[n] = 0;
    return n;
}
static bool contains_bytes(const char* hay, int hlen, const char* needle) {
    int nl = slen(needle);
    if (nl == 0 || nl > hlen) return false;
    for (int i = 0; i + nl <= hlen; ++i) {
        bool ok = true;
        for (int j = 0; j < nl; ++j) if (hay[i + j] != needle[j]) { ok = false; break; }
        if (ok) return true;
    }
    return false;
}
static bool is_finance_package(const char* pkg, int pkg_len) {
    if (pkg == nullptr || pkg_len <= 0) return false;
    char low[128];
    int n = ascii_lower_copy(pkg, pkg_len, low, sizeof(low));
    if (n <= 0) return false;
    for (const char* base : FINANCE_PACKAGES) {
        int bl = slen(base);
        if (n == bl || (n > bl && low[bl] == '.')) {
            bool ok = true;
            for (int i = 0; i < bl; ++i) if (low[i] != base[i]) { ok = false; break; }
            if (ok) return true;
        }
    }
    return false;
}
static bool looks_financial(const char* pkg, int pkg_len, const char* label, int label_len) {
    if (is_finance_package(pkg, pkg_len)) return true;
    char hay[300]; int hn = 0;
    if (pkg && pkg_len > 0) hn += ascii_lower_copy(pkg, pkg_len, hay + hn, sizeof(hay) - hn);
    if (hn >= 0 && hn < 250) { hay[hn++] = ' '; }
    if (label && label_len > 0 && hn < 290) hn += ascii_lower_copy(label, label_len, hay + hn, sizeof(hay) - hn);
    hay[hn] = 0;
    for (const char* word : FINANCE_WORDS) if (contains_bytes(hay, hn, word)) return true;
    return false;
}
enum State { ST_DISABLED = 0, ST_SHIZUKU_MISSING, ST_SHIZUKU_STOPPED, ST_PERMISSION_REQUIRED, ST_REBOOT_EXPIRED, ST_READY };
static State state_of(bool enabled, bool installed, bool running, bool permGranted, bool rebootExpired) {
    if (!enabled) return ST_DISABLED;
    if (rebootExpired) return ST_REBOOT_EXPIRED;
    if (!installed) return ST_SHIZUKU_MISSING;
    if (!running) return ST_SHIZUKU_STOPPED;
    if (!permGranted) return ST_PERMISSION_REQUIRED;
    return ST_READY;
}
static const char* state_wire(State s) {
    switch (s) {
        case ST_DISABLED: return "disabled";
        case ST_SHIZUKU_MISSING: return "shizuku_missing";
        case ST_SHIZUKU_STOPPED: return "shizuku_stopped";
        case ST_PERMISSION_REQUIRED: return "permission_required";
        case ST_REBOOT_EXPIRED: return "reboot_expired";
        default: return "ready";
    }
}
static bool valid_package(const char* p, int n) {
    if (p == nullptr || n <= 0) return false;
    int i = 0;
    if (!((p[0] >= 'A' && p[0] <= 'Z') || (p[0] >= 'a' && p[0] <= 'z'))) return false;
    ++i;
    while (i < n && p[i] != '.') {
        char c = p[i];
        if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
        ++i;
    }
    if (i >= n || p[i] != '.') return false;
    int dots = 0;
    while (i < n) {
        if (p[i] != '.') return false;
        ++dots; ++i;
        int seg = 0;
        while (i < n && p[i] != '.') {
            char c = p[i];
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
            ++i; ++seg;
        }
        if (seg == 0) return false;
    }
    return dots >= 1;
}
static bool valid_component_for(const char* comp, int n, const char* pkg, int pn) {
    // Must be exactly pkg + "/" + activity, activity in [A-Za-z0-9_.$]+ (no flags, no spaces, no ';').
    if (comp == nullptr || n <= pn + 1) return false;
    for (int i = 0; i < pn; ++i) if (comp[i] != pkg[i]) return false;
    if (comp[pn] != '/') return false;
    int start = pn + 1;
    for (int i = start; i < n; ++i) {
        char c = comp[i];
        if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '$'))
            return false;
    }
    return true;
}

static void refuse(W& w, const char* code, const char* msg) {
    w.s("{\"ok\":false,\"error\":"); w.jstr(code);
    w.s(",\"message\":"); w.jstr(msg);
    w.ch('}');
}
static void owner_off(W& w) {
    refuse(w, "owner_opt_in_off",
        "wkadb is off. Only the phone owner can turn it on, in the AppBot app under \xEA\xB3\xA0\xEA\xB8\x89 \xEC\x84\xA4\xEC\xA0\x95 > \xEA\xB0\x9C\xEB\xB0\x9C\xED\x88\xB4 > wkadb; no tool can.");
}

// createRefusal (WkadbPolicy.kt) -- returns nullptr when allowed.
struct CreateCtx {
    bool enabled; int sdk; bool installed, running, perm, rebootExpired;
    int shellUid; // -1 = null
    bool trusted, screenLocked, financialForeground, play;
    int active;
};
static const char* create_refusal_code(const CreateCtx& c, const char** msg) {
    if (!c.enabled) { *msg = nullptr; return "owner_opt_in_off"; }
    if (c.play) { *msg = "wkadb is not available in the Google Play build."; return "unsupported"; }
    if (c.sdk < MIN_SDK) { *msg = "wkadb needs Android 13 (API 33) or newer."; return "unsupported_sdk"; }
    if (c.financialForeground) {
        *msg = "\xEA\xB8\x88\xEC\x9C\xB5 \xEC\x95\xB1\xEC\x9D\x84 \xEC\x93\xB0\xEB\x8A\x94 \xEC\xA4\x91\xEC\x97\x90\xEB\x8A\x94 \xEC\xBC\x9C\xEC\xA7\x80 \xEC\x95\x8A\xEC\x95\x84\xEC\x9A\x94. \xEC\x95\xB1\xEC\x9D\x84 \xEB\x8B\xAB\xEA\xB1\xB0\xEB\x82\x98 \xEC\x8A\xA4\xEC\x9C\x84\xEC\xB9\x98\xEB\xA5\xBC \xEB\x81\x88 \xEB\x92\xA4 \xEB\x8B\xA4\xEC\x8B\x9C \xEC\x8B\x9C\xEB\x8F\x84\xED\x95\xB4 \xEC\xA3\xBC\xEC\x84\xB8\xEC\x9A\x94.";
        return "financial_app_foreground";
    }
    if (c.screenLocked) { *msg = "The screen is locked. wkadb does not bypass the lock screen."; return "screen_locked"; }
    State st = state_of(true, c.installed, c.running, c.perm, c.rebootExpired);
    if (st == ST_SHIZUKU_MISSING) { *msg = "Shizuku is not installed."; return "shizuku_not_installed"; }
    if (st == ST_SHIZUKU_STOPPED) { *msg = "Shizuku is not running."; return "shizuku_not_running"; }
    if (st == ST_PERMISSION_REQUIRED) { *msg = "Shizuku permission has not been granted to AppBot yet."; return "shizuku_permission_required"; }
    if (st == ST_REBOOT_EXPIRED) { *msg = "wkadb stopped when the phone restarted."; return "reboot_expired"; }
    if (c.active >= MAX_DISPLAYS) { *msg = "wkadb allows only one virtual display at a time."; return "display_limit_reached"; }
    if (c.shellUid < 0) { *msg = "The Shizuku shell service is not connected."; return "shell_service_disconnected"; }
    if (c.shellUid != SHELL_UID) { *msg = "wkadb needs the shell user (uid 2000); root backends are not allowed."; return "shell_uid_required"; }
    if (!c.trusted) { *msg = "Android did not grant com.android.shell ADD_TRUSTED_DISPLAY on this device/OS build."; return "trusted_display_permission_denied"; }
    return nullptr;
}

// ---- ops -------------------------------------------------------------------------
static int op_status(const char* in, int in_len, W& w) {
    bool enabled = get_bool(in, in_len, "enabled");
    int sdk = get_int(in, in_len, "sdk", 0);
    bool installed = get_bool(in, in_len, "installed");
    bool running = get_bool(in, in_len, "running");
    const char* perm = "unknown"; int perm_len = 7;
    get_str(in, in_len, "permission", perm, perm_len);
    bool rebootExpired = get_bool(in, in_len, "rebootExpired");
    const char* provider = "shizuku"; int prov_len = 7;
    get_str(in, in_len, "provider", provider, prov_len);
    int shellUid = get_int(in, in_len, "shellUid", -1);
    const char* tdp = "unknown"; int tdp_len = 7;
    get_str(in, in_len, "trustedDisplayPermission", tdp, tdp_len);
    bool wasEnabled0 = get_bool(in, in_len, "wasEnabledBeforeReboot");
    bool bootChanged0 = get_bool(in, in_len, "bootChanged");
    bool providerRunning0 = get_bool(in, in_len, "providerRunning", running);
    if (wasEnabled0 && (bootChanged0 || !providerRunning0)) rebootExpired = true;
    State st = state_of(enabled, installed, running, seq(perm, perm_len, "granted"), rebootExpired);

    w.s("{\"ok\":true,\"feature\":\"wkadb\"");
    w.kbool("enabled", enabled);
    w.kstr("state", state_wire(st));
    w.s(",\"ownerSwitch\":{\"where\":"); w.jstr(OPT_IN_PATH); w.s(",\"writableByTools\":false}");
    if (!enabled) {
        w.kstr("reason", "owner_opt_in_off");
        w.kstr("optInPath", OPT_IN_PATH);
        w.ch('}');
        return w.n;
    }
    w.kstrn("provider", provider, prov_len);
    w.knum("sdkInt", sdk);
    w.s(",\"shell\":{\"uid\":");
    if (shellUid < 0) w.s("null"); else w.num(shellUid);
    w.s(",\"trustedDisplayPermission\":"); w.jstr(tdp, tdp_len); w.ch('}');
    w.s(",\"shizuku\":{");
    w.kbool("installed", installed); w.ch(',');
    w.kbool("running", running); w.ch(',');
    w.kstrn("permission", perm, perm_len); w.ch('}');

    // reboot status computed by guest
    const char* rbReason = nullptr; const char* rbRecovery = nullptr; bool rbExpired = false;
    bool wasEnabled = get_bool(in, in_len, "wasEnabledBeforeReboot");
    bool bootChanged = get_bool(in, in_len, "bootChanged");
    bool providerRunning = get_bool(in, in_len, "providerRunning", running);
    if (wasEnabled && (bootChanged || !providerRunning)) {
        rbExpired = true;
        if (seq(provider, prov_len, "adb")) {
            rbReason = bootChanged ? "port_changed" : "wireless_debugging_off";
            rbRecovery = RECOVERY_WIRELESS_ADB;
        } else {
            rbReason = "shizuku_not_running"; rbRecovery = RECOVERY_SHIZUKU;
        }
    }
    w.s(",\"reboot\":{\"expired\":"); w.s(rbExpired ? "true" : "false");
    w.s(",\"reason\":"); if (rbReason) w.jstr(rbReason); else w.s("null");
    w.s(",\"recovery\":"); if (rbRecovery) w.jstr(rbRecovery); else w.s("null"); w.ch('}');

    // sensitive status computed by guest from fg package/label + virtual packages
    const char* fg = ""; int fg_len = 0; bool fg_present = get_str(in, in_len, "fgPkg", fg, fg_len);
    const char* fgLabel = ""; int fgl_len = 0; get_str(in, in_len, "fgLabel", fgLabel, fgl_len);
    bool fin = looks_financial(fg, fg_len, fgLabel, fgl_len);
    bool virtFin = false;
    const char* vpk = ""; int vpk_len = 0;
    if (get_str(in, in_len, "virtualPkgs", vpk, vpk_len)) {
        int s = 0;
        for (int i = 0; i <= vpk_len; ++i) {
            if (i == vpk_len || vpk[i] == ',') {
                if (i > s && looks_financial(vpk + s, i - s, nullptr, 0)) virtFin = true;
                s = i + 1;
            }
        }
    }
    w.s(",\"sensitive\":{\"foregroundOnPhone\":");
    if (fg_present && fg_len > 0) w.jstr(fg, fg_len); else w.s("null");
    w.s(",\"financialWarning\":"); if (fin) w.jstr("financial_app_foreground"); else w.s("null");
    w.s(",\"advice\":"); if (fin) w.jstr(FINANCE_ADVICE); else w.s("null");
    w.s(",\"lastSecureRefusal\":null");
    w.s(",\"virtualDisplayHasFinance\":"); w.s(virtFin ? "true" : "false");
    w.kstr("detection", "heuristic_package_list"); w.ch('}');
    w.s(",\"limits\":{\"maxDisplays\":1,\"defaultTtlSec\":300,\"maxTtlSec\":900,\"width\":\"480..2560\",\"height\":\"480..2560\",\"dpi\":\"120..640\"}");
    w.knull("lastCloseReason");
    w.ch('}');
    return w.n;
}

static int op_create_request(const char* in, int in_len, W& w) {
    const char* args = ""; int alen = 0;
    get_str(in, in_len, "args", args, alen);
    int width = DEFAULT_WIDTH, height = DEFAULT_HEIGHT, dpi = DEFAULT_DPI, ttl = DEFAULT_TTL_SEC;
    int s = 0;
    for (int i = 0; i <= alen; ++i) {
        if (i == alen || args[i] == ',') {
            int len = i - s;
            if (len > 0) {
                int eq = -1;
                for (int j = s; j < i; ++j) if (args[j] == '=') { eq = j; break; }
                if (eq < 0) { refuse(w, "invalid_arguments", "wkadb_create takes only width, height, dpi and ttlSec."); return w.n; }
                const char* k = args + s; int kl = eq - s;
                const char* v = args + eq + 1; int vl = i - eq - 1;
                int which = -1;
                if (seq(k, kl, "width")) which = 0;
                else if (seq(k, kl, "height")) which = 1;
                else if (seq(k, kl, "dpi")) which = 2;
                else if (seq(k, kl, "ttlSec")) which = 3;
                if (which < 0) { refuse(w, "invalid_arguments", "wkadb_create takes only width, height, dpi and ttlSec."); return w.n; }
                int val;
                if (!parse_int(v, vl, &val)) {
                    if (which == 2) refuse(w, "invalid_dpi", "dpi must be 120..640.");
                    else if (which == 3) refuse(w, "invalid_ttl", "ttlSec must be 30..900 seconds.");
                    else refuse(w, "invalid_size", "width and height must be 480..2560 pixels.");
                    return w.n;
                }
                if (which == 0) width = val; else if (which == 1) height = val;
                else if (which == 2) dpi = val; else ttl = val;
            }
            s = i + 1;
        }
    }
    if (width < MIN_DIMENSION || width > MAX_DIMENSION || height < MIN_DIMENSION || height > MAX_DIMENSION) {
        refuse(w, "invalid_size", "width and height must be 480..2560 pixels."); return w.n;
    }
    if (dpi < MIN_DPI || dpi > MAX_DPI) { refuse(w, "invalid_dpi", "dpi must be 120..640."); return w.n; }
    if (ttl < MIN_TTL_SEC || ttl > MAX_TTL_SEC) { refuse(w, "invalid_ttl", "ttlSec must be 30..900 seconds."); return w.n; }
    w.s("{\"ok\":true");
    w.knum("width", width); w.knum("height", height); w.knum("dpi", dpi); w.knum("ttlSec", ttl);
    w.ch('}');
    return w.n;
}

static void fill_create_ctx(const char* in, int in_len, CreateCtx& c) {
    c.enabled = get_bool(in, in_len, "enabled");
    c.sdk = get_int(in, in_len, "sdk", 0);
    c.installed = get_bool(in, in_len, "installed");
    c.running = get_bool(in, in_len, "running");
    c.perm = get_bool(in, in_len, "perm");
    c.rebootExpired = get_bool(in, in_len, "rebootExpired");
    c.shellUid = get_int(in, in_len, "shellUid", -1);
    c.trusted = get_bool(in, in_len, "trusted");
    c.screenLocked = get_bool(in, in_len, "screenLocked");
    c.play = get_bool(in, in_len, "play");
    c.active = get_int(in, in_len, "active", 0);
    c.financialForeground = get_bool(in, in_len, "financialForeground");
    const char* fg = ""; int fgl = 0;
    if (get_str(in, in_len, "fgPkg", fg, fgl) && fgl > 0) {
        const char* lab = ""; int labl = 0;
        get_str(in, in_len, "fgLabel", lab, labl);
        if (looks_financial(fg, fgl, lab, labl)) c.financialForeground = true;
    }
}

static int op_create(const char* in, int in_len, W& w) {
    // create args parsing (same as OP_CREATE_REQUEST) into local fields
    const char* args = ""; int alen = 0;
    get_str(in, in_len, "args", args, alen);
    int width = DEFAULT_WIDTH, height = DEFAULT_HEIGHT, dpi = DEFAULT_DPI, ttl = DEFAULT_TTL_SEC;
    int s = 0;
    for (int i = 0; i <= alen; ++i) {
        if (i == alen || args[i] == ',') {
            int len = i - s;
            if (len > 0) {
                int eq = -1;
                for (int j = s; j < i; ++j) if (args[j] == '=') { eq = j; break; }
                if (eq < 0) { refuse(w, "invalid_arguments", "wkadb_create takes only width, height, dpi and ttlSec."); return w.n; }
                const char* k = args + s; int kl = eq - s;
                const char* v = args + eq + 1; int vl = i - eq - 1;
                int which = -1;
                if (seq(k, kl, "width")) which = 0;
                else if (seq(k, kl, "height")) which = 1;
                else if (seq(k, kl, "dpi")) which = 2;
                else if (seq(k, kl, "ttlSec")) which = 3;
                if (which < 0) { refuse(w, "invalid_arguments", "wkadb_create takes only width, height, dpi and ttlSec."); return w.n; }
                int val;
                if (!parse_int(v, vl, &val)) {
                    if (which == 2) refuse(w, "invalid_dpi", "dpi must be 120..640.");
                    else if (which == 3) refuse(w, "invalid_ttl", "ttlSec must be 30..900 seconds.");
                    else refuse(w, "invalid_size", "width and height must be 480..2560 pixels.");
                    return w.n;
                }
                if (which == 0) width = val; else if (which == 1) height = val;
                else if (which == 2) dpi = val; else ttl = val;
            }
            s = i + 1;
        }
    }
    if (width < MIN_DIMENSION || width > MAX_DIMENSION || height < MIN_DIMENSION || height > MAX_DIMENSION) {
        refuse(w, "invalid_size", "width and height must be 480..2560 pixels."); return w.n;
    }
    if (dpi < MIN_DPI || dpi > MAX_DPI) { refuse(w, "invalid_dpi", "dpi must be 120..640."); return w.n; }
    if (ttl < MIN_TTL_SEC || ttl > MAX_TTL_SEC) { refuse(w, "invalid_ttl", "ttlSec must be 30..900 seconds."); return w.n; }

    CreateCtx c{};
    fill_create_ctx(in, in_len, c);
    const char* msg = nullptr;
    const char* code = create_refusal_code(c, &msg);
    if (code) {
        if (msg == nullptr) { owner_off(w); return w.n; }
        refuse(w, code, msg);
        return w.n;
    }
    int flags = display_flags(c.sdk);
    if (flags < 0) { refuse(w, "unsupported_sdk", "wkadb needs Android 13 (API 33) or newer."); return w.n; }
    w.s("{\"ok\":true,\"capability\":\"WkShell\",\"op\":\"createDisplay\"");
    w.knum("width", width); w.knum("height", height); w.knum("dpi", dpi);
    w.knum("flags", flags);
    w.s(",\"flagNames\":"); write_flag_names(w, c.sdk);
    w.knum("ttlSec", ttl); w.knum("maxDisplays", MAX_DISPLAYS);
    w.kbool("forbiddenBitsClear", (flags & FORBIDDEN_FLAGS) == 0);
    w.kbool("trusted", (flags & FLAG_TRUSTED) != 0);
    w.kstr("surface", "host-owned ImageReader (frames discarded)");
    w.ch('}');
    return w.n;
}

static bool list_contains(const char* list, int len, int v) {
    if (v <= 0) return false;
    int s = 0;
    for (int i = 0; i <= len; ++i) {
        if (i == len || list[i] == ',') {
            int r;
            if (i > s && parse_int(list + s, i - s, &r) && r == v) return true;
            s = i + 1;
        }
    }
    return false;
}

static int op_launch(const char* in, int in_len, W& w) {
    bool enabled = get_bool(in, in_len, "enabled");
    bool play = get_bool(in, in_len, "play");
    int displayId = get_int(in, in_len, "displayId", 0);
    const char* active = ""; int alen = 0; get_str(in, in_len, "active", active, alen);
    const char* pkg = ""; int pn = 0; bool pkg_present = get_str(in, in_len, "pkg", pkg, pn);
    const char* comp = ""; int cn = 0; get_str(in, in_len, "component", comp, cn);
    bool locked = get_bool(in, in_len, "screenLocked");

    if (!enabled) { owner_off(w); return w.n; }
    if (play) { refuse(w, "unsupported", "wkadb is not available in the Google Play build."); return w.n; }
    if (!list_contains(active, alen, displayId)) {
        refuse(w, "unknown_display",
            "displayId must be an active wkadb virtual display; the phone's main display (0) and other displays are never used, and there is no fallback.");
        return w.n;
    }
    if (!pkg_present || pn <= 0 || !valid_package(pkg, pn)) {
        refuse(w, "invalid_package", "packageName must be an exact Android package name.");
        return w.n;
    }
    if (locked) { refuse(w, "screen_locked", "The screen is locked. wkadb does not bypass the lock screen."); return w.n; }
    if (looks_financial(pkg, pn, nullptr, 0)) {
        refuse(w, "sensitive_app_refused",
            "\xEA\xB8\x88\xEC\x9C\xB5 \xEC\x95\xB1\xEC\x9D\x80 wkadb\xEB\xA1\x9C \xEC\x9E\x90\xEB\x8F\x99\xED\x99\x94\xED\x95\x98\xEC\xA7\x80 \xEC\x95\x8A\xEC\x95\x84\xEC\x9A\x94.");
        return w.n;
    }
    if (cn > 0 && !valid_component_for(comp, cn, pkg, pn)) {
        refuse(w, "invalid_component", "component must be <packageName>/<activity> from PackageManager.getLaunchIntentForPackage.");
        return w.n;
    }
    int resolved = (displayId > 0 && list_contains(active, alen, displayId)) ? displayId : 0;
    if (resolved <= 0) { refuse(w, "unknown_display", "no active wkadb display; never falling back to display 0."); return w.n; }
    // Structured intent only: the host re-checks its own invariants and builds the final argv/command itself.
    w.s("{\"ok\":true,\"capability\":\"WkShell\",\"op\":\"launch\",\"structuredIntent\":true");
    w.knum("displayId", resolved);
    w.kstrn("packageName", pkg, pn);
    if (cn > 0) { w.s(",\"component\":"); w.jstr(comp, cn); } else w.knull("component");
    w.kbool("explicitComponentOnly", true);
    w.kbool("noMainDisplayFallback", true);
    w.ch('}');
    return w.n;
}

static int op_input(const char* in, int in_len, W& w) {
    bool enabled = get_bool(in, in_len, "enabled");
    int displayId = get_int(in, in_len, "displayId", 0);
    const char* active = ""; int alen = 0; get_str(in, in_len, "active", active, alen);
    const char* verb = ""; int vl = 0; get_str(in, in_len, "verb", verb, vl);
    if (!enabled) { owner_off(w); return w.n; }
    if (!list_contains(active, alen, displayId)) {
        refuse(w, "unknown_display", "displayId must be an active wkadb display; display 0 is never used.");
        return w.n;
    }
    bool isTap = seq(verb, vl, "tap"), isSwipe = seq(verb, vl, "swipe"), isKey = seq(verb, vl, "keyevent");
    int x = 0, y = 0, x1 = 0, y1 = 0, x2 = 0, y2 = 0, dur = 300, code = 0;
    if (isTap) {
        x = get_int(in, in_len, "x", -1); y = get_int(in, in_len, "y", -1);
        if (x < 0 || y < 0 || x > 4096 || y > 4096) { refuse(w, "invalid_arguments", "tap coordinates must be 0..4096."); return w.n; }
    } else if (isSwipe) {
        x1 = get_int(in, in_len, "x1", -1); y1 = get_int(in, in_len, "y1", -1);
        x2 = get_int(in, in_len, "x2", -1); y2 = get_int(in, in_len, "y2", -1);
        dur = get_int(in, in_len, "duration", 300);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0 || x1 > 4096 || y1 > 4096 || x2 > 4096 || y2 > 4096 ||
            dur < 1 || dur > 10000) { refuse(w, "invalid_arguments", "swipe coordinates/duration out of range."); return w.n; }
    } else if (isKey) {
        code = get_int(in, in_len, "keycode", -1);
        if (code < 1 || code > 400) { refuse(w, "invalid_arguments", "keyevent code must be 1..400."); return w.n; }
    } else {
        refuse(w, "invalid_arguments", "input verb must be tap, swipe or keyevent."); return w.n;
    }
    w.s("{\"ok\":true,\"capability\":\"WkShell\",\"op\":\"input\",\"structuredIntent\":true");
    w.knum("displayId", displayId);
    if (isTap) {
        w.kstr("gesture", "tap"); w.s(",\"args\":["); w.num(x); w.ch(','); w.num(y); w.ch(']');
    } else if (isSwipe) {
        w.kstr("gesture", "swipe"); w.s(",\"args\":["); w.num(x1); w.ch(','); w.num(y1); w.ch(','); w.num(x2); w.ch(','); w.num(y2); w.ch(','); w.num(dur); w.ch(']');
    } else {
        w.kstr("gesture", "keyevent"); w.s(",\"args\":["); w.num(code); w.ch(']');
    }
    w.ch('}');
    return w.n;
}
static int op_display_flags(const char* in, int in_len, W& w) {
    int sdk = get_int(in, in_len, "sdk", 0);
    int flags = display_flags(sdk);
    if (flags < 0) { refuse(w, "unsupported_sdk", "wkadb needs Android 13 (API 33) or newer."); return w.n; }
    w.s("{\"ok\":true");
    w.knum("sdk", sdk); w.knum("flags", flags);
    w.s(",\"flagNames\":"); write_flag_names(w, sdk);
    w.knum("forbiddenBits", flags & FORBIDDEN_FLAGS);
    w.kbool("ownFocus", (flags & FLAG_OWN_FOCUS) != 0);
    w.kbool("trusted", (flags & FLAG_TRUSTED) != 0);
    w.ch('}');
    return w.n;
}

static int op_is_loopback(const char* in, int in_len, W& w) {
    const char* host = ""; int n = 0; bool present = get_str(in, in_len, "host", host, n);
    w.s("{\"ok\":true,\"allowed\":"); w.s(present && is_loopback(host, n) ? "true" : "false"); w.ch('}');
    return w.n;
}
static int op_loopback_endpoint(const char* in, int in_len, W& w) {
    int port = get_int(in, in_len, "port", 0);
    w.s("{\"ok\":true,\"endpoint\":");
    if (port >= 1 && port <= 65535) {
        char buf[32]; int k = 0; const char* pre = "127.0.0.1:";
        while (pre[k]) { buf[k] = pre[k]; ++k; }
        char rev[8]; int rn = 0; int v = port;
        while (v > 0) { rev[rn++] = (char)('0' + (v % 10)); v /= 10; }
        while (rn > 0) buf[k++] = rev[--rn];
        buf[k] = 0;
        w.jstr(buf);
    } else w.s("null");
    w.ch('}');
    return w.n;
}
static int op_looks_financial(const char* in, int in_len, W& w) {
    const char* pkg = ""; int pn = 0; bool pp = get_str(in, in_len, "pkg", pkg, pn);
    const char* label = ""; int ln = 0; bool lp = get_str(in, in_len, "label", label, ln);
    bool fin = looks_financial(pp ? pkg : nullptr, pp ? pn : 0, lp ? label : nullptr, lp ? ln : 0);
    w.s("{\"ok\":true,\"financial\":"); w.s(fin ? "true" : "false"); w.ch('}');
    return w.n;
}
static int op_may_enable(const char* in, int in_len, W& w) {
    int actor = get_int(in, in_len, "actor", -1);
    w.s("{\"ok\":true,\"allowed\":"); w.s(actor == 0 ? "true" : "false"); w.ch('}');
    return w.n;
}
static int op_may_disable(const char* in, int in_len, W& w) {
    int actor = get_int(in, in_len, "actor", -1);
    w.s("{\"ok\":true,\"allowed\":"); w.s((actor == 0 || actor == 3) ? "true" : "false"); w.ch('}');
    return w.n;
}
static int op_state(const char* in, int in_len, W& w) {
    State st = state_of(get_bool(in, in_len, "enabled"), get_bool(in, in_len, "installed"),
        get_bool(in, in_len, "running"), get_bool(in, in_len, "perm"), get_bool(in, in_len, "rebootExpired"));
    w.s("{\"ok\":true,\"state\":"); w.jstr(state_wire(st)); w.ch('}');
    return w.n;
}
static bool str_eq(const char* a, int an, bool ap, const char* b, int bn, bool bp) {
    bool a_null = !ap || an == 0;
    bool b_null = !bp || bn == 0;
    if (a_null || b_null) return a_null == b_null;
    if (an != bn) return false;
    for (int i = 0; i < an; ++i) if (a[i] != b[i]) return false;
    return true;
}
static int op_launch_after_focus(const char* in, int in_len, W& w) {
    bool enabled = get_bool(in, in_len, "enabled");
    bool sameGrant = get_bool(in, in_len, "sameGrant");
    const char* before = ""; int bn = 0; bool bp = get_str(in, in_len, "before", before, bn);
    const char* after = ""; int an = 0; bool ap = get_str(in, in_len, "after", after, an);
    bool same = str_eq(before, bn, bp, after, an, ap);
    if (!enabled || !sameGrant) { owner_off(w); return w.n; }
    if (!same) {
        w.s("{\"ok\":false,\"error\":\"phone_focus_stolen\",\"before\":");
        if (bp && bn > 0) w.jstr(before, bn); else w.s("null");
        w.s(",\"after\":");
        if (ap && an > 0) w.jstr(after, an); else w.s("null");
        w.s("}"); return w.n;
    }
    w.s("{\"ok\":true}"); return w.n;
}
static int op_reboot_status(const char* in, int in_len, W& w) {
    bool wasEnabled = get_bool(in, in_len, "wasEnabledBeforeReboot");
    bool bootChanged = get_bool(in, in_len, "bootChanged");
    const char* provider = "shizuku"; int pl = 0; get_str(in, in_len, "provider", provider, pl);
    bool providerRunning = get_bool(in, in_len, "providerRunning");
    bool expired = wasEnabled && (bootChanged || !providerRunning);
    const char* reason = nullptr; const char* recovery = nullptr;
    if (expired) {
        if (seq(provider, pl, "adb")) { reason = bootChanged ? "port_changed" : "wireless_debugging_off"; recovery = RECOVERY_WIRELESS_ADB; }
        else { reason = "shizuku_not_running"; recovery = RECOVERY_SHIZUKU; }
    }
    w.s("{\"ok\":true");
    w.kbool("expired", expired);
    w.s(",\"reason\":"); if (reason) w.jstr(reason); else w.s("null");
    w.s(",\"recovery\":"); if (recovery) w.jstr(recovery); else w.s("null");
    w.ch('}'); return w.n;
}
static int op_boot_changed(const char* in, int in_len, W& w) {
    const char* v; int n;
    int saved = 0, cur = 0;
    bool sp = get_val(in, in_len, "savedBootCount", v, n) && n > 0 && parse_int(v, n, &saved);
    bool cp = get_val(in, in_len, "currentBootCount", v, n) && n > 0 && parse_int(v, n, &cur);
    bool changed = (sp && cp) ? saved != cur : false;
    w.s("{\"ok\":true,\"changed\":"); w.s(changed ? "true" : "false"); w.ch('}'); return w.n;
}
static int hexval(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}
static int op_adb_header(const char* in, int in_len, W& w) {
    const char* hex = ""; int n = 0; get_str(in, in_len, "hex", hex, n);
    if (n < 48) { refuse(w, "adb_short_header", "ADB header needs 24 bytes (48 hex chars)."); return w.n; }
    u8 b[24];
    for (int i = 0; i < 24; ++i) {
        int hi = hexval(hex[i * 2]), lo = hexval(hex[i * 2 + 1]);
        if (hi < 0 || lo < 0) { refuse(w, "adb_bad_hex", "ADB header hex is invalid."); return w.n; }
        b[i] = (u8)((hi << 4) | lo);
    }
    u32 cmd = (u32)b[0] | ((u32)b[1] << 8) | ((u32)b[2] << 16) | ((u32)b[3] << 24);
    u32 arg0 = (u32)b[4] | ((u32)b[5] << 8) | ((u32)b[6] << 16) | ((u32)b[7] << 24);
    u32 arg1 = (u32)b[8] | ((u32)b[9] << 8) | ((u32)b[10] << 16) | ((u32)b[11] << 24);
    u32 len = (u32)b[12] | ((u32)b[13] << 8) | ((u32)b[14] << 16) | ((u32)b[15] << 24);
    u32 magic = (u32)b[20] | ((u32)b[21] << 8) | ((u32)b[22] << 16) | ((u32)b[23] << 24);
    if (magic != (cmd ^ 0xFFFFFFFFu)) { refuse(w, "adb_bad_magic", "ADB header magic does not match command."); return w.n; }
    const char* name = nullptr;
    if (cmd == 0x4e584e43u) name = "CNXN";
    else if (cmd == 0x48545541u) name = "AUTH";
    else if (cmd == 0x4e45504fu) name = "OPEN";
    else if (cmd == 0x59414b4fu) name = "OKAY";
    else if (cmd == 0x45534c43u) name = "CLSE";
    else if (cmd == 0x45545257u) name = "WRTE";
    else if (cmd == 0x534c5453u) name = "STLS";
    if (!name) { refuse(w, "adb_unknown_command", "ADB command is not in the allowed set."); return w.n; }
    if (len > 1048576u) { refuse(w, "adb_oversize", "ADB packet payload exceeds 1 MiB."); return w.n; }
    w.s("{\"ok\":true,\"cmd\":"); w.jstr(name);
    w.knum("arg0", (i64)arg0); w.knum("arg1", (i64)arg1); w.knum("dataLength", (i64)len);
    w.kbool("magicOk", true);
    w.ch('}'); return w.n;
}

// ---- exported ABI ----------------------------------------------------------------
extern "C" {
int wk_abi_version() { return 0; }
u8* wk_inbuf() { return (u8*)g_in; }
int wk_inbuf_cap() { return (int)sizeof(g_in); }
u8* wk_outbuf() { return (u8*)g_out; }
int wk_outbuf_cap() { return (int)sizeof(g_out); }
int wk_forbidden_flags() { return FORBIDDEN_FLAGS; }
int wk_base_flags() { return BASE_FLAGS; }
int wk_max_displays() { return MAX_DISPLAYS; }
int wk_shell_uid() { return SHELL_UID; }
int wk_min_sdk() { return MIN_SDK; }

int wk_call(int op, int in_len) {
    if (in_len < 0 || in_len > (int)sizeof(g_in)) return -1001;
    W w(g_out, (int)sizeof(g_out));
    int n = 0;
    switch (op) {
        case OP_STATUS: n = op_status(g_in, in_len, w); break;
        case OP_CREATE_REQUEST: n = op_create_request(g_in, in_len, w); break;
        case OP_CREATE: n = op_create(g_in, in_len, w); break;
        case OP_LAUNCH: n = op_launch(g_in, in_len, w); break;
        case OP_INPUT_ARGV: n = op_input(g_in, in_len, w); break;
        case OP_DISPLAY_FLAGS: n = op_display_flags(g_in, in_len, w); break;
        case OP_IS_LOOPBACK: n = op_is_loopback(g_in, in_len, w); break;
        case OP_LOOPBACK_ENDPOINT: n = op_loopback_endpoint(g_in, in_len, w); break;
        case OP_LOOKS_FINANCIAL: n = op_looks_financial(g_in, in_len, w); break;
        case OP_MAY_ENABLE: n = op_may_enable(g_in, in_len, w); break;
        case OP_MAY_DISABLE: n = op_may_disable(g_in, in_len, w); break;
        case OP_STATE: n = op_state(g_in, in_len, w); break;
        case OP_LAUNCH_AFTER_FOCUS: n = op_launch_after_focus(g_in, in_len, w); break;
        case OP_REBOOT_STATUS: n = op_reboot_status(g_in, in_len, w); break;
        case OP_BOOT_CHANGED: n = op_boot_changed(g_in, in_len, w); break;
        case OP_ADB_HEADER: n = op_adb_header(g_in, in_len, w); break;
        case OP_PHONE_FOCUS_STOLEN: {
            const char* a = ""; int an = 0; bool ap = get_str(g_in, in_len, "before", a, an);
            const char* b = ""; int bn = 0; bool bp = get_str(g_in, in_len, "after", b, bn);
            bool stolen = !str_eq(a, an, ap, b, bn, bp);
            w.s("{\"ok\":true,\"stolen\":"); w.s(stolen ? "true" : "false"); w.ch('}'); n = w.n; break;
        }
        case OP_RESOLVE_LAUNCH_DISPLAY: {
            int req = get_int(g_in, in_len, "requested", 0);
            const char* act = ""; int al = 0; get_str(g_in, in_len, "active", act, al);
            bool okd = req > 0 && list_contains(act, al, req);
            w.s("{\"ok\":true,\"displayId\":"); if (okd) w.num(req); else w.s("null"); w.ch('}'); n = w.n; break;
        }
        default:
            refuse(w, "unknown_op", "wkadb op is not supported by this module.");
            n = w.n;
    }
    return n;
}
}  // extern "C"
