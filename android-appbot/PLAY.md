# Google Play build (paid app readiness)

Release policy (owner): the direct APK from this repository comes first; a paid Google Play listing is prepared in parallel and its disqualifiers are fixed in advance. Licensing is a monthly plan, about 10 USD. **Nothing is created or submitted on Play from here; the owner does that himself.**

## Two distributions from one source

| | direct (`release`, `debug`) | Google Play (`play` build type) |
|---|---|---|
| Updates | signed core OTA + APK self-update | **Google Play only**; the core bundled in the APK, no OTA, no self-update (`Distribution.PLAY`, `CoreHost`, `UpdateManager`) |
| Storage | as the direct build | SAF only; **no `MANAGE_EXTERNAL_STORAGE`**, no `REQUEST_INSTALL_PACKAGES`, no APK-install receiver (`src/play/AndroidManifest.xml`) |
| First screen | the first-run consent | the **prominent accessibility disclosure**, then the consent; no accessibility settings intent before the user agrees |
| Licence | signed monthly licence key, verified offline (`LicenseKey`, `assets/license-pubkey.txt`) | Play Billing subscription `wkappbot_monthly` (`PlayBillingLicense`, linked only into this build type) |
| Actions | as the direct build | **one explicit user-requested action per request**: a second action while one runs is refused, a JSON-RPC batch is refused |

It is a build type, not a flavor, so every `assembleDebug`/`assembleRelease` task and output path used by CI is unchanged: `gradle :app:assemblePlay`. The play APK is unsigned here: Play app signing and the upload key belong to the owner.

`core_status` reports `distribution` (`play`/`direct`) and `license` (`source`, `state` valid|expired|invalid|none|unavailable, `until`). The licence is **reported, not enforced**: turning enforcement on is a product decision.

## On-device OCR (`a11y_ocr`, `media_ocr`)

`a11y_ocr` reads the text of a window that exposes no accessibility nodes (a game, a video, a canvas) with Google ML Kit text recognition using the **bundled** models (`com.google.mlkit:text-recognition` and `-korean`): offline, no model download, the screenshot is processed on the phone and never sent anywhere, the recognised text is returned only to the client that called the tool (which may be a remote AI through the gateway), and nothing is stored. `media_ocr` runs the same bundled recogniser on one image instead of the screen: a MediaStore photo (`id`) or a `.png`/`.jpg`/`.jpeg`/`.webp` file (workspace path or SAF-granted folder), downsampled on the phone; the image is never uploaded, nothing is stored, and the recognised text goes only to the calling client. The disclosure files carry both: `docs/wkappbot-privacy-policy.md`, `docs/play/privacy-policy.md` and the Data safety row in `docs/play/data-safety.md` (the ML Kit SDK's own anonymous diagnostics are called out there for the owner to verify before the form is filled). CI (`play-build`) fails when those files stop naming the OCR tool, so a feature cannot change what is processed without the disclosure changing in the same PR.

## Accessibility API policy risk

The Play Accessibility API policy forbids autonomous AI planning or execution through the API. The play build therefore never chains actions on its own: each request carries one user-requested action, runs it alone, and returns. If a reviewer decides this is still too autonomous, that flavor is not submitted; the direct build is unaffected.

## CI proof (`android-appbot-build.yml`)

- `play-build`: unit tests per variant (the `BuildConfig` flag matches the variant), both distributions build, and `aapt2` shows the play manifest has no `MANAGE_EXTERNAL_STORAGE`, no `REQUEST_INSTALL_PACKAGES`, no `UpdateInstallReceiver` and has `com.android.vending.BILLING`, while the direct manifest keeps its own (control).
- `emulator-play`: on an emulator the disclosure screen is the first screen, the first-run consent is not shown before it, agreeing leads to the consent, and the disclosure does not repeat.

## Documents for the listing (`docs/play/`)

The privacy policy, the Data safety answers, the accessibility declaration with its demo script and the disclosure screen copy are the owner's drafts, committed verbatim when received; `strings_play_disclosure.xml` carries a first draft of the screen text until then.
