// harness-core: the tool-call guard decisions as one pure function (no fs, no process, no clock), so the same module runs where the call lands:
// the Cloudflare Worker, and the AppBot app (embedded in the signed JS core, so a core OTA updates the gate without an APK release).
// STUB until the kih extraction (1211a) lands: this file is the ONE source; android-appbot/scripts/sync-harness-core.py copies it into core.js and a
// unit test fails when they differ. Replace this file with the real module; the call contract below is fixed.
//   decide({ tool, args, caller, recentRows }) -> { verdict: "allow" | "warn" | "block", text: string, skill: string | null }
// Rules of the stub: (1) test-only block: any call with args.__harness_test_block === true; (2) the ONE warn: a write-like call whose path argument
// sits in a place Android may purge or replace (cacheDir, cacheDir/tmp, the install dir). No folder layout is enforced anywhere else.
export const HARNESS_CORE_VERSION = "stub-1";
const PURGEABLE = /(^|\/)(cache|code_cache)(\/|$)|\/data\/app\/|\/data\/(user\/\d+|data)\/[^/]+\/(cache|code_cache)(\/|$)|^cacheDir(\/|$)|\/Android\/data\/[^/]+\/cache(\/|$)/;
const WRITE_LIKE = /(write|clone|git|save|create|mkdir|download|init|commit|checkout|push|pull|touch|copy|move|install|extract|unzip|store)/i;
function stringsOf(v, out) {
  if (typeof v === "string") out.push(v);
  else if (Array.isArray(v)) v.forEach(x => stringsOf(x, out));
  else if (v && typeof v === "object") Object.values(v).forEach(x => stringsOf(x, out));
  return out;
}
export function decide({ tool, args }) {
  if (args && args.__harness_test_block === true) return { verdict: "block", text: "harness-core test rule: this call is blocked.", skill: "harness-test" };
  const all = stringsOf(args ?? {}, []);
  const writeLike = WRITE_LIKE.test(String(tool || "")) || all.some(s => /^(clone|init|git|commit|push|pull|checkout)$/i.test(s));
  if (writeLike && all.some(s => PURGEABLE.test(s))) {
    return { verdict: "warn", text: "Repo or work files written here may be purged or replaced by Android (cacheDir, cacheDir/tmp or the install dir) and be lost. Documents, Download or any folder of your own is safer. This call is not blocked.", skill: "storage-purgeable-path" };
  }
  return { verdict: "allow", text: "", skill: null };
}
