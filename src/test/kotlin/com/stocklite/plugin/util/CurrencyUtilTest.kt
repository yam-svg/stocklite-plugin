package com.stocklite.plugin.util

import org.junit.Assert.assertEquals
import org.junit.Test

class CurrencyUtilTest {

    @Test
    fun `A股与北交所为人民币`() {
        listOf("sh600519", "sz000001", "bj430047").forEach {
            assertEquals(CurrencyUtil.CNY, CurrencyUtil.currencyOf(it))
        }
    }

    @Test
    fun `港股为港币`() {
        assertEquals(CurrencyUtil.HKD, CurrencyUtil.currencyOf("hk00700"))
        assertEquals(CurrencyUtil.HKD, CurrencyUtil.currencyOf("HK00700"))
    }

    @Test
    fun `美股裸代码为美元`() {
        listOf("AAPL", "GOOGL", "BRK.B", "BRK_B", "aapl").forEach {
            assertEquals(CurrencyUtil.USD, CurrencyUtil.currencyOf(it))
        }
    }

    @Test
    fun `期货与指数沿用既有口径`() {
        assertEquals(CurrencyUtil.USD, CurrencyUtil.currencyOf("hf_CL"))
        assertEquals(CurrencyUtil.CNY, CurrencyUtil.currencyOf("nf_RB0"))
        assertEquals(CurrencyUtil.CNY, CurrencyUtil.currencyOf("883404.THS"))
    }

    @Test
    fun `加密交易对不作为美股识别`() {
        assertEquals(CurrencyUtil.CNY, CurrencyUtil.currencyOf("BTC_USDT"))
        assertEquals(CurrencyUtil.CNY, CurrencyUtil.currencyOf(""))
    }

    @Test
    fun `持仓口径优先复用股票市场判定`() {
        assertEquals(CurrencyUtil.CNY, PortfolioCalc.currencyOf("sh600519"))
        assertEquals(CurrencyUtil.HKD, PortfolioCalc.currencyOf("hk00700"))
        assertEquals(CurrencyUtil.USD, PortfolioCalc.currencyOf("AAPL"))
        // 含下划线的代码不走股票判定，由 CurrencyUtil 兜底
        assertEquals(CurrencyUtil.USD, PortfolioCalc.currencyOf("BRK_B"))
        assertEquals(CurrencyUtil.CNY, PortfolioCalc.currencyOf("BTC_USDT"))
    }
}
