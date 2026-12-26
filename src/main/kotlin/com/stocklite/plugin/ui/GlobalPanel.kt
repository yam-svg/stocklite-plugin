package com.stocklite.plugin.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.AiAnalysisService
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.ForecastService
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.service.PortfolioWatcherService
import com.stocklite.plugin.state.GlobalIndexQuote
import com.stocklite.plugin.state.LimitPool
import com.stocklite.plugin.state.LimitStock
import com.stocklite.plugin.state.MarketBreadthData
import com.stocklite.plugin.state.MarketDistribution
import com.stocklite.plugin.state.PreOpenForecast
import com.stocklite.plugin.state.SectorPct
import com.stocklite.plugin.state.SentimentSnapshot
import com.stocklite.plugin.state.StatusBarCarouselData
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.MarketDistChart
import com.stocklite.plugin.ui.common.QuoteColumnType
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.ui.common.centerTableHeader
import com.stocklite.plugin.ui.common.viewColumn
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.MarketTimeUtil
import com.stocklite.plugin.util.StealthName
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import com.intellij.ide.BrowserUtil
import javax.swing.*
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter
import com.stocklite.plugin.ui.common.TriStateRowSorter

class GlobalPanel : JPanel(BorderLayout()),
    StockliteState.LanguageListener,
    StockliteState.RefreshIntervalListener {

    private val chartPanel = InlineChartPanel()
    private val aiPanel    = AiAnalysisPanel(AiAnalysisService.promptForGlobal)
    /**
     * 底部图表面板：图表显示时在底部独占 280px（内容区自动压缩让出空间），
     * 关闭时高度归零。不使用叠层+浮层——CEF 是重量级组件，叠在 JLayeredPane 里
     * 会与表头/列表发生 HW/LW 层叠冲突，被动刷新后会盖住内容。
     */
    private val chartSlot = JPanel(BorderLayout()).apply {
        isVisible = false
        border = BorderFactory.createMatteBorder(1, 0, 0, 0, UiTheme.BORDER)
        add(chartPanel, BorderLayout.CENTER)
    }

    private val MIN_INTERVAL_MS  = 5_000
    private val MAX_INTERVAL_MS  = 60_000
    private val RECOVERY_STEP_MS = 5_000
    private var currentIntervalMs = MIN_INTERVAL_MS
    // 用户配置的基础间隔：限流退避在它之上加倍，恢复也只回落到它
    private var configuredIntervalMs = MIN_INTERVAL_MS
    private var refreshTimer: Timer? = null
    private val fetchInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private var panelActive = true
    private var windowVisible = true

    private var quotes: List<GlobalIndexQuote> = emptyList()
    // 状态栏各组件的状态：语言切换/跨进程广播时按这些字段整体重建，避免截断文本丢提示
    private var lastQuoteClock: String? = null
    private var lastOfflineCount = 0
    private var lastRateLimited = false

    private val colTypes = arrayOf(
        QuoteColumnType.PLAIN, QuoteColumnType.PRICE, QuoteColumnType.PCT,
        QuoteColumnType.PLAIN, QuoteColumnType.PLAIN
    )

    private val tableModel = object : AbstractTableModel() {
        override fun getRowCount()           = quotes.size
        override fun getColumnCount()        = 5
        override fun getColumnName(col: Int) = when (col) {
            0 -> L10n.colIndex; 1 -> L10n.colPrice; 2 -> L10n.colChangePct
            3 -> L10n.colMarket; 4 -> L10n.colStatus; else -> ""
        }
        override fun isCellEditable(r: Int, c: Int) = false
        override fun getColumnClass(col: Int): Class<*> =
            if (col == 1 || col == 2) Double::class.java else String::class.java
        override fun getValueAt(row: Int, col: Int): Any {
            val q = quotes[row]
            return when (col) {
                0 -> displayName(q); 1 -> q.value; 2 -> q.changePercent
                3 -> q.market; 4 -> if (q.isOpen) L10n.cellOpen else L10n.cellClosed
                else -> ""
            }
        }
    }

    private val table        = JBTable(tableModel)
    private val tableScroll  = JBScrollPane(table)
    /** 顶部堆叠容器：表格滚动区按内容高度收缩，多余空间留在底部 */
    private val centerStack  = JPanel(StackedTopLayout(tableScroll) { tableScrollContentHeight() })
    private val statusLabel  = JLabel("${L10n.lblLastUpdate} --")
    private val delayNoticeLabel = JLabel(L10n.globalDelayNotice).apply {
        font = font.deriveFont(11f)
        foreground = UiTheme.DIM_FG
        border = BorderFactory.createEmptyBorder(2, 8, 4, 8)
    }

    private val ALL_MARKETS   = "ALL"
    private val OTHER_MARKETS = "OTHER"
    private val MAIN_MARKETS  = listOf("CN", "HK", "US")
    private var selectedMarket = ALL_MARKETS
    private val marketTabBtns = linkedMapOf<String, JButton>()
    private val otherMarketsSet: Set<String> by lazy {
        MarketDataService.visibleGlobalIndexes().map { it.market }.distinct().filterNot { it in MAIN_MARKETS }.toSet()
    }

    // ── A股大盘概览 ──────────────────────────────────────────────
    private val BREADTH_INTERVAL_MS = 20_000
    private var breadthTimer: Timer? = null
    private var lastBreadth: MarketBreadthData? = null
    private var lastForecast: PreOpenForecast? = null
    private var lastSentiment: SentimentSnapshot? = null
    private var lastAiAnalysis: String? = null

    private val breadthTitleLbl = JLabel(L10n.lblMarketBreadthTitle).apply {
        font = font.deriveFont(Font.BOLD, 11f)
        foreground = UiTheme.TEXT_FG
    }
    /** 大盘数据时间戳标注：正常灰色；数据陈旧（非今日）显示警告橙色 */
    // breadthDataTimeLbl 已移除，各子项独立在 tooltip 中显示时间
    private val chipBreadth  = JLabel("--").apply { font = font.deriveFont(11f) }
    private val chipLimits   = JLabel("--").apply { font = font.deriveFont(11f) }
    private val chipTurnover = JLabel("--").apply { font = font.deriveFont(11f) }
    /** 成交额同期变化（放量/缩量 ±增量 ±%）：独立 chip，宽度不足时最先被隐藏，保住金额本身 */
    private val chipTurnoverDelta = JLabel("").apply { font = font.deriveFont(11f) }
    private val chipCapTier  = JLabel("--").apply { font = font.deriveFont(11f) }
    private val chipFlow     = JLabel("--").apply { font = font.deriveFont(11f) }
    private val chipFuturesPosition = JLabel("--").apply { font = font.deriveFont(11f) }
    private val chipForecast = JLabel("--").apply { font = font.deriveFont(Font.BOLD, 11f) }
    private val chipSentiment = JLabel("--").apply { font = font.deriveFont(11f) }

    // 领涨/领跌板块各展示 TOP6，固定 3行×2列 网格——不依赖自动换行，格子尺寸恒定，避免内容被截断
    private val topSectorCells    = List(6) { JLabel("--").apply { font = font.deriveFont(10f) } }
    private val bottomSectorCells = List(6) { JLabel("--").apply { font = font.deriveFont(10f) } }
    private val topSectorsLbl    = JLabel(L10n.lblTopSector).apply    { font = font.deriveFont(10f); foreground = UiTheme.DIM_FG }
    private val bottomSectorsLbl = JLabel(L10n.lblBottomSector).apply { font = font.deriveFont(10f); foreground = UiTheme.DIM_FG }

    // 固定行数/固定网格——不依赖 FlowLayout 自动换行（换行后高度不会正确撑开，会把后面内容截掉）；
    // SingleRowChipLayout：宽度不足时放不下的 chip 挨个隐藏，宽度恢复后再挨个显示
    private val breadthRow1 = JPanel(SingleRowChipLayout(14, 2))
    private val breadthRow2 = JPanel(SingleRowChipLayout(14, 2))
    private val breadthRow3 = JPanel(SingleRowChipLayout(14, 2))
    /** 盘前研判单独一行：内容较长，与期指/情绪同行时在窄面板下会被裁切不可见 */
    private val breadthRowForecast = JPanel(SingleRowChipLayout(14, 2))
    private val breadthPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = BorderFactory.createEmptyBorder(4, 8, 4, 8)
    }

    // ── 涨跌分布卡片（点「涨跌家数 / 涨停跌停」chip 展开） ──────────────

    private var distVisible = false
    private var distLoading = false
    private var distData: MarketDistribution? = null
    /** 池明细所属交易日：与分布日期不一致时先清空，避免展示错日期的个股 */
    private var distPoolDate: String? = null
    private var distUpPool: LimitPool? = null
    private var distDownPool: LimitPool? = null
    /** 当前展开的明细方向：null=未展开，true=涨停，false=跌停 */
    private var distListUp: Boolean? = null
    /** 已套用列结构的方向：方向切换时才重建表头（连板/连跌天数），其余刷新只更新数据 */
    private var distAppliedUp: Boolean? = null
    private var distRows: List<LimitStock> = emptyList()
    /** 请求代次：收起/重新展开时丢弃在途旧结果 */
    private var distSeq = 0

    private val distChart = MarketDistChart()
    private val distTitleLbl = JLabel().apply {
        font = font.deriveFont(Font.BOLD, 11f); foreground = UiTheme.TEXT_FG
    }
    private val distInfoLbl = JLabel().apply { font = font.deriveFont(10f); foreground = UiTheme.DIM_FG }
    private val distUpTotalLbl = JLabel().apply { font = font.deriveFont(10f) }
    private val distDownTotalLbl = JLabel().apply { font = font.deriveFont(10f) }
    private val distUpBtn = distLinkButton(true)
    private val distDownBtn = distLinkButton(false)
    private val distCloseBtn = JButton("✕").apply {
        font = font.deriveFont(11f)
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addActionListener { toggleDistPanel() }
    }
    private val distListRow = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0)).apply {
        alignmentX = Component.LEFT_ALIGNMENT
        border = BorderFactory.createEmptyBorder(2, 0, 2, 0)
    }

    private data class DistCol(val key: String, val title: String, val type: QuoteColumnType)

    private val distCols get() = listOf(
        DistCol("name",      L10n.colName,      QuoteColumnType.PLAIN),
        DistCol("symbol",    L10n.colSymbol,    QuoteColumnType.PLAIN),
        DistCol("changePct", L10n.colChangePct, QuoteColumnType.PCT),
        DistCol("streak",    if (distListUp == false) L10n.colDistStreakDown else L10n.colDistStreakUp,
                QuoteColumnType.PLAIN),
        DistCol("sealFund",  L10n.colSealFund,  QuoteColumnType.PLAIN),
        DistCol("sector",    L10n.colSector,    QuoteColumnType.PLAIN)
    )

    private val distTableModel = object : AbstractTableModel() {
        override fun getRowCount()           = distRows.size
        override fun getColumnCount()        = distCols.size
        override fun getColumnName(col: Int) = distCols[col].title
        override fun isCellEditable(r: Int, c: Int) = false
        override fun getColumnClass(col: Int): Class<*> =
            if (distCols[col].type == QuoteColumnType.PCT) Double::class.java else String::class.java
        override fun getValueAt(row: Int, col: Int): Any? {
            val s = distRows.getOrNull(row) ?: return null
            return when (distCols[col].key) {
                "name"      -> StealthName.display(s.name)
                "symbol"    -> s.symbol
                "changePct" -> s.changePct.takeIf { it.isFinite() }
                "streak"    -> if (distListUp == false) L10n.distStreakDown(s.streak)
                               else L10n.distStreakUp(s.streak)
                "sealFund"  -> fmtYuanBig(s.sealFund)
                "sector"    -> StealthName.display(s.sector)
                else        -> ""
            }
        }
    }

    private val distTable = object : JBTable(distTableModel) {
        // 行悬浮提示：封板时间/炸板次数/流通市值等明细列放不下的信息
        override fun getToolTipText(e: MouseEvent): String? {
            val viewRow = rowAtPoint(e.point).takeIf { it >= 0 } ?: return null
            val modelRow = try { convertRowIndexToModel(viewRow) } catch (_: Exception) { -1 }
            val s = distRows.getOrNull(modelRow) ?: return null
            return distStockTip(s)
        }
    }
    private val distTableScroll = JBScrollPane(distTable)
    private val distTableWrap = JPanel(BorderLayout()).apply {
        alignmentX = Component.LEFT_ALIGNMENT
        add(distTableScroll, BorderLayout.CENTER)
        preferredSize = Dimension(10, 190)
        maximumSize = Dimension(Int.MAX_VALUE, 190)
        isVisible = false
    }

    private val distPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        alignmentX = Component.LEFT_ALIGNMENT
        border = BorderFactory.createEmptyBorder(6, 0, 2, 0)
        isVisible = false
    }

    private lateinit var titleLbl:    JLabel
    private lateinit var refreshBtn:  JButton
    private lateinit var filterField: SearchTextField

    init {
        StockliteState.getInstance().addLanguageListener(this)
        StockliteState.getInstance().addRefreshIntervalListener(this)
        setupTable()
        buildUI()
        fetchAsync()
        table.rowSorter = TriStateRowSorter(tableModel)
        startTimer()
        startBreadthTimer()
        addHierarchyListener { _ ->
            val showing = isShowing
            windowVisible = showing || (parent?.isShowing ?: false)
            if (showing != panelActive) {
                panelActive = showing
                if (showing) { fetchAsync(); fetchBreadthAsync() }
            }
        }
    }

    override fun onLanguageChanged() {
        tableModel.fireTableStructureChanged()
        tableModel.fireTableDataChanged()
        table.rowSorter = TriStateRowSorter(tableModel)
        applyRenderers()
        titleLbl.text   = L10n.lblGlobalTitle
        refreshBtn.text = L10n.btnRefresh
        delayNoticeLabel.text = L10n.globalDelayNotice
        marketTabBtns.forEach { (m, btn) -> btn.text = marketTabLabel(m) }
        updateFilter()
        breadthTitleLbl.text = L10n.lblMarketBreadthTitle
        topSectorsLbl.text = L10n.lblTopSector
        bottomSectorsLbl.text = L10n.lblBottomSector
        lastBreadth?.let { updateBreadthUI(it) }
        updateForecastUI(lastForecast)
        updateSentimentUI(lastSentiment)
        if (distVisible) renderDist()
        renderStatus()
        revalidate(); repaint()
    }

    override fun onRefreshIntervalChanged() {
        val newBase = configuredBaseMs()
        // 跨进程状态广播会高频触发本回调：配置没变就不能动定时器，否则既会无限顺延下一拍，
        // 也会把限流退避中的间隔打回基础值
        if (newBase == configuredIntervalMs) return
        configuredIntervalMs = newBase
        currentIntervalMs = newBase
        restartTimer()
        renderStatus()
    }

    // 用户拖动列头后视图顺序 ≠ 模型顺序，套用渲染器/列宽必须经 viewColumn 映射，否则挂错列
    private fun applyRenderers() {
        colTypes.forEachIndexed { i, type ->
            table.viewColumn(i)?.cellRenderer = QuoteRenderer(type)
        }
        table.viewColumn(0)?.preferredWidth = 120
        table.viewColumn(1)?.preferredWidth = 100
        table.viewColumn(2)?.preferredWidth = 80
    }

    private fun setupTable() {
        applyRenderers()
        table.autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
        table.rowHeight = 24
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        centerTableHeader(table)
        // 行数变化后表格内容高度随之变化，需让堆叠容器重新布局（滚动区贴着内容，不再撑满）
        tableModel.addTableModelListener { centerStack.revalidate() }

        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isRightMouseButton(e)) return
                val viewRow = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                val viewCol = table.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
                if (table.getColumnName(viewCol) != L10n.colChangePct) return
                val modelRow = table.convertRowIndexToModel(viewRow)
                if (modelRow < 0 || modelRow >= quotes.size) return
                val q = quotes[modelRow]
                val prev = if (q.changePercent != 0.0 && q.value > 0)
                    q.value / (1.0 + q.changePercent / 100.0) else 0.0
                chartPanel.showChart(
                    displayName   = displayName(q),
                    displaySymbol = q.symbol,
                    changePercent = q.changePercent,
                    prevClose     = prev,
                    fetchData     = { ChartDataService.getGlobalIntraday(q.symbol) },
                    market        = q.market,
                    marketZone    = MarketDataService.GLOBAL_INDEXES
                        .firstOrNull { it.symbol == q.symbol }?.timezone ?: ""
                )
            }
            override fun mousePressed(e: MouseEvent)  { if (SwingUtilities.isRightMouseButton(e)) showContextMenu(e) }
            override fun mouseReleased(e: MouseEvent) { if (SwingUtilities.isRightMouseButton(e)) showContextMenu(e) }
        })
        table.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val col = table.columnAtPoint(e.point)
                table.cursor = if (col >= 0 && table.getColumnName(col) == L10n.colChangePct)
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                else Cursor.getDefaultCursor()
            }
        })

        com.stocklite.plugin.ui.common.TableRowDragHandler.install(table) { from, to ->
            if (from != to && from in quotes.indices && to in quotes.indices) {
                val mutable = quotes.toMutableList()
                mutable.add(to, mutable.removeAt(from))
                quotes = mutable
                val state = StockliteState.getInstance()
                state.mutation {
                    state.globalIndexOrder.clear()
                    state.globalIndexOrder.addAll(quotes.map { it.symbol })
                }
                tableModel.fireTableDataChanged()
                table.setRowSelectionInterval(to, to)
                table.scrollRectToVisible(table.getCellRect(to, 0, true))
            }
        }
    }

    /**
     * 表格滚动区的自然高度（表头 + 可见行 + 边框）。
     * 不能直接用 JScrollPane.preferredSize：视图实现 Scrollable 时它返回约 16 行的默认视口高度。
     */
    private fun tableScrollContentHeight(): Int {
        val rows = table.rowSorter?.viewRowCount ?: table.rowCount
        val headerH = tableScroll.columnHeader?.preferredSize?.height ?: 0
        return table.rowHeight * rows + headerH + tableScroll.insets.top + tableScroll.insets.bottom
    }

    /**
     * 顶部堆叠布局：各组件按首选高度自上而下排列；
     * [flexible]（表格滚动区）按内容高度显示，空间不足时压缩到剩余高度并出现滚动条，
     * 其余多余空间留空在容器底部，不会被表格视口吸收。
     */
    private class StackedTopLayout(
        private val flexible: Component,
        private val flexiblePreferredHeight: () -> Int
    ) : LayoutManager {
        override fun addLayoutComponent(name: String?, comp: Component?) {}
        override fun removeLayoutComponent(comp: Component?) {}

        private fun prefHeightOf(c: Component) =
            if (c === flexible) flexiblePreferredHeight() else c.preferredSize.height

        override fun preferredLayoutSize(parent: Container): Dimension {
            val ins = parent.insets
            var w = 0
            var h = 0
            for (c in parent.components) {
                w = maxOf(w, c.preferredSize.width)
                h += prefHeightOf(c)
            }
            return Dimension(w + ins.left + ins.right, h + ins.top + ins.bottom)
        }

        override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

        override fun layoutContainer(parent: Container) {
            val ins = parent.insets
            val availW = parent.width - ins.left - ins.right
            val availH = parent.height - ins.top - ins.bottom
            val comps = parent.components
            val othersH = comps.filter { it !== flexible }.sumOf { it.preferredSize.height }
            val flexMax = (availH - othersH).coerceAtLeast(0)
            var y = ins.top
            for (c in comps) {
                val pref = prefHeightOf(c)
                val h = if (c === flexible) minOf(pref, flexMax) else pref
                c.setBounds(ins.left, y, availW, h)
                y += h
            }
        }
    }

    /** 自定义别名优先，未设置时用默认名称；别名仅影响展示，复制/AI仍用真实名称；隐秘模式再转拼音 */
    private fun displayName(q: GlobalIndexQuote): String =
        StealthName.display(StockliteState.getInstance().globalIndexAliases[q.symbol]?.takeIf { it.isNotBlank() } ?: q.name)

    private fun showContextMenu(e: MouseEvent) {
        val viewRow = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
        table.setRowSelectionInterval(viewRow, viewRow)
        val modelRow = table.convertRowIndexToModel(viewRow)
        if (modelRow < 0 || modelRow >= quotes.size) return
        val q = quotes[modelRow]

        val popup = JPopupMenu()
        popup.add(JMenuItem(L10n.menuRename).also { it.addActionListener {
            val state = StockliteState.getInstance()
            val input = JOptionPane.showInputDialog(this@GlobalPanel, L10n.dlgAliasPrompt, displayName(q))
            if (input != null) {  // null=取消；空串=恢复默认名称
                val alias = input.trim().takeIf { a -> a.isNotEmpty() && a != q.name }
                state.mutation {
                    if (alias != null) state.globalIndexAliases[q.symbol] = alias
                    else state.globalIndexAliases.remove(q.symbol)
                }
                state.notifyCarouselChanged()
                tableModel.fireTableDataChanged()
            }
        }})
        popup.add(JCheckBoxMenuItem(
            L10n.menuStatusBarCarousel,
            StockliteState.getInstance().isInStatusBarCarousel(StatusBarCarouselData.KIND_GLOBAL, q.symbol)
        ).apply {
            toolTipText = L10n.tipStatusBarCarousel
            addActionListener {
                StockliteState.getInstance().setStatusBarCarousel(
                    StatusBarCarouselData.KIND_GLOBAL, q.symbol, isSelected
                )
            }
        })
        popup.add(JMenuItem(L10n.btnCopyName).also { it.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(q.name), null)
        }})
        popup.add(JMenuItem(L10n.btnOpenBrowser).also { it.addActionListener {
            BrowserUtil.browse(buildIndexUrl(q.symbol))
        }})
        if (StockliteState.getInstance().enableAiDeepAnalysis) {
            popup.addSeparator()
            popup.add(JMenuItem(L10n.btnAiDeepAnalysis).also { it.addActionListener {
                val sign   = if (q.changePercent >= 0) "+" else ""
                val status = if (q.isOpen) "交易中" else "休市"
                val ctx    = buildString {
                    appendLine("指数名称：${q.name}"); appendLine("代码：${q.symbol}")
                    appendLine("当前点位：${"%.2f".format(q.value)}")
                    appendLine("涨跌幅：$sign${"%.2f".format(q.changePercent)}%")
                    appendLine("市场状态：$status"); appendLine("所属市场：${q.market}")
                    if (q.isDelayed) appendLine("数据延迟：约15分钟（非实时）")
                }.trim()
                com.stocklite.plugin.ui.dialogs.AiDeepAnalysisDialog(
                    displayTitle = q.name,
                    itemContext  = ctx
                ).show()
            }})
        }
        popup.show(table, e.x, e.y)
    }

    private fun buildIndexUrl(symbol: String): String = when {
        MarketDataService.isThsSymbol(symbol) -> MarketDataService.thsDetailUrl(symbol) ?: "https://q.10jqka.com.cn/"
        symbol == "000001.SS" -> "https://quote.eastmoney.com/zs000001.html"
        symbol == "399001.SZ" -> "https://quote.eastmoney.com/zs399001.html"
        symbol == "399006.SZ" -> "https://quote.eastmoney.com/zs399006.html"
        symbol == "000300.SS" -> "https://quote.eastmoney.com/zs000300.html"
        symbol == "000688.SS" -> "https://quote.eastmoney.com/zs000688.html"
        symbol == "^HSI"      -> "https://finance.yahoo.com/quote/%5EHSI/"
        symbol == "^HSTECH"   -> "https://finance.yahoo.com/quote/%5EHSTECH/"
        symbol.startsWith("^") -> "https://finance.yahoo.com/quote/${symbol.replace("^", "%5E")}/"
        else -> "https://finance.yahoo.com/quote/$symbol/"
    }

    private fun buildUI() {
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4))
        titleLbl   = JLabel(L10n.lblGlobalTitle)
        refreshBtn = JButton(L10n.btnRefresh)
        filterField = SearchTextField().also { it.preferredSize = Dimension(120, 26) }
        toolbar.add(titleLbl)
        toolbar.add(refreshBtn)
        toolbar.add(statusLabel)
        toolbar.add(JLabel(L10n.lblFilter)); toolbar.add(filterField)

        val topSection = JPanel(BorderLayout())
        topSection.add(toolbar, BorderLayout.NORTH)
        topSection.add(buildMarketTabs(), BorderLayout.SOUTH)

        buildBreadthPanel()

        // 内容自上而下排列：表格按内容高度（行多时压缩滚动），大盘概览紧随其下，多余空白留在面板底部
        centerStack.add(delayNoticeLabel)
        centerStack.add(tableScroll)
        centerStack.add(breadthPanel)

        val mainWrapper = JPanel(BorderLayout())
        mainWrapper.add(centerStack, BorderLayout.CENTER)

        // 底部区域自上而下：图表（可收起）→ AI 栏。图表显示时占走 280px，
        // 上方内容区随之压缩，因此图表始终完整可见且不会遮挡列表。
        val bottomStack = JPanel(BorderLayout())
        bottomStack.add(chartSlot, BorderLayout.CENTER)
        bottomStack.add(aiPanel,   BorderLayout.SOUTH)
        mainWrapper.add(bottomStack, BorderLayout.SOUTH)

        add(topSection,  BorderLayout.NORTH)
        add(mainWrapper, BorderLayout.CENTER)

        filterField.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
        })

        refreshBtn.addActionListener { fetchAsync() }

        // 图表显隐联动底部面板：showChart() 显示时在底部展开，close()（图表右上角 X）时收起。
        // 用显式回调而非 ComponentListener——组件未 showing 时 ComponentEvent 不会派发，不可靠。
        chartPanel.onVisibilityChanged = { shown ->
            chartSlot.isVisible = shown
            mainWrapper.revalidate(); mainWrapper.repaint()
        }
    }

    /** 按市场快捷筛选的 tab 栏，"全部" + 各市场代码（如 CN/HK/US），默认选中"全部" */
    private fun buildMarketTabs(): JPanel {
        val presentMarkets = MarketDataService.visibleGlobalIndexes().map { it.market }.distinct()
        val tabs = listOf(ALL_MARKETS) + MAIN_MARKETS.filter { it in presentMarkets } +
            (if (otherMarketsSet.isNotEmpty()) listOf(OTHER_MARKETS) else emptyList())
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            border = BorderFactory.createEmptyBorder(0, 6, 2, 6)
        }
        tabs.forEach { m ->
            val btn = JButton(marketTabLabel(m)).apply {
                isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
                font = font.deriveFont(11f)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                addActionListener { selectMarket(m) }
            }
            marketTabBtns[m] = btn
            bar.add(btn)
        }
        highlightMarketTab(ALL_MARKETS)
        return bar
    }

    private fun marketTabLabel(m: String) = when (m) {
        ALL_MARKETS   -> L10n.marketTabAll
        OTHER_MARKETS -> L10n.marketTabOther
        else          -> m
    }

    private fun selectMarket(market: String) {
        selectedMarket = market
        highlightMarketTab(market)
        updateFilter()
    }

    private fun highlightMarketTab(selected: String) {
        marketTabBtns.forEach { (m, btn) ->
            if (m == selected) {
                btn.foreground = UiTheme.TEXT_FG
                btn.font = btn.font.deriveFont(Font.BOLD, 11f)
            } else {
                btn.foreground = UiTheme.DIM_FG
                btn.font = btn.font.deriveFont(Font.PLAIN, 11f)
            }
        }
    }

    private fun updateFilter() {
        val sorter = table.rowSorter as? TableRowSorter<*> ?: return
        val text = filterField.text.trim()
        val filters = mutableListOf<RowFilter<Any, Any>>()
        if (text.isNotEmpty()) filters.add(RowFilter.regexFilter("(?i)${Regex.escape(text)}"))
        val marketMatchSet = when (selectedMarket) {
            ALL_MARKETS   -> null
            OTHER_MARKETS -> otherMarketsSet
            else          -> setOf(selectedMarket)
        }
        if (marketMatchSet != null) {
            filters.add(object : RowFilter<Any, Any>() {
                override fun include(entry: RowFilter.Entry<out Any, out Any>) = entry.getStringValue(3) in marketMatchSet
            })
        }
        sorter.rowFilter = when {
            filters.isEmpty() -> null
            filters.size == 1 -> filters[0]
            else -> RowFilter.andFilter(filters)
        }
        // 筛选改变可见行数，表格内容高度随之变化，需重新布局
        centerStack.revalidate()
    }

    /** 隐秘模式切换：指数表即时重刷；大盘概览板块名随下一轮 fetch 更新 */
    fun stealthRefresh() {
        tableModel.fireTableDataChanged()
        fetchAsync()
    }

    fun fetchAsync() {
        if (!windowVisible) return
        // 上一轮未返回就跳过本轮：慢源（Yahoo 超时等）下定时器会不断叠线程，
        // 既拖垮面板，也让首屏行情迟迟出不来
        if (!fetchInFlight.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                val result = MarketDataService.getGlobalIndexQuotes()
                SwingUtilities.invokeLater {
                    lastRateLimited = result.rateLimited
                    if (result.rateLimited) {
                        val newInterval = (currentIntervalMs * 2).coerceAtMost(MAX_INTERVAL_MS)
                        if (newInterval != currentIntervalMs) { currentIntervalMs = newInterval; restartTimer() }
                    } else {
                        if (currentIntervalMs > configuredIntervalMs) {
                            currentIntervalMs = (currentIntervalMs - RECOVERY_STEP_MS).coerceAtLeast(configuredIntervalMs)
                            restartTimer()
                        }
                        val order = StockliteState.getInstance().globalIndexOrder
                        quotes = if (order.isEmpty()) result.quotes else {
                            val map = result.quotes.associateBy { it.symbol }
                            val known = order.mapNotNull { map[it] }
                            val newOnes = result.quotes.filter { it.symbol !in order }
                            known + newOnes
                        }
                        PortfolioWatcherService.getInstance().onGlobalQuotes(quotes)
                        tableModel.fireTableDataChanged()
                        val now = java.time.LocalTime.now()
                        lastQuoteClock = String.format("%02d:%02d:%02d", now.hour, now.minute, now.second)
                        // 网络不可达的指数已从表格隐藏，说明去向避免"指数怎么不见了"的困惑（设置弹窗可看各指数状态）
                        lastOfflineCount = result.offlineSymbols.size
                    }
                    renderStatus()
                    aiPanel.updateContext(buildAiContext())
                }
            } finally {
                fetchInFlight.set(false)
            }
        }
    }

    /**
     * 状态栏唯一出口：行情刷新、语言切换、跨进程状态广播都按当前字段整体重建。
     * 不能对已有文本做截断拼接——会把"已隐藏 N 个网络不可达指数"弄丢（表现为一闪一闪）。
     */
    private fun renderStatus() {
        val text = buildString {
            if (lastRateLimited) {
                append(L10n.statusRateLimited(currentIntervalMs / 1000))
            } else {
                append(L10n.lblLastUpdate).append(' ').append(lastQuoteClock ?: "--")
                append("   ").append(MarketTimeUtil.getMarketStatusText())
                if (currentIntervalMs > configuredIntervalMs)
                    append("   (").append(L10n.statusInterval(currentIntervalMs / 1000)).append(')')
            }
            if (lastOfflineCount > 0) append("   ").append(L10n.hiddenOfflineNote(lastOfflineCount))
        }
        if (statusLabel.text != text) statusLabel.text = text
    }

    // ── A股大盘概览 ──────────────────────────────────────────────

    private fun buildBreadthPanel() {
        breadthRow1.add(breadthTitleLbl)
        breadthRow1.add(chipBreadth)
        breadthRow1.add(chipLimits)
        breadthRow1.add(chipTurnover)
        breadthRow1.add(chipTurnoverDelta)
        breadthRow2.add(chipCapTier)
        breadthRow2.add(chipFlow)
        breadthRow3.add(chipFuturesPosition)
        breadthRow3.add(chipSentiment)
        breadthRowForecast.add(chipForecast)

        val topGrid = JPanel(GridLayout(3, 2, 10, 1))
        topSectorCells.forEach { topGrid.add(it) }
        val topSection = JPanel(BorderLayout(6, 0)).apply {
            add(topSectorsLbl, BorderLayout.WEST)
            add(topGrid, BorderLayout.CENTER)
        }

        val bottomGrid = JPanel(GridLayout(3, 2, 10, 1))
        bottomSectorCells.forEach { bottomGrid.add(it) }
        val bottomSection = JPanel(BorderLayout(6, 0)).apply {
            add(bottomSectorsLbl, BorderLayout.WEST)
            add(bottomGrid, BorderLayout.CENTER)
        }

        listOf(breadthRow1, breadthRow2, breadthRow3, breadthRowForecast, topSection, bottomSection)
            .forEach { it.alignmentX = Component.LEFT_ALIGNMENT }
        breadthPanel.add(breadthRow1)
        breadthPanel.add(breadthRow2)
        breadthPanel.add(breadthRow3)
        breadthPanel.add(breadthRowForecast)
        breadthPanel.add(topSection)
        breadthPanel.add(bottomSection)
        buildDistPanel()

        // 涨跌家数 / 涨停跌停 两颗 chip 都可点开涨跌分布卡片
        listOf(chipBreadth, chipLimits).forEach { chip ->
            chip.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            chip.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (SwingUtilities.isRightMouseButton(e)) return
                    toggleDistPanel()
                }
            })
        }
    }

    // ══════════════════ 涨跌分布卡片 ══════════════════

    private fun distLinkButton(up: Boolean) = JButton().apply {
        isBorderPainted = false
        isContentAreaFilled = false
        isFocusPainted = false
        font = font.deriveFont(10f)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = BorderFactory.createEmptyBorder(1, 2, 1, 2)
        addActionListener { toggleDistList(up) }
    }

    /** BoxLayout 纵向下需要固定高度且横向撑满的一行 */
    private fun distFixedRow(content: Component, height: Int) = JPanel(BorderLayout()).apply {
        alignmentX = Component.LEFT_ALIGNMENT
        add(content, BorderLayout.CENTER)
        preferredSize = Dimension(10, height)
        maximumSize = Dimension(Int.MAX_VALUE, height)
    }

    private fun buildDistPanel() {
        val header = JPanel(BorderLayout()).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
                add(distTitleLbl); add(distInfoLbl)
            }, BorderLayout.CENTER)
            add(distCloseBtn, BorderLayout.EAST)
        }
        val totals = JPanel(BorderLayout()).apply {
            alignmentX = Component.LEFT_ALIGNMENT
            border = BorderFactory.createEmptyBorder(1, 1, 0, 1)
            add(distUpTotalLbl, BorderLayout.WEST)
            add(distDownTotalLbl, BorderLayout.EAST)
        }
        setupDistTable()
        distListRow.add(distUpBtn)
        distListRow.add(distDownBtn)
        distChart.onSegmentClick = { i -> if (i == 0) toggleDistList(true) else if (i == 10) toggleDistList(false) }

        distPanel.add(header)
        distPanel.add(distFixedRow(distChart, distChart.preferredSize.height))
        distPanel.add(totals)
        distPanel.add(distListRow)
        distPanel.add(distTableWrap)
        breadthPanel.add(distPanel)
    }

    private fun setupDistTable() {
        distTable.autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
        distTable.rowHeight = 22
        distTable.fillsViewportHeight = true
        distTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        centerTableHeader(distTable)
        applyDistRenderers()
        distTable.rowSorter = newDistSorter()
        distTable.emptyText.text = L10n.distEmpty
        distTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isRightMouseButton(e)) return
                val viewRow = distTable.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                val viewCol = distTable.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
                // 单击涨跌幅列、双击任意列 → 分时图（与板块/全球页的个股点击一致）
                val onPct = distTable.getColumnName(viewCol) == L10n.colChangePct
                if (!onPct && e.clickCount < 2) return
                val modelRow = try { distTable.convertRowIndexToModel(viewRow) } catch (_: Exception) { -1 }
                val s = distRows.getOrNull(modelRow) ?: return
                chartPanel.showChart(
                    displayName   = StealthName.display(s.name),
                    displaySymbol = s.symbol,
                    changePercent = if (s.changePct.isFinite()) s.changePct else 0.0,
                    prevClose     = 0.0,
                    fetchData     = { ChartDataService.getStockIntraday(s.symbol) },
                    market        = "CN"
                )
            }
            override fun mousePressed(e: MouseEvent)  { if (SwingUtilities.isRightMouseButton(e)) showDistStockMenu(e) }
            override fun mouseReleased(e: MouseEvent) { if (SwingUtilities.isRightMouseButton(e)) showDistStockMenu(e) }
        })
        distTable.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val col = distTable.columnAtPoint(e.point)
                val onPct = col >= 0 && distTable.getColumnName(col) == L10n.colChangePct
                distTable.cursor = if (onPct)
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
            }
        })
    }

    private fun applyDistRenderers() {
        distCols.forEachIndexed { i, col -> distTable.viewColumn(i)?.cellRenderer = QuoteRenderer(col.type) }
        distTable.viewColumn(0)?.preferredWidth = 92
        distTable.viewColumn(1)?.preferredWidth = 64
        distTable.viewColumn(2)?.preferredWidth = 58
        distTable.viewColumn(3)?.preferredWidth = 44
        distTable.viewColumn(4)?.preferredWidth = 60
        distTable.viewColumn(5)?.preferredWidth = 64
    }

    private fun newDistSorter() = TriStateRowSorter(distTableModel).also { s ->
        s.setComparator(2, TriStateRowSorter.numericComparator)
    }

    private fun showDistStockMenu(e: MouseEvent) {
        val viewRow = distTable.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
        distTable.setRowSelectionInterval(viewRow, viewRow)
        val modelRow = try { distTable.convertRowIndexToModel(viewRow) } catch (_: Exception) { -1 }
        val s = distRows.getOrNull(modelRow) ?: return
        val popup = JPopupMenu()
        popup.add(JMenuItem(L10n.btnOpenBrowser).also { mi ->
            mi.addActionListener { BrowserUtil.browse(distStockUrl(s.symbol)) } })
        popup.add(JMenuItem(L10n.btnCopyName).also { mi ->
            mi.addActionListener {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(
                    StringSelection(StealthName.display(s.name)), null)
            } })
        popup.add(JMenuItem(L10n.btnCopySymbol).also { mi ->
            mi.addActionListener {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(s.code), null)
            } })
        popup.show(distTable, e.x, e.y)
    }

    private fun distStockUrl(symbol: String): String = if (symbol.startsWith("bj"))
        "https://quote.eastmoney.com/bj/${symbol.removePrefix("bj")}.html"
    else
        "https://quote.eastmoney.com/${symbol.uppercase()}.html"

    /** 行悬浮提示：封板时间、炸板次数、流通市值等明细列放不下的信息 */
    private fun distStockTip(s: LimitStock): String {
        val sb = StringBuilder("<html><b>${StealthName.display(s.name)}</b> ${s.code}")
        if (s.sector.isNotBlank())
            sb.append("<br/>${L10n.colSector}：${StealthName.display(s.sector)}")
        sb.append("<br/>").append(
            if (distListUp == false) L10n.distStockLimitDown(s.streak) else L10n.distStockLimitUp(s.streak))
        if (s.firstSeal.isNotEmpty()) sb.append("<br/>").append(L10n.distFirstSeal(s.firstSeal))
        if (s.lastSeal.isNotEmpty()) sb.append("<br/>").append(L10n.distLastSeal(s.lastSeal))
        if (s.breakCount > 0)
            sb.append("<br/>").append(
                if (distListUp == false) L10n.distOpenCount(s.breakCount) else L10n.distBreakCount(s.breakCount))
        sb.append("<br/>${L10n.colSealFund}：${fmtYuanBig(s.sealFund)}")
        if (s.floatCap.isFinite() && s.floatCap > 0)
            sb.append("<br/>${L10n.detailFloatCap}：${fmtYuanBig(s.floatCap)}")
        return sb.append("</html>").toString()
    }

    private fun toggleDistPanel() {
        distVisible = !distVisible
        distPanel.isVisible = distVisible
        if (distVisible) {
            if (distData == null) distLoading = true
            renderDist()
            refreshDistAsync()
        } else {
            distSeq++   // 收起后丢弃在途结果，避免已隐藏的卡片被写数据
        }
        breadthPanel.revalidate()
        breadthPanel.repaint()
        centerStack.revalidate()
    }

    /** 点涨停/跌停（柱或按钮）切换个股明细；再次点击同一方向则收起 */
    private fun toggleDistList(up: Boolean) {
        distListUp = if (distListUp == up) null else up
        // 明细缺失（接口失败/首次点击）时补抓一次
        if (distListUp != null && (if (up) distUpPool == null else distDownPool == null)) refreshDistAsync()
        syncDistList()
    }

    /** 只在卡片展开时随大盘概览节奏刷新；接口自带 60 秒新鲜度，不会逐拍请求 */
    private fun refreshDistAsync(force: Boolean = false) {
        if (!distVisible) return
        val seq = ++distSeq
        ApplicationManager.getApplication().executeOnPooledThread {
            val dist = try { MarketDataService.getMarketDistribution(force) } catch (_: Exception) { null }
            // 明细池按分布接口的 qdate 取，保证柱状图与个股列表同一天
            val up = dist?.let { d ->
                try { MarketDataService.getLimitPool(true, d.date, force) } catch (_: Exception) { null }
            }
            val down = dist?.let { d ->
                try { MarketDataService.getLimitPool(false, d.date, force) } catch (_: Exception) { null }
            }
            SwingUtilities.invokeLater {
                if (seq != distSeq || !distVisible) return@invokeLater
                distLoading = false
                if (dist != null) {
                    if (dist.date != distPoolDate) {
                        distPoolDate = dist.date
                        distUpPool = null
                        distDownPool = null
                    }
                    // 单项失败时保留同日期的上次成功值，不清空已展示的明细
                    up?.let { distUpPool = it }
                    down?.let { distDownPool = it }
                    distData = dist
                }
                renderDist()
            }
        }
    }

    private fun renderDist() {
        val scheme = StockliteState.getInstance().colorScheme
        // 涨跌幅颜色选「无颜色」（或隐秘模式）时接口返回 null：不做红绿兜底，
        // 两侧统一用正文色，图表自动进入单色模式，仅靠亮度与标签区分方向
        val textColor = table.foreground ?: UiTheme.TEXT_FG
        val upColor = QuoteRenderer.positiveColor(scheme)
        val dnColor = QuoteRenderer.negativeColor(scheme)
        val upHex = colorHex(upColor ?: textColor)
        val dnHex = colorHex(dnColor ?: textColor)

        distChart.setPalette(upColor, dnColor, textColor, UiTheme.DIM_FG)
        distTitleLbl.text = L10n.lblDistTitle

        val d = distData
        if (d == null) {
            distChart.setSegments(emptyList())
            distChart.setRatio(0, 0, 0)
            distInfoLbl.text = if (distLoading) L10n.distLoading else L10n.distFailed
            distInfoLbl.toolTipText = "<html>${L10n.distScopeTip}</html>"
            distUpTotalLbl.text = ""
            distDownTotalLbl.text = ""
        } else {
            val bands = d.bands(distUpPool?.count, distDownPool?.count)
            distChart.setSegments(L10n.distBandLabels.mapIndexed { i, label ->
                MarketDistChart.Segment(label, bands[i], clickable = i == 0 || i == 10)
            })
            // 涨/平/跌合计与比例条取涨跌家数接口值（含北交所），与柱状图沪深口径的差异在提示里说明
            val b = lastBreadth
            if (b?.upCount != null && b.downCount != null && b.flatCount != null) {
                distChart.setRatio(b.upCount, b.flatCount, b.downCount)
                distUpTotalLbl.text = "<html><b style='color:$upHex'>${L10n.distUpTotal(b.upCount)}</b></html>"
                distDownTotalLbl.text = "<html><b style='color:$dnHex'>${L10n.distDownTotal(b.downCount)}</b></html>"
            } else {
                distChart.setRatio(0, 0, 0)
                distUpTotalLbl.text = ""
                distDownTotalLbl.text = ""
            }
            distInfoLbl.text = L10n.distDateLine(d.dateLabel)
            distInfoLbl.toolTipText = "<html>${L10n.distScopeTip}</html>"
        }
        syncDistList()
    }

    /** 同步明细表数据/可见性与两个切换按钮的文案（纯 UI 同步，不发请求） */
    private fun syncDistList() {
        val up = distListUp
        distRows = when (up) {
            true  -> distUpPool?.stocks ?: emptyList()
            false -> distDownPool?.stocks ?: emptyList()
            else  -> emptyList()
        }
        // 连板 / 连跌天数 列标题随方向变化，只有方向切换时才重建表头（否则每次刷新都会重置排序）
        if (distAppliedUp != up) {
            distAppliedUp = up
            distTableModel.fireTableStructureChanged()
            applyDistRenderers()
            distTable.rowSorter = newDistSorter()
        } else {
            distTableModel.fireTableDataChanged()
        }
        distTable.emptyText.text = when {
            up == true  && distUpPool == null   -> L10n.distLoading
            up == false && distDownPool == null -> L10n.distLoading
            else                                -> L10n.distEmpty
        }
        distTableWrap.isVisible = up != null
        distListRow.isVisible = distData != null

        val bands = distData?.bands(distUpPool?.count, distDownPool?.count)
        fun btnText(active: Boolean, text: String) = (if (active) "▾ " else "▸ ") + text
        distUpBtn.text = btnText(up == true,
            L10n.distListBtnUp(distUpPool?.count ?: bands?.getOrNull(0) ?: 0))
        distDownBtn.text = btnText(up == false,
            L10n.distListBtnDown(distDownPool?.count ?: bands?.getOrNull(10) ?: 0))
        val scheme = StockliteState.getInstance().colorScheme
        val btnFg = table.foreground ?: UiTheme.TEXT_FG
        distUpBtn.foreground = QuoteRenderer.positiveColor(scheme) ?: btnFg
        distDownBtn.foreground = QuoteRenderer.negativeColor(scheme) ?: btnFg
        distUpBtn.font = distUpBtn.font.deriveFont(if (up == true) Font.BOLD else Font.PLAIN, 10f)
        distDownBtn.font = distDownBtn.font.deriveFont(if (up == false) Font.BOLD else Font.PLAIN, 10f)

        distPanel.revalidate()
        distPanel.repaint()
        breadthPanel.revalidate()
    }

    private fun startBreadthTimer() {
        fetchBreadthAsync()
        breadthTimer?.stop()
        breadthTimer = Timer(BREADTH_INTERVAL_MS) {
            // 盘前研判窗口（8:40–9:25）在开盘前，isStockMarketOpen 为 false，需单独放行
            if (MarketTimeUtil.isStockMarketOpen() || ForecastService.inPreOpenWindow()) fetchBreadthAsync()
        }.also { it.isRepeats = true; it.start() }
    }

    private fun fetchBreadthAsync() {
        if (!windowVisible) return
        // 分布卡片展开时跟随大盘概览节奏刷新（接口自带 60s 新鲜度，未过期不发请求）
        refreshDistAsync()
        ApplicationManager.getApplication().executeOnPooledThread {
            // 兜底 try：任一数据源/结算/研判环节抛出异常都不能让本轮静默夭折——
            // 没有兜底时一次异常即整块大盘概览停止更新，且 20 秒定时器会反复撞在同一异常上
            try {
                val data  = MarketDataService.getMarketBreadth()
                val times = MarketDataService.getBreadthDataTimes()
                ForecastService.settleForecasts()
                val sentiment = ForecastService.getSentiment()
                // 盘前窗口内生成/补生成当日研判（当天一次即锁定）；窗口外直接展示最近一条
                val today = if (ForecastService.inPreOpenWindow()) ForecastService.generatePreOpenForecast() else null
                val forecast = today ?: ForecastService.latestRecord()?.let { ForecastService.rehydrate(it) }
                SwingUtilities.invokeLater {
                    updateBreadthUI(data, times)
                    lastSentiment = sentiment
                    updateSentimentUI(sentiment)
                    updateForecastUI(forecast)
                }
                // AI 短评：单独起线程（首次调用需数秒），不阻塞大盘数据展示；
                // 服务层缓存30分钟，后续周期几乎无开销。失败静默降级为无 AI 展示。
                if (forecast != null && forecastVisible(forecast) && StockliteState.getInstance().deepseekApiKey.isNotBlank()) {
                    ApplicationManager.getApplication().executeOnPooledThread {
                        val ai = ForecastService.getAiBrief()
                        if (ai != null) SwingUtilities.invokeLater {
                            lastAiAnalysis = ai
                            updateForecastUI(lastForecast)
                        }
                    }
                }
            } catch (_: Exception) { }
        }
    }

    /** 盘前研判行可见性：盘前窗口内始终可见；窗口外仅当日研判可见（旧研判的跳空预测已兑现，无意义） */
    private fun forecastVisible(f: PreOpenForecast?): Boolean =
        ForecastService.inPreOpenWindow() ||
            (f != null && f.date == java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString())

    private fun updateForecastUI(f: PreOpenForecast?) {
        lastForecast = f
        val show = forecastVisible(f)
        if (breadthRowForecast.isVisible != show) {
            breadthRowForecast.isVisible = show
            breadthPanel.revalidate()
        }
        if (!show) return
        val scheme = StockliteState.getInstance().colorScheme
        val up = colorHex(QuoteRenderer.positiveColor(scheme) ?: table.foreground)
        val dn = colorHex(QuoteRenderer.negativeColor(scheme) ?: table.foreground)
        val dim = UiTheme.dimHex()
        if (f == null) {
            chipForecast.text = "${L10n.lblForecast} ${L10n.forecastAwaiting}"
            chipForecast.toolTipText = "<html>${L10n.preOpenPendingTip}</html>"
            return
        }
        // 主输出是跳空三态（有实证），全天方向分退居次要位置
        val gapState = ForecastService.gapState(f.gapPct)
        val gapTxt = if (gapState == "NAN") "" else {
            val gc = if (gapState == "HIGH") up else if (gapState == "LOW") dn else dim
            " <b style='color:$gc'>${L10n.gapStateLabel(gapState)}${"%+.2f%%".format(f.gapPct)}</b>"
        }
        val (label, color) = when (ForecastService.directionOf(f.score)) {
            "BULL"  -> L10n.forecastBullish to up
            "BEAR"  -> L10n.forecastBearish to dn
            else    -> L10n.forecastNeutral to dim
        }
        val aiTag = if (lastAiAnalysis != null) " <span style='color:$dim'>·AI</span>" else ""
        val stats = ForecastService.getStats()
        val accTag = if (stats.gapSample >= 5 && !stats.gapHitRate.isNaN())
            " <span style='color:$dim'>· ${L10n.lblGapAccuracy} ${stats.gapHitRate.toInt()}%</span>" else ""
        val verTag = " <span style='color:$dim'>·${if (f.finalized) L10n.forecastVerFinal else L10n.forecastVerFirst}</span>"
        chipForecast.text = "<html>${L10n.lblForecast}(${f.date.substring(5)} ${f.generatedAt})$verTag$gapTxt " +
            "<b style='color:$color'>$label</b>$aiTag$accTag</html>"
        val gapSection = run {
            val settled = StockliteState.getInstance().forecastHistory
                .filter { it.kind == "PRE" && it.settled && !it.gapPct.isNaN() && !it.openPct.isNaN() }
            if (settled.size < 3) ""
            else {
                val recent = settled.takeLast(20)
                val hit = recent.count { it.openHit }
                val total = recent.size
                val pct = hit * 100 / total
                val rows = recent.takeLast(5).reversed().joinToString("<br/>") { r ->
                    val pred = ForecastService.gapState(r.gapPct)
                    val act  = ForecastService.gapState(r.openPct)
                    val c = if (r.openHit) up else dn
                    "· ${r.date.substring(5)} ${L10n.gapStateLabel(pred)}${"%+.2f".format(r.gapPct)} → " +
                        "${L10n.gapStateLabel(act)}${"%+.2f".format(r.openPct)} <b style='color:$c'>${if (r.openHit) "✅" else "❌"}</b>"
                }
                "<br/><b>${L10n.forecastGapTitle(total, pct, hit)}</b><br/>$rows"
            }
        }
        val dirStats = ForecastService.getStats()
        val dirSection = if (dirStats.dirSample >= 5 && !dirStats.dirHitRate.isNaN())
            "<br/>${L10n.forecastAccuracyTitle(dirStats.dirSample, dirStats.dirHitRate.toInt(), dirStats.dirHits)}"
        else ""
        val aiSection = lastAiAnalysis?.let { ai ->
            val safe = ai.replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br/>")
            "<br/><b>${L10n.lblAiAnalysis}</b>：<div style='width:360px'>$safe</div>"
        } ?: ""
        chipForecast.toolTipText = "<html><b>${L10n.lblForecast}</b> ${f.date}（隐含跳空 ${if (f.gapPct.isNaN()) "--" else "%+.2f%%".format(f.gapPct)}，全天倾向 ${"%+.0f".format(f.score)}，-100~+100）<br/>" +
            f.factors.joinToString("<br/>") { factor ->
                if (factor.score.isNaN()) "· ${factor.name}：${factor.detail.ifEmpty { "数据缺失" }}"
                else {
                    val c = if (factor.score >= 0) up else dn
                    "· ${factor.name}：${factor.detail}　<b style='color:$c'>${"%+.1f".format(factor.score)}</b>"
                }
            } +
            gapSection +
            dirSection +
            aiSection +
            "<br/><span style='color:$dim'>${L10n.forecastDisclaimer}</span></html>"
    }

    private fun updateSentimentUI(snap: SentimentSnapshot?) {
        if (snap == null || snap.score.isNaN()) {
            chipSentiment.text = "${L10n.lblSentiment} --"
            chipSentiment.toolTipText = null
            return
        }
        val tier = ForecastService.sentimentTier(snap.score)
        val dim = UiTheme.dimHex()
        val bright = UiTheme.isBright()
        val warm = if (bright) "#C05621" else "#ffa657"
        val cool = if (bright) "#2F6FDD" else "#69c0ff"
        val color = when (tier) {
            "overheated" -> if (bright) "#D32F2F" else "#ff6b6b"
            "hot"        -> warm
            "cold"       -> cool
            "freezing"   -> if (bright) "#1D4ED8" else "#4d8dff"
            else         -> dim
        }
        chipSentiment.text = "<html>${L10n.lblSentiment} <b style='color:$color'>${L10n.sentimentTierName(tier)} ${"%+.0f".format(snap.score)}</b></html>"
        chipSentiment.toolTipText = "<html><b>${L10n.lblSentiment}</b> ${snap.date}（得分 ${"%+.0f".format(snap.score)}，-100~+100）<br/>" +
            snap.factors.joinToString("<br/>") { factor ->
                if (factor.score.isNaN()) "· ${factor.name}：${factor.detail.ifEmpty { "数据缺失" }}"
                else {
                    val c = if (factor.score >= 0) warm else cool
                    "· ${factor.name}：${factor.detail}　<b style='color:$c'>${"%+.1f".format(factor.score)}</b>"
                }
            } +
            "<br/><span style='color:$dim'>${L10n.sentimentTipHint}</span></html>"
    }

    private fun updateBreadthUI(d: MarketBreadthData,
                                times: MarketDataService.BreadthDataTimes =
                                    MarketDataService.BreadthDataTimes(0,0,0,0,0,0,0)) {
        lastBreadth = d
        val up = colorHex(QuoteRenderer.positiveColor(StockliteState.getInstance().colorScheme) ?: table.foreground)
        val dn = colorHex(QuoteRenderer.negativeColor(StockliteState.getInstance().colorScheme) ?: table.foreground)
        val dim = UiTheme.dimHex()

        chipBreadth.text =
            if (d.upCount != null && d.downCount != null && d.flatCount != null)
                "<html>${L10n.lblAdvanceDecline} <b style='color:$up'>↑${d.upCount}</b> <b style='color:$dn'>↓${d.downCount}</b> ${d.flatCount}</html>"
            else "${L10n.lblAdvanceDecline} --"
        // 两颗 chip 都可点开涨跌分布卡片，提示里带上入口说明
        chipBreadth.toolTipText = distChipTooltip(dataTimeTooltip(times.advDec))

        chipLimits.text =
            if (d.limitUpCount != null && d.limitDownCount != null)
                "<html>${L10n.lblLimitCounts} <b style='color:$up'>${d.limitUpCount}</b>/<b style='color:$dn'>${d.limitDownCount}</b></html>"
            else "${L10n.lblLimitCounts} --"
        chipLimits.toolTipText =
            if (d.limitUpCount != null && d.limitDownCount != null)
                "<html><b>${L10n.lblLimitCounts}</b> " +
                    "<b style='color:$up'>${d.limitUpCount}</b> / <b style='color:$dn'>${d.limitDownCount}</b>" +
                    (d.limitDataDate?.let { "<br/>${L10n.ttLimitDataDate(it)}" } ?: "") +
                    "<br/>${L10n.ttLimitSource}" +
                    "<br/>${L10n.ttLimitScope}" +
                    "<br/>· ${L10n.ttLimitSealedOnly}" +
                    "<br/>· ${L10n.ttLimitDiffHint}" +
                    "<br/><span style='color:$dim'>${dataTimeHtml(times.limits)}</span>" +
                    "<br/>${L10n.distChipTip}</html>"
            else distChipTooltip(dataTimeTooltip(times.limits))

        chipCapTier.text =
            if (d.largeCapPct != null && d.midCapPct != null && d.smallCapPct != null) "<html>" +
                "大${pctSpan(d.largeCapPct, up, dn)} 中${pctSpan(d.midCapPct, up, dn)} 小${pctSpan(d.smallCapPct, up, dn)}</html>"
            else "大/中/小盘 --"
        chipCapTier.toolTipText = dataTimeTooltip(times.capTier)

        chipFlow.text =
            if (d.mainNetInflow != null) "<html>${L10n.lblMainFlow} ${flowSpan(d.mainNetInflow, up, dn)}</html>"
            else "${L10n.lblMainFlow} --"
        chipFlow.toolTipText = dataTimeTooltip(times.flow)

        // 成交额 chip：金额与同期变化拆成两颗 chip——宽度够放金额就显示金额，
        // 够放变化再显示变化（与上一交易日截至同一时刻对比：增量=放量，缩量=缩量）
        if (d.totalTurnover != null) {
            val todayTxt = fmtYuanBig(d.totalTurnover)
            chipTurnover.text = "${L10n.lblTotalTurnover} $todayTxt"
            // 各市场成交额明细（仅本次真实取到时展示，与总量同口径）
            val mktHtml = listOfNotNull(
                d.shTurnover?.let { "${L10n.ttMktSh} ${fmtYuanBig(it)}" },
                d.szTurnover?.let { "${L10n.ttMktSz} ${fmtYuanBig(it)}" },
                d.bjTurnover?.let { "${L10n.ttMktBj} ${fmtYuanBig(it)}" }
            ).takeIf { it.isNotEmpty() }?.joinToString(" · ", prefix = "<br/>") ?: ""
            val prev = d.prevTurnoverSameTime?.takeIf { it > 0 }
            val deltaHtml = prev?.let { p ->
                val delta = d.totalTurnover - p
                val pct   = delta / p * 100
                val label = if (delta >= 0) L10n.ttVolUp else L10n.ttVolDown
                "$label ${flowSpan(delta, up, dn)} ${pctSpan(pct, up, dn)}"
            } ?: ""
            chipTurnoverDelta.text = if (deltaHtml.isEmpty()) "" else "<html>$deltaHtml</html>"
            chipTurnoverDelta.toolTipText = if (prev != null) {
                "<html>${L10n.ttTodayCum} $todayTxt$mktHtml" +
                    "<br/>${L10n.ttPrevSameTime.replace("{0}", d.prevTurnoverDate ?: "")} ${fmtYuanBig(prev)}" +
                    "<br/>$deltaHtml</html>"
            } else null
            chipTurnover.toolTipText =
                "<html>${L10n.ttTodayCum} $todayTxt$mktHtml" +
                    (if (prev != null)
                        "<br/>${L10n.ttPrevSameTime.replace("{0}", d.prevTurnoverDate ?: "")} ${fmtYuanBig(prev)}<br/>$deltaHtml"
                     else "") +
                    "<br/><span style='color:$dim'>${dataTimeTooltip(times.turnover)}</span></html>"
        } else {
            chipTurnover.text        = "${L10n.lblTotalTurnover} --"
            chipTurnover.toolTipText = null
            chipTurnoverDelta.text   = ""
            chipTurnoverDelta.toolTipText = null
        }

        // 只展示"当日净操作"（Δ空-Δ多，正=净加空）；持仓存量和分品种明细移到悬浮提示
        chipFuturesPosition.text = d.futuresPosition?.let { fp ->
            val citicOp = fp.citicShortChange - fp.citicLongChange
            val mainOp  = fp.mainForceShortChange - fp.mainForceLongChange
            if (citicOp.isFinite() && mainOp.isFinite())
                "<html>${L10n.lblFuturesPosition}(${fp.tradeDate}) " +
                    "${L10n.lblCitic}${netOpSpan(citicOp, up, dn)} ${L10n.lblMainForce}${netOpSpan(mainOp, up, dn)}</html>"
            else "${L10n.lblFuturesPosition} --"
        } ?: "${L10n.lblFuturesPosition} --"
        chipFuturesPosition.toolTipText = d.futuresPosition?.let { fp ->
            val citicNet = fp.citicLong - fp.citicShort
            val mainNet  = fp.mainForceLong - fp.mainForceShort
            fun net(v: Double) = "${if (v >= 0) "净多" else "净空"}${"%.0f".format(kotlin.math.abs(v))}手"
            "<html>当前持仓：${L10n.lblCitic}${net(citicNet)}，${L10n.lblMainForce}${net(mainNet)}" +
                (if (fp.citicByVariety.isNotEmpty())
                    "<br/>${L10n.lblCitic}${L10n.tipVarietyDetail}：<br/>" +
                        fp.citicByVariety.joinToString("<br/>") { v ->
                            val label = if (v.netAddShort >= 0) "净加空" else "净加多"
                            "${v.code} ${StealthName.display(v.name)}：$label${"%.0f".format(kotlin.math.abs(v.netAddShort))}手"
                        }
                 else "") +
                "<br/><span style='color:$dim'>${dataTimeTooltip(times.futures)}</span></html>"
        } ?: dataTimeTooltip(times.futures)

        val sectorTimeTooltip = dataTimeTooltip(times.sector)
        updateSectorCells(topSectorCells, d.topSectors, up, dn, sectorTimeTooltip)
        updateSectorCells(bottomSectorCells, d.bottomSectors, up, dn, sectorTimeTooltip)
        // 分布卡片的涨/平/跌合计与比例条取自这里的数据，需随之重绘
        if (distVisible) renderDist()
    }

    private fun updateSectorCells(cells: List<JLabel>, sectors: List<SectorPct>,
                                   up: String, dn: String, timeTooltip: String = "") {
        cells.forEachIndexed { i, cell ->
            val s = sectors.getOrNull(i)
            cell.text = if (s != null) "<html>${StealthName.display(s.name)} ${pctSpan(s.pct, up, dn)}</html>" else "--"
            cell.toolTipText = if (s != null && timeTooltip.isNotEmpty()) timeTooltip else null
        }
    }

    private fun pctSpan(pct: Double, upHex: String, dnHex: String): String {
        val color = if (pct >= 0) upHex else dnHex
        val sign  = if (pct >= 0) "+" else ""
        return "<b style='color:$color'>$sign${"%.2f".format(pct)}%</b>"
    }

    private fun flowSpan(v: Double, upHex: String, dnHex: String): String {
        val color = if (v >= 0) upHex else dnHex
        val sign  = if (v >= 0) "+" else ""
        return "<b style='color:$color'>$sign${fmtYuanBig(v)}</b>"
    }

    /** 当日净操作显示：正=净加空（跌色，看空倾向），负=净加多（涨色），如 "加空3551手" / "加多769手" */
    private fun netOpSpan(netAddShort: Double, upHex: String, dnHex: String): String {
        val bearish = netAddShort >= 0
        val color = if (bearish) dnHex else upHex
        val label = if (bearish) "加空" else "加多"
        return "<b style='color:$color'>$label${"%.0f".format(kotlin.math.abs(netAddShort))}手</b>"
    }

    private fun colorHex(color: Color): String = String.format("#%06X", color.rgb and 0xFFFFFF)

    private fun fmtYuanBig(v: Double): String {
        val abs = kotlin.math.abs(v)
        return when {
            abs >= 1e12 -> "%.2f万亿".format(v / 1e12)
            abs >= 1e8  -> "%.1f亿".format(v / 1e8)
            abs >= 1e4  -> "%.1f万".format(v / 1e4)
            else        -> "%.0f".format(v)
        }
    }

    private fun buildAiContext(): String {
        if (quotes.isEmpty()) return ""
        val sb = StringBuilder("全球指数行情（共 ${quotes.size} 个，标注[延迟]的约有15分钟延迟）:\n")
        lastBreadth?.let { d ->
            sb.append("A股大盘概览：")
            if (d.upCount != null && d.downCount != null && d.flatCount != null)
                sb.append("涨${d.upCount}/跌${d.downCount}/平${d.flatCount}家 ")
            if (d.limitUpCount != null && d.limitDownCount != null)
                sb.append("涨停${d.limitUpCount}/跌停${d.limitDownCount}家 ")
            if (d.totalTurnover != null) {
                sb.append("三市成交额${fmtYuanBig(d.totalTurnover)}")
                val mkt = listOfNotNull(
                    d.shTurnover?.let { "沪${fmtYuanBig(it)}" },
                    d.szTurnover?.let { "深${fmtYuanBig(it)}" },
                    d.bjTurnover?.let { "北${fmtYuanBig(it)}" }
                )
                if (mkt.isNotEmpty()) sb.append("（${mkt.joinToString("、")}）")
                d.prevTurnoverSameTime?.takeIf { it > 0 }?.let { prev ->
                    val delta = d.totalTurnover!! - prev
                    sb.append("(上一交易日同期${fmtYuanBig(prev)}，${if (delta >= 0) "放量" else "缩量"}${fmtYuanBig(kotlin.math.abs(delta))})")
                }
                sb.append(" ")
            }
            if (d.largeCapPct != null && d.midCapPct != null && d.smallCapPct != null)
                sb.append("大盘${"%.2f".format(d.largeCapPct)}%/中盘${"%.2f".format(d.midCapPct)}%/小盘${"%.2f".format(d.smallCapPct)}% ")
            if (d.topSectors.isNotEmpty())
                sb.append("领涨板块TOP${d.topSectors.size}：${d.topSectors.joinToString("、") { "${StealthName.display(it.name)}${"%.2f".format(it.pct)}%" }} ")
            if (d.bottomSectors.isNotEmpty())
                sb.append("领跌板块TOP${d.bottomSectors.size}：${d.bottomSectors.joinToString("、") { "${StealthName.display(it.name)}${"%.2f".format(it.pct)}%" }} ")
            if (d.mainNetInflow != null) sb.append("主力资金净${if (d.mainNetInflow >= 0) "流入" else "流出"}${fmtYuanBig(kotlin.math.abs(d.mainNetInflow))} ")
            d.futuresPosition?.let { fp ->
                val citicNet = fp.citicLong - fp.citicShort
                val mainNet  = fp.mainForceLong - fp.mainForceShort
                fun chg(l: Double, s: Double) =
                    if (l.isFinite() && s.isFinite()) "（较上一交易日多单${"%+.0f".format(l)}/空单${"%+.0f".format(s)}）" else ""
                sb.append("股指期货龙虎榜(${fp.tradeDate}收盘后，四大期指IH/IF/IC/IM全合约合计)：" +
                    "中信净${if (citicNet >= 0) "多" else "空"}${"%.0f".format(kotlin.math.abs(citicNet))}手" +
                    chg(fp.citicLongChange, fp.citicShortChange) +
                    "，前20名会员合计净${if (mainNet >= 0) "多" else "空"}${"%.0f".format(kotlin.math.abs(mainNet))}手" +
                    chg(fp.mainForceLongChange, fp.mainForceShortChange))
                if (fp.citicByVariety.isNotEmpty()) {
                    sb.append("；中信分品种：" + fp.citicByVariety.joinToString("、") { v ->
                        "${StealthName.display(v.name)}净加${if (v.netAddShort >= 0) "空" else "多"}${"%.0f".format(kotlin.math.abs(v.netAddShort))}手"
                    })
                }
            }
            sb.appendLine().appendLine()
        }
        for (q in quotes) {
            val sign   = if (q.changePercent >= 0) "+" else ""
            val status = if (q.isOpen) "[交易中]" else "[休市]"
            val delay  = if (q.isDelayed) "[延迟]" else ""
            sb.appendLine("- ${q.name}: ${"%.2f".format(q.value)}  $sign${"%.2f".format(q.changePercent)}%  $status$delay")
        }
        return sb.toString().trim()
    }

    /** 数据时间 HTML 片段（不含外层 html，可嵌入复合 tooltip）；ts<=0 表示"从未成功获取" */
    private fun dataTimeHtml(ts: Long): String {
        if (ts <= 0) return "数据来源：从未成功获取"
        val shZone  = java.time.ZoneId.of("Asia/Shanghai")
        val today   = java.time.LocalDate.now(shZone)
        val tsDate  = java.time.Instant.ofEpochMilli(ts).atZone(shZone).toLocalDate()
        val fmt     = java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(shZone)
        val timeStr = fmt.format(java.time.Instant.ofEpochMilli(ts))
        return if (tsDate == today) "数据时间：$timeStr"
               else "数据时间：<b style='color:#f9a825'>$timeStr（非今日）</b>"
    }

    /** 格式化数据时间戳为 tooltip 字符串；0 表示"从未成功获取" */
    private fun dataTimeTooltip(ts: Long): String {
        if (ts <= 0) return "数据来源：从未成功获取"
        val body = dataTimeHtml(ts)
        return if (body.contains("<b")) "<html>$body</html>" else body
    }

    /** 涨跌家数 / 涨跌停 chip 的悬浮提示：数据时间 + 分布卡片入口说明 */
    private fun distChipTooltip(base: String): String =
        if (base.startsWith("<html>")) base.replace("</html>", "<br/>${L10n.distChipTip}</html>")
        else "<html>$base<br/>${L10n.distChipTip}</html>"

    private fun configuredBaseMs(): Int =
        (StockliteState.getInstance().refreshIntervalGlobal * 1000).coerceAtLeast(MIN_INTERVAL_MS)

    private fun startTimer() {
        configuredIntervalMs = configuredBaseMs()
        currentIntervalMs = configuredIntervalMs
        refreshTimer = Timer(currentIntervalMs) { fetchAsync() }.also { it.isRepeats = true; it.start() }
    }

    private fun restartTimer() {
        refreshTimer?.stop()
        refreshTimer = Timer(currentIntervalMs) { fetchAsync() }.also { it.isRepeats = true; it.start() }
    }

    /** 工具窗口销毁时释放全部跨重建存活的注册与重资源（StocklitePanel.dispose 级联调用） */
    fun dispose() {
        refreshTimer?.stop()
        breadthTimer?.stop()
        chartPanel.disposeResources()
        aiPanel.dispose()
        val st = StockliteState.getInstance()
        st.removeLanguageListener(this)
        st.removeRefreshIntervalListener(this)
    }
}
