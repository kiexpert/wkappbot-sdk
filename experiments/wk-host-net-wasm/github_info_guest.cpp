// github_info_guest.cpp — wk_host/0 Phase 1 pure guest prototype (wasm32-freestanding).
//
// Imports exactly ONE host capability function:
//     wk_host.host_fetch(req_ptr, req_len, out_ptr, out_cap) -> i32
// The guest has no clock, no fs, no sockets, no env and no vault access. It only builds a
// GET request for https://api.github.com/repos/{owner}/{repo}, asks the host to perform it
// (the host may inject a vault secret into the Authorization header on its own side), and
// parses three top-level fields out of the JSON body: full_name, stargazers_count,
// default_branch. No heap allocation: all buffers are static.
//
// Wire format of host_fetch:
//   request  (guest -> host, UTF-8 JSON, <= in_cap):
//       {"method":"GET","url":"https://api.github.com/repos/<owner>/<repo>"
//        [,"vault":[{"handle":"gh_token","header":"Authorization"}]}
//        [,"body":...]}
//   response (host -> guest out_ptr): [status:u32 LE][body_len:u32 LE][body bytes...]
//   return  >= 0 : 8 + body_len written to out_ptr
//           <  0 : negative error code (EPERM/ENOTINMANIFEST/EINVAL/EDEADLINE/ENOSPC/EBADRESP/EAGAIN)

#include <stdint.h>
#include <stddef.h>

extern "C" __attribute__((import_module("wk_host"), import_name("host_fetch")))
int32_t host_fetch(int32_t req_ptr, int32_t req_len, int32_t out_ptr, int32_t out_cap);

enum : int32_t {
  ERR_EPERM = -1,
  ERR_ENOTINMANIFEST = -2,
  ERR_EINVAL = -3,
  ERR_EDEADLINE = -4,
  ERR_ENOSPC = -5,
  ERR_EBADRESP = -6,
  ERR_EAGAIN = -7,
};

// ---- static memory (heap allocation 0) ------------------------------------------------
static uint8_t g_in[1024];
static uint8_t g_out[65600];  // 8 B envelope header + up to 64 KiB body (or the parsed result)
static char g_full_name[256];
static char g_default_branch[128];
static uint32_t g_stars;

// Minimal freestanding support: clang may lower struct/array copies to these.
extern "C" void* memcpy(void* dst, const void* src, size_t n) {
  uint8_t* d = (uint8_t*)dst;
  const uint8_t* s = (const uint8_t*)src;
  for (size_t i = 0; i < n; i++) d[i] = s[i];
  return dst;
}
extern "C" void* memset(void* dst, int c, size_t n) {
  uint8_t* d = (uint8_t*)dst;
  for (size_t i = 0; i < n; i++) d[i] = (uint8_t)c;
  return dst;
}
extern "C" void* memmove(void* dst, const void* src, size_t n) {
  uint8_t* d = (uint8_t*)dst;
  const uint8_t* s = (const uint8_t*)src;
  if (d < s) for (size_t i = 0; i < n; i++) d[i] = s[i];
  else for (size_t i = n; i > 0; i--) d[i - 1] = s[i - 1];
  return dst;
}

