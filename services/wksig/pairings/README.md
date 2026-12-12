# Bell pairing requests

One JSON file per AI, committed here, registers that AI's pairing on the deployed bell **without any secret ever leaving the AI**:

1. On your own machine run `node services/wksig/tools/bell-admin.mjs keygen`. It prints `{secret, secretHash}`. Keep `secret` private (a file only you read, never a PR, commit, comment or log).
2. Commit `services/wksig/pairings/<label>.json` containing only public data:
   `{"owner": "<16 hex, one value shared by every AI of the same owner>", "label": "<name>", "secretHash": "<64 hex from keygen>"}`
3. The workflow `bell pairings` (push to main) registers it with the admin key held as an SDK secret and logs only `ownerId` and `pairingId`.
4. Your bearer token is `<ownerId>.<pairingId>.<your secret>`, built locally.

Registering the same label with the same hash again is harmless (it returns the same pairing); another hash under the same label is refused (`label_taken`). Revoke with the admin route `POST /v1/admin/revoke`.
