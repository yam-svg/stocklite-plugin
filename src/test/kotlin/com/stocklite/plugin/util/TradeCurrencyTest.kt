package com.stocklite.plugin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 交易录入币种换算与价格异常检测。 */
class TradeCurrencyTest {

    @Test
    fun `原币录入无需换算`() {
        assertEquals(100.0, CurrencyUtil.convertTradePrice(100.0, "USD", "USD", 7.2)!!, 1e-9)
        assertEquals(100.0, CurrencyUtil.convertTradePrice(100.0, "USD", "USD", null)!!, 1e-9)
    }

    @Test
    fun `人民币录入按汇率折算原币`() {
        assertEquals(100.0, CurrencyUtil.convertTradePrice(720.0, "CNY", "USD", 7.2)!!, 1e-9)
        assertEquals(720.0, CurrencyUtil.convertTradePrice(100.0, "USD", "CNY", 7.2)!!, 1e-9)
        assertEquals(92.0, CurrencyUtil.convertTradePrice(100.0, "HKD", "CNY", 0.92)!!, 1e-9)
    }

    @Test
    fun `汇率缺失时无法换算`() {
        assertNull(CurrencyUtil.convertTradePrice(720.0, "CNY", "USD", null))
        assertNull(CurrencyUtil.convertTradePrice(720.0, "CNY", "USD", 0.0))
        assertNull(CurrencyUtil.convertTradePrice(720.0, "CNY", "USD", -1.0))
    }

    @Test
    fun `价格比值接近汇率量级判为币种不匹配`() {
        assertEquals(CurrencyUtil.PriceAnomaly.FX_MISMATCH, CurrencyUtil.priceAnomaly(720.0, 100.0))
        assertEquals(CurrencyUtil.PriceAnomaly.FX_MISMATCH, CurrencyUtil.priceAnomaly(14.0, 100.0))
        assertNull(CurrencyUtil.priceAnomaly(110.0, 100.0))
        assertNull(CurrencyUtil.priceAnomaly(50.0, 100.0))
    }

    @Test
    fun `价格偏离超过20倍判为极端异常`() {
        assertEquals(CurrencyUtil.PriceAnomaly.EXTREME, CurrencyUtil.priceAnomaly(3000.0, 100.0))
        assertEquals(CurrencyUtil.PriceAnomaly.EXTREME, CurrencyUtil.priceAnomaly(3.0, 100.0))
        assertNull(CurrencyUtil.priceAnomaly(100.0, 0.0))
        assertNull(CurrencyUtil.priceAnomaly(0.0, 100.0))
    }

    @Test
    fun `美元股票成本价接近汇率量级提示旧数据`() {
        assertTrue(CurrencyUtil.looksLikeCnyEnteredCost("USD", 720.0, 100.0))
        assertTrue(CurrencyUtil.looksLikeCnyEnteredCost("USD", 500.0, 80.0))
        assertFalse(CurrencyUtil.looksLikeCnyEnteredCost("USD", 100.0, 100.0))
        // 港币/人民币与美元量级不同，仅美元股票可检测
        assertFalse(CurrencyUtil.looksLikeCnyEnteredCost("HKD", 720.0, 100.0))
        assertFalse(CurrencyUtil.looksLikeCnyEnteredCost("CNY", 720.0, 100.0))
        assertFalse(CurrencyUtil.looksLikeCnyEnteredCost("USD", 100.0, 0.0))
    }
}
