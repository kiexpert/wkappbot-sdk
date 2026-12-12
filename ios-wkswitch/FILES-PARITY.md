# WKAppBot Files parity

The iPhone UI works only on explicitly picked files and folders. Access is session-only.

| Behavior | Android | iPhone |
| --- | --- | --- |
| Select/list own folder | SAF picker and bounded operations | Files picker, bounded to 500 visible entries per folder |
| Browse/find names | SAF list results | Name filter of the current bounded folder list; no recursive indexing |
| Read and metadata | SAF read/stat (includes streamed SHA-256) | Bounded preview, original byte count and provider modification date when provided; local SHA-256 of the same selected file bytes (4 MiB cap) |
| Write | User-granted SAF operations | Explicit Save a Copy only; no in-place edits or overwriting the source |
| Revoke | SAF grant can be revoked | Immediately clear session state and suppress stale in-flight results |
| Other apps' accessibility nodes | Permissioned Android service | Not available to a general third-party iOS app; use system accessibility and assistive HID controls |

Native local Files round-trip and scoped search verified in [simulator run 48571359810](https://github.com/kiexpert/wkappbot-sdk/actions/runs/48571359810). The checksum is computed on the same bounded preview/export bytes using [Apple CryptoKit](https://developer.apple.com/documentation/cryptokit), without a second read. iCloud, physical HID,
and system VoiceOver speech still need separate verification. App Intents/Shortcuts are not
included here and should not be given ambient access to any folder.
