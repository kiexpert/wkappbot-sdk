package kr.kivilab.appbot

/**
 * The scripts that let `eval` answer what a promise settles to. evaluateJavascript only answers the script's value at
 * once, so a script that is one expression is kept in a variable, and when that is a promise it is watched. A script of
 * statements runs as it is: there is no way to take its value without changing what it means.
 */
internal object PageScripts {
    const val PROMISE = "\"__wk_promise\""
    private val NOT_AN_EXPRESSION = Regex("^(\\{|function\\b|async\\s+function\\b|class\\b)")

    /** [js] without its closing semicolons, when it could be one expression; the page's parser has the last word. */
    fun candidate(js: String): String? =
        js.trim().trimEnd(';', ' ', '\n', '\t', '\r').takeIf { it.isNotEmpty() && !NOT_AN_EXPRESSION.containsMatchIn(it) }

    /** Answers 1 when [expression] parses as one: it is only wrapped in a function, not called. */
    fun probe(expression: String, n: Int) = "window.__wkf$n=function(){return ($expression\n)};1"

    fun watched(expression: String, n: Int) = "window.__wkv$n=($expression\n);" +
        "if(window.__wkv$n&&typeof window.__wkv$n.then==='function'){window.__wkp$n={};window.__wkv$n.then(" +
        "function(v){window.__wkp$n.v=v;window.__wkp$n.s='v'},function(e){window.__wkp$n.e=String(e);window.__wkp$n.s='e'});" +
        "$PROMISE}else window.__wkv$n"

    /** "v" once the promise kept a value, "e" once it failed, "" while neither. */
    fun state(n: Int) = "(window.__wkp$n&&window.__wkp$n.s)||''"
    fun value(n: Int) = "window.__wkp$n.v===undefined?null:window.__wkp$n.v"
    fun error(n: Int) = "window.__wkp$n.e"
}
