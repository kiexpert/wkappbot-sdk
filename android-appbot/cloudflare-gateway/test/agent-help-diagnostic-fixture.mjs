import assert from "node:assert/strict";

// Invoked by the actual strict two-session gateway/phone fixture, not a
// classifier replacement. All protected action routing remains real.
export async function checkAgentHelpDiagnostic(f) {
  const { post, tokenA, tokenB, first, second, hostMeta, hostTrace, refusalTrace, hostMatch } = f;
  const args = ["exec", "Agent.cmd", "--help"];
  const call = (token, session, arg = { args }, id = 11, rpc = "2.0") =>
    post(JSON.stringify({ jsonrpc: rpc, id, method: "tools/call",
      params: { name: "wkappbot_cli", arguments: arg, _meta: hostMeta } }), token, session);
  const reached = (await (await call(tokenA, first)).json()).result;
  assert.equal(reached.content[0].text, "fixture status reached");
  const refused = (await (await call(tokenA, second, { args, budget: 200000 })).json()).result;
  assert.equal(refused.isError, true);
  assert.equal(hostMatch(refused.content[0].text), hostTrace);
  assert.ok(refused.content[0].text.endsWith("trace=" + refusalTrace), "exact Agent help uses the actual refused session trace");
  for (const raw of [first, second, tokenA, hostMeta["openai/session"]])
    assert.ok(!refused.content[0].text.includes(raw));
  for (const [arg,id,rpc] of [
    [{ args: "exec Agent.cmd --help" },11,"2.0"],
    [{ args: ["exec","Agent.cmd","--help","private-arg"] },11,"2.0"],
    [{ args: ["exec","Agent.cmd","--model","codex","--brief","private-arg"] },11,"2.0"],
    [{ args: ["exec","agent.cmd","--help"] },11,"2.0"],
    [{ args, extra: "private-arg" },11,"2.0"],
    [{ args, budget: "200000" },11,"2.0"],
    [{ args },11,"1.0"],
    [{ args },"named-mismatched","2.0"],
  ]) {
    const r = (await (await call(tokenA, second, arg,id,rpc)).json()).result;
    assert.equal(r.isError,true);
    assert.ok(!r.content[0].text.includes("[on-load refusal diagnostic]"));
    assert.ok(!r.content[0].text.includes("private-arg"));
  }
  assert.equal((await call(tokenB,first)).status,404);
  console.log("PASS exact harmless Agent.cmd help: same/different session, no trace on other actions, mismatched reply or foreign owner");
}
