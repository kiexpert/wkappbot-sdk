// The message.d envelope, version 1 (byte-exact, so Android, the desktop adapter and Dot's clients interoperate).
//
//   d = base64url( 0x01 | kid[8] | nonce[12] | ciphertext || tag[16] )          (no padding, charset [A-Za-z0-9_-])
//   cipher    AES-256-GCM, 128-bit tag, key = 32 random bytes created by the RECIPIENT, one key per pairing
//   kid       first 8 bytes of SHA-256(key): names the key without revealing it
//   nonce     12 random bytes, never reused under one key
//   AAD       UTF-8 bytes of  "wksig-bell/1|to=<toPairingId>|from=<fromPairingId>|kind=<kind>"
//   plaintext UTF-8 JSON  {"title":"...","text":"..."}  (no BOM)
//
// The AAD binds the ciphertext to its route: an event delivered to another pairing, from another sender or under another kind fails
// authentication even if the key were the same. The server never decrypts; it only checks the envelope's shape (version byte,
// length) and exposes kid so a receiver can pick the right key. Key delivery: the pairing link FRAGMENT  #k=<base64url key>&kid=<16 hex>.
export const VERSION = 1, KID_LEN = 8, NONCE_LEN = 12, TAG_LEN = 16, HEADER_LEN = 1 + KID_LEN + NONCE_LEN;
const te = new TextEncoder(), td = new TextDecoder("utf-8", { fatal: true });

export const b64uEncode = bytes => btoa(String.fromCharCode(...bytes)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
export const b64uDecode = s => {
  const t = s.replace(/-/g, "+").replace(/_/g, "/"); const bin = atob(t + "=".repeat((4 - (t.length % 4)) % 4));
  return Uint8Array.from(bin, c => c.charCodeAt(0));
};
export const hexOf = bytes => [...bytes].map(b => b.toString(16).padStart(2, "0")).join("");
export const aad = (toId, fromId, kind) => te.encode(`wksig-bell/1|to=${toId}|from=${fromId}|kind=${kind}`);
export async function keyId(rawKey) { return new Uint8Array(await crypto.subtle.digest("SHA-256", rawKey)).slice(0, KID_LEN); }

// Shape check only (no key needed): version byte, minimum length. Used by the server.
export function parseEnvelope(d) {
  let bytes; try { bytes = b64uDecode(d); } catch { return null; }
  if (bytes.length < HEADER_LEN + TAG_LEN + 2 || bytes[0] !== VERSION) return null;
  return { version: bytes[0], kid: hexOf(bytes.slice(1, 1 + KID_LEN)), nonce: bytes.slice(1 + KID_LEN, HEADER_LEN), ct: bytes.slice(HEADER_LEN) };
}
export async function seal({ key, toId, fromId, kind = "message", title = "", text = "", nonce }) {
  const k = await crypto.subtle.importKey("raw", key, "AES-GCM", false, ["encrypt"]);
  const n = nonce || crypto.getRandomValues(new Uint8Array(NONCE_LEN));
  const ct = new Uint8Array(await crypto.subtle.encrypt({ name: "AES-GCM", iv: n, additionalData: aad(toId, fromId, kind), tagLength: 128 }, k, te.encode(JSON.stringify({ title, text }))));
  const out = new Uint8Array(HEADER_LEN + ct.length);
  out[0] = VERSION; out.set(await keyId(key), 1); out.set(n, 1 + KID_LEN); out.set(ct, HEADER_LEN);
  return b64uEncode(out);
}
// Throws when the key, the route (to, from, kind) or any byte is wrong.
export async function open({ key, d, toId, fromId, kind = "message" }) {
  const e = parseEnvelope(d); if (!e) throw new Error("envelope_invalid");
  const k = await crypto.subtle.importKey("raw", key, "AES-GCM", false, ["decrypt"]);
  const pt = await crypto.subtle.decrypt({ name: "AES-GCM", iv: e.nonce, additionalData: aad(toId, fromId, kind), tagLength: 128 }, k, e.ct);
  return JSON.parse(td.decode(pt));
}
