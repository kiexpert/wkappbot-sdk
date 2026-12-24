import { createHash, randomBytes } from 'node:crypto';

// Isolated lifecycle model, NOT an authorization provider or server integration.
const HANDLE = /^ws1_[0-9a-f]{64}$/;
const DIGEST = /^[0-9a-f]{64}$/;
const FIELDS = ['host', 'grant', 'device', 'work', 'catalog',
  'grantEpoch', 'deviceEpoch', 'catalogEpoch'];
const hash = value => createHash('sha256').update(value).digest('hex');

export class WorkSessionModel {
  #rows = new Map();
  #last = -1;

  constructor({ verify, now = Date.now, ttlMs = 300000, capacity = 128 }) {
    if (typeof verify !== 'function' || typeof now !== 'function' ||
        !Number.isSafeInteger(ttlMs) || ttlMs < 1 || ttlMs > 300000 ||
        !Number.isSafeInteger(capacity) || capacity < 1 || capacity > 128) {
      throw Error('invalid fixture bounds');
    }
    this.verify = verify;
    this.now = now;
    this.ttlMs = ttlMs;
    this.capacity = capacity;
    Object.freeze(this);
  }

  #binding(evidence) {
    // Only a test fixture verifier supplies this binding, never request fields.
    try {
      const verified = this.verify(evidence);
      if (!verified) return null;
      const values = FIELDS.map(key => verified[key]);
      if (values.some(value => typeof value !== 'string' || !DIGEST.test(value))) return null;
      return hash(JSON.stringify(['appbot-work-session-binding-v1', ...values]));
    } catch {
      return null;
    }
  }

  #clock() {
    let t;
    try { t = this.now(); } catch { this.#rows.clear(); return null; }
    if (!Number.isSafeInteger(t) || t < 0 || t < this.#last ||
        t > Number.MAX_SAFE_INTEGER - this.ttlMs) {
      this.#rows.clear();
      return null;
    }
    this.#last = t;
    for (const [key, row] of this.#rows) {
      if (row.until <= t) this.#rows.delete(key);
    }
    return t;
  }

  issue(evidence) {
    const binding = this.#binding(evidence), t = this.#clock();
    if (!binding || t === null || this.#rows.size >= this.capacity) return null;
    const handle = 'ws1_' + randomBytes(32).toString('hex');
    const key = hash(handle);
    if (this.#rows.has(key)) return null;
    this.#rows.set(key, { binding, until: t + this.ttlMs });
    return handle;
  }

  // A correlation result only. It cannot authorize a call or carry receipts.
  matches(evidence, handle) {
    const binding = this.#binding(evidence), t = this.#clock();
    if (!binding || t === null || typeof handle !== 'string' || !HANDLE.test(handle)) return false;
    return this.#rows.get(hash(handle))?.binding === binding;
  }

  close(evidence, handle) {
    if (!this.matches(evidence, handle)) return false;
    return this.#rows.delete(hash(handle));
  }
}
