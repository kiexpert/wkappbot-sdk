package kr.kivilab.appbot

/**
 * The wkappbot_cli verbs the app answers itself, before the JS core sees the call (they need Android state the core cannot reach:
 * the APK version, WebView, app launch, owner Git, the IME). The core's `help` lists its own verbs and adds these through host op
 * cli.verbs. When the core takes over a verb, remove it here and from McpServer in the same change.
 */
internal object HostCliVerbs {
    val LINES: List<String> = listOf(
        "version",
        "a11y windows | ime status",
        "app list | app launch <package-or-label> [--offscreen] | exec <package-or-label>",
        "browser open <url>|eval <js>|screenshot|type <selector> <text>|click <selector>|human <reason>",
        "cdp open <url> [--tab 0..9 | --new-tab] | " + CdpAdapter.USAGE.removePrefix("usage: "),
        "youtube skip",
        "ai list | ai send <recipientId> <text> <requestId> [name] | ai recv [timeoutMs] [name] [--wake-app P --wake-input ID --wake-send ID --wake-text T] | ai ack <messageId> [name] | ai status <messageId>",
        "apk-update status|check|request <versionCode> <sha256>",
        "git login | branch-create [BRANCH] | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push [BRANCH]   (owner Git)",
        "git actions status|wait kiexpert/wkappbot-sdk RUN_ID [--expect-sha SHA]",
    )

    val TEXT: String get() = LINES.joinToString("\n")
}
