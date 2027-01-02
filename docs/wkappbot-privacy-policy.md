# WKAppBot Privacy Policy

Last updated: December 3, 2026

WKAppBot is an Android accessibility automation app operated by the developer identified as **kiexpert**. This policy describes the current Android app and Cloudflare-hosted MCP service at `wkappbot-mcp.kiexpert.workers.dev`.

## Information processed

After the Android device owner enables accessibility and explicitly authorizes a remote client, WKAppBot can process the current screen's accessibility tree, including visible text, content descriptions, resource identifiers and UI control state. Such content may include information from other apps or webpages. Commands may include text provided by the owner for typing, tapping, scrolling or navigating. Only operate the service on devices you own or are permitted to control.

**On-device text recognition (`a11y_ocr`, `media_ocr`).** For a window that draws its own pixels (a game, a video, a canvas) and exposes no accessibility nodes, the app can read the text drawn on the screen with Google's ML Kit text recognition. The same bundled recogniser backs `media_ocr`, which reads the text of one image the owner or an authorised client points it at: a photo from the device's MediaStore (`id`) or a `.png`/`.jpg`/`.jpeg`/`.webp` file in the app workspace or an owner-granted folder, downsampled on the phone. The recognition models are bundled in the app: the image (screenshot or file) is processed on the phone, is not stored by this feature and is not sent to Google or to us by it. The recognised text is returned only to the authorised client that asked, like any other screen result. The ML Kit SDK may report anonymous usage and performance diagnostics to Google that contain no screen image and no recognised text..

To authenticate devices and clients, WKAppBot processes device identifiers, OAuth authorization/refresh tokens, expiry times, and client/session identifiers. The Android app keeps local service settings; the Cloudflare gateway handles encrypted session storage and forwarding to the authorized device. The current owner-managed deployment uses a **private GitHub repository** to store encrypted OAuth session records. For owner-requested portal testing, explicitly filtered navigation summaries may also be written to the owner's private GitHub repository. These are not general-purpose screen recordings.

## Purpose and sharing

Data is processed to pair a device, authenticate a client, transport approved accessibility commands and return requested results. Cloudflare provides the gateway infrastructure. GitHub provides private session storage and optional workflow automation. Connected client applications receive the accessibility results they request and are authorized to obtain. WKAppBot is not affiliated with OpenAI; use of ChatGPT is subject to OpenAI's separate terms and privacy practices.

## Retention and control

Authentication/session records can remain in private storage until removed or revoked by the deployment owner. There is **no guaranteed automatic deletion period** for all saved records or platform logs. Cloudflare, GitHub, and authorized client applications may separately retain operational data under their own policies. The device owner can disable the accessibility service or connection and can request removal of stored session records. Disabling a connection does not automatically erase records retained by other services.

## Security limitations

WKAppBot uses HTTPS for its public MCP endpoint, OAuth client authorization, and encryption for private GitHub session records. No system can guarantee the confidentiality of everything displayed by a third-party app. The current owner-managed deployment is not a general multi-tenant service; do not register other users' devices or provide them access until independent account/device isolation and review-safe authorization have been implemented.

## Contact and changes

For privacy or deletion requests contact **kiexpert@kivilab.co.kr**, or open a non-sensitive request at https://github.com/kiexpert/wkappbot-sdk/issues . Never post tokens, private screen data, or device secrets in public issues. Updates will be published at this URL before a new public release.
