package com.stocklite.plugin.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 美股日K/五日分时离线解析单测：雪球 kline JSON（前复权）与新浪美股 5 分钟线。
 */
class UsKlineSourceTest {

    @Test
    fun `parseXueqiuUsKline maps ET midnight timestamp to Shanghai trading date`() {
        val raw = """
            {"data":{"symbol":"SOXS",
              "column":["timestamp","volume","open","high","low","close","chg","percent","turnoverrate","amount"],
              "item":[[1796101200000,83313122,56.29,62.2,52.61,52.94,-9.19,-14.79,1330.88,4.72E9],
                      [1796187600000,108301827,57.09,65.445,56.86,58.77,-0.41,-0.69,1730.06,6.46E9]]}}
        """.trimIndent()
        val pts = ChartDataService.parseXueqiuUsKline(raw)
        assertEquals(2, pts.size)
        val expected1 = LocalDate.parse("2026-12-01")
            .atStartOfDay(ZoneId.of("Asia/Shanghai")).toEpochSecond()
        val expected2 = LocalDate.parse("2026-12-02")
            .atStartOfDay(ZoneId.of("Asia/Shanghai")).toEpochSecond()
        assertEquals(expected1, pts[0].time)
        assertEquals(expected2, pts[1].time)
        assertEquals(52.94, pts[0].value, 1e-9)
        assertEquals(56.29, pts[0].open, 1e-9)
        assertEquals(65.445, pts[1].high, 1e-9)
        assertEquals(83313122.0, pts[0].volume, 1e-9)
    }

    @Test
    fun `parseXueqiuUsKline skips malformed rows and empty payload`() {
        assertTrue(ChartDataService.parseXueqiuUsKline("{}").isEmpty())
        assertTrue(ChartDataService.parseXueqiuUsKline(
            """{"data":{"items":[],"items_size":0},"error_code":0}"""
        ).isEmpty())
        val raw = """
            {"data":{"column":["timestamp","close"],
              "item":[[0,10.0],[1796014800000,0],[1796014800000,43.5],[1796101200000,""]]}}
        """.trimIndent()
        val pts = ChartDataService.parseXueqiuUsKline(raw)
        assertEquals(1, pts.size)
        assertEquals(43.5, pts[0].value, 1e-9)
    }

    @Test
    fun `dropAdjustedSpikes removes one-day up and down spikes`() {
        fun p(v: Double) = ChartDataService.ChartPoint(0, v)
        val up = ChartDataService.dropAdjustedSpikes(listOf(p(100.0), p(420.0), p(100.5), p(101.0)))
        assertEquals(listOf(100.0, 100.5, 101.0), up.map { it.value })
        val down = ChartDataService.dropAdjustedSpikes(listOf(p(100.0), p(20.0), p(100.0)))
        assertEquals(listOf(100.0, 100.0), down.map { it.value })
        // 持续跳变（真实拆股未复权）不剔除
        val kept = ChartDataService.dropAdjustedSpikes(listOf(p(1.0), p(10.0), p(10.2)))
        assertEquals(3, kept.size)
    }

    @Test
    fun `parseTencentUsQfqKline reads qfq rows and maps to Shanghai date`() {
        val raw = """
            {"code":0,"data":{"usAAPL.OQ":{"qfqday":[
              ["2026-11-30","350.00","351.00","352.00","349.00","1000.00"],
              ["2026-12-01","350.99","350.45","351.72","348.45","12024400"],
              ["bad-row","1","2","3","4","5"],
              ["2026-12-02","0","0","0","0","0"]
            ]}}}
        """.trimIndent()
        val pts = ChartDataService.parseTencentUsQfqKline(raw, "usAAPL.OQ")
        assertEquals(2, pts.size)
        val sh = ZoneId.of("Asia/Shanghai")
        assertEquals(LocalDate.parse("2026-11-30").atStartOfDay(sh).toEpochSecond(), pts[0].time)
        assertEquals(351.0, pts[0].value, 1e-9)
        assertEquals(350.0, pts[0].open, 1e-9)
        assertEquals(352.0, pts[0].high, 1e-9)
        assertEquals(349.0, pts[0].low, 1e-9)
        assertEquals(1000.0, pts[0].volume, 1e-9)
        assertEquals(350.45, pts[1].value, 1e-9)
        assertTrue(ChartDataService.parseTencentUsQfqKline("{}", "usAAPL.OQ").isEmpty())
        assertTrue(ChartDataService.parseTencentUsQfqKline(raw, "usMSFT.OQ").isEmpty())
    }

    @Test
    fun `parseSinaUsFiveDay groups by ET day, keeps session bars and fills prec and vwap`() {
        fun row(d: String, c: String, v: String, a: String) =
            """{"d":"$d","o":"$c","h":"$c","l":"$c","c":"$c","v":"$v","a":"$a"}"""
        val raw = "[" + listOf(
            row("2026-11-27 09:30:00", "10.0", "100", "1000"),
            row("2026-11-27 15:55:00", "10.5", "100", "1050"),
            row("2026-11-30 08:00:00", "10.6", "50", "530"),   // 盘前，剔除
            row("2026-11-30 09:30:00", "11.0", "200", "2200"),
            row("2026-11-30 16:00:00", "11.1", "100", "1110"),
            row("2026-11-30 20:00:00", "11.2", "10", "112"),   // 盘后，剔除
        ).joinToString(",") + "]"
        val pts = ChartDataService.parseSinaUsFiveDay(raw)
        assertEquals(2, pts.size)
        val et = ZoneId.of("America/New_York")
        val expected = LocalDateTime.parse("2026-11-30T09:30:00").atZone(et).toInstant().epochSecond
        assertEquals(expected, pts[0].time)
        assertEquals(10.5, pts[0].prec, 1e-9)
        assertEquals(11.0, pts[0].avg, 1e-9)
        assertEquals(11.0, pts[0].value, 1e-9)
        assertEquals((2200.0 + 1110.0) / 300.0, pts[1].avg, 1e-9)
        assertEquals(10.5, pts[1].prec, 1e-9)
    }

    @Test
    fun `parseSinaUsFiveDay returns empty when only one session exists`() {
        val raw = """[{"d":"2026-11-30 09:30:00","o":"1","h":"1","l":"1","c":"11.0","v":"1","a":"11"}]"""
        assertTrue(ChartDataService.parseSinaUsFiveDay(raw).isEmpty())
        assertTrue(ChartDataService.parseSinaUsFiveDay("[]").isEmpty())
    }
}
