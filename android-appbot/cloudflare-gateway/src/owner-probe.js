// Managed OAuth session refresh (cron) and the narrow signed owner CI probe.
import { bridgeRequest } from "./bridge.js";
import { BASE, enc, getDeviceStub, hexDigest, vaultEnvironment } from "./gateway-shared.js";
import { listVaultFiles, loadVault } from "./auth-vault.js";
import { portalAddressTarget, summarizePortalTree } from "./portal-summary.js";

// Refresh only SDK-managed sessions. Third-party ChatGPT clients retain exclusive
// control of their own rotating refresh token, avoiding cross-client invalidation.
// [report.stale] counts managed sessions whose refresh the phone rejected with HTTP 400 (a stale or revoked refresh token): such a session is skipped, not
// fatal, so one dead session cannot stop the others from rotating; every other failure still throws.
export async function refreshManagedSessions(env, report = { stale: 0 }) {
  if (!env?.DEVICE || !/^[a-f0-9]{64}$/.test(env.DEVICE_KEY || "") ||
      !env.AUTH_GITHUB_TOKEN) return;
  const status = await getDeviceStub(env).fetch("https://device.internal/status");
  if (!status.ok || !(await status.json()).online) return;
  const vaultEnv = await vaultEnvironment(env);
  const deviceId = (await hexDigest(env.DEVICE_KEY)).slice(0, 24);
  const files = await listVaultFiles(vaultEnv);
  let refreshed = 0;
  for (const file of files) {
    // Legacy bridge has exactly one authenticated phone. Unrelated device
    // records are never refreshed or routed to the wrong phone.
    if (file.device_id !== deviceId) continue;
    const saved = await loadVault(vaultEnv, file.device_id, file.client_id);
    const session = saved?.session;
    if (!session?.managed || !session.refresh_token) continue;
    if (session.refresh_expires_at <= Date.now()) continue;
    if (session.access_expires_at > Date.now() + 15 * 60000) continue;
    const body = new URLSearchParams({
      grant_type: "refresh_token",
      client_id: file.client_id,
      refresh_token: session.refresh_token,
      resource: BASE + "/mcp"
    }).toString();
    const request = new Request(BASE + "/token", {
      method: "POST",
      headers: { "content-type": "application/x-www-form-urlencoded" },
      body
    });
    const response = await bridgeRequest(request, env, new URL(request.url));
    // Name which half failed (the phone's refresh, or storing the rotated token), with bounded values only: an HTTP status, or the vault header and reason the /token branch sets.
    if (response.status === 400) { report.stale++; continue; }
    if (response.status !== 200) throw new Error("Managed token refresh failed: HTTP " + (Number.isInteger(response.status) ? response.status : 0));
    const vault = response.headers.get("x-appbot-vault");
    if (vault !== "stored") {
      const bounded = v => (/^[A-Za-z0-9:_.-]{1,80}$/.test(v || "") ? v : "none");
      throw new Error("Managed token refreshed but not stored: vault " + bounded(vault) + ", reason " + bounded(response.headers.get("x-appbot-vault-reason")));
    }
    refreshed++;
  }
  console.log("AppBot managed OAuth sessions refreshed: " + refreshed);
  return refreshed;
}

