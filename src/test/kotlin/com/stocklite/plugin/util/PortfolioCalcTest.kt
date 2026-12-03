package com.stocklite.plugin.util

import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.TradeRecordData
import org.junit.Assert.assertEquals
import org.junit.Test

/** 持仓成本口径：加权平均 vs 摊薄的展示与盈亏拆分。 */
class PortfolioCalcTest {

    private var day = 0

    private fun trade(type: String, price: Double, qty: Double) = TradeRecordData().apply {
        tradeType = type
        this.price = price
        this.quantity = qty
        tradeAt = ++day * 86_400_000L
    }

    private fun stock(qty: Double, cost: Double = 10.0) = StockData().apply {
        symbol = "sh600000"
        quantity = qty
        costPrice = cost
    }

    private fun quote(price: Double) = StockQuote(
        symbol = "sh600000", name = "测试", price = price,
        prevClose = price, change = 0.0, changePercent = 0.0
    )

    @Test
    fun `avg keeps cost unchanged after sell`() {
        val s = stock(qty = 50.0)
        val records = listOf(trade("BUY", 10.0, 100.0), trade("SELL", 12.0, 50.0))
        val info = PortfolioCalc.costInfo(s, records, StockliteState.COST_BASIS_AVG)
        assertEquals(10.0, info.unitCost, 1e-9)
        assertEquals(500.0, info.basis, 1e-9)
        assertEquals(150.0, PortfolioCalc.totalPnl(s, quote(11.0), records, StockliteState.COST_BASIS_AVG), 1e-9)
    }

    @Test
    fun `diluted recomputes cost from net investment`() {
        val s = stock(qty = 50.0)
        val records = listOf(trade("BUY", 10.0, 100.0), trade("SELL", 12.0, 50.0))
        val info = PortfolioCalc.costInfo(s, records, StockliteState.COST_BASIS_DILUTED)
        assertEquals(8.0, info.unitCost, 1e-9)
        assertEquals(400.0, info.basis, 1e-9)
        assertEquals(150.0, PortfolioCalc.totalPnl(s, quote(11.0), records, StockliteState.COST_BASIS_DILUTED), 1e-9)
        assertEquals(37.5, PortfolioCalc.pnlPercent(s, quote(11.0), records, StockliteState.COST_BASIS_DILUTED), 1e-9)
    }

    @Test
    fun `diluted cost can go negative after profit taking`() {
        val s = stock(qty = 100.0, cost = 1.0)
        val records = listOf(
            trade("BUY", 10.0, 100.0),
            trade("SELL", 12.0, 100.0),
            trade("BUY", 1.0, 100.0)
        )
        val info = PortfolioCalc.costInfo(s, records, StockliteState.COST_BASIS_DILUTED)
        assertEquals(-1.0, info.unitCost, 1e-9)
        assertEquals(-100.0, info.basis, 1e-9)
        assertEquals(300.0, PortfolioCalc.totalPnl(s, quote(2.0), records, StockliteState.COST_BASIS_DILUTED), 1e-9)
        // 净投入 <= 0 时收益率无意义，按 0 处理（界面渲染为 "--"）
        assertEquals(0.0, PortfolioCalc.pnlPercent(s, quote(2.0), records, StockliteState.COST_BASIS_DILUTED), 1e-9)
    }

    @Test
    fun `diluted cleared position shows no unit cost but keeps realized pnl`() {
        val s = stock(qty = 0.0)
        val records = listOf(trade("BUY", 10.0, 100.0), trade("SELL", 12.0, 100.0))
        val info = PortfolioCalc.costInfo(s, records, StockliteState.COST_BASIS_DILUTED)
        assertEquals(0.0, info.unitCost, 1e-9)
        assertEquals(-200.0, info.basis, 1e-9)
        assertEquals(200.0, PortfolioCalc.totalPnl(s, quote(12.0), records, StockliteState.COST_BASIS_DILUTED), 1e-9)
    }

    @Test
    fun `placeholder sell price falls back to current average cost`() {
        val s = stock(qty = 70.0)
        val records = listOf(trade("BUY", 10.0, 100.0), trade("SELL", 0.0, 30.0))
        val info = PortfolioCalc.costInfo(s, records, StockliteState.COST_BASIS_DILUTED)
        assertEquals(10.0, info.unitCost, 1e-9)
        assertEquals(700.0, info.basis, 1e-9)
    }

    @Test
    fun `adjust rebases diluted cost`() {
        val s = stock(qty = 100.0)
        val records = listOf(trade("BUY", 10.0, 100.0), trade("ADJUST", 8.0, 100.0))
        val info = PortfolioCalc.costInfo(s, records, StockliteState.COST_BASIS_DILUTED)
        assertEquals(8.0, info.unitCost, 1e-9)
        assertEquals(800.0, info.basis, 1e-9)
    }

    @Test
    fun `records inconsistent with current position fall back to weighted average`() {
        val s = stock(qty = 120.0, cost = 7.5)
        val records = listOf(trade("BUY", 10.0, 100.0))
        val info = PortfolioCalc.costInfo(s, records, StockliteState.COST_BASIS_DILUTED)
        assertEquals(7.5, info.unitCost, 1e-9)
        assertEquals(false, info.diluted)
    }

    @Test
    fun `diluted basis replays in trade time order regardless of list order`() {
        val s = stock(qty = 50.0)
        val buy = trade("BUY", 10.0, 100.0)
        val sell = trade("SELL", 12.0, 50.0)
        val info = PortfolioCalc.costInfo(s, listOf(sell, buy), StockliteState.COST_BASIS_DILUTED)
        assertEquals(8.0, info.unitCost, 1e-9)
        assertEquals(400.0, info.basis, 1e-9)
    }

    @Test
    fun `oversell records fall back to weighted average`() {
        val s = stock(qty = 10.0, cost = 9.0)
        val records = listOf(trade("BUY", 10.0, 100.0), trade("SELL", 12.0, 95.0))
        // 回放卖出按 min(卖出量, 持仓) 截断后剩余 5 股 ≠ 当前持仓 10 股，回退加权口径
        val info = PortfolioCalc.costInfo(s, records, StockliteState.COST_BASIS_DILUTED)
        assertEquals(9.0, info.unitCost, 1e-9)
        assertEquals(false, info.diluted)
    }

    @Test
    fun `missing quote falls back to realized pnl only`() {
        val s = stock(qty = 50.0)
        val records = listOf(trade("BUY", 10.0, 100.0), trade("SELL", 12.0, 50.0))
        assertEquals(100.0, PortfolioCalc.totalPnl(s, quote(0.0), records, StockliteState.COST_BASIS_DILUTED), 1e-9)
        assertEquals(100.0, PortfolioCalc.totalPnl(s, null, records, StockliteState.COST_BASIS_AVG), 1e-9)
    }

    @Test
    fun `manual holding without records uses stored cost`() {
        val s = stock(qty = 100.0, cost = 12.5)
        val info = PortfolioCalc.costInfo(s, emptyList(), StockliteState.COST_BASIS_DILUTED)
        assertEquals(12.5, info.unitCost, 1e-9)
        assertEquals(false, info.diluted)
    }
}
