package com.stocklite.plugin.service

import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.TradeRecordData
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * 盈亏回放单测：重点是「首笔交易日晚于最后一根 K 线」时仍要产出数据，
 * 否则美股按北京时间“今天”录单会因最近收盘仍是上个美东交易日而整段无数据。
 */
class PnlChartServiceTest {

    private val sh = ZoneId.of("Asia/Shanghai")

    private fun bar(date: String, close: Double) = ChartDataService.ChartPoint(
        LocalDate.parse(date).atStartOfDay(sh).toEpochSecond(), close
    )

    private fun trade(date: String, price: Double, qty: Double, type: String = "BUY") = TradeRecordData().apply {
        tradeType = type
        this.price = price
        this.quantity = qty
        tradeAt = LocalDate.parse(date).atStartOfDay(sh).toInstant().toEpochMilli()
    }

    @Test
    fun `trade dated after last bar still yields as-of row`() {
        val stock = StockData().apply { symbol = "SOXS"; quantity = 123.0; costPrice = 40.2 }
        val rows = PnlChartService.calcStockDayRows(
            stock,
            listOf(trade("2026-12-02", 40.2, 123.0)),
            listOf(bar("2026-11-30", 48.93), bar("2026-12-01", 41.48))
        )
        assertEquals(1, rows.size)
        assertEquals(LocalDate.parse("2026-12-02"), rows[0].date)
        assertEquals((41.48 - 40.2) * 123, rows[0].cumPnl, 1e-6)
        assertEquals(rows[0].cumPnl, rows[0].dayPnl, 1e-6)
        assertEquals(3.1841, rows[0].dayPct, 1e-3)
    }

    @Test
    fun `manual holding created today gets as-of row when bars are older`() {
        val created = LocalDate.parse("2026-12-02").atStartOfDay(sh).toInstant().toEpochMilli()
        val stock = StockData().apply {
            symbol = "SOXS"; quantity = 100.0; costPrice = 40.0; createdAt = created
        }
        val rows = PnlChartService.calcStockDayRows(stock, emptyList(), listOf(bar("2026-12-01", 44.0)))
        assertEquals(1, rows.size)
        assertEquals(LocalDate.parse("2026-12-02"), rows[0].date)
        assertEquals(400.0, rows[0].cumPnl, 1e-6)
    }

    @Test
    fun `as-of row combines realized and remaining unrealized after partial sell`() {
        val stock = StockData().apply { symbol = "SOXS"; quantity = 50.0; costPrice = 10.0 }
        val rows = PnlChartService.calcStockDayRows(
            stock,
            listOf(trade("2026-12-01", 10.0, 100.0), trade("2026-12-02", 12.0, 50.0, "SELL")),
            listOf(bar("2026-11-28", 11.0))
        )
        assertEquals(1, rows.size)
        assertEquals(LocalDate.parse("2026-12-01"), rows[0].date)
        // 已实现 (12-10)*50=100 + 剩余 50 股浮盈 (11-10)*50=50
        assertEquals(150.0, rows[0].cumPnl, 1e-6)
        // 分母 = 最新收盘市值 550 - 累计盈亏 150
        assertEquals(37.5, rows[0].dayPct, 1e-6)
    }

    @Test
    fun `as-of row of cleared position keeps realized pnl with zero pct`() {
        val stock = StockData().apply { symbol = "SOXS"; quantity = 0.0 }
        val rows = PnlChartService.calcStockDayRows(
            stock,
            listOf(trade("2026-12-01", 10.0, 100.0), trade("2026-12-02", 12.0, 100.0, "SELL")),
            listOf(bar("2026-11-28", 11.0))
        )
        assertEquals(1, rows.size)
        assertEquals(200.0, rows[0].cumPnl, 1e-6)
        assertEquals(0.0, rows[0].dayPct, 1e-6)
    }

    @Test
    fun `normal series starts at trade date and replays subsequent bars`() {
        val stock = StockData().apply { symbol = "AAPL" }
        val rows = PnlChartService.calcStockDayRows(
            stock,
            listOf(trade("2026-12-01", 40.0, 10.0)),
            listOf(bar("2026-11-30", 99.0), bar("2026-12-01", 41.0), bar("2026-12-02", 42.0))
        )
        assertEquals(2, rows.size)
        assertEquals(LocalDate.parse("2026-12-01"), rows[0].date)
        assertEquals(10.0, rows[0].cumPnl, 1e-6)
        assertEquals(20.0, rows[1].cumPnl, 1e-6)
        assertEquals(10.0, rows[1].dayPnl, 1e-6)
    }
}