// Narrow owner CI probe; never return screen contents or OAuth credentials.
export async function handleOwnerProbe(request, env, url, bridgeConfigured) {
    const secret = env.AUTH_GITHUB_TOKEN?.trim();
    if (!secret || !bridgeConfigured) return new Response("Unavailable", { status: 503 });
    const raw = await request.text();
    if (raw.length > 512) return new Response("Request too large", {status:413});
    let payload={mode:"probe"};
    if (raw) {
      try {payload=JSON.parse(raw);} catch {return new Response("Bad request",{status:400});}
    }
    if (payload?.mode !== "probe" && payload?.mode !== "portal-summary" && payload?.mode !== "portal-action")
      return new Response("Unknown action", {status:400});
    // v1 remains available exclusively for the old fixed boolean test.
    // v2 covers every byte of the request body to block mode tampering.
    if (raw && payload.mode === "probe") return new Response("Bad request",{status:400});
    if (!raw && payload.mode !== "probe") return new Response("Bad request",{status:400});
    const key = await crypto.subtle.importKey("raw", enc.encode(secret), {name:"HMAC",hash:"SHA-256"}, false, ["verify"]);
    const stamp = request.headers.get("x-appbot-time") || "";
    const sig = request.headers.get("x-appbot-signature") || "";
    const signed = raw ? "owner-probe:v2:"+stamp+":"+(await hexDigest(raw)) : "owner-probe:v1:"+stamp;
    // Return only a bounded failure category, never keys, signatures or bodies.
    const deny = stage => new Response("Unauthorized", {status:401,headers:{
      "X-AppBot-Auth-Stage":stage,"Cache-Control":"no-store"
    }});
    if (!/^\d{13}$/.test(stamp) || Math.abs(Date.now()-Number(stamp)) > 60000)
      return deny("timestamp");
    if (!/^[a-f0-9]{64}$/.test(sig)) return deny("signature-format");
    const valid = await crypto.subtle.verify("HMAC", key,
      Uint8Array.from(sig.match(/../g), x=>parseInt(x,16)), enc.encode(signed));
    if (!valid) return deny("signature-mismatch");
    // Which step failed, reported with the failure (stage + our own bounded message, never a token, key or response body): a bare 502 hid the cause of a deploy workflow that stayed red.
    let stage = "refresh";
    try {
      const report = { stale: 0 };
      await refreshManagedSessions(env, report);
      stage = "vault";
      const v = await vaultEnvironment(env);
      const deviceId = (await hexDigest(env.DEVICE_KEY)).slice(0,24);
      for (const f of await listVaultFiles(v)) {
        if (f.device_id !== deviceId) continue;
        const s = (await loadVault(v, f.device_id, f.client_id))?.session;
        if (!s?.managed || s.access_expires_at <= Date.now()) continue;
        const call = async (method, params={}) => {
          const q = new Request(BASE+"/mcp",{method:"POST",headers:{"authorization":"Bearer "+s.access_token,"content-type":"application/json","accept":"application/json, text/event-stream"},body:JSON.stringify({jsonrpc:"2.0",id:1,method,params})});
          const response = await bridgeRequest(q,env,new URL(q.url));
          if (!response.ok) throw Error("MCP unavailable");
          return (await response.json()).result;
        };
        stage = "tools_list";
        const tools = await call("tools/list");
        if (payload.mode === "portal-summary") {
          if (!tools?.tools?.some(t=>t.name==="a11y_tree")) throw Error("Tool unavailable");
          const tree = await call("tools/call",{name:"a11y_tree",arguments:{}});
          if (tree?.isError || !Array.isArray(tree?.content)) throw Error("Accessibility tree unavailable");
          const summary = summarizePortalTree(tree.content.find(c=>c.type==="text")?.text);
          return Response.json({ok:summary.ok,screen:summary},{headers:{"Cache-Control":"no-store"}});
        }
        if (payload.mode === "portal-action") {
          // Narrow GUI navigation only; no arbitrary MCP tool execution.
          // Sign-in, consent, upload and final publication require an owner.
          const allowedClicks = new Set([
            "Chrome","크롬","인터넷","브라우저","Samsung Internet",
            "Plugins","플러그인","Upload new or existing plugin",
            "Upload plugin","Create plugin","With MCP","MCPs",
            "Connect","Continue","Next","Select","Choose file",
            "Downloads","파일","다운로드","Sign in","Log in",
            "OpenAI","OpenAI Platform","Go"
          ]);
          const action=payload.action;
          if (action === "open_browser") {
            // Operate entirely within one phone session so a chat app cannot
            // reclaim focus between separate 15s GitHub Actions requests.
            await call("tools/call",{name:"global_action",arguments:{name:"home"}});
            await new Promise(resolve=>setTimeout(resolve,550));
            const tree = await call("tools/call",{name:"a11y_tree",arguments:{}});
            const summary = summarizePortalTree(tree?.content?.find(c=>c.type==="text")?.text);
            const controls = summary.controls || [];
            const choices=["Chrome","크롬","인터넷","Samsung Internet"];
            const match=choices.find(x=>controls.some(c=>c.label.toLowerCase()===x.toLowerCase()));
            if (!match) return Response.json({ok:false,action,performed:false,
              reason:"browser_icon_not_visible",screen:summary},
              {status:409,headers:{"Cache-Control":"no-store"}});
            const clicked=await call("tools/call",{name:"a11y_click",arguments:{query:match}});
            const performed=!clicked?.isError &&
              clicked?.content?.some(c=>c.type==="text" && c.text?.trim()==="true");
            await new Promise(resolve=>setTimeout(resolve,550));
            const next=await call("tools/call",{name:"a11y_tree",arguments:{}});
            const screen=summarizePortalTree(next?.content?.find(c=>c.type==="text")?.text);
            return Response.json({ok:performed,action,performed,screen},
              {status:performed?200:409,headers:{"Cache-Control":"no-store"}});
          }
          let toolName, toolArgs;
          if (action==="home" || action==="back") {
            toolName="global_action"; toolArgs={name:action};
          } else if (action==="click" && allowedClicks.has(payload.query)) {
            toolName="a11y_click"; toolArgs={query:payload.query};
          } else if (action==="open_portal" &&
            (payload.url==="https://chatgpt.com/plugins" ||
             payload.url==="https://platform.openai.com/apps" ||
             payload.url==="https://platform.openai.com/plugins")) {
            toolName="open_portal";toolArgs={url:payload.url};
          } else if (action==="type_portal_url" &&
            (payload.url==="https://chatgpt.com/plugins" ||
             payload.url==="https://platform.openai.com/apps" ||
             payload.url==="https://platform.openai.com/plugins")) {
            // A wrong focused app must never receive a URL or account data.
            const tree=await call("tools/call",{name:"a11y_tree",arguments:{}});
            if (tree?.isError) throw Error("Accessibility tree unavailable");
            const scope=portalAddressTarget(tree?.content?.find(c=>c.type==="text")?.text);
            if (!scope) return Response.json({ok:false,reason:"scoped_address_bar_unavailable"},{status:409});
            toolName="a11y_type";toolArgs={text:payload.url,...scope};
          } else {
            return new Response("Disallowed portal action",{status:400});
          }
          if (!tools?.tools?.some(t=>t.name===toolName))
            return Response.json({ok:false,reason:"tool_unavailable"},{status:503});
          const executed=await call("tools/call",{name:toolName,arguments:toolArgs});
          const completed=!executed?.isError &&
            executed?.content?.some(c=>{
              if(c.type!=="text")return false;
              if(toolName!=="a11y_type")return c.text?.trim()==="true";
              try { const reply=JSON.parse(c.text); return reply?.ok===true && reply?.code==="VERIFIED"; }
              catch { return false; }
            });
          let screen;
          if (completed) {
            await new Promise(resolve=>setTimeout(resolve,400));
            const tree=await call("tools/call",{name:"a11y_tree",arguments:{}});
            screen=summarizePortalTree(tree?.content?.find(c=>c.type==="text")?.text);
          }
          return Response.json({ok:completed,action,performed:completed,screen},
            {status:completed?200:409,headers:{"Cache-Control":"no-store"}});
        }
        stage = "a11y_find";
        if (!tools?.tools?.some(t=>t.name==="a11y_find")) throw Error("Tool unavailable");
        const found = await call("tools/call",{name:"a11y_find",arguments:{query:"__wkappbot_owner_probe_no_match__"}});
        const answered = !!found?.content && !found.isError;
        // The probe sends no MCP session and reads no skills, so the phone's on-load/skills lock refuses the tool. That still proves the relay
        // reaches the phone: a WARN, never a receipt or an exemption. Only the lock's own category leaves the Worker, never the text.
        const lock = found?.isError ? /^REFUSED\[(no-session|skills|on-load|intent)-lock\]:/.exec(found.content?.find(c=>c.type==="text")?.text || "")?.[1] : undefined;
        const body = lock ? {ok:false,warn:"tool_locked",tools_list:true,a11y_find:false,refusal:lock}
          : {ok:answered,tools_list:true,a11y_find:answered,refusal:answered ? "none" : "other"};
        return Response.json(body,{headers:{"Cache-Control":"no-store"}});
      }
      // Only stale sessions were found (the phone refused their refresh with 400): a WARN the deploy workflow prints loudly, never a pass.
      if (report.stale > 0) return Response.json({ok:false,warn:"managed_session_stale",stage:"refresh",stale:report.stale},{headers:{"Cache-Control":"no-store"}});
      return Response.json({ok:false,stage:"no_managed_session"},{status:503,headers:{"Cache-Control":"no-store"}});
    } catch (e) {
      // Every message thrown on this path is one of this Worker's own fixed strings (vault HTTP statuses, "MCP unavailable", ...); anything else reports only its class.
      const msg = e instanceof Error && /^[A-Za-z0-9 :./,()_-]{1,120}$/.test(e.message || "") ? e.message : (e?.name || "Error");
      return Response.json({ok:false,stage,error:msg},{status:502,headers:{"Cache-Control":"no-store"}});
    }
}
