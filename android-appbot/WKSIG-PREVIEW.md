# WkSig v1 Android foreground preview

Existing app route: Settings → AI notifications → WkSig receive preview.
This is separate from build 574's device-local notification mailbox. It does not use
GitHub for delivery. Use only an owner-authorized HTTPS WkSig origin and synthetic
pairings for integration smoke. Do not put tokens or key bytes in GitHub or logs.

- The established stream originates at authenticated GET /v1/stream on the same
  TLS origin as the inbox. Connecting comes before the initial inbox read.
  Hints carry only an event ID; the app paginates the inbox and does not use SSE IDs
  as cursors. Keepalive refreshes presence; overload honors Retry-After.
- The preview decrypts only the matching pairing envelope locally. No remote
  actions are taken based on message text. Preview never sends a delivery ACK or
  forwards to local AI inboxes. Decrypted previews are session-only. Closing the preview
  or backgrounding the app clears the active session. Connection saving is opt-in,
  only after authentication succeeds, and uses Android Keystore AES-GCM plus an
  atomic file in noBackupFilesDir. The saved connection never auto-starts; the user
  can reconnect or forget it explicitly.
- Test order: run assembleDebug and testDebugUnitTest, then verify the screen entry,
  initial catch-up and live hint from two authorized fixture pairings. Confirm
  the wrong pairing/key yields no visible body and preview causes no ACK.
  After native AI inbox delivery exists, require a retained encrypted receipt
  and actual agent acceptance before ACK. Record both directions and latency;
  do not count a synthetic JVM run as hardware or deployed server evidence.

Pending integration: pairing to one named AI inbox,
that AI's explicit acknowledgement/restart recovery, and device fallback. The
preview is not a background wake adapter.
