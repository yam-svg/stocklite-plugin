package com.stocklite.plugin.util

import com.stocklite.plugin.state.StockliteState
import org.junit.Assert.assertEquals
import org.junit.Test

/** 交易费用计算：佣金（最低佣金）、印花税方向、过户费、规费的组合。 */
class TradeFeeCalcTest {

    private fun cnProfile() = StockliteState.defaultFeeProfile(StockliteState.FEE_MARKET_CN)
    private fun hkProfile() = StockliteState.defaultFeeProfile(StockliteState.FEE_MARKET_HK)
    private fun usProfile() = StockliteState.defaultFeeProfile(StockliteState.FEE_MARKET_US)

    @Test
    fun `default profiles follow broker fee conventions`() {
        val cn = cnProfile()
        assertEquals(0.02, cn.commissionPercent, 1e-12)     // 万 2
        assertEquals(5.0, cn.minCommission, 1e-12)
        assertEquals(0.05, cn.stampDutyPercent, 1e-12)      // 万 5，仅卖出
        assertEquals(0.001, cn.transferPercent, 1e-12)
        assertEquals(0.00541, cn.regulatoryPercent, 1e-12)

        val hk = hkProfile()
        assertEquals(0.03, hk.commissionPercent, 1e-12)      // 万 3
        assertEquals(3.0, hk.minCommission, 1e-12)
        assertEquals(0.1, hk.stampDutyPercent, 1e-12)        // 0.1%，双向
        assertEquals(0.0127, hk.regulatoryPercent, 1e-12)

        val us = usProfile()
        assertEquals(0.0, us.commissionPercent, 1e-12)
        assertEquals(0.00206, us.stampDutyPercent, 1e-12)    // SEC FY2026，仅卖出
    }

    @Test
    fun `cn buy charges commission above minimum plus transfer and regulatory fees`() {
        // 成交额 10000：佣金万2 = 2（低于最低5元，按 5 收）
        val fee = TradeFeeCalc.feeFor("BUY", 10.0, 1000.0, cnProfile())
        assertEquals(5.0, fee.commission, 1e-9)
        assertEquals(0.0, fee.stampDuty, 1e-9)          // 印花税仅卖出
        assertEquals(0.1, fee.transferFee, 1e-9)        // 万0.1
        assertEquals(0.54, fee.regulatoryFee, 1e-9)     // 万0.541 → 0.54
        assertEquals(5.64, fee.total, 1e-9)
    }

    @Test
    fun `cn commission uses rate when above minimum`() {
        // 成交额 100W：佣金万2 = 200（高于最低5元）
        val fee = TradeFeeCalc.feeFor("BUY", 100.0, 10_000.0, cnProfile())
        assertEquals(200.0, fee.commission, 1e-9)
    }

    @Test
    fun `cn sell adds stamp duty on top of commission`() {
        val fee = TradeFeeCalc.feeFor("SELL", 10.0, 1000.0, cnProfile())
        assertEquals(5.0, fee.commission, 1e-9)
        assertEquals(5.0, fee.stampDuty, 1e-9)          // 万5
        assertEquals(0.1, fee.transferFee, 1e-9)
        assertEquals(0.54, fee.regulatoryFee, 1e-9)
        assertEquals(10.64, fee.total, 1e-9)
    }

    @Test
    fun `hk stamp duty applies both directions`() {
        val buy  = TradeFeeCalc.feeFor("BUY", 10.0, 100.0, hkProfile())
        val sell = TradeFeeCalc.feeFor("SELL", 10.0, 100.0, hkProfile())
        // 成交额 1000：佣金 max(0.3, 最低3) = 3；印花税双向 0.1% = 1；规费 0.0127% → 0.13
        assertEquals(3.0, buy.commission, 1e-9)
        assertEquals(1.0, buy.stampDuty, 1e-9)
        assertEquals(0.13, buy.regulatoryFee, 1e-9)
        assertEquals(buy.total, sell.total, 1e-9)
    }

    @Test
    fun `us sec fee applies on sell only and commission is zero`() {
        // 成交额 1W：SEC 0.00206% = 0.206 → 0.21
        val buy  = TradeFeeCalc.feeFor("BUY",  100.0, 100.0, usProfile())
        val sell = TradeFeeCalc.feeFor("SELL", 100.0, 100.0, usProfile())
        assertEquals(0.0, buy.total, 1e-9)
        assertEquals(0.21, sell.total, 1e-9)
    }

    @Test
    fun `adjust and invalid inputs charge nothing`() {
        assertEquals(0.0, TradeFeeCalc.feeFor("ADJUST", 10.0, 100.0, cnProfile()).total, 1e-9)
        assertEquals(0.0, TradeFeeCalc.feeFor("BUY", 0.0, 100.0, cnProfile()).total, 1e-9)
        assertEquals(0.0, TradeFeeCalc.feeFor("BUY", 10.0, 0.0, cnProfile()).total, 1e-9)
    }

    @Test
    fun `zero rates charge nothing`() {
        val zero = StockliteState.defaultFeeProfile(StockliteState.FEE_MARKET_CN).apply {
            commissionPercent = 0.0
            stampDutyPercent = 0.0
            transferPercent = 0.0
            regulatoryPercent = 0.0
        }
        assertEquals(0.0, TradeFeeCalc.feeFor("BUY", 10.0, 1000.0, zero).total, 1e-9)
        assertEquals(0.0, TradeFeeCalc.feeFor("SELL", 10.0, 1000.0, zero).total, 1e-9)
    }

    @Test
    fun `non stock symbols are not charged`() {
        assertEquals("", TradeFeeCalc.marketOf(""))
        assertEquals("", TradeFeeCalc.marketOf("btc_usdt"))
        assertEquals(0.0, TradeFeeCalc.feeFor("BUY", 10.0, 100.0, "btc_usdt").total, 1e-9)
        assertEquals(StockliteState.FEE_MARKET_CN, TradeFeeCalc.marketOf("sh600519"))
        assertEquals(StockliteState.FEE_MARKET_HK, TradeFeeCalc.marketOf("hk00700"))
        assertEquals(StockliteState.FEE_MARKET_US, TradeFeeCalc.marketOf("AAPL"))
    }
}
