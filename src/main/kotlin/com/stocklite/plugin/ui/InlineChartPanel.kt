package com.stocklite.plugin.ui

import com.intellij.ide.ui.LafManager
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.CefChartBrowser
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.MarketTimeUtil
import com.stocklite.plugin.util.StealthName
import com.stocklite.plugin.util.TradeMarkerUtil
import java.awt.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.swing.*

class InlineChartPanel : JPanel(BorderLayout()) {

    companion object {
        const val PANEL_HEIGHT = 280

        // Period constants
        const val PERIOD_INTRADAY  = "INTRADAY"
        const val PERIOD_FIVE_DAY  = "FIVE_DAY"
        const val PERIOD_DAILY     = "DAILY"
        const val PERIOD_WEEKLY    = "WEEKLY"
        const val PERIOD_MONTHLY   = "MONTHLY"
        const val PERIOD_QUARTERLY = "QUARTERLY"
        const val PERIOD_YEARLY    = "YEARLY"
        const val PERIOD_MIN30     = "MIN30"
        const val PERIOD_MIN60     = "MIN60"
        const val PERIOD_MIN120    = "MIN120"

        private val MINUTE_PERIODS = setOf(PERIOD_MIN30, PERIOD_MIN60, PERIOD_MIN120)

        /** 日内基准重取间隔：均价累计与漏掉的分钟都靠它补齐 */
        private const val BASE_REFRESH_MS = 60_000L

        /** 头部/周期栏底色相对面板背景的混合比例：轻区分层次又保持同色系 */
        private const val HEADER_TINT = 0.07
        private const val PERIOD_BAR_TINT = 0.03
    }

    private var chartBrowser: CefChartBrowser? = null
    private var loadId = 0

    /** 可见性变化回调：showChart/showPnlChart 显示时传 true，close 时传 false。供外部（如底部图表面板）联动 */
    var onVisibilityChanged: ((Boolean) -> Unit)? = null

    // Current chart state for reload-on-period-change
    private var currentName      = ""
    private var currentSymbol    = ""
    private var currentMarket    = ""
    /** 交易所 IANA 时区（如 America/New_York）；空串表示按本机时区 */
    private var currentMarketZone = ""
    private var currentChangePct = 0.0
    private var currentPrevClose = 0.0
    private var currentFetchIntraday: (() -> List<ChartDataService.ChartPoint>)? = null
    private var currentPeriod    = PERIOD_INTRADAY
    /** 盈亏折线图缓存：主题切换后按新配色重绘，不重新请求 */
    private var currentPnlPoints: List<ChartDataService.ChartPoint> = emptyList()
    private var currentPnlTotal = 0.0

    private var stockChart   = false
    private var syncingPeriod = false
    private var minuteComboEnabled = false

    // 分时盘中实时刷新：整日仍是 1 分钟 K，只把“正在形成”的那根每 3 秒更新
    private var intradayBase: List<ChartDataService.ChartPoint> = emptyList()
    private var intradayBaseAt = 0L
    private var baseRefreshing = false
    private var liveTimer: Timer? = null
    private var liveBusy = false
    private var liveSeq = 0
    private var livePaused = false
    private var hiddenAt = 0L
    private var staleReloadAt = 0L
    private var staleReloads = 0

    // 集合竞价分时：9:15–9:30 窗口内用腾讯竞价快照（约 3 秒/笔）累积当日竞价曲线
    private data class AuctionSample(val time: Long, val price: Double, val lots: Double,
                                     val unmatched: Long? = null)
    private var auctionMode = false
    private var auctionSamples = mutableListOf<AuctionSample>()
    private var auctionLastQuoteMs = 0L
    private var auctionLastCumLots = 0.0
    private var auctionBusy = false
    private var auctionExitBusy = false