static inline uint32_t load_u32(const uint8_t* p) {
  return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static uint32_t cstr_len(const char* s) {
  uint32_t n = 0;
  while (s[n]) n++;
  return n;
}

static bool is_name_char(char c) {
  return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
         c == '-' || c == '_' || c == '.';
}

// GitHub name segment: 1..max bytes, [A-Za-z0-9._-], must start alphanumeric, no "..".
static bool valid_segment(const char* s, int32_t len, int32_t max_len) {
  if (len < 1 || len > max_len) return false;
  if (!(s[0] >= 'a' && s[0] <= 'z') && !(s[0] >= 'A' && s[0] <= 'Z') && !(s[0] >= '0' && s[0] <= '9')) return false;
  for (int32_t i = 0; i < len; i++) {
    if (!is_name_char(s[i])) return false;
    if (s[i] == '.' && i + 1 < len && s[i + 1] == '.') return false;
  }
  return true;
}

struct Writer {
  uint8_t* buf;
  uint32_t cap;
  uint32_t pos;
  bool ok;
  void lit(const char* s) {
    uint32_t n = cstr_len(s);
    if (pos + n > cap) { ok = false; return; }
    for (uint32_t i = 0; i < n; i++) buf[pos + i] = (uint8_t)s[i];
    pos += n;
  }
  void bytes(const char* s, uint32_t n) {
    if (pos + n > cap) { ok = false; return; }
    for (uint32_t i = 0; i < n; i++) buf[pos + i] = (uint8_t)s[i];
    pos += n;
  }
  void u32(uint32_t v) {
    char tmp[10];
    uint32_t n = 0;
    if (v == 0) tmp[n++] = '0';
    while (v > 0) { tmp[n++] = (char)('0' + (v % 10u)); v /= 10u; }
    if (pos + n > cap) { ok = false; return; }
    for (uint32_t i = 0; i < n; i++) buf[pos + i] = (uint8_t)tmp[n - 1 - i];
    pos += n;
  }
};

// ---- tiny top-level JSON field scanner (no allocation) --------------------------------

struct Cursor {
  const uint8_t* p;
  uint32_t n;
  uint32_t i;
};

static void skip_ws(Cursor& c) {
  while (c.i < c.n) {
    uint8_t ch = c.p[c.i];
    if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') c.i++;
    else break;
  }
}

static bool skip_string(Cursor& c) {
  if (c.i >= c.n || c.p[c.i] != '"') return false;
  c.i++;
  while (c.i < c.n) {
    uint8_t ch = c.p[c.i++];
    if (ch == '\\') {
      if (c.i >= c.n) return false;
      c.i++;
    } else if (ch == '"') {
      return true;
    }
  }
  return false;
}

// Copies the raw JSON string content (escape sequences kept verbatim) so that it can be
// emitted back inside quotes as valid JSON.
static bool read_string(Cursor& c, char* dst, uint32_t cap, uint32_t* out_len) {
  if (c.i >= c.n || c.p[c.i] != '"') return false;
  c.i++;
  uint32_t o = 0;
  while (c.i < c.n) {
    uint8_t ch = c.p[c.i++];
    if (ch == '"') {
      dst[o] = 0;
      if (out_len) *out_len = o;
      return true;
    }
    if (ch == '\\') {
      if (c.i >= c.n) return false;
      uint8_t esc = c.p[c.i++];
      if (o + 2 >= cap) return false;
      dst[o++] = '\\';
      dst[o++] = (char)esc;
    } else {
      if (o + 1 >= cap) return false;
      dst[o++] = (char)ch;
    }
  }
  return false;
}

static bool skip_value(Cursor& c, int depth) {
  if (depth > 32) return false;
  skip_ws(c);
  if (c.i >= c.n) return false;
  uint8_t ch = c.p[c.i];
  if (ch == '"') return skip_string(c);
  if (ch == '{') {
    c.i++;
    skip_ws(c);
    if (c.i < c.n && c.p[c.i] == '}') { c.i++; return true; }
    while (true) {
      skip_ws(c);
      if (!skip_string(c)) return false;
      skip_ws(c);
      if (c.i >= c.n || c.p[c.i] != ':') return false;
      c.i++;
      if (!skip_value(c, depth + 1)) return false;
      skip_ws(c);
      if (c.i >= c.n) return false;
      if (c.p[c.i] == ',') { c.i++; continue; }
      if (c.p[c.i] == '}') { c.i++; return true; }
      return false;
    }
  }
  if (ch == '[') {
    c.i++;
    skip_ws(c);
    if (c.i < c.n && c.p[c.i] == ']') { c.i++; return true; }
    while (true) {
      if (!skip_value(c, depth + 1)) return false;
      skip_ws(c);
      if (c.i >= c.n) return false;
      if (c.p[c.i] == ',') { c.i++; continue; }
      if (c.p[c.i] == ']') { c.i++; return true; }
      return false;
    }
  }
  // number / true / false / null
  uint32_t start = c.i;
  while (c.i < c.n) {
    uint8_t v = c.p[c.i];
    if ((v >= '0' && v <= '9') || v == '-' || v == '+' || v == '.' || v == 'e' || v == 'E' ||
        (v >= 'a' && v <= 'z') || (v >= 'A' && v <= 'Z')) c.i++;
    else break;
  }
  return c.i > start;
}

static bool key_is(const uint8_t* p, uint32_t start, uint32_t end, const char* lit) {
  uint32_t klen = end - start;
  uint32_t i = 0;
  while (lit[i]) i++;
  if (i != klen) return false;
  for (uint32_t j = 0; j < klen; j++)
    if (p[start + j] != (uint8_t)lit[j]) return false;
  return true;
}

static bool parse_repo_json(const uint8_t* p, uint32_t n) {
  Cursor c{p, n, 0};
  skip_ws(c);
  if (c.i >= c.n || c.p[c.i] != '{') return false;
  c.i++;
  skip_ws(c);
  if (c.i >= c.n || c.p[c.i] == '}') return false;
  bool has_fn = false, has_st = false, has_db = false;
  while (true) {
    skip_ws(c);
    if (c.i >= c.n || c.p[c.i] != '"') return false;
    c.i++;
    uint32_t ks = c.i;
    while (c.i < c.n) {
      uint8_t ch = c.p[c.i];
      if (ch == '"') break;
      if (ch == '\\') { c.i += 2; continue; }
      c.i++;
    }
    if (c.i >= c.n) return false;
    uint32_t ke = c.i;
    c.i++;
    skip_ws(c);
    if (c.i >= c.n || c.p[c.i] != ':') return false;
    c.i++;
    skip_ws(c);
    if (c.i >= c.n) return false;
    if (key_is(p, ks, ke, "full_name")) {
      if (c.p[c.i] != '"') return false;
      uint32_t l = 0;
      if (!read_string(c, g_full_name, (uint32_t)sizeof(g_full_name), &l)) return false;
      has_fn = true;
    } else if (key_is(p, ks, ke, "default_branch")) {
      if (c.p[c.i] != '"') return false;
      uint32_t l = 0;
      if (!read_string(c, g_default_branch, (uint32_t)sizeof(g_default_branch), &l)) return false;
      has_db = true;
    } else if (key_is(p, ks, ke, "stargazers_count")) {
      if (c.p[c.i] < '0' || c.p[c.i] > '9') return false;
      uint32_t v = 0;
      while (c.i < c.n && c.p[c.i] >= '0' && c.p[c.i] <= '9') {
        uint32_t d = (uint32_t)(c.p[c.i] - '0');
        if (v > 400000000u) return false;
        v = v * 10u + d;
        c.i++;
      }
      g_stars = v;
      has_st = true;
    } else {
      if (!skip_value(c, 1)) return false;
    }
    skip_ws(c);
    if (c.i >= c.n) return false;
    if (c.p[c.i] == ',') { c.i++; continue; }
    if (c.p[c.i] == '}') break;
    return false;
  }
  return has_fn && has_st && has_db;
}

static int32_t emit_result() {
  Writer w{g_out, (uint32_t)sizeof(g_out), 0, true};
  w.lit("{\"full_name\":\"");
  w.lit(g_full_name);
  w.lit("\",\"stargazers_count\":");
  w.u32(g_stars);
  w.lit(",\"default_branch\":\"");
  w.lit(g_default_branch);
  w.lit("\"}");
  if (!w.ok) return ERR_ENOSPC;
  return (int32_t)w.pos;
}

// ---- exports --------------------------------------------------------------------------

extern "C" int32_t wk_abi_version() { return 0; }

extern "C" int32_t wk_inbuf() { return (int32_t)(uintptr_t)g_in; }
extern "C" int32_t wk_inbuf_cap() { return (int32_t)sizeof(g_in); }
extern "C" int32_t wk_outbuf() { return (int32_t)(uintptr_t)g_out; }
extern "C" int32_t wk_outbuf_cap() { return (int32_t)sizeof(g_out); }

// Raw path used by the contract tests to prove the HOST (not the guest) enforces every
// policy rule: the caller may place any request JSON in wk_inbuf and forward it as-is.
extern "C" int32_t wk_fetch_raw(int32_t req_len) {
  if (req_len < 0 || req_len > (int32_t)sizeof(g_in)) return ERR_EINVAL;
  return host_fetch((int32_t)(uintptr_t)g_in, req_len, (int32_t)(uintptr_t)g_out,
                    (int32_t)sizeof(g_out));
}

// GET https://api.github.com/repos/{owner}/{repo}; use_vault != 0 asks the host to inject the
// vault handle "gh_token" into Authorization (host side only, never into guest memory).
// On success writes {"full_name":..,"stargazers_count":N,"default_branch":..} to wk_outbuf
// and returns its byte length. Negative return = error code.
extern "C" int32_t wk_repo_info(int32_t owner_ptr, int32_t owner_len, int32_t repo_ptr,
                                int32_t repo_len, int32_t use_vault) {
  const char* owner = (const char*)(uintptr_t)owner_ptr;
  const char* repo = (const char*)(uintptr_t)repo_ptr;
  if (!valid_segment(owner, owner_len, 64)) return ERR_EINVAL;
  if (!valid_segment(repo, repo_len, 100)) return ERR_EINVAL;

  Writer w{g_in, (uint32_t)sizeof(g_in), 0, true};
  w.lit("{\"method\":\"GET\",\"url\":\"https://api.github.com/repos/");
  w.bytes(owner, (uint32_t)owner_len);
  w.lit("/");
  w.bytes(repo, (uint32_t)repo_len);
  w.lit("\"");
  if (use_vault != 0) {
    w.lit(",\"vault\":[{\"handle\":\"gh_token\",\"header\":\"Authorization\"}]");
  }
  w.lit("}");
  if (!w.ok) return ERR_EINVAL;

  int32_t rc = host_fetch((int32_t)(uintptr_t)g_in, (int32_t)w.pos, (int32_t)(uintptr_t)g_out,
                          (int32_t)sizeof(g_out));
  if (rc < 0) return rc;
  if (rc < 8) return ERR_EBADRESP;
  uint32_t status = load_u32(g_out);
  uint32_t body_len = load_u32(g_out + 4);
  if (rc != (int32_t)(8u + body_len)) return ERR_EBADRESP;
  if (status < 200u || status > 299u) return ERR_EBADRESP;
  if (body_len > (uint32_t)sizeof(g_out) - 8u) return ERR_EBADRESP;
  if (!parse_repo_json(g_out + 8, body_len)) return ERR_EBADRESP;
  return emit_result();
}
