// What someone who knows only the address can read without signing in. Public text: nothing about the phone, an
// account or a key belongs here.
import { BASE, noStore } from "./gateway-shared.js";

export const PUBLIC_HELP = `wkappbot gateway - public help

No sign-in needed, at ${BASE}:
  GET  /             this help
  GET  /health       gateway status
  POST /skills/mcp   MCP skills door, read only (JSON-RPC 2.0)
    tools/call wkappbot_cli args ["help"]
    tools/call wkappbot_cli args ["skill","search","<3+ words>"]
    tools/call wkappbot_cli args ["skill","read","<id>"]
    tools/call wkappbot_cli args ["skill","list"]
    tools/call wkappbot_cli args ["reflex","<words>"]

Screen and app verbs (a11y) need sign-in first:
  POST /mcp          OAuth sign-in, then the same wkappbot_cli tool
`;

export const PUBLIC_INSTRUCTIONS = 'Read-only public skills. Call wkappbot_cli with args ["help"] to see what needs ' +
  "no sign-in; screen and app (a11y) verbs need sign-in on /mcp.";

export const helpResponse = () => new Response(PUBLIC_HELP,
  { headers: { ...noStore, "Content-Type": "text/plain; charset=utf-8" } });

// Every 401 of /mcp: says where the public help is. The challenge (RFC 6750) is set only when a sign-in came.
export function unauthorizedResponse(replyHeaders, hadAuthorization, challenge) {
  const headers = new Headers(replyHeaders);
  headers.delete("content-length");
  headers.set("content-type", "application/json");
  if (hadAuthorization) headers.set("www-authenticate", challenge("phone refused"));
  return new Response(JSON.stringify({ error: "unauthorized",
    message: "Sign-in required. The public help and the read-only skills door need none.", help: BASE + "/" }),
    { status: 401, headers });
}
