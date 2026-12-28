// Live check against the deployed Worker: two peers exchange a frame (<300 ms after both are connected),
// then a late joiner receives the ring. Usage: node live-smoke.mjs [baseUrl]
import { randomBytes } from "node:crypto";
const base = (process.argv[2] || "https://wksig.kiexpert.workers.dev").replace(/^http/, "ws");
const ch = randomBytes(16).toString("hex");
const open = (peer) => new Promise((res, rej) => {
  const ws = new WebSocket(`${base}/c/${ch}?peer=${peer}`);
  const q = []; let wake;
  ws.onmessage = (e) => { q.push(JSON.parse(e.data)); wake?.(); };
  ws.onopen = () => res({ ws, next: async (pred) => { for (;;) { const i = q.findIndex(pred); if (i >= 0) return q.splice(i, 1)[0]; await new Promise(r => (wake = r)); } } });
  ws.onerror = () => rej(new Error("ws error"));
});
const a = await open("alice001"), b = await open("bobbob02");
await a.next(m => m.t === "ring"); await b.next(m => m.t === "ring");
const t0 = performance.now();
a.ws.send("Y2lwaGVydGV4dA==");
const got = await b.next(m => m.t === "f");
const ms = Math.round(performance.now() - t0);
if (got.d !== "Y2lwaGVydGV4dA==" || ms >= 300) { console.error("FAIL exchange", ms); process.exit(1); }
const c = await open("carol003");
const ring = await c.next(m => m.t === "ring");
if (ring.frames.length !== 1 || ring.frames[0].d !== got.d) { console.error("FAIL ring"); process.exit(1); }
console.log(`RESULT wksig live: exchange ${ms} ms, late joiner ring ${ring.frames.length} frame`);
for (const x of [a, b, c]) x.ws.close();
process.exit(0);
