package com.stocklite.plugin.util

import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.PnlChartService
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.TradeRecordData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

/**
 * 启用交易费用后，成本价、已实现盈亏、今日盈亏与盈亏日历的集成口径。
 * 注入普通 [StockliteState]（CN 默认方案）替代 IDE 全局服务：
 * 买入 100@10 费用 5.06（佣金 5 + 过户 0.01 + 规费 0.05），
 * 卖出 50@12 费用 5.34（佣金 5 + 印花 0.3 + 过户 0.01 + 规费 0.03）。
 */
class TradeFeeIntegrationTest {

    private val sh = TradeTimeUtil.SHANGHAI

    @Before
    fun setUp() {
        val s = StockliteState().apply { tradeFeeEnabled = true }
        TradeFeeCalc.stateProvider = { s }
    }

    @After
    fun tearDown() {
        TradeFeeCalc.stateProvider = null
    }

    private fun trade(
        type: String, price: Double, qty: Double, day: String = "2026-12-01"
    ) = TradeRecordData().apply {
        tradeType = type
        this.price = price
        this.quantity = qty
        symbol = "sh600000"
        tradeAt = LocalDate.parse(day).atStartOfDay(sh).toInstant().toEpochMilli()
    }

    private fun stock(qty: Double = 50.0) = StockData().apply {
        symbol = "sh600000"
        quantity = qty
        costPrice = 10.0506
    }

    private fun quote(price: Double) = StockQuote(
        symbol = "sh600000", name = "测试", price = price,
        prevClose = price - 0.1, change = 0.1, changePercent = 1.0
    )

    @Test
    fun `symbol fee includes buy cost when enabled`() {
        assertEquals(5.06, TradeFeeCalc.feeFor("BUY", 10.0, 100.0, "sh600000").total, 1e-9)
        // 非股票代码不收费
        assertEquals(0.0, TradeFeeCalc.feeFor("BUY", 10.0, 100.0, "btc_usdt").total, 1e-9)
    }

    @Test
    fun `disabled fees charge nothing`() {
        TradeFeeCalc.stateProvider = { StockliteState().apply { tradeFeeEnabled = false } }
        assertEquals(0.0, TradeFeeCalc.feeFor("BUY", 10.0, 100.0, "sh600000").total, 1e-9)
        assertEquals(0.0, TradeFeeCalc.feeFor("SELL", 10.0, 100.0, "sh600000").total, 1e-9)
    }

    @Test
    fun `realized pnl deducts buy and sell fees`() {
        val realized = MarketTimeUtil.calcRealizedPnl(
            listOf(trade("BUY", 10.0, 100.0), trade("SELL", 12.0, 50.0, "2026-12-02"))
        )
        // (12 − 10.0506) × 50 − 卖出费用 5.34
        assertEquals(92.13, realized, 1e-9)
    }

    @Test
    fun `diluted basis includes fees and matches avg total pnl`() {
        val records = listOf(trade("BUY", 10.0, 100.0), trade("SELL", 12.0, 50.0, "2026-12-02"))
        val info = PortfolioCalc.costInfo(stock(), records, StockliteState.COST_BASIS_DILUTED)
        // 净投入 = 1000 + 5.06 − (600 − 5.34) = 410.40
        assertEquals(410.4, info.basis, 1e-9)
        assertEquals(8.208, info.unitCost, 1e-9)
        // 两种口径的总盈亏应一致：市值 550 − 净投入 410.4
        val quote = quote(11.0)
        assertEquals(139.6, PortfolioCalc.totalPnl(stock(), quote, records, StockliteState.COST_BASIS_DILUTED), 1e-9)
        assertEquals(139.6, PortfolioCalc.totalPnl(stock(), quote, records, StockliteState.COST_BASIS_AVG), 1e-9)
    }

    @Test
    fun `today pnl deducts fees of today buys`() {
        val today = LocalDate.now(sh).toString()
        val records = listOf(trade("BUY", 10.0, 100.0, today))
        // 今日买入：(11 − 10) × 100 − 5.06
        assertEquals(94.94, MarketTimeUtil.calcTodayPnl(stock(100.0), quote(11.0), records), 1e-9)
    }

    @Test
    fun `pnl calendar replays fees into cost`() {
        val bars = listOf(
            ChartDataService.ChartPoint(LocalDate.parse("2026-11-28").atStartOfDay(sh).toEpochSecond(), 9.0),
            ChartDataService.ChartPoint(LocalDate.parse("2026-12-01").atStartOfDay(sh).toEpochSecond(), 11.0),
            ChartDataService.ChartPoint(LocalDate.parse("2026-12-02").atStartOfDay(sh).toEpochSecond(), 12.0)
        )
        val rows = PnlChartService.calcStockDayRows(
            stock(100.0), listOf(trade("BUY", 10.0, 100.0)), bars
        )
        assertEquals(2, rows.size)
        assertEquals(94.94, rows[0].cumPnl, 1e-6)
        assertEquals(194.94, rows[1].cumPnl, 1e-6)
        assertEquals(100.0, rows[1].dayPnl, 1e-6)
    }
}
