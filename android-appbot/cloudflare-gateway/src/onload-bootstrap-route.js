/**
 * Opt-in adapter seam for the existing owner-device bridge. Absent a valid
 * server configuration the public/catalog and ordinary gateway behavior is unchanged.
 * Never treats a request header, local catalog result or this predicate as a receipt.
 * Positive means leave the original request untouched for the existing phone
 * transport, which owns bearer + session verification and all on-load receipts.
 */
export function usePhoneOnLoadBootstrap(body, configuredProof) {
  if (typeof configuredProof !== "string" || configuredProof.length > 8192) return false;
  let config, request;
  try {
    config = JSON.parse(configuredProof);
    request = JSON.parse(body);
  } catch { return false; }
  const ids = config?.skills;
  if (typeof config?.version !== "string" || !/^[a-zA-Z0-9][.a-zA-Z0-9_-]{0,79}$/.test(config.version) ||
      !Array.isArray(ids) || !ids.length || ids.length > 64 ||
      new Set(ids).size !== ids.length ||
      !ids.every(id => typeof id === "string" && /^[a-z0-9][.a-z0-9_-]{0,119}$/.test(id))) return false;
  if (request?.jsonrpc !== "2.0" ||
      !["string", "number"].includes(typeof request.id) ||
      request.method !== "tools/call" || request.params?.name !== "wkappbot_cli") return false;
  const input = request.params.arguments;
  if (!input || Object.keys(input).length !== 1 || !Array.isArray(input.args)) return false;
  const argv = input.args;
  if (!argv.every(x => typeof x === "string") || argv[0] !== "skill") return false;
  if (argv[1] === "read") return argv.length === 3 && ids.includes(argv[2]);
  return argv[1] === "search" && argv.length >= 3 && argv.length <= 18 &&
    argv.slice(2).every(word => word.length <= 256 && word.trim() && !word.startsWith("-"));
}
