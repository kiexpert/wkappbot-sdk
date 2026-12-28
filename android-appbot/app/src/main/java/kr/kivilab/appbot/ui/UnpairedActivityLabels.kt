package kr.kivilab.appbot.ui

internal object UnpairedActivityLabels {
    enum class Unit { SECOND, MINUTE, HOUR, DAY, MONTH, YEAR }
    data class Age(val unit: Unit, val amount: String)

    fun count(value: Int): String = compact(value.toLong())

    fun age(seconds: Long): Age {
        val s = seconds.coerceAtLeast(0)
        val days = s / 86_400
        return when {
            s < 60 -> Age(Unit.SECOND, compact(s))
            s < 3_600 -> Age(Unit.MINUTE, compact(s / 60))
            days == 0L -> Age(Unit.HOUR, compact(s / 3_600))
            days < 100 -> Age(Unit.DAY, compact(days))
            days < 365 -> Age(Unit.MONTH, compact(days / 30))
            else -> Age(Unit.YEAR, compact(days / 365))
        }
    }

    private fun compact(value: Long): String = if (value > 99) "99+" else value.toString()
}
