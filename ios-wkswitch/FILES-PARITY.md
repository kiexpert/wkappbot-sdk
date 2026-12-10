# WKAppBot Files parity

The iPhone UI works only on explicitly picked files and folders. Access is session-only.

| Behavior | Android | iPhone |
| --- | --- | --- |
| Select/list own folder | SAF picker and bounded operations | Files picker, bounded to 500 visible entries per folder |
| Browse/find names | SAF list results | Name filter of the current bounded folder list; no recursive indexing |
| Read and metadata | SAF read/stat (includes streamed SHA-256) | Bounded preview, original byte count and provider modification date when provided; no hash yet |
| Write | User-granted SAF operations | Explicit Save a Copy only; no in-place edits or overwriting the source |
| Revoke | SAF grant can be revoked | Immediately clear session state and suppress stale in-flight results |
| Other apps' accessibility nodes | Permissioned Android service | Not available to a general third-party iOS app; use system accessibility and assistive HID controls |

Native local Files round-trip verified in simulator run 48553990224. iCloud, physical HID,
and system VoiceOver speech still need separate verification. App Intents/Shortcuts are not
included here and should not be given ambient access to any folder.
