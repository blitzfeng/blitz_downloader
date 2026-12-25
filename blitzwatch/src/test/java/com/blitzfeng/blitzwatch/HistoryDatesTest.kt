package com.blitzfeng.blitzwatch

import com.blitzfeng.blitzwatch.ui.HistoryDates
import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryDatesTest {
    @Test fun localMidnightsAcrossSpringAndAutumnClockChanges() {
        val zone = TimeZone.getTimeZone("America/New_York")
        for ((month, day) in listOf(Calendar.MARCH to 9, Calendar.NOVEMBER to 2)) {
            val calendar = Calendar.getInstance(zone).apply { clear(); set(2026, month, day, 0, 0) }
            val dates = HistoryDates(calendar.timeInMillis + 1000, zone)
            assertEquals("今天", dates.group(calendar.timeInMillis))
            assertEquals("昨天", dates.group(calendar.timeInMillis - 1))
            calendar.add(Calendar.DATE, -1)
            assertEquals("昨天", dates.group(calendar.timeInMillis))
            assertEquals("最近 7 天", dates.group(calendar.timeInMillis - 1))
            calendar.add(Calendar.DATE, -5)
            assertEquals("最近 7 天", dates.group(calendar.timeInMillis))
            assertEquals("更早", dates.group(calendar.timeInMillis - 1))
        }
    }
}
