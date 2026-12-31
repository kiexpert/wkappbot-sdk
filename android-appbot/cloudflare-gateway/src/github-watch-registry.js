// The authenticated device bridge owns subscription state. No public mutation endpoint.
// Pairing IDs stay on the phone; this snapshot is only a bounded routing-interest set.
export const WATCH_MAX = 64;
export const WATCH_BODY = 65536;
const KEY = "github-watch-registry-v1";
const REPO = /^[A-Za-z0-9_.-]{1,100}\/[A-Za-z0-9_.-]{1,100}$/;
const NONCE = /^[A-Za-z0-9_-]{16,80}$/;
const EVENTS = new Set(["pull_request","issue_comment","pull_request_review","pull_request_review_comment"]);
const exact = (o, keys) => !!o && typeof o === "object" && !Array.isArray(o) &&
  Object.keys(o).length === keys.length && keys.every(k => Object.hasOwn(o,k));

function normalize(rows) {
  if (!Array.isArray(rows) || rows.length > WATCH_MAX) return null;
  const result = new Map();
  for (const r of rows) {
    if (!exact(r,["repo","repoId","pull","events"]) || !REPO.test(r.repo || "") ||
        !Number.isSafeInteger(r.repoId) || r.repoId < 1 ||
        (r.pull !== null && (!Number.isSafeInteger(r.pull) || r.pull < 1)) ||
        !Array.isArray(r.events) || !r.events.length || r.events.length > EVENTS.size ||
        !r.events.every(e => typeof e === "string" && EVENTS.has(e)) ||
        new Set(r.events).size !== r.events.length) return null;
    const canonical = { repo:r.repo.toLowerCase(), repoId:r.repoId,pull:r.pull,events:[...r.events].sort() };
    result.set(JSON.stringify(canonical),canonical);
  }
  return [...result].sort(([a],[b])=>a<b?-1:a>b?1:0).map(([,r])=>r);
}

// Called by DeviceConnection only from its currently authenticated owner socket and under DO serialization.
export async function applyWatchSync(storage, frame, stillCurrent, expectedEpoch) {
  if (!exact(frame,["type","epoch","revision","nonce","rows"]) || frame.type !== "watch_sync" ||
      typeof expectedEpoch !== "string" || !NONCE.test(expectedEpoch) || frame.epoch !== expectedEpoch ||
      !Number.isSafeInteger(frame.revision) || frame.revision < 0 || !NONCE.test(frame.nonce || "")) return {ok:false,reason:"invalid"};
  const rows=normalize(frame.rows);
  if(!rows || (frame.revision===0 && rows.length!==0)) return {ok:false,reason:"invalid"};
  const old=await storage.get(KEY);
  if(!stillCurrent())return {ok:false,reason:"stale_socket"};
  if(old && (!Number.isSafeInteger(old.revision)||!Array.isArray(old.rows)))return {ok:false,reason:"store_invalid"};
  const same=old?.epoch===expectedEpoch;
  if(same && old.revision>frame.revision)return {ok:false,reason:"stale_revision"};
  if(same && old.revision===frame.revision && JSON.stringify(old.rows)!==JSON.stringify(rows))return {ok:false,reason:"revision_conflict"};
  if(!same || old.revision!==frame.revision) await storage.put(KEY,{epoch:expectedEpoch,revision:frame.revision,rows});
  return {ok:true,epoch:expectedEpoch,revision:frame.revision,nonce:frame.nonce};
}

// Only non-content facts from the verified GitHub webhook reach this internal lookup.
export async function watchMatches(storage,f) {
  if(!f || !REPO.test(f.repo||"") || !Number.isSafeInteger(f.repoId) || f.repoId<1 ||
    !Number.isSafeInteger(f.number)||f.number<1 || f.pull!==true || !EVENTS.has(f.event))return false;
  const old=await storage.get(KEY);
  if(old===undefined || old===null)return false;
  const rows=normalize(old.rows);
  if(!rows)return null;
  return rows.some(r=>r.repoId===f.repoId && r.repo===f.repo.toLowerCase() &&
    (r.pull===null || r.pull===f.number) && r.events.includes(f.event));
}
