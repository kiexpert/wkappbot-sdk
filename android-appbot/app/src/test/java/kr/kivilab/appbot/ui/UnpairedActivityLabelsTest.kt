package kr.kivilab.appbot.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import kr.kivilab.appbot.ui.UnpairedActivityLabels.Unit

class UnpairedActivityLabelsTest {
    @Test fun secondsMinutesAndHoursSwitchAtTheirBoundaries() {
        assertAge(0, Unit.SECOND, "0")
        assertAge(59, Unit.SECOND, "59")
        assertAge(60, Unit.MINUTE, "1")
        assertAge(1800, Unit.MINUTE, "30")
        assertAge(3599, Unit.MINUTE, "59")
        assertAge(3600, Unit.HOUR, "1")
        assertAge(86399, Unit.HOUR, "23")
        assertAge(86400, Unit.DAY, "1")
    }

    @Test fun veryOldActivityUsesLargerUnitsAndRemainsVisible() {
        assertAge(99 * 86400L, Unit.DAY, "99")
        assertAge(100 * 86400L, Unit.MONTH, "3")
        assertAge(365 * 86400L, Unit.YEAR, "1")
        assertAge(Long.MAX_VALUE, Unit.YEAR, "99+")
    }

    @Test fun countUsesAtMostTwoDigitsWithoutChangingTheActualCount() {
        assertEquals("1", UnpairedActivityLabels.count(1))
        assertEquals("99", UnpairedActivityLabels.count(99))
        assertEquals("99+", UnpairedActivityLabels.count(100))
    }

    private fun assertAge(seconds: Long, unit: Unit, amount: String) {
        assertEquals(UnpairedActivityLabels.Age(unit, amount), UnpairedActivityLabels.age(seconds))
    }
}
