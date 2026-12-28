// MCP session ids of the bell's MCP gateway (/mcp, /bell/mcp). A session id is SERVER-MINTED, only at an authenticated `initialize`, and bound to the
// pairing that initialized. Every later request that carries `Mcp-Session-Id` is verified against owner + pairing BEFORE the harness gate, any logging or any
// tool runs. An unknown id, another pairing's id, an expired id and a malformed id all get ONE indistinguishable "not found" answer (404, same body), a
// storage failure refuses the request (503, fail closed), and a rejected id never falls back to a fresh session. A request with NO session header keeps the
// legacy behaviour (explicitly: it is recorded under the fixed session id "legacy" of its pairing).
export const MCP_SESSION_TTL_MS = 24 * 3600_000;
export const MAX_LIVE_PER_PAIRING = 32;
export const LEGACY_SESSION = "legacy";
const hex = n => [...crypto.getRandomValues(new Uint8Array(n))].map(b => b.toString(16).padStart(2, "0")).join("");

export class McpSessions {
  constructor(storage) { this.s = storage; }
  // Mints and stores a new id for the authenticated pairing; the oldest live ones beyond the cap are dropped.
  async open(pairingId, now) {
    const id = hex(16);
    const idx = (await this.s.get("msi:" + pairingId)) || [];
    idx.push(id);
    while (idx.length > MAX_LIVE_PER_PAIRING) await this.s.delete("ms:" + idx.shift());
    await this.s.put("ms:" + id, { pairingId, at: now, exp: now + MCP_SESSION_TTL_MS });
    await this.s.put("msi:" + pairingId, idx);
    return id;
  }
  // true only for a live id minted for THIS pairing. Throws when storage fails: the caller must refuse the request.
  async check(pairingId, id, now) {
    if (typeof id !== "string" || !/^[0-9a-f]{32}$/.test(id)) return false;
    const rec = await this.s.get("ms:" + id);
    return !!rec && rec.pairingId === pairingId && rec.exp > now;
  }
}
