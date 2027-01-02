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
        "app list | app launch <package-or-label> | exec <package-or-label> | exec <name> [args] (a bundled tool first: exec gh <args>, also rg fd jq yq fzf sqlite3 kubectl ssh scp ssh-keygen openssl zip xz zstd less; else a program in \$HOME/bin or \$HOME/.local/bin: <name>.wasm | .js | .mjs)",
        "flow save NAME --last N | record NAME | stop | run NAME [name=value] [--from N] [--wait SECONDS] [--dry-run] [--confirm N|all] | list | show NAME | rm NAME",
        "a11y click|scroll-to \"phone:<package>#<name>\" | a11y type \"phone:<package>#<field>\" <text> [--launch]",
        "browser open <url>|eval <js>|screenshot|type <selector> <text>|click <selector>|human <reason>",
        "cdp open <url> [--tab 0..9 | --new-tab] | " + CdpAdapter.USAGE.removePrefix("usage: "),
        "youtube skip",
        "apk-update status|check|request <versionCode> <sha256>",
        "dictation status|model-status|review-status|archive-status (read-only readiness, counts and live rows)",
        "git login | status | use OWNER/REPO | branch-create [BRANCH] | file-write FILE CONTENT | file-edit FILE OLD NEW | commit FILE MESSAGE | push [BRANCH]   (owner Git)",
        "git actions status|wait OWNER/REPO RUN_ID [--expect-sha SHA]",
        "git pr search OWNER/REPO QUERY [--state open|closed|all] [--sort SORT] [--order asc|desc] [--limit N]",
    )

    val TEXT: String get() = LINES.joinToString("\n")
}
