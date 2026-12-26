package com.stocklite.plugin.service

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.stocklite.plugin.state.FutureQuote
import com.stocklite.plugin.state.GlobalIndexQuote
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.StatusBarCarouselData
import com.stocklite.plugin.ui.PortfolioStatusWidget
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.PortfolioCalc
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import javax.swing.Timer

/**
 * 持仓与状态栏轮播后台轮询服务。
 * 作为 ApplicationService 全程独立运行，不依赖行情面板是否打开：
 * - 持仓盈亏：拉取持仓股票行情并推送到 IDE 状态栏 PortfolioStatusWidget（常驻）；
 * - 状态栏轮播：按 state.statusBarCarouselItems 顺序拉取股票/期货/全球指数行情并推送轮播行。
 *
 * 轮询间隔与 Settings → 刷新间隔 → 股票 保持一致；面板打开时会推送最新行情，
 * 面板已覆盖的轮播标的在新鲜窗口内不重复请求。
 */
class PortfolioWatcherService : Disposable,
    StockliteState.CarouselListener,
    StockliteState.DataChangeListener,
    StockliteState.FeatureToggleListener,
    StockliteState.LanguageListener,
    StockliteState.StealthListener {

    private val pollTimer = Timer(0) { doPoll() }.also { it.isRepeats = false }
    private val pollInFlight = AtomicBoolean(false)

    /** 最近一次行情快照：汇率到账/改动后用它立即重算，不必等下一轮行情 */
    @Volatile private var lastQuotes: Map<String, StockQuote> = emptyMap()
    @Volatile private var lastFutureQuotes: Map<String, FutureQuote> = emptyMap()
    @Volatile private var lastGlobalQuotes: Map<String, GlobalIndexQuote> = emptyMap()

    /** 各行情面板最近推送时间：新鲜窗口内后台轮询跳过这些标的，避免与面板重复请求 */
    @Volatile private var stockPushedAt: Map<String, Long> = emptyMap()
    @Volatile private var futurePushedAt: Map<String, Long> = emptyMap()
    @Volatile private var globalPushedAt: Map<String, Long> = emptyMap()

    private val fxListener = FxRateService.Listener { recomputeWithLastQuotes() }

    init {
        FxRateService.addListener(fxListener)
        val st = StockliteState.getInstance()
        st.addCarouselListener(this)
        st.addDataChangeListener(this)
        st.addFeatureToggleListener(this)
        st.addLanguageListener(this)
        st.addStealthListener(this)
        // IDE 启动后延迟 20 秒再开始第一次轮询（错开 StockAlertWatcher 的 15 秒）
        Timer(20_000) { doPoll() }.also { it.isRepeats = false; it.start() }
    }

    // ── 状态/设置变更监听：立即按缓存重绘，并让下一轮轮询按新状态调度 ──

    override fun onCarouselChanged() {
        refreshNow()
        rescheduleIfIdle()
    }

    override fun onDataChanged() {
        refreshNow()
        rescheduleIfIdle()
    }

    override fun onFeatureToggleChanged() {
        refreshNow()
        rescheduleIfIdle()
    }

    override fun onLanguageChanged() = refreshNow()
    override fun onStealthChanged() = refreshNow()

    // ── 面板推送的最新行情（已在 EDT 调用，用于右键加入后立即显示） ──

    fun onStockQuotes(quotes: Map<String, StockQuote>) {
        if (quotes.isEmpty()) return
        runOnEdt {
            val now = System.currentTimeMillis()
            lastQuotes = lastQuotes + quotes
            stockPushedAt = stockPushedAt + quotes.keys.associateWith { now }
            rebuildCarouselRows()
        }
    }

    fun onFutureQuotes(quotes: Map<String, FutureQuote>) {
        if (quotes.isEmpty()) return
        runOnEdt {
            val now = System.currentTimeMillis()
            lastFutureQuotes = lastFutureQuotes + quotes
            futurePushedAt = futurePushedAt + quotes.keys.associateWith { now }
            rebuildCarouselRows()
        }
    }

    fun onGlobalQuotes(quotes: List<GlobalIndexQuote>) {
        if (quotes.isEmpty()) return
        runOnEdt {
            val now = System.currentTimeMillis()
            val map = quotes.associateBy { it.symbol }
            lastGlobalQuotes = lastGlobalQuotes + map
            globalPushedAt = globalPushedAt + map.keys.associateWith { now }
            rebuildCarouselRows()
        }
    }

    // ── 轮询 ──

    private fun doPoll() = pollGuarded()

    private fun triggerPollNow() = pollGuarded()

    private fun pollGuarded() {
        if (!pollInFlight.compareAndSet(false, true)) return
        try {
            pollOnce()
        } catch (_: Exception) {
            pollInFlight.set(false)
            rescheduleIfIdle()
        }
    }

    private fun pollOnce() {
        val state = StockliteState.getInstance()
        val holdings = if (state.enablePortfolioStatusBar) state.stocks.filter { it.quantity > 0 } else emptyList()
        val carousel = state.statusBarCarouselItems
            .filter { isValidCarouselItem(state, it) }
            .distinctBy { it.kind to it.symbol }

        if (holdings.isEmpty() && carousel.isEmpty()) {
            PortfolioStatusWidget.update(0.0, 0.0, 0.0, emptyList())
            PortfolioStatusWidget.updateCarousel(emptyList())
            pollInFlight.set(false)
            scheduleNext()
            return
        }

        val now = System.currentTimeMillis()
        val stockFreshWindow = state.refreshIntervalStock * 1000L * 2
        val globalFreshWindow = maxOf(state.refreshIntervalGlobal, 5) * 1000L * 2

        val holdingSymbols = holdings.map { it.symbol }.distinct()
        val carouselStockSymbols = carousel
            .filter { it.kind == StatusBarCarouselData.KIND_STOCK }.map { it.symbol }.distinct()
        val carouselFutureSymbols = carousel
            .filter { it.kind == StatusBarCarouselData.KIND_FUTURE }.map { it.symbol }.distinct()
        val carouselGlobalSymbols = carousel
            .filter { it.kind == StatusBarCarouselData.KIND_GLOBAL }.map { it.symbol }.distinct()

        val stockSymbols = (holdingSymbols + carouselStockSymbols.filter {
            !isFresh(stockPushedAt, it, now, stockFreshWindow)
        }).distinct()
        val futureSymbols = carouselFutureSymbols.filter {
            !isFresh(futurePushedAt, it, now, stockFreshWindow)
        }
        val globalSymbols = carouselGlobalSymbols.filter {
            !isFresh(globalPushedAt, it, now, globalFreshWindow)
        }

        if (stockSymbols.isEmpty() && futureSymbols.isEmpty() && globalSymbols.isEmpty()) {
            rebuildHoldingsFromCache()
            rebuildCarouselRows()
            pollInFlight.set(false)
            scheduleNext()
            return
        }

        ApplicationManager.getApplication().executeOnPooledThread {
            val stockFetched = if (stockSymbols.isEmpty()) emptyMap() else try {
                MarketDataService.getStockQuotes(stockSymbols)
            } catch (_: Exception) {
                emptyMap()
            }
            val futureFetched = if (futureSymbols.isEmpty()) emptyMap() else try {
                MarketDataService.getFutureQuotes(futureSymbols)
            } catch (_: Exception) {
                emptyMap()
            }
            val globalFetched = if (globalSymbols.isEmpty()) emptyList() else try {
                MarketDataService.getGlobalIndexQuotes(carouselGlobalSymbols.toSet()).quotes
            } catch (_: Exception) {
                emptyList()
            }

            SwingUtilities.invokeLater {
                try {
                    if (stockFetched.isNotEmpty()) lastQuotes = lastQuotes + stockFetched
                    if (futureFetched.isNotEmpty()) lastFutureQuotes = lastFutureQuotes + futureFetched
                    if (globalFetched.isNotEmpty()) {
                        lastGlobalQuotes = lastGlobalQuotes + globalFetched.associateBy { it.symbol }
                    }
                    val st = StockliteState.getInstance()
                    if (holdings.isNotEmpty() && st.enablePortfolioStatusBar) {
                        pushStatusBar(holdings, lastQuotes)
                    } else {
                        PortfolioStatusWidget.update(0.0, 0.0, 0.0, emptyList())
                    }
                    rebuildCarouselRows()
                } finally {
                    pollInFlight.set(false)
                    scheduleNext()
                }
            }
        }
    }

    /** 设置/数据变更后立即按最近行情重算状态栏；缓存缺失时立刻补拉一轮 */
    fun refreshNow() {
        runOnEdt {
            rebuildHoldingsFromCache()
            rebuildCarouselRows()
            if (hasMissingCachedQuotes()) triggerPollNow()
        }
    }

    private fun rebuildHoldingsFromCache() {
        val st = StockliteState.getInstance()
        val holdings = if (st.enablePortfolioStatusBar) st.stocks.filter { it.quantity > 0 } else emptyList()
        if (holdings.isEmpty()) {
            PortfolioStatusWidget.update(0.0, 0.0, 0.0, emptyList())
            return
        }
        val quotes = lastQuotes
        if (quotes.isEmpty()) return
        pushStatusBar(holdings, quotes)
    }

    /** 汇率变化后按最近一次行情重算状态栏（不重新拉行情） */
    private fun recomputeWithLastQuotes() {
        val quotes = lastQuotes
        if (quotes.isEmpty()) return
        SwingUtilities.invokeLater {
            val st = StockliteState.getInstance()
            if (!st.enablePortfolioStatusBar) return@invokeLater
            val holdings = st.stocks.filter { it.quantity > 0 }
            if (holdings.isNotEmpty()) pushStatusBar(holdings, quotes)
        }
    }

    private fun hasMissingCachedQuotes(): Boolean {
        val state = StockliteState.getInstance()
        if (state.enablePortfolioStatusBar &&
            state.stocks.any { it.quantity > 0 && it.symbol !in lastQuotes }) return true
        return state.statusBarCarouselItems.any { item ->
            when (item.kind) {
                StatusBarCarouselData.KIND_STOCK ->
                    state.stocks.any { it.symbol == item.symbol } && item.symbol !in lastQuotes
                StatusBarCarouselData.KIND_FUTURE ->
                    state.futures.any { it.symbol == item.symbol } && item.symbol !in lastFutureQuotes
                StatusBarCarouselData.KIND_GLOBAL ->
                    MarketDataService.GLOBAL_INDEXES.any { it.symbol == item.symbol } &&
                        item.symbol !in lastGlobalQuotes
                else -> false
            }
        }
    }

    private fun rebuildCarouselRows() {
        val state = StockliteState.getInstance()
        val stockQuotes = lastQuotes
        val futureQuotes = lastFutureQuotes
        val globalQuotes = lastGlobalQuotes
        val en = L10n.isEn()
        val rows = ArrayList<PortfolioStatusWidget.CarouselRow>()
        val seen = HashSet<String>()
        for (item in state.statusBarCarouselItems) {
            if (!seen.add("${item.kind}:${item.symbol}")) continue
            when (item.kind) {
                StatusBarCarouselData.KIND_STOCK -> {
                    val stock = state.stocks.firstOrNull { it.symbol == item.symbol } ?: continue
                    val q = stockQuotes[item.symbol]
                    rows += PortfolioStatusWidget.CarouselRow(
                        kind = item.kind, symbol = item.symbol,
                        name = stock.alias.ifBlank { stock.name },
                        price = q?.price ?: 0.0, changePct = q?.changePercent ?: 0.0,
                        hasQuote = q != null && q.price > 0.0
                    )
                }
                StatusBarCarouselData.KIND_FUTURE -> {
                    val future = state.futures.firstOrNull { it.symbol == item.symbol } ?: continue
                    val q = futureQuotes[item.symbol]
                    rows += PortfolioStatusWidget.CarouselRow(
                        kind = item.kind, symbol = item.symbol,
                        name = future.alias.ifBlank { future.name },
                        price = q?.price ?: 0.0, changePct = q?.changePercent ?: 0.0,
                        hasQuote = q != null && q.price > 0.0
                    )
                }
                StatusBarCarouselData.KIND_GLOBAL -> {
                    val cfg = MarketDataService.GLOBAL_INDEXES.firstOrNull { it.symbol == item.symbol } ?: continue
                    val q = globalQuotes[item.symbol]
                    val rawName = state.globalIndexAliases[item.symbol]?.takeIf { it.isNotBlank() }
                        ?: if (en) cfg.nameEn else cfg.nameCn
                    rows += PortfolioStatusWidget.CarouselRow(
                        kind = item.kind, symbol = item.symbol, name = rawName,
                        price = q?.value ?: 0.0, changePct = q?.changePercent ?: 0.0,
                        hasQuote = q != null && q.value > 0.0
                    )
                }
            }
        }
        PortfolioStatusWidget.updateCarousel(rows)
    }

    private fun isValidCarouselItem(st: StockliteState, item: StatusBarCarouselData): Boolean = when (item.kind) {
        StatusBarCarouselData.KIND_STOCK -> st.stocks.any { it.symbol == item.symbol }
        StatusBarCarouselData.KIND_FUTURE -> st.futures.any { it.symbol == item.symbol }
        StatusBarCarouselData.KIND_GLOBAL -> MarketDataService.GLOBAL_INDEXES.any { it.symbol == item.symbol }
        else -> false
    }

    private fun isFresh(stamps: Map<String, Long>, symbol: String, now: Long, windowMs: Long): Boolean {
        val ts = stamps[symbol] ?: return false
        return ts > 0 && now >= ts && now - ts <= windowMs
    }

    private fun rescheduleIfIdle() {
        runOnEdt { if (!pollInFlight.get()) scheduleNext() }
    }

    private fun runOnEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeLater(block)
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
     * 持仓/轮播涉及的任一市场处于交易时段时按常规间隔轮询；
     * 全休市（仅股票类且 A 股/港股/美股均休市）降频到 10 分钟一次，避免整车空转。
     * 注意是降频而非跳过：重启 IDE / 夜间从设置页导入持仓后，状态栏仍能靠轮询自行恢复。
     * 期货/全球指数轮播项覆盖多个时区/夜盘，存在时按常规间隔轮询。
     */
    private fun scheduleNext() {
        val st = StockliteState.getInstance()
        val holdings = if (st.enablePortfolioStatusBar) st.stocks.filter { it.quantity > 0 } else emptyList()
        val carousel = st.statusBarCarouselItems.filter { isValidCarouselItem(st, it) }
        val hasAny = holdings.isNotEmpty() || carousel.isNotEmpty()
        val stockSymbols = holdings.map { it.symbol } +
            carousel.filter { it.kind == StatusBarCarouselData.KIND_STOCK }.map { it.symbol }
        val alwaysActive = carousel.any {
            it.kind == StatusBarCarouselData.KIND_FUTURE || it.kind == StatusBarCarouselData.KIND_GLOBAL
        }
        val active = hasAny && (alwaysActive || anyMarketActive(stockSymbols))
        pollTimer.initialDelay = if (active) st.refreshIntervalStock * 1000 else 600_000
        pollTimer.restart()
    }

    private fun anyMarketActive(symbols: List<String>): Boolean {
        if (symbols.isEmpty()) return false
        val now = java.time.ZonedDateTime.now(java.time.ZoneId.of("Asia/Shanghai"))
        if (now.dayOfWeek.value !in 1..5) return false
        val t = now.toLocalTime()
        val usOpen = MarketDataService.currentUsSession() != MarketDataService.UsSession.CLOSED
        for (sym in symbols) {
            when {
                MarketDataService.isThsSymbol(sym) ->
                    if (inCnActiveWindow()) return true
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
        val st = StockliteState.getInstance()
        st.removeCarouselListener(this)
        st.removeDataChangeListener(this)
        st.removeFeatureToggleListener(this)
        st.removeLanguageListener(this)
        st.removeStealthListener(this)
    }

    companion object {
        fun getInstance(): PortfolioWatcherService =
            ApplicationManager.getApplication().getService(PortfolioWatcherService::class.java)
    }
}
