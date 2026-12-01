package com.stocklite.plugin.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 标的市场归属单测：同花顺情绪指数按 A 股处理，避免被当成美股导致时区/刷新/币种错乱。
 */
class MarketClassificationTest {

    @Test
    fun `THS index is treated as CN market and Shanghai zone`() {
        assertEquals("CN", ChartDataService.stockMarketOf("883404.THS"))
        assertEquals("CN", ChartDataService.stockMarketOf("883404.ths"))
        assertEquals("Asia/Shanghai", ChartDataService.marketZoneOf("CN"))
    }

    @Test
    fun `regular markets keep their classification`() {
        assertEquals("CN", ChartDataService.stockMarketOf("sh600519"))
        assertEquals("CN", ChartDataService.stockMarketOf("bj920001"))
        assertEquals("HK", ChartDataService.stockMarketOf("hk00700"))
        assertEquals("US", ChartDataService.stockMarketOf("AAPL"))
        assertEquals("US", ChartDataService.stockMarketOf("BRK.B"))
    }

    @Test
    fun `THS index does not advertise unsupported stock periods`() {
        assertFalse(ChartDataService.stockSupportsFiveDay("883404.THS"))
        assertFalse(ChartDataService.stockSupportsMinuteK("883404.THS"))
        assertFalse(ChartDataService.stockSupportsQuarterYear("883404.THS"))
        assertTrue(ChartDataService.stockSupportsQuarterYear("AAPL"))
        assertTrue(ChartDataService.stockSupportsFiveDay("AAPL"))
        assertTrue(ChartDataService.stockSupportsMinuteK("sh600519"))
    }
}
