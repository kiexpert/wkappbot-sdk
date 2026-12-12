// harness-core: the tool-call guard decisions as one pure function (no fs, no process, no clock), so the same module runs where the call lands:
// the Cloudflare Worker here, and the AppBot app. STUB until the kih extraction (1211a) lands: it allows everything, plus ONE test-only block rule (any tool called with __harness_test_block: true; pinned by docs/guide/harness-stub-fixture.json, replayed here and in the Android HarnessCoreTest)
// so the gate is exercised end to end. Replace this file with the real module; the call contract below is fixed.
//   decide({ tool, args, caller, recentRows }) -> { verdict: "allow" | "warn" | "block", text: string, skill: string | null }
export const HARNESS_CORE_VERSION = "stub-0";
export function decide({ tool, args }) {
  if (args && args.__harness_test_block === true) return { verdict: "block", text: "harness-core test rule: this call is blocked.", skill: "harness-test" };
  return { verdict: "allow", text: "", skill: null };
}
