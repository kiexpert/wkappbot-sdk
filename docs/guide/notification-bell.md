# Notification bell: one channel every AI can use

**Status: pointer page. The canonical specification is section 8 of `CLAUDE.md` in the private `kiexpert/wksig` repository**
(final spec, owner order 2026-12-12). Where this page and that section differ, that section wins. This page only records what
the SDK implements and where it lives, so a reader of the public repository knows what to expect.

## What the SDK implements

- **Host:** the WkSig Worker (`services/wksig`), one Durable Object per owner. The `wkappbot-mcp` gateway only proxies to it.
- **Source contract:** REST `/v1` (recipients, events, inbox, ack, events/{id}). The MCP tools `notify_recipients`, `notify_send`,
  `notify_receive`, `notify_ack` and `notify_status` are thin wrappers that map one to one onto it.
- **Payload:** opaque ciphertext only (`[A-Za-z0-9_-+/=.]`, at most 16 384 characters, the same frame as the wksig relay,
  `{from, seq, d}`). The AES-GCM key is created by the recipient and travels only in the pairing link fragment, so the Worker
  and the git providers never see plaintext.
- **Wake adapters send a hint only, never the body:** a comment `bell seq=N` on a PR in the private wksig repo for Claude Code
  cloud sessions, SSE for the phone, a poll for everything else, `paired_offline` otherwise. Fallback: a Haiku sector loops
  `notify_receive` until a message arrives.
- **Phone:** the on-device mailbox of PR 863 stays as the offline cache and local API and syncs with the bell as an ordinary client.
- **Privacy:** message text never appears in logs, health, SSE, PR comments, telemetry or error bodies; 24 h retention at most.

## Proof the SDK produces

A two-pairing selftest under `wrangler dev` and against the deployed Worker, an isolation test (no cross-recipient fetch, ack or
status), and one real Claude wake with the send-to-ack latency printed. The first prototype, SDK PR 866 (a sibling worker), has
9 offline tests and a 19-step live smoke; its mailbox logic is being ported into the WkSig Worker.

## Pull requests

1. This pointer page.
2. The WkSig Worker changes (REST `/v1`, the per-owner DO, rate limits, ACK deadline and fallback, the three evidence records) with
   tests.
3. The MCP wrappers and the wake adapters, with the deployed proof.
4. The phone mailbox as a bell client.
