package com.stocklite.plugin.service

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.PortfolioStatusWidget
import com.stocklite.plugin.util.PortfolioCalc
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * 持仓状态栏后台轮询服务。
 * 作为 ApplicationService 全程独立运行，不依赖 StockPanel 是否打开，
 * 定期拉取持仓股票行情并推送到 IDE 状态栏 PortfolioStatusWidget。
 *
 * 轮询间隔与 Settings → 刷新间隔 → 股票 保持一致。
 * 面板打开时 StockPanel 本身也会更新状态栏，两者写同一个静态状态，互不干扰。
 */
class PortfolioWatcherService : Disposable {

    private val pollTimer = Timer(0) { doPoll() }.also { it.isRepeats = false }

    /** 最近一次行情快照：汇率到账/改动后用它立即重算，不必等下一轮行情 */
    @Volatile private var lastQuotes: Map<String, StockQuote> = emptyMap()

    private val fxListener = FxRateService.Listener { recomputeWithLastQuotes() }

    init {
        FxRateService.addListener(fxListener)
        // IDE 启动后延迟 20 秒再开始第一次轮询（错开 StockAlertWatcher 的 15 秒）
        Timer(20_000) { doPoll() }.also { it.isRepeats = false; it.start() }
    }

    private fun doPoll() {
        val state = StockliteState.getInstance()

        if (!state.enablePortfolioStatusBar) {
            scheduleNext(); return
        }

        val holdings = state.stocks.filter { it.quantity > 0 }
        if (holdings.isEmpty()) {
            PortfolioStatusWidget.update(0.0, 0.0, 0.0, emptyList())
            scheduleNext(); return
        }

        val symbols = holdings.map { it.symbol }.distinct()

        ApplicationManager.getApplication().executeOnPooledThread {
            val fetched = try {
                MarketDataService.getStockQuotes(symbols)
            } catch (_: Exception) {
                emptyMap()
            }

            SwingUtilities.invokeLater {
                lastQuotes = fetched
                pushStatusBar(holdings, fetched)
                scheduleNext()
            }
        }
    }

    /** 成本口径等设置变更后立即按最近行情重算状态栏 */
    fun refreshNow() = recomputeWithLastQuotes()

    /** 汇率变化后按最近一次行情重算状态栏（不重新拉行情） */
    private fun recomputeWithLastQuotes() {
        val quotes = lastQuotes
        if (quotes.isEmpty()) return
        val holdings = StockliteState.getInstance().stocks.filter { it.quantity > 0 }
        if (holdings.isEmpty()) return
        SwingUtilities.invokeLater { pushStatusBar(holdings, quotes) }
    }

    private fun pushStatusBar(holdings: List<StockData>, fetched: Map<String, StockQuote>) {
        val state = StockliteState.getInstance()
        val summary = PortfolioCalc.summarize(holdings, fetched) { id ->
            state.getTradeRecordsForStock(id)
        }
        PortfolioStatusWidget.update(
            totalValue = summary.totalValueCny,
            totalPnl   = summary.totalPnlCny,
            todayPnl   = summary.todayPnlCny,
            holdings   = summary.rows.map { r ->
                PortfolioStatusWidget.HoldingRow(
                    name      = r.stock.name,        symbol    = r.stock.symbol,
                    qty       = r.stock.quantity,     price     = r.quote?.price ?: 0.0,
                    cost      = r.cost,               changePct = r.quote?.changePercent ?: 0.0,
                    pnl       = r.totalPnl,           todayPnl  = r.todayPnl,
                    currency  = r.currency,           rate      = r.rate ?: 0.0
                )
            }
        )
    }

    /**
     * 持仓涉及的任一市场处于交易时段时按常规间隔轮询；
     * 全休市（A 股收盘/周末、美股盘后结束）降频到 10 分钟一次，避免整车整车空转。
     * 注意是降频而非跳过：重启 IDE / 夜间从设置页导入持仓后，状态栏仍能靠轮询自行恢复。
     */
    private fun scheduleNext() {
        val st = StockliteState.getInstance()
        val holdings = st.stocks.filter { it.quantity > 0 }
        val idle = holdings.isNotEmpty() && !anyMarketActive(holdings)
        pollTimer.initialDelay = if (idle) 600_000 else st.refreshIntervalStock * 1000
        pollTimer.restart()
    }

    private fun anyMarketActive(holdings: List<StockData>): Boolean {
        val now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
        if (now.dayOfWeek.value !in 1..5) return false
        val t = now.toLocalTime()
        val usOpen = MarketDataService.currentUsSession() != MarketDataService.UsSession.CLOSED
        for (s in holdings) {
            val sym = s.symbol
            when {
                sym.startsWith("sh") || sym.startsWith("sz") || sym.startsWith("bj") ->
                    if (inCnActiveWindow()) return true
                sym.startsWith("hk", ignoreCase = true) ->
                    if (inHkActiveWindow(t)) return true
                ChartDataService.isStockSymbol(sym) && ChartDataService.stockMarketOf(sym) == "US" ->
                    if (usOpen) return true
            }
        }
        return false
    }

    /** 港股时段：工作日 09:30–12:00、13:00–16:00 */
    private fun inHkActiveWindow(t: java.time.LocalTime): Boolean =
        (t >= java.time.LocalTime.of(9, 30) && t <= java.time.LocalTime.of(12, 0)) ||
        (t >= java.time.LocalTime.of(13, 0) && t <= java.time.LocalTime.of(16, 0))

    /** A 股活跃时段（含开盘竞价与收盘结算缓冲）：工作日 09:10–11:35、13:00–15:05 */
    private fun inCnActiveWindow(): Boolean {
        val now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
        if (now.dayOfWeek.value !in 1..5) return false
        val t = now.toLocalTime()
        return (t >= java.time.LocalTime.of(9, 10)  && t <= java.time.LocalTime.of(11, 35)) ||
               (t >= java.time.LocalTime.of(13, 0)  && t <= java.time.LocalTime.of(15, 5))
    }

    override fun dispose() {
        pollTimer.stop()
        FxRateService.removeListener(fxListener)
    }

    companion object {
        fun getInstance(): PortfolioWatcherService =
            ApplicationManager.getApplication().getService(PortfolioWatcherService::class.java)
    }
}
