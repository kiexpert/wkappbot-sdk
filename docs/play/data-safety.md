# Data safety review table (draft)

"Yes if" means answer Yes when the shipped build sends that data off the device; this is a review table, not the final checkboxes.

| Data type | Collected: local / remote | Shared | Purpose | Optional? |
|---|---|---|---|---|
| App interactions / accessible UI results | No / Yes if transmitted | No locally; remote recipient and exemption must be verified | App functionality | Remote connection optional |
| Other user-generated content (inputs, tool results, session records) | No / Yes if transmitted or recorded by the Worker | No locally; remote recipient and exemption must be verified | App functionality, session history | Remote/export optional |
| Messages, personal information, photos or files | No locally / Yes for each category that a shipped feature can transmit | No locally; remote recipient and exemption must be verified | Requested app functionality | By feature |
| User IDs, device or other IDs | No locally / Yes if a transmitted identifier fits Google's definition | No locally; remote recipient and exemption must be verified | Pairing, authentication | Remote optional |
| Diagnostics or other categories | Unknown; audit shipped permissions, SDKs and network traffic before marking No | Unknown | Declare actual uses only | By feature |

Check user-chosen export, Cloudflare processing and the connected AI provider separately; do not assume service-provider or user-initiated-transfer exemptions. Source: https://support.google.com/googleplay/android-developer/answer/10787469
