package kr.kivilab.appbot

/**
 * The `.flow` file, shared with the desktop: one wkappbot command per line without the program name, `#` comments,
 * `@blank NAME [secret]` declarations used as `${NAME}` (a literal `${` is written `$${`), and `@timeout SECONDS` /
 * `@confirm` before the step they belong to. No Android types.
 */
internal object FlowFormat {
    data class Blank(val name: String, val secret: Boolean)
    /** [words] as written: they still hold their `${blank}` places. */
    data class Step(val words: List<String>, val timeoutSec: Int? = null, val confirm: Boolean = false)
    data class Flow(val blanks: List<Blank>, val steps: List<Step>)

    private val NAME = Regex("[A-Za-z][A-Za-z0-9_]{0,39}")
    private val PLACE = Regex("\\$\\$\\{|\\$\\{([A-Za-z][A-Za-z0-9_]*)\\}")
    /** A step that sends, pays or destroys needs a yes on the run that does it. */
    private val RISKY = Regex("(보내|전송|송금|결제|결재|구매|구입|주문|이체|삭제|제출|서명|탈퇴|해지|승인|확정|닫기|게시|등록|신청|충전)|" +
        "\\b(send|pay|payment|buy|purchase|order|transfer|delete|remove|submit|sign|close|checkout|confirm|post|publish|withdraw)\\b", RegexOption.IGNORE_CASE)
    private val CAMEL = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")
    private val PLAIN_YES = setOf("확인", "ok", "okay", "yes", "예", "네", "완료", "done")

    /** Ids such as btn_send, sendButton or payment-submit are read word by word. */
    fun risky(label: String) = RISKY.containsMatchIn(label.replace(CAMEL, " ").replace('_', ' ').replace('-', ' '))

    private val SECRET_NAME = Regex("\\b(password|passwd|pwd|pin|otp|cvc|cvv|card)\\b|비밀|인증번호", RegexOption.IGNORE_CASE)

    /** A field whose id or hint says what is typed there must not be written. */
    fun secretName(name: String) = SECRET_NAME.containsMatchIn(name.replace(CAMEL, " ").replace('_', ' ').replace('-', ' '))

    /** A button that does not say what it does: no words at all, or only a yes. */
    fun unclear(label: String) = label.trim().lowercase() in PLAIN_YES || label.none { it.isLetterOrDigit() }

    fun quote(word: String): String =
        if (word.isNotEmpty() && word.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' || it == '#' }) word
        else "\"" + word.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""

    fun split(line: String): List<String> {
        val words = mutableListOf<String>()
        val word = StringBuilder()
        var open = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' || c == '\'' -> {
                    open = true
                    var j = i + 1
                    while (j < line.length && line[j] != c) {
                        if (c == '"' && line[j] == '\\' && j + 1 < line.length) {
                            j++
                            word.append(when (line[j]) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; else -> line[j] })
                        } else word.append(line[j])
                        j++
                    }
                    require(j < line.length) { "a quote is not closed: $line" }
                    i = j
                }
                c.isWhitespace() -> { if (open) { words.add(word.toString()); word.clear(); open = false } }
                else -> { word.append(c); open = true }
            }
            i++
        }
        if (open) words.add(word.toString())
        return words
    }

    fun write(flow: Flow): String = buildString {
        for (b in flow.blanks) append("@blank ").append(b.name).append(if (b.secret) " secret" else "").append('\n')
        for (s in flow.steps) {
            s.timeoutSec?.let { append("@timeout ").append(it).append('\n') }
            if (s.confirm) append("@confirm\n")
            append(s.words.joinToString(" ") { quote(it) }).append('\n')
        }
    }

    fun parse(text: String): Flow {
        val blanks = mutableListOf<Blank>()
        val steps = mutableListOf<Step>()
        var timeout: Int? = null
        var confirm = false
        for (raw in text.removePrefix("\uFEFF").lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("@")) {
                val w = split(line)
                when (w[0]) {
                    "@blank" -> {
                        val name = w.getOrNull(1).orEmpty()
                        require(NAME.matches(name)) { "not a blank name: $line" }
                        blanks.add(Blank(name, w.getOrNull(2) == "secret"))
                    }
                    "@timeout" -> timeout = w.getOrNull(1)?.toIntOrNull() ?: throw IllegalArgumentException("not a timeout: $line")
                    "@confirm" -> confirm = true
                    else -> throw IllegalArgumentException("the phone does not know ${w[0]}")
                }
                continue
            }
            steps.add(Step(split(line), timeout, confirm))
            timeout = null
            confirm = false
        }
        require(timeout == null && !confirm) { "a directive at the end belongs to no step" }
        // a blank used without a declaration is an ordinary one
        val undeclared = steps.flatMap(::blanksOf).distinct().filter { name -> blanks.none { it.name == name } }
        return Flow(blanks + undeclared.map { Blank(it, false) }, steps)
    }

    /** A web flow recorded on a PC says `cdp`; the phone's word for the same is `browser`. */
    fun phoneWords(words: List<String>) =
        if (words.size < 2 || words[0] != "cdp" || words[1] !in setOf("open", "navigate", "click", "type")) words
        else listOf("browser", if (words[1] == "navigate") "open" else words[1]) + words.drop(2)

    fun blanksOf(step: Step): List<String> = step.words.flatMap { w -> PLACE.findAll(w).mapNotNull { it.groups[1]?.value }.toList() }

    /** A literal `${` as it is written in a file. */
    fun literal(text: String) = text.replace("\${", "\$\${")

    /**
     * The words to run. A value is always exactly one argument: it may not start an option, break a line, rewrite the
     * verb, or (inside a target) bring the characters a target is read by.
     */
    fun fill(step: Step, values: Map<String, String>): List<String> = step.words.mapIndexed { index, word ->
        var used = false
        val out = PLACE.replace(word) { m ->
            val name = m.groups[1]?.value ?: return@replace "\${"
            used = true
            val value = requireNotNull(values[name]) { "no value for $name" }
            require(value.none { it == '\n' || it == '\r' || it == '\u0000' }) { "the value of $name holds a line break" }
            require(!word.startsWith("phone:") || value.none { it in "'\"{}#;." }) { "the value of $name cannot be part of a target" }
            value
        }
        require(!used || !out.startsWith("--")) { "a value cannot be an option" }
        require(!used || index > 1) { "a value cannot change which command runs" }
        out
    }
}
