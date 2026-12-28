// Seat token endpoint: lets an authorised Claude Code seat obtain a short-lived access token
// for ONE dedicated seat OAuth client (vaulted + SDK-managed), without the owner typing.
// Limits: HMAC-signed request with timestamp+nonce (60 s window, nonce single-use), dedicated
// seat client only, access token only (never a refresh token), TTL <= 1 h, scope appbot:control,
// per-seat rate limit, one audit line per mint (no secrets), one switch (SEAT_REVOKED=1) to stop minting.
export const SEAT_WINDOW_MS = 60_000;
export const SEAT_MAX_TTL_S = 3600;
export const SEAT_RATE_PER_MIN = 6;
const enc = new TextEncoder();
const hex = (buf) => [...new Uint8Array(buf)].map(b => b.toString(16).padStart(2, "0")).join("");
const SEAT_ID = /^[a-z0-9][a-z0-9-]{2,39}$/;
const NONCE = /^[0-9a-f]{16,64}$/;
const SEAT_CLIENT = /^appbot_[0-9a-f]{32}$/;

export function seatSigningString(stamp, nonce, seat) { return `seat-token:v1:${stamp}:${nonce}:${seat}`; }

export async function signSeat(key, stamp, nonce, seat) {
  const k = await crypto.subtle.importKey("raw", enc.encode(key), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return hex(await crypto.subtle.sign("HMAC", k, enc.encode(seatSigningString(stamp, nonce, seat))));
}
async function verifySig(key, stamp, nonce, seat, sig) {
  if (!/^[0-9a-f]{64}$/.test(sig)) return false;
  const k = await crypto.subtle.importKey("raw", enc.encode(key), { name: "HMAC", hash: "SHA-256" }, false, ["verify"]);
  const bytes = Uint8Array.from(sig.match(/../g).map(h => parseInt(h, 16)));
  return crypto.subtle.verify("HMAC", k, bytes, enc.encode(seatSigningString(stamp, nonce, seat)));
}
const deny = (status, reason, extra = {}) => new Response(JSON.stringify({ error: reason }), {
  status, headers: { "content-type": "application/json", "Cache-Control": "no-store", ...extra } });

// deps: { gate(seat, nonce, now) -> {ok, reason}, loadSession() -> vault session | null, now() }
export async function handleSeatToken(request, env, deps) {
  if (env.SEAT_REVOKED === "1") return deny(503, "seat_tokens_revoked");
  if (typeof env.SEAT_KEY !== "string" || env.SEAT_KEY.length < 32 || !SEAT_CLIENT.test(env.SEAT_CLIENT_ID || ""))
    return deny(503, "seat_not_configured");
  const now = deps.now();
  const stamp = request.headers.get("x-appbot-time") || "";
  const nonce = request.headers.get("x-appbot-nonce") || "";
  const seat = request.headers.get("x-appbot-seat") || "";
  const sig = request.headers.get("x-appbot-signature") || "";
  if (!SEAT_ID.test(seat) || !NONCE.test(nonce) || !/^\d{10,16}$/.test(stamp)) return deny(400, "bad_request");
  const age = now - Number(stamp);
  if (age > SEAT_WINDOW_MS || age < -5000) return deny(401, "stale_timestamp");
  if (!(await verifySig(env.SEAT_KEY, stamp, nonce, seat, sig))) return deny(401, "bad_signature");
  // Only after the signature is valid do we spend nonce/rate state (unauthenticated callers cannot fill it).
  const g = await deps.gate(seat, nonce, now);
  if (!g.ok) return deny(g.reason === "rate_limited" ? 429 : 401, g.reason, g.reason === "rate_limited" ? { "Retry-After": "60" } : {});
  const s = await deps.loadSession();
  if (!s?.managed || s.client_id !== env.SEAT_CLIENT_ID || !s.access_token || !String(s.scope || "").split(" ").includes("appbot:control"))
    return deny(503, "seat_session_unavailable");
  const remaining = Math.floor((s.access_expires_at - now) / 1000);
  if (remaining < 120) return deny(503, "seat_token_refreshing", { "Retry-After": "30" });
  const ttl = Math.min(remaining, SEAT_MAX_TTL_S);
  console.log(`AppBot seat token minted seat=${seat} ttl=${ttl}`); // audit: no token, no signature
  return new Response(JSON.stringify({ access_token: s.access_token, token_type: "Bearer", expires_in: ttl, scope: "appbot:control" }),
    { headers: { "content-type": "application/json", "Cache-Control": "no-store" } });
}

// Durable-Object side state: single-use nonces (kept 2 windows) and per-seat per-minute counters.
export async function seatGate(storage, seat, nonce, now) {
  const nk = "seat-nonce:" + nonce;
  if (await storage.get(nk)) return { ok: false, reason: "replayed_nonce" };
  const minute = Math.floor(now / 60000);
  const rk = `seat-rate:${seat}:${minute}`;
  const count = (await storage.get(rk)) || 0;
  if (count >= SEAT_RATE_PER_MIN) return { ok: false, reason: "rate_limited" };
  await storage.put(nk, now + 2 * SEAT_WINDOW_MS);
  await storage.put(rk, count + 1);
  // Opportunistic cleanup of expired nonces and old rate buckets.
  const old = await storage.list({ prefix: "seat-nonce:", limit: 100 });
  for (const [k, exp] of old) if (exp < now) await storage.delete(k);
  const buckets = await storage.list({ prefix: "seat-rate:", limit: 100 });
  for (const k of buckets.keys()) if (Number(k.split(":").pop()) < minute - 1) await storage.delete(k);
  return { ok: true };
}
