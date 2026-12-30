// GitHub Actions' own OIDC token, checked against GitHub's published keys. One check for every caller that takes one
// (/qa and the runner side of the chat door); each then judges the claims by its own rules.
export const ISSUER = "https://token.actions.githubusercontent.com";

const bytes = value => Uint8Array.from(atob(value.replace(/-/g, "+").replace(/_/g, "/")), c => c.charCodeAt(0));
const part = value => JSON.parse(new TextDecoder().decode(bytes(value)));

async function githubKeys() {
  const response = await fetch(ISSUER + "/.well-known/jwks");
  if (!response.ok) throw Error("keys unavailable");
  return (await response.json()).keys;
}

// Whether a bearer says it comes from GitHub Actions. Unverified: it only picks which check judges the token.
export function claimsGithub(token) {
  const pieces = token.split(".");
  if (pieces.length !== 3 || token.length > 8000) return false;
  try { return part(pieces[1]).iss === ISSUER; } catch { return false; }
}

// Returns { claims } of a genuine, current token for this audience, else { why: the name of the failed check }.
export async function verify(token, audience, { keys = githubKeys, now = () => Date.now() } = {}) {
  const pieces = token.split(".");
  if (pieces.length !== 3 || token.length > 8000) return { why: "format" };
  let header, claims, signature;
  try { header = part(pieces[0]); claims = part(pieces[1]); signature = bytes(pieces[2]); } catch { return { why: "format" }; }
  if (header.alg !== "RS256" || typeof header.kid !== "string") return { why: "algorithm" };
  let jwk;
  try { jwk = (await keys()).find(k => k.kid === header.kid && k.kty === "RSA"); } catch { return { why: "keys" }; }
  if (!jwk) return { why: "key" };
  const key = await crypto.subtle.importKey("jwk", jwk, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["verify"]);
  const signed = new TextEncoder().encode(pieces[0] + "." + pieces[1]);
  if (!await crypto.subtle.verify("RSASSA-PKCS1-v1_5", key, signature, signed)) return { why: "signature" };
  const seconds = now() / 1000;
  if (claims.iss !== ISSUER) return { why: "issuer" };
  if (claims.aud !== audience) return { why: "audience" };
  if (!(Number(claims.exp) > seconds)) return { why: "expired" };
  if (Number(claims.nbf || 0) > seconds + 60) return { why: "not-yet-valid" };
  return { claims };
}