    private val infoLabel     = JLabel("", SwingConstants.LEFT)
    private val closeBtn      = JButton("✕")
    private val browserHolder = JPanel(BorderLayout())
    private val header        = JPanel(BorderLayout())
    private val periodBar     = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2))

    // Period toggle buttons
    private val periodBtns = linkedMapOf(
        PERIOD_INTRADAY  to JButton(),
        PERIOD_FIVE_DAY  to JButton(),
        PERIOD_DAILY     to JButton(),
        PERIOD_WEEKLY    to JButton(),
        PERIOD_MONTHLY   to JButton(),
        PERIOD_QUARTERLY to JButton(),
        PERIOD_YEARLY    to JButton()
    )

    private data class MinuteItem(val period: String?) {
        override fun toString(): String = when (period) {
            null           -> L10n.chartPeriodMinute
            PERIOD_MIN30   -> L10n.chartPeriodMin30
            PERIOD_MIN60   -> L10n.chartPeriodMin60
            else           -> L10n.chartPeriodMin120
        }
    }

    private val minuteItems = listOf(
        MinuteItem(null), MinuteItem(PERIOD_MIN30),
        MinuteItem(PERIOD_MIN60), MinuteItem(PERIOD_MIN120)
    )

    private val minuteCombo: JComboBox<MinuteItem> = JComboBox(minuteItems.toTypedArray()).apply {
        background = UiTheme.panelBgTint(PERIOD_BAR_TINT)
        foreground = UiTheme.TEXT_FG
        font = font.deriveFont(11f)
        preferredSize = Dimension(74, 22)
        maximumRowCount = 3
        isFocusable = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = BorderFactory.createLineBorder(UiTheme.BORDER)
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val lbl = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus) as JLabel
                val placeholder = (value as? MinuteItem)?.period == null
                lbl.font = lbl.font.deriveFont(11f)
                lbl.isOpaque = true
                lbl.background = if (isSelected) UiTheme.BG_SEL else UiTheme.panelBgTint(PERIOD_BAR_TINT)
                lbl.foreground = when {
                    !minuteComboEnabled -> UiTheme.FG_OFF
                    placeholder -> UiTheme.DIM_FG
                    else -> UiTheme.TEXT_FG
                }
                lbl.border = BorderFactory.createEmptyBorder(0, 4, 0, 2)
                return lbl
            }
        }
    }

    /** 主题切换监听：用户可随时在 IDE 里换明/暗主题 */
    private val themeBus = ApplicationManager.getApplication().messageBus.connect()

    init {
        isVisible = false
        // 隐藏时高度归零——BorderLayout 在计算首选尺寸时不会区分可见性，
        // 固定高度会导致父容器即使图表未打开也一直预留这块空间（出现空白区域）。
        preferredSize = Dimension(0, 0)
        border = BorderFactory.createMatteBorder(1, 0, 0, 0, UiTheme.BORDER)

        themeBus.subscribe(LafManagerListener.TOPIC, object : LafManagerListener {
            override fun lookAndFeelChanged(source: LafManager) = onThemeChanged()
        })

        // ── 标题栏 ──
        header.background = UiTheme.panelBgTint(HEADER_TINT)
        header.border = BorderFactory.createEmptyBorder(4, 10, 4, 4)
        infoLabel.font = infoLabel.font.deriveFont(12f)
        closeBtn.apply {
            preferredSize = Dimension(26, 26)
            isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
            font = font.deriveFont(Font.BOLD, 14f)
            toolTipText = L10n.chartCloseTip
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { close() }
        }

        // ── 周期切换栏 ──
        periodBar.background = UiTheme.panelBgTint(PERIOD_BAR_TINT)
        periodBar.border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, UiTheme.BORDER),
            BorderFactory.createEmptyBorder(0, 6, 0, 6)
        )
        periodBtns.forEach { (key, btn) ->
            btn.apply {
                isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
                font = font.deriveFont(11f)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                foreground = UiTheme.DIM_FG
                preferredSize = Dimension(38, 22)
                addActionListener { selectPeriod(key) }
            }
            periodBar.add(btn)
        }
        minuteCombo.addActionListener {
            if (syncingPeriod) return@addActionListener
            val p = (minuteCombo.selectedItem as? MinuteItem)?.period
            if (p == null) {
                // 占位项只作标签；选中它不应让下拉与当前周期脱节
                highlightPeriodBtn(currentPeriod)
                return@addActionListener
            }
            selectPeriod(p)
        }
        periodBar.add(minuteCombo)
        updatePeriodButtonTexts()
        highlightPeriodBtn(PERIOD_INTRADAY)
        updatePeriodControlsVisibility()

        header.add(infoLabel, BorderLayout.CENTER)
        header.add(closeBtn,  BorderLayout.EAST)

        val topSection = JPanel(BorderLayout())
        topSection.add(header,    BorderLayout.NORTH)
        topSection.add(periodBar, BorderLayout.SOUTH)

        add(topSection,    BorderLayout.NORTH)
        add(browserHolder, BorderLayout.CENTER)
    }

    fun showChart(
        displayName: String,
        displaySymbol: String,
        changePercent: Double,
        prevClose: Double,
        fetchData: (() -> List<ChartDataService.ChartPoint>)? = null,
        market: String = "",
        marketZone: String = ""
    ) {
        closeBtn.toolTipText = L10n.chartCloseTip
        updatePeriodButtonTexts()
        staleReloads = 0
        staleReloadAt = 0L
        hiddenAt = 0L
        resetAuctionState()
        stockChart = ChartDataService.isStockSymbol(displaySymbol)
        updatePeriodControlsVisibility()

        currentName          = displayName   // 存原名，头部渲染时过隐秘模式（见 headerName）
        currentSymbol        = displaySymbol
        currentMarket        = market
        currentMarketZone    = marketZone.ifEmpty { ChartDataService.marketZoneOf(market) }
        currentChangePct     = changePercent
        currentPrevClose     = prevClose
        currentFetchIntraday = fetchData
        currentPnlPoints     = emptyList()
        refreshHeader()

        // 无日内数据时默认显示日K，并禁用日内按钮
        val hasIntraday = fetchData != null
        periodBtns[PERIOD_INTRADAY]?.isEnabled = hasIntraday
        periodBtns[PERIOD_INTRADAY]?.foreground = if (hasIntraday) UiTheme.DIM_FG else UiTheme.FG_OFF

        // 新增周期仅对股票开放；港股无分钟K，美股本期三项均不开放
        val fiveDayOk = stockChart && ChartDataService.stockSupportsFiveDay(displaySymbol)
        val quarterOk = stockChart && ChartDataService.stockSupportsQuarterYear(displaySymbol)
        val minuteOk  = stockChart && ChartDataService.stockSupportsMinuteK(displaySymbol)
        setPeriodBtnEnabled(PERIOD_FIVE_DAY,  fiveDayOk,  L10n.chartPeriodFiveDayUnsupported)
        setPeriodBtnEnabled(PERIOD_QUARTERLY, quarterOk,  L10n.chartPeriodQuarterYearUnsupported)
        setPeriodBtnEnabled(PERIOD_YEARLY,    quarterOk,  L10n.chartPeriodQuarterYearUnsupported)
        minuteCombo.isEnabled = minuteOk
        minuteComboEnabled = minuteOk
        minuteCombo.toolTipText = if (minuteOk) L10n.chartPeriodMinute else L10n.chartMinuteUnsupported

        val defaultPeriod = if (hasIntraday) PERIOD_INTRADAY else PERIOD_DAILY
        currentPeriod = defaultPeriod
        highlightPeriodBtn(defaultPeriod)

        preferredSize = Dimension(0, PANEL_HEIGHT)
        isVisible = true
        onVisibilityChanged?.invoke(true)
        revalidate(); repaint()
        (parent as? JComponent)?.revalidate()
        loadCurrentPeriod()
    }

    /**
     * 直接显示预计算好的盈亏折线图（不走网络）。
     * 用于持仓历史盈亏场景，隐藏周期切换栏（只显示折线）。
     */
    fun showPnlChart(
        displayName: String,
        points: List<ChartDataService.ChartPoint>,
        totalPnl: Double
    ) {
        stopLiveRefresh()
        closeBtn.toolTipText = L10n.chartCloseTip
        updatePeriodButtonTexts()

        currentName      = displayName   // 存原名，见 headerName()
        currentSymbol    = "__pnl__"
        currentChangePct = 0.0
        currentPrevClose = 0.0
        currentFetchIntraday = null
        currentPnlPoints = points
        currentPnlTotal  = totalPnl
        refreshHeader()

        // 隐藏周期切换栏
        stockChart = false
        updatePeriodControlsVisibility()
        periodBtns.values.forEach { it.isEnabled = false; it.foreground = UiTheme.FG_OFF }
        minuteCombo.isEnabled = false
        minuteComboEnabled = false
        syncingPeriod = true
        try { minuteCombo.selectedItem = minuteItems.first() } finally { syncingPeriod = false }

        preferredSize = Dimension(0, PANEL_HEIGHT)
        isVisible = true
        onVisibilityChanged?.invoke(true)
        revalidate(); repaint()
        (parent as? JComponent)?.revalidate()

        val b = ensureChartBrowser() ?: return
        val id = ++loadId
        SwingUtilities.invokeLater {
            if (loadId != id) return@invokeLater
            b.loadHtml(
                if (points.isEmpty()) errorHtml()
                else buildChartHtml(points, 0.0, 0.0, isIntraday = false, period = PERIOD_DAILY),
                "http://stocklite.local/"
            )
        }
    }

    fun close() {
        stopLiveRefresh()
        loadId++
        isVisible = false
        onVisibilityChanged?.invoke(false)
        preferredSize = Dimension(0, 0)
        revalidate(); repaint()
        (parent as? JComponent)?.revalidate()
    }

    fun disposeResources() {
        stopLiveRefresh()
        themeBus.disconnect()
        chartBrowser?.dispose(); chartBrowser = null
    }

    /** 头部涨跌信息随主题/颜色方案重建（HTML 颜色需按当前主题解析） */
    private fun refreshHeader() {
        val scheme = StockliteState.getInstance().colorScheme
        if (currentSymbol == "__pnl__") {
            val color = pctHexColor(currentPnlTotal, scheme)
            val sign  = if (currentPnlTotal >= 0) "+" else ""
            infoLabel.text = "<html><b>${headerName()}</b>&nbsp;&nbsp;" +
                "<b style='color:$color'>$sign${Fmt.value(currentPnlTotal)}</b></html>"
            return
        }
        val color  = pctHexColor(currentChangePct, scheme)
        val sign   = if (currentChangePct >= 0) "+" else ""
        val pct    = "%.2f".format(currentChangePct)
        infoLabel.text = "<html><b>${headerName()}</b>&nbsp;&nbsp;" +
            "<span style='color:${UiTheme.dimHex()};font-size:11px'>$currentSymbol</span>&nbsp;&nbsp;" +
            "<b style='color:$color'>$sign${pct}%</b></html>"
    }

    /**
     * IDE 明/暗主题切换：Swing 侧 JBColor 自动生效，JCEF 图表 HTML 是构建时定色的，
     * 可见时按当前周期重建页面（PnL 图用缓存数据重绘，不重新请求）。
     */
    private fun onThemeChanged() {
        SwingUtilities.invokeLater {
            applyHeaderColors()
            if (currentSymbol.isNotEmpty()) refreshHeader()
            if (!isVisible || currentSymbol.isEmpty()) return@invokeLater
            if (currentSymbol == "__pnl__") {
                val b = ensureChartBrowser() ?: return@invokeLater
                val points = currentPnlPoints
                b.loadHtml(
                    if (points.isEmpty()) errorHtml()
                    else buildChartHtml(points, 0.0, 0.0, isIntraday = false, period = PERIOD_DAILY),
                    "http://stocklite.local/"
                )
            } else {
                loadCurrentPeriod()
            }
        }
    }

    /** 头部/周期栏按当前主题重算同色系底色，随 IDE 主题切换刷新 */
    private fun applyHeaderColors() {
        header.background = UiTheme.panelBgTint(HEADER_TINT)
        val barBg = UiTheme.panelBgTint(PERIOD_BAR_TINT)
        periodBar.background = barBg
        minuteCombo.background = barBg
        minuteCombo.repaint()
        header.repaint()
        periodBar.repaint()
    }

    /** A 股分时：每 3 秒用分笔刷新正在形成的那根分钟线（整日仍是 1 分钟 K）；美股/港股无分笔源，30 秒拉一次分钟基准 */
    private fun startLiveRefresh(id: Int) {
        stopLiveRefresh()
        if (livePaused) return
        val intervalMs = when {
            ChartDataService.stockSupportsLiveIntraday(currentSymbol) -> 3_000
            currentMarket in setOf("US", "HK") && ChartDataService.isStockSymbol(currentSymbol) -> 30_000
            else -> return
        }
        liveTimer = Timer(intervalMs) { refreshLiveBar(id) }.also { it.start() }
    }

    /** 列表「暂停刷新」时同步停掉分时实时刷新，恢复后继续 */
    fun setLivePaused(paused: Boolean) {
        if (paused == livePaused) return
        livePaused = paused
        if (paused) {
            stopLiveRefresh()
        } else if (isVisible && currentPeriod == PERIOD_INTRADAY) {
            startLiveRefresh(loadId)
            // 暂停期间竞价可能已结束：保留定格竞价图，等今日首根分钟线再切回
            if (auctionMode) {
                if (!MarketDataService.isInAStockAuction()) tryExitAuction(loadId)
                return
            }
            // 暂停期间漏掉的分钟一次补回来（同样用于跨收盘恢复）
            refreshIntradayBase(loadId, force = true)
        }
    }

    private fun resetAuctionState() {
        auctionMode = false
        auctionSamples.clear()
        auctionLastQuoteMs = 0L
        auctionLastCumLots = 0.0
        auctionBusy = false
        auctionExitBusy = false
    }

    private fun stopLiveRefresh() {
        liveTimer?.stop()
        liveTimer = null
        liveBusy = false
        liveSeq++
    }

    private fun refreshLiveBar(id: Int) {
        if (!isVisible || currentPeriod != PERIOD_INTRADAY || loadId != id) { stopLiveRefresh(); return }
        // 工具窗口隐藏/切到其他标签时 isShowing=false：跳过请求但保留 timer，恢复后自动继续
        if (!isShowing) {
            if (hiddenAt == 0L) hiddenAt = System.currentTimeMillis()
            return
        }
        // 从隐藏恢复：先补一次基准并回填漏掉的分钟，再恢复 3 秒分笔
        if (hiddenAt > 0L) {
            val gap = System.currentTimeMillis() - hiddenAt
            hiddenAt = 0L
            if (gap >= BASE_REFRESH_MS && !auctionMode) { refreshIntradayBase(id, force = true); return }
        }
        // 美股/港股：无分笔源，仅交易时段刷新分钟线基准（盘前/盘后保持静止，收盘后不再请求）
        if (currentMarket == "US" || currentMarket == "HK") {
            if (!ChartDataService.isIntradayRefreshOpen(currentMarket)) return
            if (intradayBase.isEmpty() || !intradayBaseIsToday()) { reloadStaleBase(); return }
            refreshIntradayBase(id, force = true)
            return
        }
        // 集合竞价：9:15–9:30 走独立竞价图；开盘瞬间切回正常日内，竞价开始也会自动切入
        val auctionNow = currentMarket == "CN" && MarketDataService.isInAStockAuction()
        if (auctionMode) {
            if (!auctionNow) { tryExitAuction(id); return }
            pollAuction(id)
            return
        }
        if (auctionNow && ChartDataService.stockSupportsLiveIntraday(currentSymbol)) {
            loadCurrentPeriod()
            return
        }
        if (liveBusy || intradayBase.isEmpty()) {
            if (intradayBase.isEmpty() && ChartDataService.isIntradayRefreshOpen(currentMarket)) reloadStaleBase()
            return
        }
        if (!ChartDataService.isIntradayRefreshOpen(currentMarket)) return
        // 盘前打开时基准还是上一交易日：开市后重载一次，把今天的分时接上
        if (!intradayBaseIsToday()) { reloadStaleBase(); return }
        refreshIntradayBase(id)
        val browser = chartBrowser ?: return
        val sym = currentSymbol
        val base = intradayBase
        val seq = ++liveSeq
        liveBusy = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val point = runCatching { ChartDataService.getStockLiveIntradayPoint(sym, base) }.getOrNull()
            SwingUtilities.invokeLater {
                liveBusy = false
                if (point == null || seq != liveSeq || loadId != id ||
                    currentPeriod != PERIOD_INTRADAY) return@invokeLater
                browser.executeJavaScript("window.__slLive&&window.__slLive(${livePointJs(point)});")
            }
        }
    }

    /** 进入竞价图：用首笔快照种下第一个点，随后由 3 秒实时循环追加 */
    private fun enterAuctionMode(id: Int, q: StockQuote) {
        auctionMode = true
        auctionSamples.clear()
        auctionLastQuoteMs = 0L
        auctionLastCumLots = 0.0
        val prev = if (q.prevClose > 0) q.prevClose else currentPrevClose
        addAuctionSample(q)
        val b = chartBrowser ?: return
        b.loadHtml(buildAuctionChartHtml(prev, auctionStatus(q)), "http://stocklite.local/")
        startLiveRefresh(id)
    }

    /**
     * 竞价结束切回正常分时：新浪今日第一根分钟线约 9:31 才出现，
     * 在此之前保留定格竞价图，避免闪一下上一交易日的曲线。
     */
    private fun tryExitAuction(id: Int) {
        if (auctionExitBusy) return
        val sym = currentSymbol
        auctionExitBusy = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val pts = runCatching { ChartDataService.getStockIntraday(sym, silent = true) }.getOrNull()
            val zone = ZoneId.of("Asia/Shanghai")
            val today = LocalDate.now(zone)
            val hasToday = pts != null && pts.isNotEmpty() &&
                Instant.ofEpochSecond(pts.last().time).atZone(zone).toLocalDate() == today
            SwingUtilities.invokeLater {
                auctionExitBusy = false
                if (loadId != id || !auctionMode) return@invokeLater
                if (hasToday) loadCurrentPeriod()
            }
        }
    }

    /** 竞价快照轮询（3 秒/次，与腾讯竞价源刷新节奏一致） */
    private fun pollAuction(id: Int) {
        if (auctionBusy) return
        val sym = currentSymbol
        auctionBusy = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val q = runCatching {
                MarketDataService.getAStockAuctionSnapshots(listOf(sym)).values.firstOrNull()
            }.getOrNull()
            SwingUtilities.invokeLater {
                auctionBusy = false
                if (loadId != id || !auctionMode || currentPeriod != PERIOD_INTRADAY) return@invokeLater
                if (q == null) return@invokeLater
                addAuctionSample(q)
                pushAuction(auctionStatus(q))
            }
        }
    }

    /** 追加竞价采样点：行情时间未前进则跳过；量柱取累计匹配量的增量（手） */
    private fun addAuctionSample(q: StockQuote) {
        if (q.quoteTime <= 0 || q.quoteTime <= auctionLastQuoteMs) return
        val cumLots = q.auctionMatchLots?.toDouble()?.takeIf { it > 0 }
            ?: (q.volumeShares?.toDouble()?.takeIf { it > 0 }?.let { it / 100.0 }) ?: 0.0
        val lots = (cumLots - auctionLastCumLots).coerceAtLeast(0.0)
        if (cumLots > 0) auctionLastCumLots = cumLots
        auctionLastQuoteMs = q.quoteTime
        // 9:25 定格后的行情时间仍可能落在 9:25:0x：统一钳到 9:25，避免点落在固定轴之外
        val zone = ZoneId.of("Asia/Shanghai")
        val zdt = Instant.ofEpochMilli(q.quoteTime).atZone(zone)
        val cap = zdt.toLocalDate().atTime(9, 25).atZone(zone).toEpochSecond()
        val t = minOf(q.quoteTime / 1000, cap)
        val last = auctionSamples.lastOrNull()
        if (last != null && t <= last.time) {
            // 同一秒只保留最新一帧（定格后的重复快照），匹配量累加
            auctionSamples[auctionSamples.size - 1] = last.copy(
                price = q.price, lots = last.lots + lots, unmatched = q.auctionUnmatchedLots)
        } else {
            auctionSamples.add(AuctionSample(t, q.price, lots, q.auctionUnmatchedLots))
        }
    }

    private fun pushAuction(status: String) {
        val b = chartBrowser ?: return
        val arr = auctionSamples.joinToString(",") {
            """{"t":${it.time},"p":${"%.4f".format(it.price)},"v":${"%.4f".format(it.lots)},"u":${it.unmatched}}"""
        }
        b.executeJavaScript("window.__slAuction&&window.__slAuction([$arr],\"${jsEsc(status)}\");")
    }

    private fun auctionStatus(q: StockQuote): String {
        val zdt = Instant.ofEpochMilli(q.quoteTime).atZone(ZoneId.of("Asia/Shanghai"))
        val parts = mutableListOf(Fmt.price(q.price))
        q.auctionMatchLots?.let { parts += "${L10n.auctionMatch} ${L10n.auctionLots(it)}" }
        q.auctionUnmatchedLots?.takeIf { it != 0L }?.let { u ->
            val dir = if (u > 0) L10n.auctionBuy else L10n.auctionSell
            parts += "${L10n.auctionUnmatched} $dir${L10n.auctionLots(kotlin.math.abs(u))}"
        }
        q.book?.bids?.firstOrNull()?.let {
            parts += "${L10n.auctionBid1} ${Fmt.price(it.price)}×${L10n.auctionLots(it.lots)}"
        }
        q.book?.asks?.firstOrNull()?.let {
            parts += "${L10n.auctionAsk1} ${Fmt.price(it.price)}×${L10n.auctionLots(it.lots)}"
        }
        parts += "%02d:%02d:%02d".format(zdt.hour, zdt.minute, zdt.second)
        return parts.joinToString(" · ")
    }

    private fun jsEsc(s: String) =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "")

    /**
     * 竞价图：固定 9:15–9:25 时间轴，竞价撮合价折线（带圆点）+ 底部匹配量柱。
     * 数据点由 3 秒轮询以全量覆盖方式推入，9:25 定格、9:30 自动切回正常分时。
     */
    private fun buildAuctionChartHtml(prevClose: Double, status: String): String {
        val scheme = StockliteState.getInstance().colorScheme
        val palette = UiTheme.chartPalette()
        val up: String
        val dn: String
        when (scheme) {
            "RED_DOWN" -> { up = "#26a69a"; dn = "#ef5350" }
            "BLACK_UP" -> { up = palette.monoUp; dn = palette.monoDown }
            "NONE"     -> { up = "#4e9af1"; dn = "#4e9af1" }
            "CUSTOM"   -> { up = QuoteRenderer.customUpHex(); dn = QuoteRenderer.customDownHex() }
            else       -> { up = "#ef5350"; dn = "#26a69a" }
        }
        val zone = ZoneId.of("Asia/Shanghai")
        val today = LocalDate.now(zone)
        val t915 = today.atTime(9, 15).atZone(zone).toEpochSecond()
        val t925 = today.atTime(9, 25).atZone(zone).toEpochSecond()
        val samplesJs = auctionSamples.joinToString(",") {
            """{"t":${it.time},"p":${"%.4f".format(it.price)},"v":${"%.4f".format(it.lots)},"u":${it.unmatched}}"""
        }
        val prevLabel = L10n.chartPrevClose.replace("'", "\\'")
        val lotUnit = if (L10n.isEn()) " lots" else "手"
        val umLabel   = L10n.auctionUnmatched.replace("'", "\\'")
        val buyLabel  = L10n.auctionBuy.replace("'", "\\'")
        val sellLabel = L10n.auctionSell.replace("'", "\\'")
        return """<!DOCTYPE html><html><head><meta charset="UTF-8">
<style>
*{margin:0;padding:0;box-sizing:border-box;}
html,body{height:100%;}
body{background:${palette.bg};overflow:hidden;display:flex;flex-direction:column;}
#infobar{height:22px;flex-shrink:0;padding:0 8px;
  font:11px/22px system-ui,sans-serif;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;
  color:${palette.dim};border-bottom:1px solid ${palette.grid};}
#chart{width:100%;flex:1;min-height:0;position:relative;}
#span{position:absolute;left:50%;transform:translateX(-50%);bottom:2px;
  font:11px/16px system-ui,sans-serif;color:${palette.bg};background:${palette.dim};
  padding:0 8px;border-radius:9px;pointer-events:none;z-index:5;}
</style>
</head><body>
<div id="infobar">${status.replace("<", "&lt;")}</div>
<div id="chart"><div id="span">09:15~25</div></div>
<script src="https://unpkg.com/lightweight-charts@4.2.0/dist/lightweight-charts.standalone.production.js"></script>
<script>
(function(){
  var T915=$t915,T925=$t925,PREV=${"%.6f".format(prevClose)},UP='$up',DN='$dn';
  var UM='$umLabel',BUYL='$buyLabel',SELLL='$sellLabel';
  var SAMPLES=[$samplesJs];
  var el=document.getElementById('chart'),tip=document.getElementById('infobar');
  var TIP=tip.textContent;
  function pad(n){return String(n).padStart(2,'0');}
  var chart=LightweightCharts.createChart(el,{
    width:el.clientWidth,height:el.clientHeight,
    layout:{background:{color:'${palette.bg}'},textColor:'${palette.fg}'},
    grid:{vertLines:{color:'${palette.grid}'},horzLines:{color:'${palette.grid}'}},
    crosshair:{mode:LightweightCharts.CrosshairMode.Normal},
    rightPriceScale:{visible:false},
    leftPriceScale:{visible:true,borderColor:'${palette.border}'},
    timeScale:{timeVisible:true,secondsVisible:false,borderColor:'${palette.border}',
      tickMarkFormatter:function(){return '';}},
    localization:{priceFormatter:function(p){return p.toFixed(2);},
      timeFormatter:function(t){var d=new Date(t*1000);
        return pad(d.getHours())+':'+pad(d.getMinutes())+':'+pad(d.getSeconds());}}
  });
  var line=chart.addLineSeries({color:'#4e9af1',lineWidth:2,priceScaleId:'left',
    priceLineVisible:false,lastValueVisible:true});
  if(PREV>0) line.createPriceLine({price:PREV,color:'${palette.priceLine}',lineWidth:1,
    lineStyle:LightweightCharts.LineStyle.Dashed,axisLabelVisible:true,title:'$prevLabel'});
  var vols=chart.addHistogramSeries({priceFormat:{type:'volume'},priceScaleId:'',
    priceLineVisible:false,lastValueVisible:false});
  vols.priceScale().applyOptions({scaleMargins:{top:0.8,bottom:0}});

  function render(){
    var pts=[],bars=[];
    for(var i=0;i<SAMPLES.length;i++){
      var s=SAMPLES[i];
      var col=(i>0&&s.p<SAMPLES[i-1].p)?DN:((i===0&&PREV>0&&s.p<PREV)?DN:UP);
      pts.push({time:s.t,value:s.p});
      bars.push({time:s.t,value:s.v,color:col});
    }
    if(!pts.length){
      pts=[{time:T915},{time:T925}];bars=[{time:T915},{time:T925}];
    }else{
      if(pts[0].time>T915){pts.unshift({time:T915});bars.unshift({time:T915});}
      if(pts[pts.length-1].time<T925){pts.push({time:T925});bars.push({time:T925});}
    }
    line.setData(pts);
    vols.setData(bars);
    try{ line.setMarkers(SAMPLES.map(function(s){
      return {time:s.t,position:'inBar',shape:'circle',color:'#4e9af1',size:0.7};
    })); }catch(e){}
    chart.timeScale().setVisibleRange({from:T915,to:T925});
  }
  render();

  window.__slAuction=function(list,status){
    if(list&&list.length) SAMPLES=list;
    if(status!=null){TIP=status;tip.textContent=status;}
    render();
  };

  chart.subscribeCrosshairMove(function(p){
    if(!p.point||p.time==null){tip.textContent=TIP;return;}
    var s=null;
    for(var i=0;i<SAMPLES.length;i++){if(SAMPLES[i].t===p.time){s=SAMPLES[i];break;}}
    if(!s){tip.textContent=TIP;return;}
    var d=new Date(s.t*1000);
    tip.textContent=pad(d.getHours())+':'+pad(d.getMinutes())+':'+pad(d.getSeconds())
      +'  '+s.p.toFixed(2)+'  '+Math.round(s.v)+'$lotUnit'
      +(s.u!=null&&s.u!==0?'  '+UM+' '+(s.u>0?BUYL:SELLL)+Math.abs(s.u)+'$lotUnit':'');
  });

  new ResizeObserver(function(){
    chart.applyOptions({width:el.clientWidth,height:el.clientHeight});
  }).observe(el);
})();
</script></body></html>"""
    }

    /**
     * 每分钟重取一次日内基准：既修正均价累计（只靠初始基准会漏掉中间分钟的成交量），
     * 也把漏掉的分钟按原值补进图表（窗口隐藏、请求失败后恢复）。
     */
    /** 分时所属市场的时区：美股纽约、港股香港，其余沿用上海 */
    private fun intradayZone(): ZoneId = when (currentMarket) {
        "US" -> ZoneId.of("America/New_York")
        "HK" -> ZoneId.of("Asia/Hong_Kong")
        else -> ZoneId.of("Asia/Shanghai")
    }

    private fun refreshIntradayBase(id: Int, force: Boolean = false) {
        if (baseRefreshing || intradayBase.isEmpty() || !intradayBaseIsToday()) return
        val now = System.currentTimeMillis()
        if (!force && now - intradayBaseAt < BASE_REFRESH_MS) return
        intradayBaseAt = now
        val sym = currentSymbol
        val oldLast = intradayBase.last().time
        baseRefreshing = true
        val zone = intradayZone()
        ApplicationManager.getApplication().executeOnPooledThread {
            val pts = runCatching { ChartDataService.getStockIntraday(sym, silent = true) }.getOrNull()
            SwingUtilities.invokeLater {
                baseRefreshing = false
                if (pts.isNullOrEmpty() || loadId != id || currentPeriod != PERIOD_INTRADAY ||
                    currentSymbol != sym) return@invokeLater
                if (Instant.ofEpochSecond(pts.last().time).atZone(zone).toLocalDate() != LocalDate.now(zone))
                    return@invokeLater
                if (pts.last().time < oldLast) return@invokeLater
                intradayBase = pts
                intradayBaseAt = System.currentTimeMillis()
                val added = pts.filter { it.time > oldLast }
                if (added.isNotEmpty()) {
                    val js = added.joinToString("") { "window.__slLive&&window.__slLive(${livePointJs(it)});" }
                    chartBrowser?.executeJavaScript(js)
                }
            }
        }
    }

    private fun intradayBaseIsToday(): Boolean {
        val zone = intradayZone()
        return Instant.ofEpochSecond(intradayBase.last().time).atZone(zone).toLocalDate() ==
            LocalDate.now(zone)
    }

    /**
     * 新浪 1 分钟数据在开盘头一分钟才出现今天的 bar：30 秒重载一次，
     * 最多 12 次（约 6 分钟）。节假日避免整天反复重载闪屏，同时给首根 bar 迟到留出余量。
     */
    private fun reloadStaleBase() {
        if (staleReloads >= 12) return
        val now = System.currentTimeMillis()
        if (now - staleReloadAt < 30_000) return
        staleReloadAt = now
        staleReloads++
        loadCurrentPeriod()
    }

    private fun livePointJs(p: ChartDataService.ChartPoint): String {
        fun n(d: Double) = if (d.isFinite()) "%.6f".format(d) else "null"
        return "{time:${p.time},price:${n(p.value)},open:${n(p.open)},high:${n(p.high)},low:${n(p.low)},vol:${n(p.volume)},avg:${n(p.avg)}}"
    }

    private fun selectPeriod(period: String) {
        if (currentSymbol.isEmpty()) return
        if (period == PERIOD_INTRADAY && currentFetchIntraday == null) return
        if (period == PERIOD_FIVE_DAY && !ChartDataService.stockSupportsFiveDay(currentSymbol)) return
        if (period in MINUTE_PERIODS && !ChartDataService.stockSupportsMinuteK(currentSymbol)) return
        if ((period == PERIOD_QUARTERLY || period == PERIOD_YEARLY) &&
            !ChartDataService.stockSupportsQuarterYear(currentSymbol)) return
        currentPeriod = period
        highlightPeriodBtn(period)
        loadCurrentPeriod()
    }

    private fun loadCurrentPeriod() {
        stopLiveRefresh()
        resetAuctionState()
        val b = ensureChartBrowser() ?: return
        b.loadHtml(loadingHtml(), "http://stocklite.local/")
        val id = ++loadId
        val sym = currentSymbol
        val market = currentMarket
        val marketZone = currentMarketZone
        val fiveDayMarket = ChartDataService.stockMarketOf(sym)
        val period = currentPeriod
        val fetchIntraday = currentFetchIntraday
        val prevClose = currentPrevClose
        val changePercent = currentChangePct

        // 买卖点标记（B/S）：K 线标全部交易记录，日内只标当天交易。
        // 记录快照在 EDT 取好，后台线程只做匹配计算，避免与交易记录增删并发。
        val st = StockliteState.getInstance()
        val tradesSnapshot: List<TradeMarkerUtil.TradeLite> =
            if (!st.showTradeMarkers) emptyList()
            else st.tradeRecords
                .filter { it.symbol == sym && (it.tradeType == "BUY" || it.tradeType == "SELL") }
                .map { TradeMarkerUtil.TradeLite(it.tradeAt, it.tradeType, it.price, it.quantity) }

        ApplicationManager.getApplication().executeOnPooledThread {
            // 五日分时单独取数：5 日拼接、每日 prec，trade marker 仍需按交易日对齐
            if (period == PERIOD_FIVE_DAY) {
                val points = ChartDataService.getStockFiveDayIntraday(sym)
                // 只保留五日窗口内的交易，避免更早的交易被 match 的“顺延到下一根 bar”误标到首日
                val markerZone = if (fiveDayMarket == "US") ZoneId.of("America/New_York")
                                 else ZoneId.of("Asia/Shanghai")
                val firstDay = points.firstOrNull()?.let {
                    Instant.ofEpochSecond(it.time).atZone(markerZone).toLocalDate()
                }
                val inRange = if (firstDay == null) emptyList() else tradesSnapshot.filter {
                    Instant.ofEpochMilli(it.tradeAt).atZone(markerZone).toLocalDate() >= firstDay
                }
                val tradeMarkers = TradeMarkerUtil.match(inRange, points.map { it.time })
                SwingUtilities.invokeLater {
                    if (loadId != id) return@invokeLater
                    b.loadHtml(
                        if (points.isEmpty()) errorHtml()
                        else buildChartHtml(points, 0.0, 0.0, isIntraday = false, period = period,
                            market = fiveDayMarket,
                            marketZone = ChartDataService.marketZoneOf(fiveDayMarket),
                            tradeMarkers = tradeMarkers),
                        "http://stocklite.local/"
                    )
                }
                return@executeOnPooledThread
            }
            // 集合竞价窗口：新浪 1 分钟今日无数据，改画腾讯竞价快照曲线（9:15 起，约 3 秒/笔）
            if (period == PERIOD_INTRADAY && market == "CN" &&
                ChartDataService.stockSupportsLiveIntraday(sym) && MarketDataService.isInAStockAuction()) {
                val aq = runCatching {
                    MarketDataService.getAStockAuctionSnapshots(listOf(sym)).values.firstOrNull()
                }.getOrNull()
                if (aq != null && aq.price > 0 && aq.quoteTime > 0) {
                    SwingUtilities.invokeLater {
                        if (loadId != id || currentPeriod != PERIOD_INTRADAY || currentSymbol != sym) return@invokeLater
                        enterAuctionMode(id, aq)
                    }
                    return@executeOnPooledThread
                }
            }
            val points = when (period) {
                PERIOD_INTRADAY   -> fetchIntraday?.invoke() ?: emptyList()
                PERIOD_DAILY      -> ChartDataService.getHistoryKLine(sym, "daily",   2000)
                PERIOD_WEEKLY     -> ChartDataService.getHistoryKLine(sym, "weekly",  1000)
                PERIOD_MONTHLY    -> ChartDataService.getHistoryKLine(sym, "monthly", 300)
                PERIOD_QUARTERLY  -> ChartDataService.getHistoryKLine(sym, "quarterly", 80)
                PERIOD_YEARLY     -> ChartDataService.getHistoryKLine(sym, "yearly", 40)
                PERIOD_MIN30      -> ChartDataService.getHistoryKLine(sym, "m30", 1000)
                PERIOD_MIN60      -> ChartDataService.getHistoryKLine(sym, "m60", 800)
                PERIOD_MIN120     -> ChartDataService.getHistoryKLine(sym, "m120", 400)
                else              -> fetchIntraday?.invoke() ?: emptyList()
            }
            val usePrevClose = period == PERIOD_INTRADAY  // only intraday uses prevClose baseline
            // 领涨股等入口不直接提供昨收：用最新分时价与涨跌幅反推，保证昨收基准线可用
            val baseline = if (usePrevClose && market == "CN" && prevClose <= 0.0 &&
                changePercent != 0.0 && points.isNotEmpty()) {
                val derived = points.last().value / (1.0 + changePercent / 100.0)
                if (derived.isFinite() && derived > 0.0) derived else prevClose
            } else prevClose
            // 分钟K只覆盖最近一段，先剔除窗口前的交易，避免误标到第一根 bar（日/周/月等长周期保持原逻辑）
            val markerTrades = if (period in MINUTE_PERIODS && points.isNotEmpty()) {
                val shZone = ZoneId.of("Asia/Shanghai")
                val firstDay = Instant.ofEpochSecond(points.first().time).atZone(shZone).toLocalDate()
                tradesSnapshot.filter {
                    Instant.ofEpochMilli(it.tradeAt).atZone(shZone).toLocalDate() >= firstDay
                }
            } else tradesSnapshot
            // 日内：有成交时刻按时间定位，无时刻用价格反查曲线；K 线按交易日对齐
            val tradeMarkers =
                if (period == PERIOD_INTRADAY) TradeMarkerUtil.matchIntraday(tradesSnapshot, points.map { it.time to it.value })
                else TradeMarkerUtil.match(markerTrades, points.map { it.time })
            SwingUtilities.invokeLater {
                if (loadId != id) return@invokeLater
                b.loadHtml(
                    if (points.isEmpty()) errorHtml()
                    else buildChartHtml(points, if (usePrevClose) baseline else 0.0, changePercent, isIntraday = period == PERIOD_INTRADAY, period = period, market = market, marketZone = marketZone, tradeMarkers = tradeMarkers),
                    "http://stocklite.local/"
                )
                if (period == PERIOD_INTRADAY) {
                    intradayBase = points
                    intradayBaseAt = if (points.isNotEmpty()) System.currentTimeMillis() else 0L
                    if (points.isNotEmpty() && intradayBaseIsToday()) staleReloads = 0
                    // 空数据也启动：refreshLiveBar 会按 30 秒节奏重试，避免一次失败后永久停更
                    startLiveRefresh(id)
                }
            }
        }
    }

    private fun updatePeriodButtonTexts() {
        periodBtns[PERIOD_INTRADAY]?.text  = L10n.chartPeriodIntraday
        periodBtns[PERIOD_FIVE_DAY]?.text  = L10n.chartPeriodFiveDay
        periodBtns[PERIOD_DAILY]?.text     = L10n.chartPeriodDaily
        periodBtns[PERIOD_WEEKLY]?.text    = L10n.chartPeriodWeekly
        periodBtns[PERIOD_MONTHLY]?.text   = L10n.chartPeriodMonthly
        periodBtns[PERIOD_QUARTERLY]?.text = L10n.chartPeriodQuarterly
        periodBtns[PERIOD_YEARLY]?.text    = L10n.chartPeriodYearly
        minuteCombo.repaint()
    }

    private fun setPeriodBtnEnabled(period: String, enabled: Boolean, disabledTip: String) {
        val btn = periodBtns[period] ?: return
        btn.isEnabled = enabled
        btn.foreground = if (enabled) UiTheme.DIM_FG else UiTheme.FG_OFF
        btn.toolTipText = if (enabled) null else disabledTip
    }

    /** 新增周期控件只对股票展示；盈亏/指数/期货/基金/加密只保留原四个周期 */
    private fun updatePeriodControlsVisibility() {
        periodBtns[PERIOD_FIVE_DAY]?.isVisible  = stockChart
        periodBtns[PERIOD_QUARTERLY]?.isVisible = stockChart
        periodBtns[PERIOD_YEARLY]?.isVisible    = stockChart
        minuteCombo.isVisible = stockChart
        periodBar.revalidate()
        periodBar.repaint()
    }

    private fun highlightPeriodBtn(selected: String) {
        periodBtns.forEach { (key, btn) ->
            if (key == selected) {
                btn.foreground = UiTheme.TEXT_FG
                btn.font = btn.font.deriveFont(Font.BOLD, 11f)
            } else {
                // 禁用的按钮保持灰暗色，不恢复为普通灰色
                if (btn.isEnabled) btn.foreground = UiTheme.DIM_FG
                btn.font = btn.font.deriveFont(Font.PLAIN, 11f)
            }
        }
        // 分钟周期没有独立按钮，用下拉框同步；其它周期回到“分钟K”占位
        val minuteKey = selected.takeIf { it in MINUTE_PERIODS }
        val target = minuteItems.first { it.period == minuteKey }
        if (minuteCombo.selectedItem != target) {
            syncingPeriod = true
            try { minuteCombo.selectedItem = target } finally { syncingPeriod = false }
        }
    }

    /** 返回 null 表示 JCEF 不可用，此时已展示降级提示，调用方直接 return */
    private fun ensureChartBrowser(): CefChartBrowser? {
        chartBrowser?.let { return it }
        if (!CefChartBrowser.isSupported()) { showFallback(L10n.chartUnsupported); return null }
        val b = CefChartBrowser.create()
        if (b == null) { showFallback(L10n.chartUnsupported); return null }
        chartBrowser = b
        browserHolder.removeAll(); browserHolder.add(b.component, BorderLayout.CENTER); browserHolder.revalidate()
        return b
    }

    private fun showFallback(msg: String) {
        browserHolder.removeAll()
        browserHolder.add(JLabel(msg, SwingConstants.CENTER), BorderLayout.CENTER)
        browserHolder.revalidate()
    }

    /** 头部展示名：图表头部名称过隐秘模式（K线本体配色不动，同 mns 只混淆展示文本的取舍） */
    private fun headerName() = StealthName.display(currentName)

    /** 交易所时区短名：时间轴双时区对照时的第二时区标签 */
    private fun marketZoneLabel(market: String) = when (market) {
        "HK" -> "香港"; "US" -> "纽约"; "UK" -> "伦敦"; "DE" -> "法兰克福"
        "FR" -> "巴黎"; "EU" -> "欧洲中部"; "CH" -> "苏黎世"; "NL" -> "阿姆斯特丹"
        "SE" -> "斯德哥尔摩"; "ES" -> "马德里"; "BR" -> "圣保罗"; "JP" -> "东京"
        "KR" -> "首尔"; "TW" -> "台北"; "IN" -> "孟买"; "CA" -> "多伦多"
        "AR" -> "布宜诺斯艾利斯"; "SG" -> "新加坡"; "MY" -> "吉隆坡"; "ID" -> "雅加达"
        "TH" -> "曼谷"; "VN" -> "胡志明市"; "SA" -> "利雅得"; "IL" -> "特拉维夫"
        "ZA" -> "约翰内斯堡"; "EG" -> "开罗"
        else -> "当地"
    }

    private fun pctHexColor(pct: Double, scheme: String) = when {
        scheme == "NONE" || StealthName.active() -> "#888888"   // 隐秘模式抹平头部涨跌色
        pct >= 0 -> when (scheme) {
            "RED_DOWN" -> "#26a69a"
            "BLACK_UP" -> UiTheme.hex(QuoteRenderer.MONO_UP)
            "CUSTOM"   -> QuoteRenderer.customUpHex()
            else       -> "#ef5350"
        }
        else -> when (scheme) {
            "RED_DOWN" -> "#ef5350"
            "BLACK_UP" -> UiTheme.hex(QuoteRenderer.MONO_DOWN)
            "CUSTOM"   -> QuoteRenderer.customDownHex()
            else       -> "#26a69a"
        }
    }

    private fun loadingHtml(): String {
        val palette = UiTheme.chartPalette()
        return minPage("<div>${L10n.chartLoading}</div>", palette.fg, palette.bg)
    }

    private fun errorHtml(): String {
        val palette = UiTheme.chartPalette()
        return minPage("<div>${L10n.chartNoData}</div>", UiTheme.hex(UiTheme.ERROR_FG), palette.bg)
    }

    private fun minPage(body: String, color: String, bg: String) = """
        <!DOCTYPE html><html><head><meta charset="UTF-8">
        <style>body{margin:0;display:flex;align-items:center;justify-content:center;
        height:100vh;background:$bg;color:$color;font:13px sans-serif;}</style>
        </head><body>$body</body></html>""".trimIndent()

    private fun buildChartHtml(
        points: List<ChartDataService.ChartPoint>,
        prevClose: Double,
        changePercent: Double,
        isIntraday: Boolean,
        period: String = PERIOD_INTRADAY,
        market: String = "",
        marketZone: String = "",
        tradeMarkers: List<TradeMarkerUtil.Marker> = emptyList()
    ): String {
        val scheme = StockliteState.getInstance().colorScheme
        val tpal = UiTheme.chartPalette()

        data class Pal(
            val upL: String, val upF1: String, val upF2: String,
            val dnL: String, val dnF1: String, val dnF2: String
        )
        val pal = when (scheme) {
            "RED_DOWN" -> Pal("#26a69a","rgba(38,166,154,.30)","rgba(38,166,154,.05)",
                              "#ef5350","rgba(239,83,80,.05)","rgba(239,83,80,.30)")
            "BLACK_UP" -> Pal(tpal.monoUp, QuoteRenderer.rgba(tpal.monoUp, 0.30), QuoteRenderer.rgba(tpal.monoUp, 0.05),
                              tpal.monoDown, QuoteRenderer.rgba(tpal.monoDown, 0.05), QuoteRenderer.rgba(tpal.monoDown, 0.30))
            "NONE"     -> Pal("#4e9af1","rgba(78,154,241,.30)","rgba(78,154,241,.05)",
                              "#4e9af1","rgba(78,154,241,.05)","rgba(78,154,241,.30)")
            "CUSTOM"   -> {
                val u = QuoteRenderer.customUpHex()
                val d = QuoteRenderer.customDownHex()
                Pal(u, QuoteRenderer.rgba(u, 0.30), QuoteRenderer.rgba(u, 0.05),
                    d, QuoteRenderer.rgba(d, 0.05), QuoteRenderer.rgba(d, 0.30))
            }
            else       -> Pal("#ef5350","rgba(239,83,80,.30)","rgba(239,83,80,.05)",
                              "#26a69a","rgba(38,166,154,.05)","rgba(38,166,154,.30)")
        }

        val isFiveDay = period == PERIOD_FIVE_DAY
        val isMinute  = period in MINUTE_PERIODS
        val hasPrev = isIntraday && prevClose > 0.0
        val prevJs  = "%.6f".format(prevClose)
        // A 股/港股日内：同花顺式固定交易日轴（9:30 开盘，午休压缩；A 股 15:00 收盘，港股 16:00 + 收盘竞价）
        val fixedAxis = isIntraday && (market == "CN" || market == "HK") && points.isNotEmpty()
        val isHkAxis = market == "HK"
        val axisMornEnd = if (isHkAxis) 150 else 120       // 上午收盘相对 9:30 的分钟偏移
        val axisLunch   = if (isHkAxis) 60 else 90
        val axisPmStart = 210                              // 13:00
        val axisRawEnd  = if (isHkAxis) 400 else 330       // 港股含 16:08 收盘竞价
        val axisLunchLbl = if (isHkAxis) "12:00/13:00" else "11:30/13:00"
        // 非固定轴日内/五日：坐标用真实时间戳，主显示北京时间、对照显示交易所当地时间。
        // 时区走 IANA，夏令时由 Intl 自动切换（美股 22:30/09:30 冬夏一致，英欧市场会随 DST 变动）
        val chartZone = marketZone.ifEmpty { ChartDataService.marketZoneOf(market) }
        val mktTz = if ((isIntraday || isFiveDay || isMinute) &&
            chartZone.isNotEmpty() && !fixedAxis) chartZone else ""
        val dualTz = mktTz.isNotEmpty() && mktTz != "Asia/Shanghai"
        val mktLbl = if (dualTz) marketZoneLabel(market) else ""
        val sessionStart = if (fixedAxis) {
            val axisZone = ZoneId.of(if (isHkAxis) "Asia/Hong_Kong" else "Asia/Shanghai")
            Instant.ofEpochSecond(points.first().time).atZone(axisZone)
                .toLocalDate().atTime(9, 30).atZone(axisZone).toEpochSecond()
        } else 0L
        // 虚拟轴基准对齐整点，让库的自动刻度落在整 30/60 分钟
        val sessionBase = if (fixedAxis) sessionStart - sessionStart % 3600 else 0L
        // 蜡烛图仅用于日/周/月K线；日内走势保持折线/面积图。
        // 且只有当绝大多数数据点都带真实开高低收时才画蜡烛图，否则保留折线/面积图（不伪造K线）
        val ohlcCount = points.count { it.hasOhlc }
        val hasOhlc = !isIntraday && !isFiveDay && points.isNotEmpty() && ohlcCount >= points.size * 0.8
        // 成交量：CN/HK 用新浪/腾讯数据（可靠）；KR/TW/IN Yahoo 返回的是合约数或未知单位，屏蔽。
        val isCnHk = market.isEmpty() || market == "CN" || market == "HK"
        val suppressVol = market in setOf("KR", "TW", "IN")
        val hasVol = StockliteState.getInstance().enableChartVolume && !suppressVol && points.any { it.hasVolume }
        // 日内均价线（VWAP）：日内与五日分时、设置开启、且源提供均价（或可由量近似）时绘制
        val hasAvg = (isIntraday || isFiveDay) &&
            StockliteState.getInstance().enableChartIntradayAvg && points.any { it.hasAvg }
        fun num(d: Double) = if (d.isFinite()) "%.6f".format(d) else "null"
        val rawJs = points.joinToString(",") {
            """{"time":${it.time},"price":${it.value},"open":${num(it.open)},"high":${num(it.high)},"low":${num(it.low)},"vol":${num(it.volume)},"avg":${num(it.avg)},"prec":${num(it.prec)}}"""
        }
        val prevCloseLabel = L10n.chartPrevClose.replace("'", "\\'")
        val lblOpen  = L10n.chartOpen.replace("'", "\\'")
        val lblHigh  = L10n.chartHigh.replace("'", "\\'")
        val lblLow   = L10n.chartLow.replace("'", "\\'")
        val lblClose = L10n.chartClose.replace("'", "\\'")
        val lblVol   = L10n.chartVol.replace("'", "\\'")
        val lblAvg   = L10n.chartAvg.replace("'", "\\'")
        // 日内百分比图的零轴线（0% 基准），可在设置中关闭；只画线，右侧刻度已能读出数值
        val zeroLineJs = if (StockliteState.getInstance().enableChartZeroLine)
            "series.createPriceLine({price:0,color:'${tpal.priceLine}',lineWidth:1,lineStyle:LightweightCharts.LineStyle.Solid});"
        else ""
        val timeVisible = if (isIntraday || isFiveDay || isMinute) "true" else "false"
        // 日内/五日：库默认柱间距下限 0.5px，24h 的 1441 个分钟点需 ≥720px 才能画满，
        // 窄面板下 fitContent 会被夹住只剩尾部一段；固定左右边缘后下限放宽为“宽度/点数”，
        // 一次视野即可展示全部数据（滚轮缩放/拖动仍可用）
        val fitAllEdges = isIntraday || isFiveDay

        // ── 买卖点标记（B/S）：字母标签 + 竖直短线指向 K 线（同主流软件），+ 悬浮明细 ──
        val BUY_COL  = "#ff5b5b"   // 买入：红色标签，置于柱下方
        val SELL_COL = "#3fa7ff"   // 卖出：蓝色标签，置于柱上方
        fun jsEsc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        val lblBuy  = L10n.tradeTypeBuy
        val lblSell = L10n.tradeTypeSell
        val markersJs = tradeMarkers.joinToString(",") { m ->
            val text = (if (m.type == "BUY") "B" else "S") + if (m.trades.size > 1) "×${m.trades.size}" else ""
            """{time:${m.time},type:'${m.type}',text:'$text'}"""
        }
        val tradeTipsJs = tradeMarkers.joinToString(",") { m ->
            val buy = m.type == "BUY"
            val col = if (buy) BUY_COL else SELL_COL
            val tip = m.trades.joinToString("&nbsp;&nbsp;") { t ->
                val priceTxt = if (t.price > 0) Fmt.price(t.price) else "--"
                "${if (buy) lblBuy else lblSell} ${Fmt.qty(t.quantity)} @ $priceTxt"
            }
            val span = "<span style=\"color:$col\">$tip</span>"
            "${m.time}:\"${jsEsc(span)}\""
        }

        // 初始可见 K 线根数（滚动查看历史；日K显示半年，周K显示2年，月K显示5年）
        val initBars = when (period) {
            PERIOD_DAILY     -> 120
            PERIOD_WEEKLY    -> 104
            PERIOD_MONTHLY   -> 60
            PERIOD_QUARTERLY -> 40
            PERIOD_MIN30     -> 160
            PERIOD_MIN60     -> 120
            PERIOD_MIN120    -> 80
            else             -> 0   // 日内/五日/年K：fitContent
        }

        return """<!DOCTYPE html><html><head><meta charset="UTF-8">
<style>
*{margin:0;padding:0;box-sizing:border-box;}
html,body{height:100%;}
body{background:${tpal.bg};overflow:hidden;display:flex;flex-direction:column;}
#infobar{height:22px;flex-shrink:0;padding:0 8px;
  font:11px/22px system-ui,sans-serif;white-space:nowrap;overflow:hidden;
  color:${tpal.dim};border-bottom:1px solid ${tpal.grid};}
#chart{width:100%;flex:1;min-height:0;position:relative;}
.hl-lbl{position:absolute;font:10px/1.4 system-ui,sans-serif;white-space:nowrap;
  padding:1px 4px;border-radius:2px;pointer-events:none;z-index:5;display:none;}
.tm-lbl{position:absolute;font:bold 10px/14px system-ui,sans-serif;white-space:nowrap;
  padding:0 3px;border-radius:2px;pointer-events:none;z-index:6;display:none;color:#fff;}
.tm-line{position:absolute;width:1px;pointer-events:none;z-index:6;display:none;}
.day-line{position:absolute;top:0;bottom:0;width:1px;background:${tpal.dayLine};pointer-events:none;z-index:4;display:none;}
.day-lbl{position:absolute;top:2px;font:10px/1.2 system-ui,sans-serif;color:${tpal.dim};
  background:${tpal.dayLblBg};padding:0 3px;border-radius:2px;pointer-events:none;z-index:4;display:none;}
</style>
</head><body>
<div id="infobar"></div><div id="chart"><div id="hi" class="hl-lbl"></div><div id="lo" class="hl-lbl"></div></div>
<script src="https://unpkg.com/lightweight-charts@4.2.0/dist/lightweight-charts.standalone.production.js"></script>
<script>
(function(){
  var PREV=$prevJs, HAS=${if (hasPrev) "true" else "false"}, HAS_OHLC=${if (hasOhlc) "true" else "false"};
  var HAS_VOL=${if (hasVol) "true" else "false"};
  var IS_CN=${if (isCnHk) "true" else "false"};
  var ISINTRADAY=${if (isIntraday) "true" else "false"};
  var IS5D=${if (isFiveDay) "true" else "false"};
  var ISMINUTE=${if (isMinute) "true" else "false"};
  var UP='${pal.upL}', DN='${pal.dnL}';
  var C_FG='${tpal.fg}', C_DIM='${tpal.dim}', C_HLBG='${tpal.hlLblBg}';
  var raw=[$rawJs];
  var MARKERS=[$markersJs];
  var TM_BUY='$BUY_COL', TM_SELL='$SELL_COL';
  var TRADE_TIPS={$tradeTipsJs};
  // ── A 股/港股日内：压缩午休的固定交易日轴 ──
  var COMPRESS=${if (fixedAxis) "true" else "false"};
  // ── 非 A 股日内/五日：坐标用真实时间戳；主显示北京时间，跨时区时对照交易所当地时间 ──
  var MKT_TZ='$mktTz';
  var TZ_ON=MKT_TZ!=='';
  // 以北京 UTC+8 为基准，仅当交易所偏移不同才做双时区（香港/台北/新加坡等同偏移不重复显示）
  var DUAL=TZ_ON&&raw.length>0&&tzOff(MKT_TZ,raw[0].time*1000)!==480;
  var MKT_LBL='${mktLbl.replace("\\", "\\\\").replace("'", "\\'")}';
  var SHF=TZ_ON?new Intl.DateTimeFormat('en-GB',{timeZone:'Asia/Shanghai',hour:'2-digit',minute:'2-digit',hour12:false}):null;
  var SHDF=TZ_ON?new Intl.DateTimeFormat('en-CA',{timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit'}):null;
  var MKTF=DUAL?new Intl.DateTimeFormat('en-GB',{timeZone:MKT_TZ,hour:'2-digit',minute:'2-digit',hour12:false}):null;
  var MKTDF=TZ_ON?new Intl.DateTimeFormat('en-CA',{timeZone:MKT_TZ,year:'numeric',month:'2-digit',day:'2-digit'}):null;
  function tzParts(fmt,t){
    var p=fmt.formatToParts(new Date(t*1000)), o={};
    p.forEach(function(x){o[x.type]=x.value;});
    return o;
  }
  function tzOff(tz,ms){
    var p=new Intl.DateTimeFormat('en-US',{timeZone:tz,hourCycle:'h23',year:'numeric',month:'2-digit',
      day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit'}).formatToParts(new Date(ms));
    var o={};p.forEach(function(x){o[x.type]=x.value;});
    return Math.round((Date.UTC(+o.year,+o.month-1,+o.day,+o.hour,+o.minute,+o.second)-ms)/60000);
  }
  function shTime(t){return SHF.format(new Date(t*1000));}
  function mktTime(t){return DUAL?MKTF.format(new Date(t*1000)):shTime(t);}
  function mktDate(t){return tzParts(MKTDF,t);}
  function mktDateStr(t){var o=mktDate(t);return o.year+'/'+o.month+'/'+o.day;}
  function mktDateShort(t){var o=mktDate(t);return o.month+'-'+o.day;}
  function shDateStr(t){var o=tzParts(SHDF,t);return o.year+'/'+o.month+'/'+o.day;}
  function shDateShort(t){var o=tzParts(SHDF,t);return o.month+'-'+o.day;}
  function tzTick(t){return DUAL?(shTime(t)+'/'+mktTime(t)):shTime(t);}
  var TZ_LEGEND=DUAL?'<span style="color:'+C_DIM+'">时间对照：北京 / '+MKT_LBL+'</span>':'';
  var S0=$sessionStart, SB=$sessionBase, MORN_END=$axisMornEnd, LUNCH=$axisLunch,
      PM_START=$axisPmStart, RAW_END=$axisRawEnd,
      SESSION_END=${axisRawEnd - axisLunch + 1}, LUNCH_LBL='$axisLunchLbl';
  function synth(t){
    if(!COMPRESS) return t;
    var off=Math.round((t-S0)/60);
    return SB+(off<=MORN_END?off:off-LUNCH+1)*60;
  }
  function synthOff(t){return Math.round((t-SB)/60);}
  function realMins(off){return off<=MORN_END?(9*60+30+off):(13*60+(off-MORN_END-1));}
  function clockOf(t){
    var m=realMins(synthOff(t));
    return String(Math.floor(m/60)).padStart(2,'0')+':'+String(m%60).padStart(2,'0');
  }
  function sessionLabel(t){
    var off=synthOff(t);
    if(off===MORN_END) return LUNCH_LBL;
    var m=Math.round(realMins(off)/5)*5;
    return String(Math.floor(m/60)).padStart(2,'0')+':'+String(m%60).padStart(2,'0');
  }
  if(COMPRESS){
    // 只保留真实交易分钟（剔除集合竞价与午休时段）；虚拟轴上不出现重复时间点
    raw=raw.filter(function(d){var o=Math.round((d.time-S0)/60);return o>=0&&(o<=MORN_END||(o>=PM_START&&o<=RAW_END));});
    raw.forEach(function(d){d.time=synth(d.time);});
    MARKERS.forEach(function(m){m.time=synth(m.time);});
    var tt={};Object.keys(TRADE_TIPS).forEach(function(k){tt[synth(Number(k))]=TRADE_TIPS[k];});
    TRADE_TIPS=tt;
  }
  // 盘中把轴补到 15:00（whitespace），右侧留白，走势随时间向右生长
  function tailWhitespace(){
    var out=[];
    if(!COMPRESS) return out;
    var from=raw.length?(synthOff(raw[raw.length-1].time)+1):0;
    for(var o=from;o<=SESSION_END;o++) out.push({time:SB+o*60});
    return out;
  }
  var barByTime={};raw.forEach(function(d){barByTime[d.time]=d;});
  var priceMap={};raw.forEach(function(d){priceMap[d.time]=d.price;});
  var volMap={};raw.forEach(function(d){if(d.vol!=null&&d.vol>0) volMap[d.time]=d.vol;});
  // 各系列数据统一由 raw 重建：初始 setData 与盘中实时刷新共用同一套逻辑
  function mainData(){
    var data;
    if(HAS) data=raw.map(function(d){return{time:d.time,value:(d.price-PREV)/PREV*100};});
    else    data=raw.map(function(d){return{time:d.time,value:d.price};});
    if(COMPRESS) data=data.concat(tailWhitespace());
    return data;
  }
  function avgData(){
    return raw.filter(function(d){return d.avg!=null;}).map(function(d){
      return {time:d.time,value:HAS?((d.avg-PREV)/PREV*100):d.avg};
    });
  }
  function volData(){
    return raw.map(function(d,i){
      var v=(d.vol!=null&&d.vol>0)?d.vol:0;
      var col;
      if(HAS_OHLC){
        var o=d.open!=null?d.open:d.price;
        col=d.price>=o?'#ef5350':'#26a69a';
      } else if(IS5D){
        col=(d.prec!=null&&d.prec>0)?(d.price>=d.prec?UP:DN)
          :((i>0&&d.price<raw[i-1].price)?DN:UP);
      } else if(HAS){
        col=d.price>=PREV?UP:DN;
      } else {
        col=(i>0&&d.price<raw[i-1].price)?DN:UP;
      }
      return {time:d.time,value:v,color:col};
    });
  }
  // 每根K线相对上一根收盘价的涨跌幅，用于蜡烛图悬浮提示
  var pctMap={};
  for(var pi=1;pi<raw.length;pi++){
    var prevC=raw[pi-1].price;
    if(prevC>0) pctMap[raw[pi].time]=(raw[pi].price-prevC)/prevC*100;
  }

  // 五日分时：按自然日切分，记录起止时间与每日昨收，用于日期标签/分隔线/昨收虚线
  var DAYS=[];
  if(IS5D&&raw.length){
    var cur=null;
    for(var di=0;di<raw.length;di++){
      var d5=raw[di];
      var d5key,d5label;
      if(TZ_ON){
        // 跨时区市场的收盘段会落到北京次日，必须按交易所日期分组
        var u5=mktDate(d5.time);
        d5key=u5.year+'-'+u5.month+'-'+u5.day;
        d5label=u5.month+'-'+u5.day;
      }else{
        var d5t=new Date(d5.time*1000);
        d5key=d5t.getFullYear()+'-'+(d5t.getMonth()+1)+'-'+d5t.getDate();
        d5label=String(d5t.getMonth()+1).padStart(2,'0')+'-'+String(d5t.getDate()).padStart(2,'0');
      }
      if(!cur||cur.key!==d5key){
        cur={key:d5key,label:d5label,
             startTime:d5.time,endTime:d5.time,firstIndex:di,lastIndex:di,
             prec:(d5.prec!=null?d5.prec:null)};
        DAYS.push(cur);
      }else{
        cur.endTime=d5.time;cur.lastIndex=di;
        if(cur.prec==null&&d5.prec!=null) cur.prec=d5.prec;
      }
    }
  }

  var el=document.getElementById('chart'), tip=document.getElementById('infobar');
  tip.innerHTML=TZ_LEGEND;
  var chart=LightweightCharts.createChart(el,{
    width:el.clientWidth, height:el.clientHeight,
    layout:{background:{color:'${tpal.bg}'},textColor:'${tpal.fg}'},
    grid:{vertLines:{color:'${tpal.grid}'},horzLines:{color:'${tpal.grid}'}},
    crosshair:{mode:LightweightCharts.CrosshairMode.Normal},
    timeScale:{timeVisible:$timeVisible,secondsVisible:false,borderColor:'${tpal.border}'${if (fitAllEdges) ",fixLeftEdge:true,fixRightEdge:true" else ""},
      tickMarkFormatter:function(t,type){
        if(COMPRESS) return sessionLabel(t);
        var TM=LightweightCharts.TickMarkType;
        var d=new Date(t*1000);
        if(TZ_ON){
          // 分钟K（仅 A 股）跨日时仍保留年/月/日刻度；分钟刻度统一走北京时间
          if(ISMINUTE){
            var u=tzParts(SHDF,t);
            if(type===TM.Year) return u.year+'年';
            if(type===TM.Month) return Number(u.month)+'月';
            if(type===TM.DayOfMonth) return Number(u.month)+'月'+Number(u.day)+'日';
          }
          return tzTick(t);
        }
        if(IS5D) return String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
        if(type===TM.Year) return d.getFullYear()+'年';
        if(type===TM.Month) return (d.getMonth()+1)+'月';
        if(type===TM.DayOfMonth) return (d.getMonth()+1)+'月'+d.getDate()+'日';
        return String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
      }},
    rightPriceScale:{borderColor:'${tpal.border}',
      scaleMargins:HAS_VOL?{top:0.08,bottom:0.28}:{top:0.08,bottom:0.08}},
    localization:{
      priceFormatter:(HAS&&!HAS_OHLC)
        ?function(p){return(p>=0?'+':'')+p.toFixed(2)+'%';}
        :function(p){return p.toFixed(3);},
      timeFormatter:function(t){
        if(COMPRESS) return clockOf(t);
        if(TZ_ON){
          if(IS5D) return DUAL
            ?(shDateShort(t)+' '+shTime(t)+'('+mktDateShort(t)+' '+mktTime(t)+')')
            :(mktDateStr(t)+' '+mktTime(t));
          return DUAL?(shTime(t)+'('+mktTime(t)+')'):shTime(t);
        }
        var d=new Date(t*1000);
        if(ISINTRADAY||IS5D||ISMINUTE) return d.getFullYear()+'/'+(d.getMonth()+1)+'/'+d.getDate()
          +' '+String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
        return d.getFullYear()+'/'+(d.getMonth()+1)+'/'+d.getDate();
      }},
  });

  var series;
  if(HAS_OHLC){
    // 真实K线：蜡烛图，绝对价格坐标（不做涨跌幅换算，避免失真）
    // K线固定“涨红跌绿”，不随涨跌颜色方案切换（该方案仅影响普通折线/面积图）
    var CU='#ef5350', CD='#26a69a';
    series=chart.addCandlestickSeries({
      upColor:CU, downColor:CD, borderUpColor:CU, borderDownColor:CD,
      wickUpColor:CU, wickDownColor:CD, priceLineVisible:false, lastValueVisible:true,
    });
    series.setData(raw.map(function(d,i){
      var o=d.open!=null?d.open:d.price, h=d.high!=null?d.high:d.price, l=d.low!=null?d.low:d.price;
      var c=d.price, bc;
      if(c>o) bc=CU; else if(c<o) bc=CD;
      else{ var pct=i>0?(c-raw[i-1].price)/raw[i-1].price:0; bc=pct>=0?CU:CD; }
      return{time:d.time,open:o,high:Math.max(h,o,c),low:Math.min(l,o,c),close:c,
             color:bc,borderColor:bc,wickColor:bc};
    }));
    if(HAS){
      series.createPriceLine({price:PREV,color:'${tpal.priceLine}',lineWidth:1,
        lineStyle:LightweightCharts.LineStyle.Dashed,axisLabelVisible:true,title:'$prevCloseLabel'});
    }
    // 均线 MA5 / MA10 / MA20（由设置控制）
    var MA_DEFS=${if (StockliteState.getInstance().enableChartMA) "[{n:5,color:'${tpal.maShort}'},{n:10,color:'#2196f3'},{n:20,color:'#e040fb'}]" else "[]"};
    var maSeries=MA_DEFS.map(function(def){
      var s=chart.addLineSeries({color:def.color,lineWidth:1,priceLineVisible:false,lastValueVisible:false,crosshairMarkerVisible:false});
      var maData=[];
      for(var mi=def.n-1;mi<raw.length;mi++){
        var sum=0;
        for(var mj=mi-def.n+1;mj<=mi;mj++) sum+=raw[mj].price;
        maData.push({time:raw[mi].time,value:sum/def.n});
      }
      s.setData(maData);
      return{s:s,n:def.n,color:def.color,data:maData};
    });
  } else if(HAS){
    series=chart.addBaselineSeries({
      baseValue:{type:'price',price:0},
      topLineColor:UP, topFillColor1:'${pal.upF1}', topFillColor2:'${pal.upF2}',
      bottomLineColor:DN, bottomFillColor1:'${pal.dnF1}', bottomFillColor2:'${pal.dnF2}',
      lineWidth:2, priceLineVisible:false, lastValueVisible:true,
    });
    $zeroLineJs
    series.setData(mainData());
  } else {
    // 五日分时用中性蓝，避免整条五日曲线被单日涨跌色误导
    var lineCol=IS5D?'#4e9af1':UP;
    var topCol=IS5D?'rgba(78,154,241,.18)':'${pal.upF1}';
    var botCol=IS5D?'rgba(78,154,241,.02)':'${pal.upF2}';
    series=chart.addAreaSeries({lineColor:lineCol,topColor:topCol,bottomColor:botCol,
      lineWidth:2,priceLineVisible:false,lastValueVisible:true});
    series.setData(mainData());
  }

  // 五日分时：每日昨收虚线（画在主图之后，避免被面积填充遮住）
  if(IS5D){
    DAYS.forEach(function(day){
      if(day.prec!=null&&day.prec>0&&day.startTime!==day.endTime){
        var ps=chart.addLineSeries({color:'${tpal.priceLine}',lineWidth:1,
          lineStyle:LightweightCharts.LineStyle.Dashed,priceLineVisible:false,
          lastValueVisible:false,crosshairMarkerVisible:false});
        ps.setData([{time:day.startTime,value:day.prec},{time:day.endTime,value:day.prec}]);
      }
    });
  }

  // ── 日内均价线（VWAP）：与主图共用坐标（有昨收时为相对昨收的百分比）──
  var HAS_AVG=${if (hasAvg) "true" else "false"};
  var AVG_COL='${tpal.avgLine}';
  var avgMap={};
  if(HAS_AVG){
    if(IS5D){
      // 五日分时：每日单独一条均价线，避免跨日把两天的 VWAP 连成一条斜线
      DAYS.forEach(function(day){
        var arr=[];
        for(var ai=day.firstIndex;ai<=day.lastIndex;ai++){
          var d=raw[ai];
          if(d.avg!=null){
            avgMap[d.time]=d.avg;
            arr.push({time:d.time,value:d.avg});
          }
        }
        if(arr.length){
          var s=chart.addLineSeries({color:AVG_COL,lineWidth:1,priceLineVisible:false,
            lastValueVisible:false,crosshairMarkerVisible:false});
          s.setData(arr);
        }
      });
    }else{
      var avgSeries=chart.addLineSeries({color:AVG_COL,lineWidth:1,priceLineVisible:false,
        lastValueVisible:false,crosshairMarkerVisible:false});
      raw.forEach(function(d){if(d.avg!=null) avgMap[d.time]=d.avg;});
      avgSeries.setData(avgData());
    }
  }

  // ── 成交量柱（底部叠加层，红绿与主图涨跌色一致）──
  var volSeries=null;
  function fmtVol(v){
    if(v==null||!isFinite(v)||v<=0) return '';
    if(IS_CN){
      if(v>=1e8) return (v/1e8).toFixed(2)+'亿';
      if(v>=1e4) return (v/1e4).toFixed(2)+'万';
      return Math.round(v).toString();
    }
    if(v>=1e9) return (v/1e9).toFixed(2)+'B';
    if(v>=1e6) return (v/1e6).toFixed(2)+'M';
    if(v>=1e3) return (v/1e3).toFixed(1)+'K';
    return Math.round(v).toString();
  }
  if(HAS_VOL){
    volSeries=chart.addHistogramSeries({
      priceFormat:{type:'volume'},
      priceScaleId:'',
      priceLineVisible:false,
      lastValueVisible:false,
    });
    volSeries.priceScale().applyOptions({
      scaleMargins:{top:0.74,bottom:0},
    });
    volSeries.setData(volData());
  }

  // ── 五日分时：每日分隔线与顶部日期标签 ──
  var dayLines=[], dayLabels=[];
  if(IS5D){
    DAYS.forEach(function(day){
      var ln=document.createElement('div'); ln.className='day-line';
      var lb=document.createElement('div'); lb.className='day-lbl'; lb.textContent=day.label;
      el.appendChild(ln); el.appendChild(lb);
      dayLines.push(ln); dayLabels.push(lb);
    });
  }
  function updateDayDecor(){
    if(!IS5D) return;
    var priceAxisW=62;
    for(var i=0;i<DAYS.length;i++){
      var day=DAYS[i], line=dayLines[i], label=dayLabels[i];
      var x=chart.timeScale().timeToCoordinate(day.startTime);
      if(x==null||x<0||x>el.clientWidth-priceAxisW){
        line.style.display='none'; label.style.display='none'; continue;
      }
      if(i>0){ line.style.display='block'; line.style.left=Math.round(x)+'px'; }
      else line.style.display='none';
      var nextX=(i+1<DAYS.length)?chart.timeScale().timeToCoordinate(DAYS[i+1].startTime):null;
      var right=(nextX==null||nextX>el.clientWidth-priceAxisW)?(el.clientWidth-priceAxisW):nextX;
      label.style.display='block';
      var lw=label.offsetWidth||34;
      var cx=(x+right)/2-lw/2;
      if(cx<2||cx+lw>el.clientWidth-priceAxisW-2){
        label.style.display='none';
      }else{
        label.style.left=Math.round(cx)+'px';
      }
    }
  }

  // 初始视野：日/周/月K 默认显示最近 N 根，日内/五日/年K 自适应全量。
  // 用户手动缩放/平移后不再自动复位；双击恢复初始视野并重新启用自动适配。
  var userTouched=false;
  ['wheel','mousedown','touchstart'].forEach(function(ev){
    el.addEventListener(ev,function(){userTouched=true;},{passive:true});
  });
  function resetView(){
    var INIT_BARS=$initBars;
    if(INIT_BARS>0&&raw.length>INIT_BARS){
      chart.timeScale().setVisibleRange({
        from:raw[raw.length-INIT_BARS].time,
        to:raw[raw.length-1].time
      });
    } else if(el.clientWidth>0){
      // 布局过渡期宽度可能为 0：跳过，等 ResizeObserver 拿到真实宽度后补做
      chart.timeScale().fitContent();
    }
  }
  resetView();
  // 双击图表复原：缩放/平移后回到初始视野，自适应当前窗口宽度
  el.addEventListener('dblclick',function(){userTouched=false;resetView();});

  chart.timeScale().subscribeVisibleLogicalRangeChange(updateDayDecor);
  updateDayDecor();

  chart.subscribeCrosshairMove(function(p){
    if(!p.point||!p.time){tip.innerHTML=TZ_LEGEND;return;}
    var sd=p.seriesData&&p.seriesData.get(series);
    if(!sd){tip.innerHTML=TZ_LEGEND;return;}
    var dt=new Date(p.time*1000);
    var hm=TZ_ON?tzTick(p.time):(String(dt.getHours()).padStart(2,'0')+':'+String(dt.getMinutes()).padStart(2,'0'));
    var dateFull,dateShort;
    if(TZ_ON){
      var u2=mktDate(p.time);
      dateFull=u2.year+'-'+u2.month+'-'+u2.day;
      dateShort=u2.month+'-'+u2.day;
    }else{
      dateFull=dt.getFullYear()+'-'+String(dt.getMonth()+1).padStart(2,'0')+'-'+String(dt.getDate()).padStart(2,'0');
      dateShort=String(dt.getMonth()+1).padStart(2,'0')+'-'+String(dt.getDate()).padStart(2,'0');
    }
    var ts=COMPRESS
      ?clockOf(p.time)
      :(ISINTRADAY
        ?(DUAL?('北京 '+shTime(p.time)+' · '+MKT_LBL+' '+mktTime(p.time)):hm)
        :(IS5D
          ?(DUAL
             ?('北京 '+shDateShort(p.time)+' '+shTime(p.time)+' · '+MKT_LBL+' '+mktDateShort(p.time)+' '+mktTime(p.time))
             :(dateShort+' '+hm))
          :(ISMINUTE?(dateFull+' '+hm):dateFull)));
    if(HAS_OHLC){
      var pct=pctMap[p.time];
      var col=sd.close>sd.open?CU:(sd.close<sd.open?CD:(pct!=null&&pct<0?CD:CU));
      var pctTxt=(pct!=null)?('&nbsp;&nbsp;'+(pct>=0?'+':'')+pct.toFixed(2)+'%'):'';
      var maTxt='';
      if(typeof maSeries!=='undefined'){
        maSeries.forEach(function(ma){
          var idx=-1;
          for(var mi=0;mi<ma.data.length;mi++){if(ma.data[mi].time===p.time){idx=mi;break;}}
          if(idx>=0) maTxt+='&nbsp;&nbsp;<span style="color:'+ma.color+'">MA'+ma.n+' '+ma.data[idx].value.toFixed(3)+'</span>';
        });
      }
      tip.innerHTML='<span style="color:'+C_DIM+'">'+ts+'</span>'
        +'&nbsp;&nbsp;<b style="color:'+col+'">'+pctTxt.trim()+'</b>'
        +'&nbsp;&nbsp;<span style="color:'+C_FG+'">$lblOpen <b style="color:'+col+'">'+sd.open.toFixed(3)+'</b>'
        +'&nbsp;$lblHigh <b style="color:'+col+'">'+sd.high.toFixed(3)+'</b>'
        +'&nbsp;$lblLow <b style="color:'+col+'">'+sd.low.toFixed(3)+'</b>'
        +'&nbsp;$lblClose <b style="color:'+col+'">'+sd.close.toFixed(3)+'</b></span>'
        +maTxt
        +(HAS_VOL&&volMap[p.time]?'&nbsp;&nbsp;<span style="color:'+C_DIM+'">$lblVol <b style="color:'+col+'">'+fmtVol(volMap[p.time])+'</b></span>':'')
        +(TRADE_TIPS[p.time]?'&nbsp;&nbsp;'+TRADE_TIPS[p.time]:'');
      return;
    }
    var val=sd.value!==undefined?sd.value:(sd.lowerValue!==undefined?sd.lowerValue:null);
    if(val===null){tip.innerHTML='';return;}
    var price=priceMap[p.time];
    var pct=pctMap[p.time];
    var bar=barByTime[p.time];
    // 五日：按当日昨收算涨跌幅；日内 baseline：val 已是相对昨收的涨跌幅；
    // 加密日内无昨收：以 24h 窗口首点为基准算累计涨跌（与标题/行情表 24h 同口径）；其他折线图：逐 bar
    var chgPct=IS5D
      ?((bar&&bar.prec!=null&&bar.prec>0&&price!=null)?((price-bar.prec)/bar.prec*100):null)
      :(HAS?val
        :((ISINTRADAY&&price!=null&&raw.length>0&&raw[0].price>0)
          ?((price-raw[0].price)/raw[0].price*100)
          :pct));
    var col=chgPct!=null?(chgPct>=0?UP:DN):C_FG;
    var sign=chgPct!=null&&chgPct>=0?'+':'';
    var priceTxt=price!=null?((HAS_OHLC||HAS||IS5D)?price.toFixed(3):(ISINTRADAY?price.toFixed(2):((price>=0?'+':'')+price.toFixed(2)))):null;
    var avgTxt=avgMap[p.time]!=null?'&nbsp;&nbsp;<span style="color:'+AVG_COL+'">$lblAvg <b>'+avgMap[p.time].toFixed(3)+'</b></span>':'';
    tip.innerHTML='<span style="color:'+C_DIM+'">'+ts+'</span>'
      +(chgPct!=null?'&nbsp;&nbsp;<b style="color:'+col+'">'+sign+chgPct.toFixed(2)+'%</b>':'')
      +(priceTxt!=null?'&nbsp;&nbsp;<b style="color:'+col+'">'+priceTxt+'</b>':'')
      +avgTxt
      +(HAS_VOL&&volMap[p.time]?'&nbsp;&nbsp;<span style="color:'+C_DIM+'">$lblVol <b style="color:'+col+'">'+fmtVol(volMap[p.time])+'</b></span>':'')
      +(TRADE_TIPS[p.time]?'&nbsp;&nbsp;'+TRADE_TIPS[p.time]:'');
  });

  // ── 可见区间最高/最低价标注 ──────────────────────────────────────────
  var hiEl=document.getElementById('hi'), loEl=document.getElementById('lo');

  function updateHiLo(){
    var lr=chart.timeScale().getVisibleLogicalRange();
    if(!lr) return;
    var from=Math.max(0,Math.floor(lr.from)), to=Math.min(raw.length-1,Math.ceil(lr.to));
    var hiVal=-Infinity, loVal=Infinity, hiTime=0, loTime=0;
    for(var i=from;i<=to;i++){
      var d=raw[i];
      var h=d.high!=null?d.high:d.price, l=d.low!=null?d.low:d.price;
      if(HAS_OHLC){ if(h>hiVal){hiVal=h;hiTime=d.time;} if(l<loVal){loVal=l;loTime=d.time;} }
      else{ if(d.price>hiVal){hiVal=d.price;hiTime=d.time;} if(d.price<loVal){loVal=d.price;loTime=d.time;} }
    }
    if(!isFinite(hiVal)||!isFinite(loVal)||hiVal===loVal){hiEl.style.display='none';loEl.style.display='none';return;}

    function place(labelEl, val, time, isHi){
      // baseline series 用百分比坐标，area/candle 用绝对价格坐标
      var coordVal=(HAS&&!HAS_OHLC)?((val-PREV)/PREV*100):val;
      var y=series.priceToCoordinate(coordVal);
      var x=chart.timeScale().timeToCoordinate(time);
      if(y==null||x==null){labelEl.style.display='none';return;}
      var col=isHi?'#ef5350':'#26a69a';
      labelEl.textContent=val.toFixed(3);
      labelEl.style.color=col;
      labelEl.style.background=C_HLBG;
      labelEl.style.border='1px solid '+col;
      labelEl.style.display='block';
      var lw=labelEl.offsetWidth||44, lh=labelEl.offsetHeight||16;
      var priceAxisW=62;
      var cx=Math.min(Math.max(x-lw/2, 2), el.clientWidth-priceAxisW-lw-2);
      labelEl.style.left=cx+'px';
      labelEl.style.top=(isHi?y-lh-4:y+4)+'px';
    }
    place(hiEl, hiVal, hiTime, true);
    place(loEl, loVal, loTime, false);
  }

  chart.timeScale().subscribeVisibleLogicalRangeChange(updateHiLo);
  updateHiLo();

  // ── 买卖点标记：字母标签 + 竖直短线指向对应 K 线（买入在下、卖出在上）──
  var TM_GAP=2, TM_LEN=12;
  var tmEls=MARKERS.map(function(m){
    var col=m.type==='BUY'?TM_BUY:TM_SELL;
    var ln=document.createElement('div');ln.className='tm-line';ln.style.background=col;
    var lb=document.createElement('div');lb.className='tm-lbl';lb.style.background=col;lb.textContent=m.text;
    el.appendChild(ln);el.appendChild(lb);
    return {m:m,ln:ln,lb:lb};
  });
  function updateTradeMarkers(){
    tmEls.forEach(function(o){
      var m=o.m,d=barByTime[m.time];
      var x=chart.timeScale().timeToCoordinate(m.time);
      var hide=function(){o.ln.style.display='none';o.lb.style.display='none';};
      if(!d||x==null){hide();return;}
      // 可视范围外的 bar 返回的是视口外坐标（非 null），越界直接隐藏，避免标签贴边假显示
      var priceAxisW=62;
      if(x<2||x>el.clientWidth-priceAxisW-2){hide();return;}
      var buy=m.type==='BUY';
      var anchor=buy?(d.low!=null?d.low:d.price):(d.high!=null?d.high:d.price);
      var coord=(HAS&&!HAS_OHLC)?((anchor-PREV)/PREV*100):anchor;
      var y=series.priceToCoordinate(coord);
      if(y==null){hide();return;}
      o.lb.style.display='block';
      var lw=o.lb.offsetWidth||16, lh=o.lb.offsetHeight||14;
      var lx=Math.min(Math.max(x-lw/2,2),el.clientWidth-priceAxisW-lw-2);
      var x2=Math.round(x), ly, lineTop, lineH;
      if(buy){
        ly=Math.min(y+TM_GAP+TM_LEN,el.clientHeight-lh-2);
        lineTop=y+TM_GAP; lineH=Math.max(ly-lineTop,0);
      }else{
        ly=Math.max(y-TM_GAP-TM_LEN-lh,2);
        lineTop=ly+lh; lineH=Math.max(y-TM_GAP-lineTop,0);
      }
      o.lb.style.left=lx+'px'; o.lb.style.top=ly+'px';
      o.ln.style.left=x2+'px'; o.ln.style.top=lineTop+'px'; o.ln.style.height=lineH+'px';
      o.ln.style.display=lineH>0?'block':'none';
    });
  }
  chart.timeScale().subscribeVisibleLogicalRangeChange(updateTradeMarkers);
  updateTradeMarkers();
  // 结算兜底：加载初期的 range 事件可能落在布局过渡态（宽度未定/fitContent 前后），
  // 若最后一个事件恰好把标记误判为视口外且再无后续事件，标记会一直隐藏；延迟重算一次消除该竞态
  setTimeout(function(){ updateHiLo(); updateTradeMarkers(); updateDayDecor(); }, 400);

  new ResizeObserver(function(){
    chart.applyOptions({width:el.clientWidth,height:el.clientHeight});
    // 未手动缩放/平移时保持全量视野：补正加载期宽度未定，面板拉宽/收窄后也不必拖动
    if(!userTouched) resetView();
    updateHiLo();
    updateTradeMarkers();
    updateDayDecor();
  }).observe(el);

  // ── 盘中实时刷新：用分笔更新“正在形成”的那根分钟线 ──
  // 整日仍是 1 分钟 K（240 根）；没有该分钟 bar 时顺延插入，时间轴不被密集点撑乱
  window.__slLive=function(b){
    if(!COMPRESS||!b||!isFinite(b.price)||b.price<=0) return;
    var t=synth(b.time);
    var off=synthOff(t);
    if(off<0||(off>MORN_END&&(off<PM_START||off>RAW_END))) return;
    var ex=barByTime[t];
    if(ex){
      // 开盘价保留该分钟第一笔，其余用分笔聚合覆盖（含实时高低/量/均价）
      ex.price=b.price;
      if(b.high!=null&&isFinite(b.high)) ex.high=b.high;
      if(b.low!=null&&isFinite(b.low)) ex.low=b.low;
      if(b.vol!=null&&isFinite(b.vol)) ex.vol=b.vol;
      if(b.avg!=null&&isFinite(b.avg)) ex.avg=b.avg;
    }else{
      // 允许乱序补录：基准每分钟重取时会把中间漏掉的分钟按原值插回
      raw.push({time:t,price:b.price,open:b.open,high:b.high,low:b.low,vol:b.vol,avg:b.avg,prec:null});
      raw.sort(function(a,b){return a.time-b.time;});
    }
    barByTime={};priceMap={};volMap={};avgMap={};
    raw.forEach(function(d){
      barByTime[d.time]=d;priceMap[d.time]=d.price;
      if(d.vol!=null&&d.vol>0) volMap[d.time]=d.vol;
      if(d.avg!=null) avgMap[d.time]=d.avg;
    });
    if(!HAS_OHLC) series.setData(mainData());
    if(typeof avgSeries!=='undefined'&&avgSeries) avgSeries.setData(avgData());
    if(volSeries) volSeries.setData(volData());
    updateHiLo();updateTradeMarkers();
  };
})();
</script></body></html>"""
    }
}
