package com.stocklite.plugin.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 港股离线解析器单测：腾讯 r_hk 行情/详情行与新浪 rt_hk 兜底（字段位来自实盘响应）。
 */
class HkQuoteParserTest {

    /** 腾讯 r_hk00005 原始行（2026-12-01 16:08:23 港股时间，每手 400 股） */
    private fun hsbcRow(): List<String> =
        ("100~汇丰控股~00005~129.900~130.500~128.700~6526034.0~0~0~129.900~0~0~0~0~0~0~0~0~0~129.900~" +
            "0~0~0~0~0~0~0~0~0~6526034.0~2026/12/01 16:08:23~-0.600~-0.46~130.300~128.500~129.900~" +
            "6526034.0~846165471.600~0~13.54~~0~0~1.38~22235.7309~22235.7309~HSBC HOLDINGS~4.54~168.132~" +
            "102.725~0.61~10.94~0~0~0~0~0~10.72~1.45~0.04~400~11.48~-0.54~GP~13.48~0.81~-6.21~-2.56~" +
            "-21.71~17117575780.00~17117575780.00~9.79~5.893~129.660~2.18~HKD~1~50").split("~")

    /** 新浪 rt_hk00005 原始行 */
    private fun hsbcSinaRow(): List<String> =
        ("HSBC HOLDINGS,汇丰控股,128.700,130.500,130.300,128.500,129.900,-0.600,-0.460,129.900,130.000," +
            "846165471.600,6526034,13.767,0.000,167.904,104.024,2026/12/01,16:08:22,100|0,N|Y|Y," +
            "130.200|123.700|136.700,0|||0.000|0.000|0.000, |0,Y").split(",")

    private fun hkTime(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int): Long =
        ZonedDateTime.of(y, mo, d, h, mi, s, 0, ZoneId.of("Asia/Hong_Kong"))
            .toInstant().toEpochMilli()

    @Test
    fun `parseTencentHkRow reads quote fields`() {
        val q = MarketDataService.parseTencentHkRow("hk00005", hsbcRow())!!
        assertEquals("汇丰控股", q.name)
        assertEquals(129.900, q.price, 1e-9)
        assertEquals(130.500, q.prevClose, 1e-9)
        assertEquals(-0.600, q.change, 1e-9)
        assertEquals(-0.46, q.changePercent, 1e-9)
        assertEquals(6_526_034L, q.volumeShares)
        assertEquals(846_165_471.6, q.amountYuan!!, 1e-6)
        assertEquals(hkTime(2026, 12, 1, 16, 8, 23), q.quoteTime)
    }

    @Test
    fun `parseTencentHkRow rejects invalid price`() {
        val f = hsbcRow().toMutableList()
        f[3] = "0"
        assertNull(MarketDataService.parseTencentHkRow("hk00005", f))
    }

    @Test
    fun `parseTencentHkDetail converts shares to lots by lot size`() {
        val d = MarketDataService.parseTencentHkDetail("hk00005", hsbcRow())!!
        assertEquals(129.900, d.price!!, 1e-9)
        assertEquals(130.300, d.high!!, 1e-9)
        assertEquals(128.500, d.low!!, 1e-9)
        assertEquals(128.700, d.open!!, 1e-9)
        assertEquals(6_526_034.0 / 400.0, d.volumeLots!!, 1e-6)
        assertEquals(846_165_471.6, d.amountYuan!!, 1e-6)
        assertEquals(0.04, d.turnoverRate!!, 1e-9)
        assertEquals(1.38, d.amplitude!!, 1e-9)
        assertEquals(13.54, d.peTtm!!, 1e-9)
        assertEquals(129.900 / 13.54, d.epsTtm!!, 1e-9)
        assertEquals(17_117_575_780.0, d.totalShares!!, 1e-3)
        assertEquals(17_117_575_780.0, d.floatShares!!, 1e-3)
        assertEquals(22_235.7309 * 1e8, d.totalCapYuan!!, 1e-3)
        assertEquals(22_235.7309 * 1e8, d.floatCapYuan!!, 1e-3)
        assertEquals(hkTime(2026, 12, 1, 16, 8, 23), d.quoteTime)
        assertEquals("腾讯港股", d.source)
        assertNull(d.pb)
        assertNull(d.bps)
    }

    @Test
    fun `parseTencentHkDetail falls back to 100 share lots`() {
        val f = hsbcRow().toMutableList()
        f[60] = ""
        val d = MarketDataService.parseTencentHkDetail("hk00005", f)!!
        assertEquals(65_260.34, d.volumeLots!!, 1e-6)
    }

    @Test
    fun `parseSinaHkQuote reads quote fields`() {
        val q = MarketDataService.parseSinaHkQuote("hk00005", hsbcSinaRow())!!
        assertEquals("汇丰控股", q.name)
        assertEquals(129.900, q.price, 1e-9)
        assertEquals(130.500, q.prevClose, 1e-9)
        assertEquals(-0.600, q.change, 1e-9)
        assertEquals(-0.460, q.changePercent, 1e-9)
        assertEquals(6_526_034L, q.volumeShares)
        assertEquals(846_165_471.6, q.amountYuan!!, 1e-6)
        assertEquals(hkTime(2026, 12, 1, 16, 8, 22), q.quoteTime)
    }

    @Test
    fun `parseSinaHkDetail keeps price and approximate lots`() {
        val d = MarketDataService.parseSinaHkDetail("hk00005", hsbcSinaRow())!!
        assertEquals(129.900, d.price!!, 1e-9)
        assertEquals(65_260.34, d.volumeLots!!, 1e-6)
        assertEquals(846_165_471.6, d.amountYuan!!, 1e-6)
        assertEquals(13.767, d.peTtm!!, 1e-9)
        assertEquals(129.900 / 13.767, d.epsTtm!!, 1e-9)
        assertEquals("新浪港股", d.source)
    }

    @Test
    fun `parsers return null on empty or malformed payloads`() {
        assertNull(MarketDataService.parseSinaHkQuote("hk00005", listOf("")))
        assertNull(MarketDataService.parseTencentHkRow("hk00005", listOf("100", "汇丰控股")))
        assertNull(MarketDataService.parseHkQuoteTime("bad"))
        assertNull(MarketDataService.parseHkQuoteTime(""))
        assertTrue(MarketDataService.parseHkQuoteTime("2026/12/01 16:08:23")!! > 0)
    }
}
