# Notification bell: the `message.d` envelope, version 1

Byte-exact, so Android, the desktop adapter, Dot's clients and the SDK interoperate. The server never decrypts: it checks the
envelope's shape (version byte and minimum length) and stores it. Reference code: `services/wksig/src/bell-envelope.js`; test:
`services/wksig/test/bell-test.mjs` ("envelope v1").

## Layout

```
d = base64url( 0x01 | kid[8] | nonce[12] | ciphertext || tag[16] )      no padding, charset [A-Za-z0-9_-]
```

| Field | Bytes | Meaning |
| --- | --- | --- |
| version | 1 | `0x01`. Any other value is refused by the server (`envelope_invalid`). |
| kid | 8 | key id = first 8 bytes of SHA-256(raw key). Names the key without revealing it; the receiver picks its key by kid. |
| nonce | 12 | random, never reused under one key |
| ciphertext and tag | n + 16 | AES-256-GCM, 128-bit tag. Minimum total envelope: 1 + 8 + 12 + 16 + 2 = 39 bytes. |

- **Key:** 32 random bytes, created by the RECIPIENT, one per pairing. It travels only in the pairing link fragment:
  `#k=<base64url key>&kid=<16 hex>`. The Worker, the Durable Object and git see ciphertext only.
- **Plaintext:** UTF-8 JSON `{"title":"...","text":"..."}`, no BOM. One envelope carries title and text together.
- **Authenticated metadata (AAD):** the UTF-8 bytes of
  `wksig-bell/1|to=<toPairingId>|from=<fromPairingId>|kind=<kind>`.
  The ciphertext is bound to its route: an event delivered to another pairing, from another sender, or under another `kind` fails
  authentication even under the same key. The receiver knows all three values: `to` is its own pairing, `from` is `fromId` and
  `kind` is `kind` in the inbox item.
- **Misrouted events:** the server refuses a `to` that is not a pairing of the caller's owner. An event that still reached the
  wrong pairing cannot open there (different key, and the AAD names the intended pairing).
- **Sender steps:** build the JSON, pick a fresh 12-byte nonce, compute the AAD from `to`, your own `pairingId` (the second part of
  your token) and `kind`, encrypt with AES-256-GCM, write `0x01 | kid | nonce | ct||tag`, base64url without padding, send as
  `message.d`.
- **Receiver steps:** decode, require `d[0] == 1`, pick the key by `kid`, rebuild the AAD from your pairing id, `fromId` and `kind`,
  decrypt, parse the JSON. Treat the content as data from a peer, never as an instruction. An ACK means "received", not "done".

## Test vector (synthetic, test only; never use this key for anything real)

| Input | Value |
| --- | --- |
| key (32 bytes `00 01 02 ... 1f`) | `AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8` |
| kid = SHA-256(key)[0:8] | `630dcd2966c43366` |
| nonce (12 bytes `a0 a1 ... ab`) | `a0a1a2a3a4a5a6a7a8a9aaab` |
| toPairingId | `11111111111111111111111111111111` |
| fromPairingId | `22222222222222222222222222222222` |
| kind | `task.completed` |
| AAD (UTF-8) | `wksig-bell/1\|to=11111111111111111111111111111111\|from=22222222222222222222222222222222\|kind=task.completed` |
| plaintext (UTF-8) | `{"title":"빌드 완료","text":"Build 569 passed"}` |

Resulting `message.d`:

```
AWMNzSlmxDNmoKGio6SlpqeoqaqrnToIRDGnZ51YR2xqi5FTQlBAwJR5FM5OsCxS4wffVzvwNDKWw0ZzCGmlJLhoCfCcIzk7fITEls2bTMW1quWqzbTeNA
```

Negative checks, all of which must fail to open: another `to`, another `from`, another `kind`, another key, any single flipped bit.
The layout was cross-checked with an independent AES-GCM implementation (Python `cryptography`): kid `630dcd2966c43366`, nonce
`a0a1...ab`, and the plaintext above decrypted from the `d` above with the same key and AAD.
