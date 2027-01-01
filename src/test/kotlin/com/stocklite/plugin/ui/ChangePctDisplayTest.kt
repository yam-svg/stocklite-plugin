package com.stocklite.plugin.ui

import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.TriStateRowSorter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本地验证：正常交易 0% 显示 0.00%，停牌/未开盘显示 "--" */
class ChangePctDisplayTest {

    private fun sinaRow(price: String, volume: String): List<String> {
        val f = MutableList(32) { "0" }
        f[0] = "测试股份"
        f[2] = "10.00"
        f[3] = price
        f[8] = volume
        f[9] = "0"
        f[30] = "2026-12-01"
        f[31] = "14:30:00"
        return f
    }

    private fun tencentRow(price: String, volume: String, amount: String): List<String> {
        val f = MutableList(50) { "0" }
        f[1] = "测试股份"
        f[3] = price
        f[4] = "10.00"
        f[6] = volume
        f[30] = "20261201143000"
        f[31] = "0.00"
        f[32] = "0.00"
        f[37] = amount
        f[47] = "11.00"
        f[48] = "9.00"
        return f
    }

    @Test
    fun `formatter shows 0 00 percent for explicit zero`() {
        assertEquals("0.00%", Fmt.pctSigned(0.0))
        assertEquals("+1.23%", Fmt.pctSigned(1.234))
        assertEquals("-1.23%", Fmt.pctSigned(-1.234))
        assertEquals("--", Fmt.pctSigned(Double.NaN))
        assertEquals("--", Fmt.pctSigned(Double.POSITIVE_INFINITY))
        // 其他面板仍沿用 0 表示缺失的约定
        assertEquals("--", Fmt.pct(0.0))
        assertNull(TriStateRowSorter.parseNum("--"))
        assertEquals(0.0, TriStateRowSorter.parseNum("0.00%")!!, 1e-9)
    }

    @Test
    fun `sina suspended vs flat trading`() {
        val suspended = MarketDataService.parseSinaAStock("sh600000", sinaRow("0", "0"))!!
        assertEquals(10.00, suspended.price, 1e-9)
        assertEquals(0.0, suspended.changePercent, 1e-9)
        assertFalse(suspended.hasTrade)

        val flat = MarketDataService.parseSinaAStock("sh600000", sinaRow("10.00", "100000"))!!
        assertEquals(10.00, flat.price, 1e-9)
        assertEquals(0.0, flat.changePercent, 1e-9)
        assertTrue(flat.hasTrade)
    }

    @Test
    fun `tencent suspended vs flat trading`() {
        val suspended = MarketDataService.parseTencentAStock("sh600000", tencentRow("10.00", "0", "0"))!!
        assertEquals(0.0, suspended.changePercent, 1e-9)
        assertFalse(suspended.hasTrade)

        val flat = MarketDataService.parseTencentAStock("sh600000", tencentRow("10.00", "100", "1000"))!!
        assertEquals(0.0, flat.changePercent, 1e-9)
        assertTrue(flat.hasTrade)
    }

    @Test
    fun `hk parsers mark zero volume as no trade`() {
        val tencent = MarketDataService.parseTencentHkRow("hk00005", hkTencentRow("0"))!!
        assertEquals(0.0, tencent.changePercent, 1e-9)
        assertFalse(tencent.hasTrade)
    }

    private fun hkTencentRow(volume: String): List<String> {
        val f = MutableList(40) { "0" }
        f[1] = "测试"
        f[3] = "10.00"
        f[4] = "10.00"
        f[6] = volume
        f[31] = "0.00"
        f[32] = "0.00"
        return f
    }
}
