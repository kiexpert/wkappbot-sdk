# wksig - encrypted signal relay on Cloudflare

Worker `wksig` relays opaque ciphertext frames between peers of a channel. One Durable Object per channel id (128-bit random hex), WebSocket hibernation so frames are pushed, last 64 frames per peer kept for late joiners, per-IP and per-channel rate limits, idle channels wiped after 24 h. The key stays in the link fragment (`#...`) of the client URL and is never sent to the server; the relay accepts only base64url-style text, so plaintext JSON is refused.

Connect: `wss://wksig.kiexpert.workers.dev/c/<32 hex channel>?peer=<8-32 [a-z0-9] peer id>`

Server -> client: `{"t":"ring","frames":[{from,seq,d}]}` once on join, `{"t":"f",from,seq,d}` per frame, `{"t":"err","reason":...}`. Client -> server: one text frame of ciphertext (max 16384 chars).

Limits: 8 peers/channel, 30 frames/10 s per peer, 200 frames/10 s per channel, 30 connects/min per IP.

Tests: `node --experimental-default-type=module test/wksig-test.mjs` (offline), `node test/live-smoke.mjs` (deployed).
