package com.stocklite.plugin.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 美股离线解析器单测：腾讯 qt 行情行与腾讯分时行（字段位来自实盘响应）。
 */
class UsQuoteParserTest {

    /** 腾讯 usAAPL 原始行（2026-12-01 10:47:20 美东），空位用 "" 占位 */
    private fun aaplRow(): MutableList<String> {
        val f = MutableList(70) { "" }
        f[1] = "苹果"
        f[2] = "AAPL.OQ"
        f[3] = "351.57"
        f[4] = "354.00"
        f[5] = "350.99"
        f[6] = "7957585"
        f[30] = "2026-12-01 10:47:20"
        f[31] = "-2.43"
        f[32] = "-0.69"
        f[33] = "351.72"
        f[34] = "348.45"
        f[35] = "USD"
        f[37] = "2790950341"
        return f
    }

    @Test
    fun `normalizeUsSymbol uppercases and converts underscore to dot`() {
        assertEquals("BRK.B", MarketDataService.normalizeUsSymbol(" brk_b "))
        assertEquals("AAPL", MarketDataService.normalizeUsSymbol("aapl"))
        assertEquals("BRK.B", MarketDataService.normalizeUsSymbol("BRK.B"))
    }

    @Test
    fun `parseTencentUsRow reads quote fields and eastern trade date`() {
        val snap = MarketDataService.parseTencentUsRow("AAPL", aaplRow())!!
        assertEquals("苹果", snap.name)
        assertEquals(351.57, snap.price, 1e-9)
        assertEquals(354.00, snap.prevClose, 1e-9)
        assertEquals(350.99, snap.open, 1e-9)
        assertEquals(351.72, snap.high, 1e-9)
        assertEquals(348.45, snap.low, 1e-9)
        assertEquals(7_957_585.0, snap.volumeShares, 1e-9)
        assertEquals(2_790_950_341.0, snap.amount, 1e-9)
        assertEquals(-2.43, snap.change, 1e-9)
        assertEquals(-0.69, snap.changePercent, 1e-9)
        assertEquals(LocalDate.of(2026, 12, 1), snap.tradeDate)
        assertEquals("AAPL.OQ", snap.tencentCode)
        val expected = ZonedDateTime.of(2026, 12, 1, 10, 47, 20, 0, ZoneId.of("America/New_York"))
            .toInstant().toEpochMilli()
        assertEquals(expected, snap.quoteTime)
    }

    @Test
    fun `parseTencentUsRow keeps price when prev close is zero`() {
        val f = aaplRow()
        f[4] = "0"
        f[31] = ""
        f[32] = ""
        val snap = MarketDataService.parseTencentUsRow("AAPL", f)!!
        assertEquals(351.57, snap.prevClose, 1e-9)
        assertEquals(0.0, snap.change, 1e-9)
    }

    @Test
    fun `parseTencentUsRow rejects invalid price`() {
        val f = aaplRow()
        f[3] = "0"
        assertNull(MarketDataService.parseTencentUsRow("AAPL", f))
    }

    @Test
    fun `parseTencentUsMinuteRows diffs cumulative volume in New York time`() {
        val pts = ChartDataService.parseTencentUsMinuteRows(
            "20261201",
            listOf("0930 348.52 570375", "0931 348.52 1681642", "0932 350.04 1881770")
        )
        assertEquals(3, pts.size)
        assertEquals(570_375.0, pts[0].volume, 1e-9)
        assertEquals(1_681_642.0 - 570_375.0, pts[1].volume, 1e-9)
        assertEquals(1_881_770.0 - 1_681_642.0, pts[2].volume, 1e-9)
        val ny = ZoneId.of("America/New_York")
        val first = ZonedDateTime.of(2026, 12, 1, 9, 30, 0, 0, ny).toInstant().epochSecond
        assertEquals(first, pts[0].time)
        assertEquals(348.52, pts[0].value, 1e-9)
        assertTrue(pts[2].time > pts[1].time)
    }

    @Test
    fun `parseTencentUsMinuteRows skips malformed rows`() {
        val pts = ChartDataService.parseTencentUsMinuteRows(
            "20261201",
            listOf("", "0930", "0930 abc 100", "0931 350.0 200")
        )
        assertEquals(1, pts.size)
        assertEquals(200.0, pts[0].volume, 1e-9)
    }

    @Test
    fun `parseTencentUsMinuteRows returns empty on bad date`() {
        assertTrue(ChartDataService.parseTencentUsMinuteRows("bad", listOf("0930 350.0 100")).isEmpty())
    }
}
