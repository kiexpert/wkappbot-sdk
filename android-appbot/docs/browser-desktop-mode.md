# In-app browser: desktop mode (default on) and http -> https upgrade

The in-app browser (`BrowserController`, `browser_*` tools, `wkappbot cdp` slots) presents itself as
a desktop browser by default and upgrades public plain-http navigations to https. Cookies, logins,
`browser_lens` and every security setting stay as they were.

## Desktop mode (default on)

- Default: `BrowserMode.DEFAULT = BrowserMode.DESKTOP` (`BrowserModePolicy.kt`).
- User-Agent: a desktop Chrome string built from the WebView's own Chrome version, so the claim matches
  the engine that renders the page:
  `Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/<version> Safari/537.36`.
  The WebView's default Android tokens (`Android`, `Mobile`, `wv`) are never copied; if the default
  User-Agent carries no Chrome version, `120.0.0.0` is used (`BrowserUserAgent.FALLBACK_CHROME_VERSION`).
- Viewport: `WebSettings.useWideViewPort = true` and `loadWithOverviewMode = true`, so the page is laid
  out at desktop width and zoomed out to fit the view.
- Why: with the mobile WebView User-Agent, sites serve their mobile pages (for example JobKorea
  `m.jobkorea.co.kr` has no Copy button on the resume list) and bounce PC paths (`/resume/list`,
  `/User/ResumeMng`) with `302 -> m.jobkorea.co.kr`.
- Mobile mode: `BrowserMode.MOBILE` sets `userAgentString = null` (the WebView's own Android
  User-Agent, restored by the system) and both viewport flags back to `false`.

### Switching modes

- Per tab/slot, at open time:
  - `browser_open {"url": "...", "mode": "mobile" | "desktop"}` — sets that tab's mode; the choice stays
    for that slot until changed or the numbered tab closes. Omitting `mode` keeps the slot's current mode.
  - `wkappbot_cli ["browser","open","<url>","mobile"|"desktop"]` — same through the CLI.
  - `wkappbot_cli ["cdp","open","<url>","--tab","N","--mode","mobile"|"desktop"]` — numbered tabs 2..9
    (`--new-tab` also combines with `--mode`).
- Global default switch: `app_settings_set {"setting":"browser_desktop","enabled":false}` turns the
  default to mobile (enabled `true` restores desktop, the default). `app_settings_get` reports
  `browserDesktopMode`. Changing the switch clears per-slot choices and applies the default to every
  live WebView, so the global switch always takes effect; a per-slot `mode` choice holds until the
  switch changes or the numbered tab closes. The settings apply from the next load on (the current
  page is not reloaded, so form/SPA state is not lost).
- `browser_open` and `cdp open` answers carry `"mode": "desktop" | "mobile"`. Cookies, localStorage
  logins and `browser_lens` are unaffected by a mode change.
- Known limitation: Chromium's Client Hints (`Sec-CH-UA-Platform`, `Sec-CH-UA-Mobile`,
  `navigator.userAgentData`) still describe the engine and are not overridden here; sites that sniff
  those instead of the User-Agent still see Android. Overriding them needs the androidx.webkit
  `WebSettingsCompat.setUserAgentMetadata` dependency, which this change does not add.

### Unchanged security and compatibility

- `FLAG_SECURE` on the browser screen, password/one-time-code/card masking in snapshots and screenshots,
  `allowFileAccess = false` / `allowContentAccess = false` on numbered tabs, cleartext being off
  (`network_security_config.xml` `cleartextTrafficPermitted="false"`), JavaScript/DOM storage/cookies:
  none of these are modified by desktop mode.

## http -> https upgrade (cleartext stays off)

- Policy: `BrowserHttpsPolicy.upgrade(url, mainFrame, method)` in `BrowserHttpsPolicy.kt`, pure Kotlin.
  A **main-frame GET** navigation or redirect whose URL is plain `http://` is rewritten to the same
  `https://` address (same userinfo, host, port, path, query, fragment) when the host is a public
  address. An explicit `:80` is dropped; any other port is kept. POST and other methods are not
  upgraded (the request body would be lost by a new navigation).
- Local/private hosts are never upgraded (`BrowserHttpsPolicy.isLocalOrPrivateHost`, pure string
  parsing, no DNS lookup): `localhost` and `*.localhost`, `*.local` mDNS names, single-label intranet
  names, IPv6 `::`, `::1`, `fc00::/7`, `fe80::/10`, IPv4-mapped private addresses (`::ffff:a.b.c.d`),
  and IPv4 `0.0.0.0/8`, `10/8`, `100.64/10`, `127/8`, `169.254/16`, `172.16/12`, `192.168/16`.
- Wiring (`BrowserController`):
  - `shouldOverrideUrlLoading` (the `WebResourceRequest` overload only): a main-frame request is
    upgraded only when `isForMainFrame` is true and `method` is GET, then loaded with
    `WebView.loadUrl(https)` (the override returns `true`); sub-frame requests and non-GET requests are
    left to the WebView. `onReceivedError` / `onReceivedHttpError` already ignore sub-resources
    (`isForMainFrame`), so a favicon error never touches the guard.
  - `open()` and `openCdp()` upgrade a public `http://` URL before the first load; the answer reports
    `upgradedFrom` (open) or `upgradedTo` (cdp open).
  - `BrowserOpenRoute.parse` still accepts `http://` URLs (the upgrade happens at load time).
- Loop guard: `HttpsUpgradeGuard`, one per WebView (`windowMs = 10 s`, `maxPerChain = 4`), fed with the
  monotonic `SystemClock.elapsedRealtime()` from the main thread only (every call site is inside
  `onMain` or a WebViewClient callback).
  - An address upgraded inside the window is not upgraded again: a server that redirects `https://...` back to
    the same `http://...`, or a page that reloads its own plain-http address, gets one upgrade and then the WebView
    handles the plain request itself (an error page, never a bounce loop).
  - One navigation chain gets at most 4 upgrades, so a downgrade loop whose path or query changes every
    time is stopped too; `onPageLanded()` (from `onPageFinished` when the main-frame load reported no
    error) ends the chain but keeps the address remembered until the window passes.
  - An explicit `open` / `cdp open` resets the guard: asking again for the same `http://` address always reloads
    it over https. The guard fires a plain request to the WebView (error page shown), never a silent stop.
- Why: JobKorea's login lands on `http://m.jobkorea.co.kr/?1=1`, which WebView refused with
  `net::ERR_CLEARTEXT_NOT_PERMITTED`. Upgrading to `https://m.jobkorea.co.kr/?1=1` keeps the session
  cookie (same host) without permitting cleartext.

## Tests

- `BrowserDesktopModeTest.kt` — default mode, mode parsing, desktop User-Agent derivation (Chrome
  version carried, no Android/Mobile/wv token), fallback version, viewport flags.
- `BrowserHttpsPolicyTest.kt` — upgrade of public http URLs (query/fragment/port), passthrough of
  https/data/about/javascript/sub-frame/POST/malformed URLs, the local/private range list (IPv4 and
  IPv6) and its public neighbours, port 80 handling, and the loop guard (same URL, chain cap, clean
  landing, explicit open reset, window expiry, POST does not consume the chain).
- `BrowserOpenRouteTest.kt` — `--mode desktop|mobile` with `--tab`/`--new-tab` and refusals.
- `BrowserToolsTest.kt` — `browser_open` `mode` option and its refusal text.
