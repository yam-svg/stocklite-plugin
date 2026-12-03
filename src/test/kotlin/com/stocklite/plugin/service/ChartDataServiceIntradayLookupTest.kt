package com.stocklite.plugin.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** 按成交价定位交易时间：分时数据可查范围判断与不支持市场的空返回（不触网）。 */
class ChartDataServiceIntradayLookupTest {

    private val chart = ChartDataService

    @Test
    fun `a share and crypto symbols support intraday lookup`() {
        assertTrue(chart.supportsIntradayLookup("sh600519"))
        assertTrue(chart.supportsIntradayLookup("sz000001"))
        assertTrue(chart.supportsIntradayLookup("bj430047"))
        assertTrue("代码大小写不敏感", chart.supportsIntradayLookup("SH600519"))
        assertTrue("加密货币对符号含下划线", chart.supportsIntradayLookup("btc_usdt"))
    }

    @Test
    fun `other markets do not support intraday lookup`() {
        assertFalse(chart.supportsIntradayLookup("hk00700"))
        assertFalse(chart.supportsIntradayLookup("AAPL"))
        assertFalse(chart.supportsIntradayLookup("^GSPC"))
        assertFalse(chart.supportsIntradayLookup(""))
        assertFalse("缺市场前缀的纯数字不视为 A 股", chart.supportsIntradayLookup("600519"))
    }

    @Test
    fun `unsupported markets return empty list not null`() {
        val date = LocalDate.parse("2026-12-01")
        assertEquals(emptyList<ChartDataService.ChartPoint>(), chart.getIntradayForDate("AAPL", date))
        assertEquals(emptyList<ChartDataService.ChartPoint>(), chart.getIntradayForDate("hk00700", date))
    }
}
