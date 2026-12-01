package com.stocklite.plugin.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 腾讯美股分时行解析单测：行格式 "HHMM 价 累计量(股)"，时间按美东还原，成交量差分。
 */
class UsIntradayParserTest {

    private val et = ZoneId.of("America/New_York")

    private fun ts(h: Int, m: Int): Long =
        LocalDateTime.of(2026, 12, 1, h, m).atZone(et).toInstant().epochSecond

    @Test
    fun `parses rows and diffs cumulative volume`() {
        val pts = ChartDataService.parseTencentUsMinuteRows(
            "20261201",
            listOf(
                "0930 348.52 570375",
                "0931 348.50 600000",
                "1214 350.48 11833566"
            )
        )
        assertEquals(3, pts.size)
        assertEquals(ts(9, 30), pts[0].time)
        assertEquals(348.52, pts[0].value, 1e-9)
        assertEquals(570375.0, pts[0].volume, 1e-9)
        assertEquals(600000.0 - 570375.0, pts[1].volume, 1e-9)
        assertEquals(ts(12, 14), pts[2].time)
        assertEquals(11833566.0 - 600000.0, pts[2].volume, 1e-9)
    }

    @Test
    fun `skips malformed rows and clamps negative volume`() {
        val pts = ChartDataService.parseTencentUsMinuteRows(
            "20261201",
            listOf(
                "0930 0 100",          // 无效价
                "0931 abc 100",        // 无效价
                "093 10 100",          // 时刻长度不符
                "0932 10.0 x",         // 无效累计量
                "0933 10.0 50",
                "0934 10.0 40",        // 累计量回退，成交量按 0
                "0935 10.1 60"
            )
        )
        assertEquals(3, pts.size)
        assertEquals(ts(9, 33), pts[0].time)
        assertEquals(50.0, pts[0].volume, 1e-9)
        assertEquals(0.0, pts[1].volume, 1e-9)
        assertEquals(20.0, pts[2].volume, 1e-9)
    }

    @Test
    fun `invalid trade date yields empty list`() {
        assertTrue(ChartDataService.parseTencentUsMinuteRows("", listOf("0930 10 1")).isEmpty())
        assertTrue(ChartDataService.parseTencentUsMinuteRows("2026-12-01", listOf("0930 10 1")).isEmpty())
    }
}
