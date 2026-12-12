package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.FxRateService
import com.stocklite.plugin.service.PnlChartService
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.DayStockRow
import com.stocklite.plugin.ui.InlineChartPanel
import com.stocklite.plugin.ui.PnlCalendarPanel
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.util.CurrencyUtil
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.PortfolioCalc
import com.stocklite.plugin.util.StealthName
import java.awt.BorderLayout
import java.awt.Dimension
import java.time.LocalDate
import javax.swing.*

class PortfolioPnlDialog : DialogWrapper(true) {

    private val chartPanel    = InlineChartPanel()
    private val calendarPanel = PnlCalendarPanel()
    private val statusLbl     = JLabel(L10n.chartLoading, SwingConstants.CENTER).apply {
        font = font.deriveFont(12f)
        foreground = UiTheme.DIM_FG
    }

    init {
        title = L10n.dlgPortfolioPnl
        isModal = false
        init()
        loadAsync()
    }

    override fun createCenterPanel(): JComponent {
        val chartTab = JPanel(BorderLayout()).apply {
            add(statusLbl,  BorderLayout.NORTH)
            add(chartPanel, BorderLayout.CENTER)
        }

        val tabs = JTabbedPane()
        tabs.addTab(L10n.tabPnlChart,    chartTab)
        tabs.addTab(L10n.tabPnlCalendar, calendarPanel)

        val panel = JPanel(BorderLayout()).apply {
            // 高度需容纳"明细区占满（持仓多时固定 140px）"的最坏情况，否则日历格子会被压扁
            preferredSize = Dimension(720, 480)
        }
        panel.add(tabs, BorderLayout.CENTER)
        return panel
    }

    override fun createActions(): Array<Action> =
        arrayOf(cancelAction.also { it.putValue(Action.NAME, L10n.btnClose) })

    private fun loadAsync() {
        val state   = StockliteState.getInstance()
        // 清仓后数量归零，但交易记录仍在：只要有过交易就纳入统计，否则历史日历/曲线会整段消失
        val tracked = state.stocks.filter {
            it.quantity > 0 || state.getTradeRecordsForStock(it.id).isNotEmpty()
        }
        if (tracked.isEmpty()) {
            statusLbl.text = L10n.pnlNoHoldings
            return
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            data class StockRows(val name: String, val rows: List<PnlChartService.DayRow>)
            // 多币种持仓按当前汇率整体折算（一期口径），标题与日历注明；二期再引入交易日历史汇率
            val hasNonCny = tracked.any { CurrencyUtil.isNonCny(PortfolioCalc.currencyOf(it.symbol)) }
            val fxNote = when {
                !hasNonCny -> null
                !state.fxEnabled -> L10n.fxNotConvertedNote
                else -> L10n.fxConvertedNote
            }
            val perStock = tracked.mapNotNull { stock ->
                val records = state.getTradeRecordsForStock(stock.id)
                val kline = ChartDataService.getHistoryKLine(stock.symbol, "daily", 9999)
                if (kline.isEmpty()) return@mapNotNull null
                val currency = PortfolioCalc.currencyOf(stock.symbol)
                val rate = FxRateService.rateOf(currency)
                // 非人民币且汇率缺失时不并入统计，避免把美元/港币按 1:1 混入
                if (CurrencyUtil.isNonCny(currency) && rate == null) return@mapNotNull null
                val fx = rate ?: 1.0
                PnlChartService.calcStockDayRows(stock, records, kline)
                    .takeIf { it.isNotEmpty() }
                    ?.map { it.copy(cumPnl = it.cumPnl * fx, dayPnl = it.dayPnl * fx) }
                    ?.let { StockRows(StealthName.display(stock.alias.ifBlank { stock.name }), it) }
            }

            val merged = PnlChartService.mergePortfolioPnl(perStock.map { s ->
                s.rows.map { PnlChartService.DailyPnl(it.date, it.cumPnl) }
            })
            val points = PnlChartService.toChartPoints(merged)
            val totalPnl = merged.lastOrNull()?.pnl ?: 0.0
            // 当日盈亏由各股当日盈亏直接求和，和明细表逐行相加完全一致；
            // 不用累计曲线差分，避免个股某日缺 K 线（停牌等）时累计值整块缺失造成当天数值失真
            val dailyPnl = LinkedHashMap<LocalDate, Double>()
            for (s in perStock) {
                for (r in s.rows) {
                    dailyPnl[r.date] = (dailyPnl[r.date] ?: 0.0) + r.dayPnl
                }
            }
            // 日期 → 各股当日盈亏明细（供日历点击钻取）
            val detailMap = mutableMapOf<LocalDate, MutableList<DayStockRow>>()
            for (s in perStock) {
                for (r in s.rows) {
                    if (r.dayPnl == 0.0) continue
                    detailMap.getOrPut(r.date) { mutableListOf() }.add(DayStockRow(s.name, r.dayPnl, r.dayPct))
                }
            }

            SwingUtilities.invokeLater {
                statusLbl.text = ""
                if (points.isEmpty()) {
                    statusLbl.text = L10n.chartNoData
                    return@invokeLater
                }
                val title = if (fxNote != null) "${L10n.dlgPortfolioPnl} $fxNote" else L10n.dlgPortfolioPnl
                chartPanel.showPnlChart(title, points, totalPnl)
                calendarPanel.setData(dailyPnl, detailMap, fxNote)
            }
        }
    }

    override fun dispose() {
        chartPanel.disposeResources()
        calendarPanel.disposeResources()
        super.dispose()
    }
}
