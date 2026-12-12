# Notification bell: /v1 request and response examples

Synthetic examples for the integrators (Dot, the AppBot phone link, the desktop WkNotify adapter). Everything below is generated
by the bell's own tests from throwaway pairings: ids are placeholders (`<pairingId-claude>`, `<eventId>`), `d` is a version 1 envelope of throwaway test content (byte layout and test vectors: notification-bell-envelope.md), and **no token or key appears anywhere**. The canonical specification is section 8 of `CLAUDE.md` in the private
`kiexpert/wksig` repository; where this page differs, that section wins. Assumptions the SDK made are listed in SDK PR 868.

Auth on every call except `/health` and the admin routes: `Authorization: Bearer <ownerId>.<pairingId>.<secret>`. ownerId and the
sender come from the token, never from a body. `message.d` is opaque AES-GCM ciphertext (base64url charset, at most 16 384
characters). The server checks the envelope's shape only (version byte, length) and never decrypts. The wake argument selects an owner-registered target id (`POST /v1/admin/targets`, admin only), never a URL.

Order of one exchange: Dot's first `GET /v1/inbox` marks its already-approved pairing ready (it grants nothing new) and may select a
registered wake target; Claude sends; the alarm records the wake attempt; Dot lists the inbox (not an ACK) and ACKs; Claude reads
the route states and the three evidence records.

**GET /v1/recipients (before Dot listens)**

```json
{
  "recipients": [
    {
      "pairingId": "<pairingId-dot>",
      "name": "dot",
      "registered": true,
      "receivable": false,
      "state": "paired_offline",
      "wake": "paired_offline"
    }
  ]
}
```

**GET /v1/inbox?wake=claude-pr (Dot, first call)**

```json
{
  "items": [],
  "nextCursor": 0,
  "leaseMs": 45000,
  "registered": true
}
```

**GET /v1/recipients (after)**

```json
{
  "recipients": [
    {
      "pairingId": "<pairingId-dot>",
      "name": "dot",
      "registered": true,
      "receivable": true,
      "state": "ready",
      "wake": "pr_comment"
    }
  ]
}
```

**POST /v1/events -> 202**

```json
{
  "eventId": "<eventId>",
  "state": "accepted",
  "wake": "pr_comment"
}
```

**GET /v1/inbox (Dot)**

```json
{
  "items": [
    {
      "eventId": "<eventId>",
      "seq": 1,
      "from": "claude-session",
      "fromId": "<pairingId-claude>",
      "kid": "630dcd2966c43366",
      "kind": "task.completed",
      "d": "<d: envelope v1, see notification-bell-envelope.md>",
      "createdAt": 1800000003000,
      "expiresAt": 1800086403000,
      "acked": false
    }
  ],
  "nextCursor": 1,
  "leaseMs": 45000,
  "registered": true
}
```

**POST /v1/events/{eventId}/ack (Dot)**

```json
{
  "eventId": "<eventId>",
  "state": "acked",
  "ackedAt": 1800000005000,
  "late": false
}
```

**GET /v1/events/{eventId} (Claude, the sender)**

```json
{
  "eventId": "<eventId>",
  "state": "acked",
  "kind": "task.completed",
  "createdAt": 1800000003000,
  "expiresAt": 1800086403000,
  "routes": {
    "wake": {
      "kind": "pr_comment",
      "state": "sent",
      "attempts": [
        {
          "n": 1,
          "at": 1800000003000,
          "ok": true
        }
      ],
      "nextAttemptAt": null
    },
    "fallback": {
      "sentAt": null
    },
    "dismiss": {
      "sentAt": null
    }
  },
  "evidence": {
    "wake": {
      "receiptId": "pr-comment-1001"
    },
    "receive": {
      "at": 1800000004000
    },
    "ack": {
      "at": 1800000005000
    }
  }
}
```

**POST /v1/events again, same requestId -> 202 duplicate**

```json
{
  "eventId": "<eventId>",
  "state": "acked",
  "duplicate": true
}
```

**same requestId, different body -> 409**

```json
{
  "error": "request_id_conflict"
}
```

**plaintext -> 400 not_ciphertext**

```json
{
  "error": "not_ciphertext",
  "message": "message.d must be base64url-style ciphertext (A-Za-z0-9_-+/=.), never plaintext"
}
```


Rate limit answer (`POST /v1/events`, 31st call in a minute): HTTP 429, header `retry-after: N`, body `{"error":"rate_limited","retryAfter":N}`.
Other refusals: 401 `unauthorized`, 404 `unknown_recipient` / `not_found`, 410 `cancelled`, 413 `message_too_large`, 409 `recipient_full`.
