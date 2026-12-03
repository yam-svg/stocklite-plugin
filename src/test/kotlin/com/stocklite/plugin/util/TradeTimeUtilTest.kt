package com.stocklite.plugin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/** 交易时间解析：留空=当天 0 点，兼容多种时分写法。 */
class TradeTimeUtilTest {

    @Test
    fun `blank time means midnight`() {
        assertEquals(LocalTime.MIDNIGHT, TradeTimeUtil.parseTime(""))
        assertEquals(LocalTime.MIDNIGHT, TradeTimeUtil.parseTime("   "))
    }

    @Test
    fun `parses colon and compact forms`() {
        assertEquals(LocalTime.of(9, 30), TradeTimeUtil.parseTime("9:30"))
        assertEquals(LocalTime.of(9, 30), TradeTimeUtil.parseTime("09:30"))
        assertEquals(LocalTime.of(9, 30), TradeTimeUtil.parseTime("930"))
        assertEquals(LocalTime.of(9, 30), TradeTimeUtil.parseTime("0930"))
        assertEquals(LocalTime.of(9, 30), TradeTimeUtil.parseTime("9：30"))
    }

    @Test
    fun `rejects invalid time`() {
        assertNull(TradeTimeUtil.parseTime("24:00"))
        assertNull(TradeTimeUtil.parseTime("12:60"))
        assertNull(TradeTimeUtil.parseTime("abc"))
        assertNull(TradeTimeUtil.parseTime("12345"))
        assertNull(TradeTimeUtil.parseTime("12:30:00"))
    }

    @Test
    fun `hasTimeOfDay distinguishes date-only records`() {
        val d = LocalDate.of(2026, 12, 3)
        assertFalse(TradeTimeUtil.hasTimeOfDay(TradeTimeUtil.toEpochMs(d, LocalTime.MIDNIGHT)))
        assertTrue(TradeTimeUtil.hasTimeOfDay(TradeTimeUtil.toEpochMs(d, LocalTime.of(14, 5))))
        assertFalse(TradeTimeUtil.hasTimeOfDay(0L))
    }

    @Test
    fun `formatDateTime shows time only when present`() {
        val d = LocalDate.of(2026, 12, 3)
        assertEquals(
            "2026-12-03",
            TradeTimeUtil.formatDateTime(TradeTimeUtil.toEpochMs(d, LocalTime.MIDNIGHT))
        )
        assertEquals(
            "2026-12-03 14:05",
            TradeTimeUtil.formatDateTime(TradeTimeUtil.toEpochMs(d, LocalTime.of(14, 5)))
        )
    }
}
