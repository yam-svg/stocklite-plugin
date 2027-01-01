package com.stocklite.plugin.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.Messages
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.AiAnalysisService
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.FxRateService
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.service.PortfolioWatcherService
import com.stocklite.plugin.service.StockDeviationService
import com.stocklite.plugin.state.*
import com.stocklite.plugin.ui.common.QuoteColumnType
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.ui.dialogs.AddStockDialog
import com.stocklite.plugin.ui.dialogs.AddTradeRecordDialog
import com.stocklite.plugin.ui.dialogs.BatchImportStockDialog
import com.stocklite.plugin.ui.dialogs.ClosePositionDialog
import com.stocklite.plugin.ui.dialogs.FundHoldingsDialog
import com.stocklite.plugin.ui.dialogs.ManageGroupsDialog
import com.stocklite.plugin.ui.dialogs.SetAlertDialog
import com.stocklite.plugin.ui.dialogs.StockDetailDialog
import com.stocklite.plugin.ui.dialogs.PortfolioPnlDialog
import com.stocklite.plugin.ui.dialogs.TradeHistoryDialog
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.centerTableHeader
import com.stocklite.plugin.ui.common.viewColumn
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.CurrencyUtil
import com.stocklite.plugin.util.MarketTimeUtil
import com.stocklite.plugin.util.PortfolioCalc
import com.stocklite.plugin.util.StealthName
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import com.intellij.ide.BrowserUtil
import javax.swing.*
import javax.swing.event.TableColumnModelEvent
import javax.swing.event.TableColumnModelListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter
import com.stocklite.plugin.ui.common.TriStateRowSorter

class StockPanel : JPanel(BorderLayout()),
    StockliteState.ColumnSettingsListener,
    StockliteState.LanguageListener,
    StockliteState.RefreshIntervalListener,
    StockliteState.DataChangeListener {

    private val chartPanel = InlineChartPanel()
    private val aiPanel    = AiAnalysisPanel(AiAnalysisService.promptForStock)

    /** changePercent 列的值包装：主涨跌幅 + 可选的盘前/盘后信息 + 可选的 A 股集合竞价标记 / 封单手数 */
    private data class ChangePctValue(
        val changePct: Double,
        val extPct: Double?,
        val session: ExtendedSession?,
        val auction: Boolean = false,
        val sealLots: Long? = null
    )

    /** 能正确渲染 ChangePctValue 的 renderer（主行着色 + 盘前/盘后、集合竞价小字行） */
    private inner class ChangePctRenderer : QuoteRenderer(QuoteColumnType.PCT) {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?,
            isSelected: Boolean, hasFocus: Boolean,
            row: Int, column: Int
        ): java.awt.Component {
            val wrapped = value as? ChangePctValue
            val mainPct = wrapped?.changePct ?: (value as? Double)
            val comp = super.getTableCellRendererComponent(table, mainPct ?: value, isSelected, hasFocus, row, column)
                    as javax.swing.JLabel
            // 有效行情下 0% 正常显示 0.00%；无行情/停牌时透传 "--"
            val mainText = mainPct?.let { Fmt.pctSigned(it) } ?: "--"
            if (mainPct != null) comp.text = mainText
            if (!isSelected && mainPct != null && !mainPct.isFinite()) comp.foreground = QuoteRenderer.FLAT

            // 涨跌停封单：与涨跌幅同行小字（优先于竞价标记，封板信息更有价值）
            if (wrapped?.sealLots != null) {
                val hex = "#%02x%02x%02x".format(comp.foreground.red, comp.foreground.green, comp.foreground.blue)
                comp.text = "<html><center>" +
                    "<span style='color:$hex'>$mainText</span>" +
                    " <span style='font-size:85%;color:gray'>${L10n.sealText(wrapped.sealLots!!)}</span>" +
                    "</center></html>"
                return comp
            }

            // 集合竞价：标记与涨跌幅同行显示（拆行会被行高截断）
            if (wrapped != null && wrapped.auction) {
                val hex = "#%02x%02x%02x".format(comp.foreground.red, comp.foreground.green, comp.foreground.blue)
                comp.text = "<html><center>" +
                    "<span style='color:$hex'>$mainText</span>" +
                    " <span style='font-size:85%;color:gray'>${L10n.lblAuction}</span>" +
                    "</center></html>"
                return comp
            }

            // 美股盘前/盘后：与涨跌幅同行灰色小字（同封单样式，保持单行行高）
            val subText = when {
                wrapped == null -> null
                wrapped.extPct != null && wrapped.session != null -> {
                    val sessionLabel = when (wrapped.session) {
                        ExtendedSession.PRE_MARKET  -> L10n.lblPreMarket
                        ExtendedSession.POST_MARKET -> L10n.lblPostMarket
                    }
                    val sign = if (wrapped.extPct >= 0) "+" else ""
                    "$sessionLabel $sign${"%.2f".format(wrapped.extPct)}%"
                }
                else -> null
            }
            if (subText != null) {
                val hex = "#%02x%02x%02x".format(comp.foreground.red, comp.foreground.green, comp.foreground.blue)
                comp.text = "<html><center>" +
                    "<span style='color:$hex'>$mainText</span>" +
                    " <span style='font-size:85%;color:gray'>$subText</span>" +
                    "</center></html>"
            }
            return comp
        }
    }

    /** 名称列 renderer：临近财报时在名称后附加彩色圆点 */
    private inner class EarningsNameRenderer : QuoteRenderer(QuoteColumnType.PLAIN) {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): java.awt.Component {
            val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                as javax.swing.JLabel
            val modelRow = try { table.convertRowIndexToModel(row) } catch (_: Exception) { row }
            val dot = earningsDotMap[modelRow]
            if (dot != null) {
                comp.text = "<html>${value ?: ""}  <span style='color:$dot'>●</span></html>"
            }
            return comp
        }
    }

    /** 分组列 renderer：分组名按普通文本渲染（仍可点击）；未分组显示占位符 */
    private inner class GroupRenderer : QuoteRenderer(QuoteColumnType.PLAIN) {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): Component {
            val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
                as javax.swing.JLabel
            val text = value as? String ?: ""
            if (text.isEmpty()) {
                comp.text = "—"
                if (!isSelected) comp.foreground = QuoteRenderer.FLAT
            } else {
                comp.text = text
            }
            return comp
        }
    }

    /** 偏离值列 renderer：无数据显示 "--"（灰色）；默认普通文字色，设置开启后跟随涨跌幅颜色 */
    private inner class DeviationRenderer : QuoteRenderer(QuoteColumnType.PCT) {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): java.awt.Component {
            val comp = super.getTableCellRendererComponent(
                table, if (value is Double) value else null, isSelected, hasFocus, row, column
            ) as javax.swing.JLabel
            if (value !is Double) {
                comp.text = "--"
            } else if (!isSelected && !state.deviationFollowsColor) {
                comp.foreground = table.foreground
            }
            return comp
        }
    }

    private companion object {
        /** 分组列多标签分隔符：渲染与点击命中计算共用，保证两者排版一致 */
        const val GROUP_TAG_SEP = " · "
        /** 自选股偏离值列 key（与短线题材同口径：N 日涨幅 − 同期基准指数涨幅） */
        val DEV_COL_KEYS = listOf("dev5", "dev10", "dev20", "dev30")
        /** 名称列自适应宽度：默认下限、单元格左右留白与财报圆点余量、上限（防超长名称挤占整表） */
        const val NAME_COL_BASE_WIDTH = 100
        const val NAME_COL_PADDING = 28
        const val NAME_COL_MAX_WIDTH = 280
    }

    private data class ColDef(
        val key: String, val title: String, val type: QuoteColumnType,
        val getValue: (StockData, StockQuote?) -> Any?
    )

    private val allCols get() = listOf(
        ColDef("name",         L10n.colName,      QuoteColumnType.PLAIN)    { s, _  ->
            val name = StealthName.display(s.alias.ifBlank { s.name })
            if (state.showStockCodeInName) "$name (${s.symbol})" else name
        },
        ColDef("symbol",       L10n.colSymbol,    QuoteColumnType.PLAIN)    { s, _  -> s.symbol },
        ColDef("group",        L10n.colGroup,     QuoteColumnType.PLAIN)    { s, _  ->
            groupTagsOf(s).joinToString(GROUP_TAG_SEP) { it.second }
        },
        ColDef("quantity",     L10n.colQty,       QuoteColumnType.QTY)      { s, _  -> s.quantity },
        ColDef("cost",         L10n.colCost,      QuoteColumnType.PRICE)    { s, _  ->
            PortfolioCalc.displayCost(s, state.getTradeRecordsForStock(s.id))
        },
        ColDef("price",        L10n.colPrice,     QuoteColumnType.PRICE)    { _, q  -> q?.price ?: 0.0 },
        ColDef("currency",     L10n.colCurrency,  QuoteColumnType.PLAIN)    { s, _  -> PortfolioCalc.currencyOf(s.symbol) },
        ColDef("changePercent",L10n.colChangePct, QuoteColumnType.PCT)      { _, q  ->
            // 停牌/未开盘等尚无成交的标的显示 "--"；正常交易涨跌 0% 显示 0.00%
            if (q == null || !q.hasTrade) "--" else {
                val pct = q.changePercent
                when {
                    q.sealLots != null && state.enableSealLots -> ChangePctValue(pct, null, null, auction = q.isAuction, sealLots = q.sealLots)
                    q.isAuction -> ChangePctValue(pct, null, null, auction = true)
                    q.extendedSession != null -> ChangePctValue(pct, q.extendedChangePercent, q.extendedSession)
                    else -> pct
                }
            }
        },
        ColDef("dev5",         L10n.colDev5,      QuoteColumnType.PCT)      { s, _  -> StockDeviationService.cached(s.symbol)?.dev5 },
        ColDef("dev10",        L10n.colDev10,     QuoteColumnType.PCT)      { s, _  -> StockDeviationService.cached(s.symbol)?.dev10 },
        ColDef("dev20",        L10n.colDev20,     QuoteColumnType.PCT)      { s, _  -> StockDeviationService.cached(s.symbol)?.dev20 },
        ColDef("dev30",        L10n.colDev30,     QuoteColumnType.PCT)      { s, _  -> StockDeviationService.cached(s.symbol)?.dev30 },
        ColDef("marketValue",  L10n.colValue,     QuoteColumnType.VALUE)    { s, q  -> (q?.price ?: 0.0) * s.quantity },
        ColDef("marketValueCny", L10n.colValueCny, QuoteColumnType.VALUE)   { s, q  -> PortfolioCalc.marketValueCny(s, q) },
        ColDef("dayPnl",       L10n.colDayPnl,    QuoteColumnType.PNL)      { s, q  ->
            val prev = q?.prevClose ?: 0.0
            val p    = q?.price     ?: 0.0
            if (p > 0 && prev > 0) (p - prev) * s.quantity else 0.0
        },
        ColDef("dayPnlCny",    L10n.colDayPnlCny, QuoteColumnType.PNL)      { s, q  -> PortfolioCalc.dayPnlCny(s, q) },
        ColDef("pnl",          L10n.colPnl,       QuoteColumnType.PNL)      { s, q  ->
            PortfolioCalc.totalPnl(s, q, state.getTradeRecordsForStock(s.id))
        },
        ColDef("pnlCny",       L10n.colPnlCny,    QuoteColumnType.PNL)      { s, q  ->
            PortfolioCalc.totalPnlCny(s, q, state.getTradeRecordsForStock(s.id))
        },
        ColDef("pnlPercent",   L10n.colPnlPct,   QuoteColumnType.PCT)      { s, q  ->
            PortfolioCalc.pnlPercent(s, q, state.getTradeRecordsForStock(s.id))
        },
    )

    private var visibleCols: List<ColDef> = emptyList()
    /** 重建列结构时会程序化 moveColumn：此标志避免把回放过程记成用户拖动 */
    private var restoringColumnOrder = false
    /** fireTableStructureChanged 复用同一列模型，监听器只装一次，避免每次重建累积 */
    private var columnModelListenerInstalled = false
    private val state get() = StockliteState.getInstance()
    private var currentGroupId = SystemGroups.ALL_STOCK_ID
    private var rows: List<Pair<StockData, StockQuote?>> = emptyList()
    private val quotes = mutableMapOf<String, StockQuote>()

    // ── 行内分时盘口（key=StockData.id）──
    private val expandedBookIds = linkedSetOf<String>()
    private val inlineBookPanels = linkedMapOf<String, IntradayBookPanel>()
    private var bookTimer: Timer? = null
    private val bookFetching = java.util.concurrent.atomic.AtomicBoolean(false)
    private val bookBaseLoading = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val bookBaseRetryAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** 各股基准的成功拉取时间：盘中每分钟重取一次，避免实时拼接拉出长直线 */
    private val inlineBookBaseAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val inlineBookBaseRefreshMs = 60_000L
    /** 财报日期缓存：纯6位代码 -> (上次财报日, 下次财报日)，当日缓存，不跨天 */
    private val earningsCache = mutableMapOf<String, Pair<String?, String?>>()
    private var earningsCacheDate = ""
    /** modelRow -> tooltip HTML */
    private val earningsTooltipMap = mutableMapOf<Int, String>()
    /** modelRow -> 小红点/橙点颜色（临近财报） */
    private val earningsDotMap = mutableMapOf<Int, String>()
    /** 偏离值异步计算单飞标记 */
    private val devFetching = java.util.concurrent.atomic.AtomicBoolean(false)

    private val tableModel = object : AbstractTableModel() {
        override fun getRowCount()            = rows.size
        override fun getColumnCount()         = visibleCols.size
        override fun getColumnName(col: Int)  = visibleCols[col].title
        override fun isCellEditable(r: Int, c: Int) = false
        override fun getColumnClass(col: Int): Class<*> {
            if (col >= visibleCols.size) return String::class.java
            val colDef = visibleCols[col]
            // changePercent 列的值可能是 ChangePctValue、Double 或 "--"；偏离值列可能无数据（null）
            if (colDef.key == "changePercent" || colDef.key in DEV_COL_KEYS) return Any::class.java
            return if (colDef.type != QuoteColumnType.PLAIN) Double::class.java else String::class.java
        }
        override fun getValueAt(row: Int, col: Int): Any? {
            val (s, q) = rows[row]
            return visibleCols[col].getValue(s, q)
        }
    }

    private val table = object : JBTable(tableModel) {
        // 展开行下部让给分时盘口：单元格仍按正常行高绘制，多出的高度由面板覆盖
        override fun getCellRect(row: Int, column: Int, includeSpacing: Boolean): Rectangle {
            val rect = super.getCellRect(row, column, includeSpacing)
            val extra = inlineExtraForViewRow(row)
            if (extra > 0) rect.height = (rect.height - extra).coerceAtLeast(1)
            return rect
        }
    }
    private val groupCombo   = JComboBox<String>()
    private var updatingCombo = false
    private val summaryLabel   = JLabel("${L10n.lblTotalValue} --   ${L10n.lblTotalPnl} --").apply {
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        toolTipText = L10n.btnPortfolioPnl
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) { PortfolioPnlDialog().show() }
        })
    }
    private val statusLabel    = JLabel(MarketTimeUtil.getMarketStatusText())

    private lateinit var groupLbl:   JLabel
    private lateinit var manageBtn:  JButton
    private lateinit var addBtn:     JButton
    private lateinit var batchBtn:   JButton
    private lateinit var deleteBtn:  JButton
    private lateinit var upBtn:      JButton
    private lateinit var downBtn:    JButton
    private lateinit var refreshBtn: JButton
    private lateinit var pauseBtn:   JButton
    private lateinit var filterField: SearchTextField

    private var refreshTimer: Timer? = null

    /** 汇率更新后重算汇总与 CNY 列（回调可能来自后台线程，统一切回 EDT） */
    private val fxListener = FxRateService.Listener {
        SwingUtilities.invokeLater {
            // 不能 fireTableDataChanged：挂了 RowSorter 时会走 allRowsChanged 分支，清空自定义行高与选中，
            // 展开的盘口行会被压回默认高度、面板盖住后续行。只更新行值以保留行高与选中。
            if (rows.isNotEmpty()) tableModel.fireTableRowsUpdated(0, rows.size - 1)
            updateSummary()
        }
    }

    /** 非模态股票详情窗：单实例复用，关闭后释放引用 */
    private var detailDialog: StockDetailDialog? = null
    /** 暂停刷新：停止定时器并拦截所有行情拉取，恢复时立即刷新一次 */
    private var quoteRefreshPaused = false
    // 面板是否可见（用于生命周期优化）
    private var panelActive = true

    init {
        seedDefaults()
        state.addColumnListener(this)
        state.addLanguageListener(this)
        state.addRefreshIntervalListener(this)
        state.addDataChangeListener(this)
        FxRateService.addListener(fxListener)
        rebuildVisibleCols()
        setupTable()
        buildUI()
        restoreExpandedBooks()
        refreshGroups()
        scheduleRefresh()
        startBookPoller()

        // 生命周期：面板隐藏时暂停刷新
        addHierarchyListener { e ->
            val showing = isShowing
            // 先更新可见性再补建面板：syncInlineBookPanels 依赖 panelActive
            if (showing != panelActive) {
                panelActive = showing
                if (showing) fetchQuotesAsync()
            }
            // 首次显示时展开集合仍需在此补建面板
            if (showing) onShown()
        }
    }

    /** 首次挂到可显示层级时补建展开面板（标签页内容可能在工具窗口已可见后才创建） */
    override fun addNotify() {
        super.addNotify()
        SwingUtilities.invokeLater { if (isShowing) onShown() }
    }

    private fun onShown() {
        syncInlineBookPanels()
        val now = System.currentTimeMillis()
        inlineBookPanels.keys.toList().forEach { id ->
            val panel = inlineBookPanels[id] ?: return@forEach
            if (!panel.hasBase()) {
                loadInlineBookBase(id)
            } else if (now - (inlineBookBaseAt[id] ?: 0L) >= inlineBookBaseRefreshMs) {
                // 已有基准但已过期时强刷：切回标签页能看到离开期间的完整曲线
                loadInlineBookBase(id, force = true)
            }
        }
        fetchBookSnapshots(force = true)
    }

    private fun restoreExpandedBooks() {
        expandedBookIds.clear()
        expandedBookIds.addAll(state.expandedBookIds)
    }

    /**
     * 首次使用时内置一组示例股票，安装后标签页即有数据可看，
     * 也供新手指引点名演示（沪深300ETF 用于演示右键「基金持仓明细」）。
     * stocksDefaultsSeeded 置位后不再播种，用户删除的内置股票不会复活。
     * 在注册数据监听之前调用，避免播种过程中的 notify 打到未完成的 UI。
     */
    private fun seedDefaults() {
        if (state.stocksDefaultsSeeded) return
        // 播种标记与内置数据一起入库，避免其他窗口/进程首次打开时重复播种
        state.mutation {
            if (state.stocksDefaultsSeeded) return@mutation
            state.stocksDefaultsSeeded = true
            if (state.stocks.isNotEmpty() || state.stockGroups.isNotEmpty()) return@mutation
            val group = state.createStockGroup(L10n.stockDefaultGroup)
            state.createStock("sh600519", "贵州茅台",  listOf(group.id), 0.0, 0.0)
            state.createStock("sz300059", "东方财富",  listOf(group.id), 0.0, 0.0)
            state.createStock("sh510300", "沪深300ETF", listOf(group.id), 0.0, 0.0)
        }
    }

    override fun onColumnSettingsChanged() {
        rebuildVisibleCols()
        loadRows()
        restoreColumnWidths()
        fetchDeviationsAsync()
    }

    override fun onDataChanged() { refreshGroups() }

    override fun onLanguageChanged() {
        rebuildVisibleCols()
        refreshGroups()
        groupLbl.text   = L10n.lblGroup
        manageBtn.text  = L10n.btnManageGroups
        addBtn.text     = L10n.btnAddStock
        batchBtn.text   = L10n.btnBatchImport
        deleteBtn.text  = L10n.btnDeleteSelected(table.selectedRowCount)
        refreshBtn.text = L10n.btnRefresh
        inlineBookPanels.values.forEach { it.applyLanguage() }
        updatePauseUi()
        updateSummary()
        revalidate(); repaint()
    }

    override fun onRefreshIntervalChanged() {
        refreshTimer?.stop()
        scheduleRefresh()
        startBookPoller()
    }

    private fun rebuildVisibleCols() {
        val enabled = state.effectiveStockColumns()
        // 设置页保证至少勾选一列；这里再兜底按名称列显示，避免历史/导入的空配置生成零列表格
        visibleCols = allCols.filter { it.key in enabled }.ifEmpty { allCols.take(1) }
        tableModel.fireTableStructureChanged()
        val sorter = TriStateRowSorter(tableModel)
        // changePercent 列值为 ChangePctValue / Double / "--"（无成交），按数值排序且缺失值沉底
        visibleCols.indexOfFirst { it.key == "changePercent" }.takeIf { it >= 0 }?.let { colIdx ->
            sorter.setComparator(colIdx, Comparator<Any?> { a, b ->
                fun toDouble(v: Any?): Double? =
                    (v as? ChangePctValue)?.changePct ?: TriStateRowSorter.parseNum(v)
                val da = toDouble(a); val db = toDouble(b)
                when {
                    da != null && db != null -> da.compareTo(db)
                    da != null -> 1
                    db != null -> -1
                    else -> 0
                }
            })
        }
        // 偏离值列可空：缺失值按数值排序的最小值处理
        DEV_COL_KEYS.forEach { key ->
            visibleCols.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.let { colIdx ->
                sorter.setComparator(colIdx, TriStateRowSorter.numericComparator)
            }
        }
        table.rowSorter = sorter
        sorter.addRowSorterListener {
            adjustRowHeights()
            reanchorInlineBookPanels()
        }
        applyRenderers()
        restoreColumnWidths()
        applySavedColumnOrder()
        installColumnWidthListener()
        // fireTableStructureChanged 会重置全部自定义行高：恢复展开行高度并重新锚定面板
        adjustRowHeights()
        reanchorInlineBookPanels()
    }

    // 注意：columnModel.getColumn(i) 的 i 是视图序号，而 visibleCols 是模型序号；
    // 用户拖动列头后两者不再一致，必须经 viewColumn 映射，
    // 否则刷新数据时渲染器/列宽会挂错列（涨跌幅列显示 ChangePctValue 源码即此因）。
    private fun viewColumnOf(modelIndex: Int) = table.viewColumn(modelIndex)

    private fun applyRenderers() {
        visibleCols.forEachIndexed { i, col ->
            viewColumnOf(i)?.cellRenderer = when (col.key) {
                "changePercent" -> ChangePctRenderer()
                "name"          -> EarningsNameRenderer()
                "group"         -> GroupRenderer()
                in DEV_COL_KEYS -> DeviationRenderer()
                else            -> QuoteRenderer(col.type)
            }
        }
        applyNameColumnWidth()
    }

    /**
     * 名称列最小宽度跟随当前分组最长名称：AUTO_RESIZE 分配或手动往回拖都不会把名称压到截断，
     * 拖得更宽时仍保留用户宽度。不要在此重置 preferredWidth——每轮行情刷新都会调用，
     * 会把用户调好的列宽反复压回默认。
     */
    private fun applyNameColumnWidth() {
        val modelIndex = visibleCols.indexOfFirst { it.key == "name" }
        if (modelIndex < 0) return
        val col = viewColumnOf(modelIndex) ?: return
        val nameCol = visibleCols[modelIndex]
        val fm = table.getFontMetrics(table.font)
        val maxText = rows.maxOfOrNull { (s, q) -> fm.stringWidth(nameCol.getValue(s, q) as? String ?: "") } ?: 0
        val need = maxOf(maxText, fm.stringWidth(nameCol.title)) + NAME_COL_PADDING
        val minWidth = need.coerceIn(NAME_COL_BASE_WIDTH, NAME_COL_MAX_WIDTH)
        if (col.minWidth != minWidth) col.minWidth = minWidth
    }

    private fun restoreColumnWidths() {
        visibleCols.forEachIndexed { i, col ->
            val saved = state.getColumnWidth("stock.${col.key}")
            if (saved != null) viewColumnOf(i)?.preferredWidth = saved
        }
    }

    private fun installColumnWidthListener() {
        if (columnModelListenerInstalled) return
        columnModelListenerInstalled = true
        table.columnModel.addColumnModelListener(object : TableColumnModelListener {
            override fun columnMarginChanged(e: javax.swing.event.ChangeEvent) {
                visibleCols.forEachIndexed { i, col ->
                    val w = viewColumnOf(i)?.width ?: 0
                    if (w > 0) state.setColumnWidth("stock.${col.key}", w)
                }
            }
            override fun columnAdded(e: TableColumnModelEvent) {}
            override fun columnRemoved(e: TableColumnModelEvent) {}
            override fun columnMoved(e: TableColumnModelEvent) {
                if (restoringColumnOrder) return
                state.saveStockColumnOrder(currentViewColumnKeys())
            }
            override fun columnSelectionChanged(e: javax.swing.event.ListSelectionEvent) {}
        })
    }

    private fun currentViewColumnKeys(): List<String> =
        (0 until table.columnCount).mapNotNull { viewIdx ->
            visibleCols.getOrNull(table.convertColumnIndexToModel(viewIdx))?.key
        }

    /** 结构重建后按保存的视图顺序重排列；新出现的列追加到末尾 */
    private fun applySavedColumnOrder() {
        val visibleKeys = visibleCols.map { it.key }
        val saved = state.stockColumnOrder.filter { it in visibleKeys }
        if (saved.isEmpty()) return
        val desired = saved + visibleKeys.filter { it !in saved }
        restoringColumnOrder = true
        try {
            desired.forEachIndexed { target, key ->
                val modelIndex = visibleCols.indexOfFirst { it.key == key }
                if (modelIndex < 0) return@forEachIndexed
                val from = table.convertColumnIndexToView(modelIndex)
                if (from >= 0 && from != target && target < table.columnCount) table.moveColumn(from, target)
            }
        } finally {
            restoringColumnOrder = false
        }
    }

    private fun setupTable() {
        table.autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
        table.rowHeight = 24
        table.selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        centerTableHeader(table)

        // Delete/Backspace：删除当前选中的一只或多只股票（仅表格获得焦点时生效）
        val deleteActionKey = "stocklite.deleteSelectedStocks"
        table.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_DELETE, 0), deleteActionKey)
        table.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_SPACE, 0), deleteActionKey)
        table.actionMap.put(deleteActionKey, object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent) = deleteSelectedStocks()
        })

        // 左键：点击涨跌幅列展开图表；点击名称列对 ETF 弹出持仓明细
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val viewRow = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                // 展开行的行高包含行内面板：面板区域内的点击不触发行点击（图表/五档自带交互）
                val modelRowIdx = table.convertRowIndexToModel(viewRow)
                if (modelRowIdx in rows.indices && expandedBookIds.contains(rows[modelRowIdx].first.id)) {
                    val content = table.getCellRect(viewRow, 0, false)
                    if (e.point.y >= content.y + content.height) return
                }
                val viewCol = table.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
                if (SwingUtilities.isRightMouseButton(e)) return
                val modelRow = table.convertRowIndexToModel(viewRow)
                if (modelRow < 0 || modelRow >= rows.size) return
                val (s, q) = rows[modelRow]
                // 分组列：点在标签上→按该分组筛选；点在空白处→维护分组/切换系统视图
                if (columnKeyAt(viewCol) == "group") {
                    val gid = groupTagAt(s, viewRow, viewCol, e.point)
                    if (gid != null) switchToGroup(gid) else showGroupPopup(s, e)
                    return
                }
                when (table.getColumnName(viewCol)) {
                    L10n.colChangePct -> chartPanel.showChart(
                        displayName   = s.alias.ifBlank { s.name },
                        displaySymbol = s.symbol,
                        changePercent = q?.changePercent ?: 0.0,
                        prevClose     = q?.prevClose ?: 0.0,
                        fetchData     = { ChartDataService.getStockIntraday(s.symbol) },
                        market        = ChartDataService.stockMarketOf(s.symbol)
                    )
                    L10n.colName -> if (isEtfLike(s.symbol, s.name)) {
                        FundHoldingsDialog(
                            fundName = s.alias.ifBlank { s.name },
                            fundCode = toPureCode(s.symbol)
                        ).show()
                    }
                }
            }

            // 右键菜单
            override fun mousePressed(e: MouseEvent)  { if (SwingUtilities.isRightMouseButton(e)) showContextMenu(e) }
            override fun mouseReleased(e: MouseEvent) { if (SwingUtilities.isRightMouseButton(e)) showContextMenu(e) }
        })

        table.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val col     = table.columnAtPoint(e.point)
                val viewRow = table.rowAtPoint(e.point)
                val colKey  = if (col >= 0) columnKeyAt(col) else null
                val colName = if (col >= 0) table.getColumnName(col) else ""
                // 鼠标指针：分组列（可点击筛选/维护）、涨跌幅列和 ETF 名称列显示手形
                val isHandCursor = colKey == "group" || colName == L10n.colChangePct ||
                    (colName == L10n.colName && viewRow >= 0 && run {
                        val mr = try { table.convertRowIndexToModel(viewRow) } catch (_: Exception) { -1 }
                        mr >= 0 && mr < rows.size && rows[mr].first.let { isEtfLike(it.symbol, it.name) }
                    })
                table.cursor = if (isHandCursor) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                               else Cursor.getDefaultCursor()
                table.toolTipText = when {
                    colKey == "group" -> L10n.tipGroupCell
                    colKey in DEV_COL_KEYS -> L10n.tipStockDeviation
                    // 名称列：显示财报日期 tooltip
                    col >= 0 && colName == L10n.colName && viewRow >= 0 ->
                        earningsTooltipMap[table.convertRowIndexToModel(viewRow)]
                    else -> null
                }
            }
        })

        com.stocklite.plugin.ui.common.TableRowDragHandler.install(table) { from, to ->
            moveRowTo(from, to)
        }

        // 列宽/窗口尺寸变化时让行内面板铺满表格宽度
        table.addComponentListener(object : java.awt.event.ComponentAdapter() {
            override fun componentResized(e: java.awt.event.ComponentEvent) = reanchorInlineBookPanels()
        })
    }

    private fun showContextMenu(e: MouseEvent) {
        val viewRow = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
        // 右键落在已选区内时保留多选，落在选区外收敛为当前行
        if (!table.isRowSelected(viewRow)) table.setRowSelectionInterval(viewRow, viewRow)
        val modelRow = table.convertRowIndexToModel(viewRow)
        if (modelRow < 0 || modelRow >= rows.size) return
        val (s, q) = rows[modelRow]
        val selectedIds = selectedStockIds()

        val popup = JPopupMenu()

        popup.add(JMenuItem(L10n.btnStockDetail).also { it.addActionListener {
            showStockDetail(s)
        }})
        popup.add(JCheckBoxMenuItem(L10n.btnIntradayBook, expandedBookIds.contains(s.id)).apply {
            isEnabled = isCnSymbol(s.symbol)
            toolTipText = L10n.tipIntradayBook
            addActionListener { toggleInlineBook(s) }
        })
        popup.add(JCheckBoxMenuItem(
            L10n.menuStatusBarCarousel,
            state.isInStatusBarCarousel(StatusBarCarouselData.KIND_STOCK, s.symbol)
        ).apply {
            toolTipText = L10n.tipStatusBarCarousel
            addActionListener {
                StockliteState.getInstance()
                    .setStatusBarCarousel(StatusBarCarouselData.KIND_STOCK, s.symbol, isSelected)
            }
        })
        popup.addSeparator()

        popup.add(JMenuItem(L10n.btnEdit).also { it.addActionListener {
            AddStockDialog(defaultGroupId = s.groupId, groups = state.stockGroups, existingStock = s) {
                _, _, groupIds, cost, qty ->
                if (qty < 0) { JOptionPane.showMessageDialog(this, L10n.validationQtyNotNegative()); return@AddStockDialog }
                state.updateStock(s.id, cost, qty, groupIds)
                loadRows(); fetchQuotesAsync()
            }.show()
        }})

        // 分组子菜单：勾选/取消对全部选中股票生效，无需打开编辑弹窗
        popup.add(JMenu(L10n.colGroup).also { menu ->
            groupToggleItems(selectedIds).forEach { menu.add(it) }
            if (state.stockGroups.isNotEmpty()) menu.addSeparator()
            menu.add(newGroupMenuItem(selectedIds))
        })

        if (selectedIds.size > 1) {
            popup.add(JMenuItem(L10n.btnDeleteSelected(selectedIds.size)).also { it.addActionListener {
                deleteStocksWithConfirm(selectedIds)
            }})
        } else {
            popup.add(JMenuItem(L10n.btnDelete).also { it.addActionListener {
                deleteStocksWithConfirm(listOf(s.id))
            }})
        }

        popup.addSeparator()

        popup.add(JMenuItem(L10n.btnSetAlert).also { it.addActionListener {
            SetAlertDialog(s.symbol, s.name, q?.price ?: 0.0) { targetPrice, alertType ->
                state.createAlert(s.symbol, s.name, targetPrice, alertType)
            }.show()
        }})

        // 是否有有效提醒
        val alerts = state.getAlertsForSymbol(s.symbol)
        if (alerts.isNotEmpty()) {
            popup.add(JMenuItem("${L10n.btnDeleteAlert} (${alerts.size})").also { mi ->
                mi.addActionListener {
                    alerts.forEach { state.deleteAlert(it.id) }
                }
            })
        }

        popup.addSeparator()

        popup.add(JMenuItem(L10n.btnCopySymbol).also { it.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(s.symbol), null)
        }})
        popup.add(JMenuItem(L10n.btnCopyName).also { it.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(s.name), null)
        }})
        popup.add(JMenuItem(L10n.btnOpenBrowser).also { it.addActionListener {
            BrowserUtil.browse(buildStockUrl(s.symbol))
        }})
        popup.addSeparator()
        popup.add(JMenuItem(L10n.btnAddTrade).also { it.addActionListener {
            AddTradeRecordDialog(s, currentPrice = q?.price ?: 0.0) { input ->
                try {
                    state.addTradeRecordAndSync(s.id, s.symbol, s.name, input)
                    loadRows()
                    fetchQuotesAsync()
                } catch (ex: IllegalArgumentException) {
                    JOptionPane.showMessageDialog(this, ex.message,
                        L10n.dlgConfirmTitle, JOptionPane.ERROR_MESSAGE)
                }
            }.show()
        }})
        popup.add(JMenuItem(L10n.btnTradeHistory).also { it.addActionListener {
            TradeHistoryDialog(s) {
                loadRows()
                fetchQuotesAsync()
            }.show()
        }})
        // 清仓：仅持仓时显示
        if (s.quantity > 0) {
            popup.add(JMenuItem(L10n.btnClosePosition).also { it.addActionListener {
                val currentPrice = q?.price ?: 0.0
                ClosePositionDialog(s, currentPrice) { input ->
                    try {
                        state.addTradeRecordAndSync(s.id, s.symbol, s.name, input)
                        loadRows()
                        fetchQuotesAsync()
                    } catch (ex: IllegalArgumentException) {
                        JOptionPane.showMessageDialog(this, ex.message,
                            L10n.dlgConfirmTitle, JOptionPane.ERROR_MESSAGE)
                    }
                }.show()
            }})
        }
        // ETF/LOF/指数基金：显示持仓明细入口
        if (isEtfLike(s.symbol, s.name)) {
            popup.add(JMenuItem(L10n.btnFundHoldings).also { it.addActionListener {
                FundHoldingsDialog(
                    fundName = s.alias.ifBlank { s.name },
                    fundCode = toPureCode(s.symbol)
                ).show()
            }})
        }
        if (state.enableAiDeepAnalysis) {
            popup.addSeparator()
            popup.add(JMenuItem(L10n.btnAiDeepAnalysis).also { it.addActionListener {
                com.stocklite.plugin.ui.dialogs.AiDeepAnalysisDialog(
                    displayTitle = "${s.name} (${s.symbol})",
                    itemContext  = buildStockItemContext(s, q)
                ).show()
            }})
        }

        popup.show(table, e.x, e.y)
    }

    /** 当前选中的股票 id：视图行映射回模型行，被筛选隐藏的行不会误删 */
    private fun selectedStockIds(): List<String> =
        table.selectedRows.toList().mapNotNull { viewRow ->
            rows.getOrNull(table.convertRowIndexToModel(viewRow))?.first?.id
        }.distinct()

    private fun deleteSelectedStocks() = deleteStocksWithConfirm(selectedStockIds())

    private fun deleteStocksWithConfirm(ids: List<String>) {
        if (ids.isEmpty()) return
        val message = if (ids.size == 1) {
            val name = rows.firstOrNull { it.first.id == ids[0] }?.first?.name ?: ""
            L10n.dlgConfirmDelete(name)
        } else {
            L10n.dlgConfirmDeleteSelected(ids.size)
        }
        if (JOptionPane.showConfirmDialog(this, message, L10n.dlgConfirmTitle,
                JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        state.deleteStocks(ids)
        loadRows()
        applyEarningsTooltips()
    }

    /** 行情刷新会重建表格模型并清空选中，按 id 恢复（排序后行号会变，不能按行号恢复） */
    private fun restoreSelection(ids: Set<String>) {
        if (ids.isEmpty()) return
        val sm = table.selectionModel
        sm.valueIsAdjusting = true
        try {
            sm.clearSelection()
            rows.forEachIndexed { modelRow, (s, _) ->
                if (s.id !in ids) return@forEachIndexed
                val viewRow = try { table.convertRowIndexToView(modelRow) } catch (_: Exception) { -1 }
                if (viewRow >= 0) sm.addSelectionInterval(viewRow, viewRow)
            }
        } finally {
            sm.valueIsAdjusting = false
        }
    }

    private fun showStockDetail(s: StockData) {
        val name = s.alias.ifBlank { s.name }
        val existing = detailDialog
        // 最小化时 isShowing 也为 false，用窗口是否已销毁判断实例能否复用
        if (existing != null && existing.window?.isDisplayable == true) {
            existing.reload(s.symbol, name)
            existing.toFront()
            return
        }
        detailDialog = StockDetailDialog(s.symbol, name) { detailDialog = null }.also { it.show() }
    }

    private fun buildStockItemContext(s: StockData, q: StockQuote?): String {
        val sb = StringBuilder()
        sb.appendLine("名称：${s.name}")
        sb.appendLine("代码：${s.symbol}")
        if (q != null) {
            val sign = if (q.changePercent >= 0) "+" else ""
            sb.appendLine("现价：${"%.3f".format(q.price)}")
            sb.appendLine("涨跌幅：$sign${"%.2f".format(q.changePercent)}%")
            sb.appendLine("昨收：${"%.3f".format(q.prevClose)}")
            val records = state.getTradeRecordsForStock(s.id)
            val cost = PortfolioCalc.displayCost(s, records)
            if (cost != 0.0) {
                sb.appendLine("持仓成本：${"%.3f".format(cost)}")
                val pnlPct = PortfolioCalc.pnlPercent(s, q, records)
                val pSign  = if (pnlPct >= 0) "+" else ""
                sb.appendLine("持仓盈亏：$pSign${"%.2f".format(pnlPct)}%")
            }
        }
        return sb.toString().trim()
    }

    /**
     * 判断股票代码是否为 ETF/LOF/指数基金，可以用基金持仓明细接口查持仓。
     * 规则：A 股代码前缀匹配常见 ETF/LOF 号段，或名称含"ETF"/"LOF"/"指数"。
     */
    private fun isEtfLike(symbol: String, name: String): Boolean {
        // 同花顺指数名称常含"指数"，但不是基金，不能走基金持仓入口
        if (isThsIndex(symbol)) return false
        val code = symbol.lowercase()
        val etfPrefixes = listOf(
            "sh51", "sh15", "sh56", "sh58", "sh50",   // 沪市 ETF
            "sz15", "sz16", "sz18", "sz16"              // 深市 ETF/LOF
        )
        if (etfPrefixes.any { code.startsWith(it) }) return true
        val upperName = name.uppercase()
        return upperName.contains("ETF") || upperName.contains("LOF") ||
               upperName.contains("指数") || upperName.contains("增强")
    }

    /** 从 sh600519 / sz000858 / bj920001 格式提取纯6位代码 */
    private fun toPureCode(symbol: String): String =
        symbol.removePrefix("sh").removePrefix("sz").removePrefix("bj").removePrefix("hk")

    private fun buildStockUrl(symbol: String): String {
        return when {
            isThsIndex(symbol) ->
                MarketDataService.thsDetailUrl(symbol) ?: "https://q.10jqka.com.cn/"
            symbol.startsWith("sh") || symbol.startsWith("sz") -> {
                // 东方财富：SH600519 / SZ000858
                "https://quote.eastmoney.com/${symbol.uppercase()}.html"
            }
            symbol.startsWith("bj") -> {
                // 北交所：东财页面路径为小写 bj/920001（大写会 404）
                "https://quote.eastmoney.com/bj/${symbol.removePrefix("bj")}.html"
            }
            symbol.startsWith("hk") -> {
                // 港股：东方财富 HK00700
                val code = symbol.removePrefix("hk").padStart(5, '0')
                "https://quote.eastmoney.com/HK$code.html"
            }
            else ->
                "https://finance.yahoo.com/quote/$symbol"
        }
    }

    private fun buildUI() {
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
        groupLbl     = JLabel(L10n.lblGroup)
        manageBtn    = JButton(L10n.btnManageGroups)
        addBtn       = JButton(L10n.btnAddStock)
        batchBtn     = JButton(L10n.btnBatchImport)
        deleteBtn    = JButton(L10n.btnDeleteSelected(0))
        upBtn        = JButton("↑")
        downBtn      = JButton("↓")
        refreshBtn   = JButton(L10n.btnRefresh)
        pauseBtn     = JButton(L10n.btnPauseRefresh)
        filterField  = SearchTextField().also { it.preferredSize = Dimension(120, 26) }

        deleteBtn.isVisible = false
        upBtn.isVisible   = false
        downBtn.isVisible = false

        toolbar.add(groupLbl);  toolbar.add(groupCombo)
        toolbar.add(addBtn);    toolbar.add(refreshBtn); toolbar.add(pauseBtn)
        toolbar.add(manageBtn); toolbar.add(batchBtn)
        toolbar.add(deleteBtn)
        toolbar.add(upBtn);     toolbar.add(downBtn)
        // FlowLayout 顶部对齐：标签比输入框矮会显得偏上，拉齐到输入框高度让文字垂直居中
        val filterLbl = JLabel(L10n.lblFilter).apply {
            preferredSize = Dimension(preferredSize.width, filterField.preferredSize.height)
        }
        toolbar.add(filterLbl); toolbar.add(filterField)

        val bottomBar = JPanel(FlowLayout(FlowLayout.LEFT, 12, 2))
        bottomBar.add(summaryLabel)
        bottomBar.add(statusLabel)

        val centerWrapper = JPanel(BorderLayout())
        val tableScroll = JBScrollPane(table)
        // 横向滚动/视口尺寸变化时面板钉在可视区右侧，避免五档列被推到视口外
        tableScroll.viewport.addChangeListener { reanchorInlineBookPanels() }
        centerWrapper.add(tableScroll, BorderLayout.CENTER)
        centerWrapper.add(chartPanel, BorderLayout.SOUTH)

        val mainWrapper = JPanel(BorderLayout())
        mainWrapper.add(centerWrapper, BorderLayout.CENTER)
        mainWrapper.add(aiPanel,       BorderLayout.SOUTH)

        add(toolbar,     BorderLayout.NORTH)
        add(mainWrapper, BorderLayout.CENTER)
        add(bottomBar,   BorderLayout.SOUTH)

        // 快速筛选
        filterField.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
        })

        groupCombo.addActionListener {
            if (updatingCombo) return@addActionListener
            val idx = groupCombo.selectedIndex.takeIf { it >= 0 } ?: return@addActionListener
            currentGroupId = groupIdList()[idx]
            loadRows(); fetchQuotesAsync()
        }

        manageBtn.addActionListener {
            ManageGroupsDialog(
                groups   = state.stockGroups,
                onCreate = { name -> state.createStockGroup(name) },
                onRename = { id, name -> state.updateStockGroup(id, name) },
                onDelete = { id -> state.deleteStockGroup(id) },
                onDone   = { refreshGroups() }
            ).show()
        }

        addBtn.addActionListener {
            AddStockDialog(
                defaultGroupId = currentGroupId.takeIf { !isSystemGroup(it) } ?: state.stockGroups.firstOrNull()?.id ?: "",
                groups  = state.stockGroups,
                existingStock = null,
                existingSymbols = state.stocks.map { it.symbol }.toSet()
            ) { symbol, name, groupIds, cost, qty ->
                if (cost < 0) { JOptionPane.showMessageDialog(this, L10n.validationCostPositive()); return@AddStockDialog }
                if (qty < 0) { JOptionPane.showMessageDialog(this, L10n.validationQtyNotNegative()); return@AddStockDialog }
                if (state.stocks.any { it.symbol.equals(symbol, ignoreCase = true) }) {
                    JOptionPane.showMessageDialog(this, L10n.dlgStockAlreadyAdded, L10n.btnAddStock, JOptionPane.INFORMATION_MESSAGE)
                    return@AddStockDialog
                }
                state.createStock(symbol, name, groupIds, cost, qty)
                loadRows(); fetchQuotesAsync()
            }.show()
        }

        batchBtn.addActionListener { openBatchImport() }

        upBtn.addActionListener   { moveRow(-1) }
        downBtn.addActionListener { moveRow(+1) }
        refreshBtn.addActionListener { fetchQuotesAsync() }
        pauseBtn.addActionListener { toggleRefreshPaused() }
        deleteBtn.addActionListener { deleteSelectedStocks() }
        updatePauseUi()

        table.selectionModel.addListSelectionListener {
            val count = table.selectedRowCount
            upBtn.isVisible     = count == 1
            downBtn.isVisible   = count == 1
            deleteBtn.isVisible = count > 0
            deleteBtn.text      = L10n.btnDeleteSelected(count)
            toolbar.revalidate(); toolbar.repaint()
        }
    }

    private fun openBatchImport() {
        val defaultGid = currentGroupId.takeIf { !isSystemGroup(it) }
            ?: state.stockGroups.firstOrNull()?.id ?: ""
        BatchImportStockDialog(
            groups          = state.stockGroups,
            defaultGroupId  = defaultGid,
            existingSymbols = state.stocks.map { it.symbol }.toSet(),
            onImport = { items ->
                // 整批合并为一次落盘，避免逐条写共享文件
                state.mutation {
                    items.forEach {
                        val gids = listOf(it.groupId).filter { gid -> gid.isNotBlank() }
                        state.createStock(it.symbol, it.name, gids, it.cost, it.qty)
                    }
                    state.notifyDataChanged()
                }
                loadRows(); fetchQuotesAsync()
            },
            onOverwrite = { items ->
                // 截图覆盖已有持仓：保留原有分组与交易记录逻辑，走 updateStock 自动生成加仓/减仓/成本调整记录
                state.mutation {
                    items.forEach { item ->
                        val existing = state.stocks.find { it.symbol.equals(item.symbol, ignoreCase = true) }
                        if (existing != null) {
                            state.updateStock(existing.id, item.cost, item.qty, existing.memberGroupIds())
                        }
                    }
                    state.notifyDataChanged()
                }
                loadRows(); fetchQuotesAsync()
            }
        ).show()
    }

    private fun updateFilter() {
        val text = filterField.text.trim()
        val sorter = table.rowSorter as? TableRowSorter<*> ?: return
        if (text.isEmpty()) {
            sorter.rowFilter = null
        } else {
            sorter.rowFilter = RowFilter.regexFilter("(?i)${Regex.escape(text)}")
        }
    }

    private fun moveRow(delta: Int) {
        val viewRow  = table.selectedRow.takeIf { it >= 0 } ?: return
        val modelRow = table.convertRowIndexToModel(viewRow)
        val items    = state.getStocksForGroup(currentGroupId)
        if (modelRow !in items.indices) return
        val movingId = items[modelRow].id

        val newRow = if (!isSystemGroup(currentGroupId)) {
            // 自定义分组：只调整该组的成员顺序，不影响其他分组
            state.moveStockWithinGroup(currentGroupId, movingId, delta) ?: return
        } else {
            var target = modelRow
            // 事务内先合并其他窗口的更新，行位置可能变化，因此按 id 重新定位
            state.mutation {
                state.stocks.sortedBy { it.sortOrder }.forEachIndexed { i, s -> s.sortOrder = i }
                val fresh = state.getStocksForGroup(currentGroupId)
                val curIdx = fresh.indexOfFirst { it.id == movingId }
                if (curIdx < 0) return@mutation
                val targetIdx = curIdx + delta
                if (targetIdx !in fresh.indices) return@mutation
                val a = fresh[curIdx]; val b = fresh[targetIdx]
                val tmp = a.sortOrder
                state.stocks.find { it.id == a.id }?.sortOrder = b.sortOrder
                state.stocks.find { it.id == b.id }?.sortOrder = tmp
                target = targetIdx
                state.notifyDataChanged()
            }
            target
        }

        (table.rowSorter as? TableRowSorter<*>)?.sortKeys = emptyList()
        loadRows()
        val row = newRow.coerceIn(0, tableModel.rowCount - 1)
        table.setRowSelectionInterval(row, row)
        table.scrollRectToVisible(table.getCellRect(row, 0, true))
    }

    private fun moveRowTo(fromModelRow: Int, toModelRow: Int) {
        val items = state.getStocksForGroup(currentGroupId)
        if (fromModelRow !in items.indices || toModelRow !in items.indices) return

        if (!isSystemGroup(currentGroupId)) {
            // 自定义分组：只调整该组的成员顺序
            state.moveStockWithinGroupTo(currentGroupId, items[fromModelRow].id, items[toModelRow].id) ?: return
        } else {
            val movingId = items[fromModelRow].id
            val targetId = items[toModelRow].id

            state.mutation {
                state.stocks.sortedBy { it.sortOrder }.forEachIndexed { i, s -> s.sortOrder = i }
                val groupItems = state.getStocksForGroup(currentGroupId)
                val from = groupItems.indexOfFirst { it.id == movingId }
                val to   = groupItems.indexOfFirst { it.id == targetId }
                if (from < 0 || to < 0) return@mutation
                val sortOrders = groupItems.map { g -> state.stocks.find { it.id == g.id }!!.sortOrder }.sorted()
                val mutable = groupItems.toMutableList()
                mutable.add(to, mutable.removeAt(from))
                mutable.forEachIndexed { i, data -> state.stocks.find { it.id == data.id }?.sortOrder = sortOrders[i] }
                state.notifyDataChanged()
            }
        }

        loadRows()
        val row = toModelRow.coerceIn(0, tableModel.rowCount - 1)
        table.setRowSelectionInterval(row, row)
        table.scrollRectToVisible(table.getCellRect(row, 0, true))
    }

    // ══════════════════════════════════════════════════════════════
    // 列表内分组维护（分组列 / 右键子菜单）
    // ══════════════════════════════════════════════════════════════

    /** 股票所属的自定义分组（id → 名称，按 groupIds 顺序；已不存在的分组自动忽略） */
    private fun groupTagsOf(s: StockData): List<Pair<String, String>> =
        s.memberGroupIds().mapNotNull { gid ->
            state.stockGroups.find { it.id == gid }?.let { gid to it.name }
        }

    /** 视图列 → 列 key（visibleCols 为模型序，需先做视图/模型换算） */
    private fun columnKeyAt(viewCol: Int): String? =
        visibleCols.getOrNull(table.convertColumnIndexToModel(viewCol))?.key

    /** 命中测试：分组列中鼠标落在哪个标签上，返回分组 id；未命中（空白处）返回 null */
    private fun groupTagAt(s: StockData, viewRow: Int, viewCol: Int, p: Point): String? {
        val tags = groupTagsOf(s)
        if (tags.isEmpty()) return null
        // 按展开后的纯文本累计宽度判断命中区（渲染 HTML 不改变字形宽度，与纯文本一致）
        val fm = table.getFontMetrics(table.font)
        val spans = mutableListOf<Triple<String, Int, Int>>() // 分组 id, 起止 x
        var x = 0
        tags.forEachIndexed { i, (gid, name) ->
            if (i > 0) x += fm.stringWidth(GROUP_TAG_SEP)
            val w = fm.stringWidth(name)
            spans += Triple(gid, x, x + w)
            x += w
        }
        val cell = table.getCellRect(viewRow, viewCol, false)
        val clickX = p.x - cell.x - (cell.width - x) / 2
        return spans.firstOrNull { clickX >= it.second - 4 && clickX <= it.third + 4 }?.first
    }

    /** 切换分组视图：直接复用下拉框的刷新链路，保持两者状态一致 */
    private fun switchToGroup(groupId: String) {
        if (groupId == currentGroupId) return
        currentGroupId = groupId
        refreshGroups()
        fetchQuotesAsync()
    }

    /**
     * 点击分组列空白处：顶部为系统视图（非真实分组，仅用于切换，不可勾选）；
     * 中部为用户分组的勾选项（多选时对全部选中股票生效）；底部可新建分组。
     */
    private fun showGroupPopup(s: StockData, e: MouseEvent) {
        val selected = selectedStockIds()
        val targets = if (s.id in selected) selected else listOf(s.id)
        val popup = JPopupMenu()
        listOf(
            SystemGroups.ALL_STOCK_ID to L10n.groupAllStocks,
            SystemGroups.HOLDING_STOCK_ID to L10n.groupHoldingStocks
        ).forEach { (gid, name) ->
            popup.add(JMenuItem(name).apply { addActionListener { switchToGroup(gid) } })
        }
        popup.addSeparator()
        groupToggleItems(targets).forEach { popup.add(it) }
        if (state.stockGroups.isNotEmpty()) popup.addSeparator()
        popup.add(newGroupMenuItem(targets))
        popup.show(table, e.x, e.y)
    }

    /** 生成各分组的勾选项：勾选表示目标股票都已在组内，切换对全部目标一次生效 */
    private fun groupToggleItems(targets: List<String>): List<JMenuItem> {
        val st = state
        return st.stockGroups.map { g ->
            val allIn = targets.all { id -> stockGroupIdsOf(id).contains(g.id) }
            JCheckBoxMenuItem(g.name, allIn).apply {
                addActionListener {
                    st.setStocksGroups(targets.associateWith { id ->
                        val cur = stockGroupIdsOf(id)
                        if (allIn) cur - g.id else (cur + g.id).distinct()
                    })
                }
            }
        }
    }

    private fun newGroupMenuItem(targets: List<String>): JMenuItem {
        val st = state
        return JMenuItem(L10n.btnNewGroup).apply {
            addActionListener {
                val name = Messages.showInputDialog(L10n.dlgNewGroupPrompt, L10n.dlgNewGroupTitle, null)
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: return@addActionListener
                val g = st.createStockGroup(name)
                st.setStocksGroups(targets.associateWith { (stockGroupIdsOf(it) + g.id).distinct() })
            }
        }
    }

    private fun stockGroupIdsOf(id: String): List<String> =
        state.stocks.find { it.id == id }?.memberGroupIds() ?: emptyList()

    private fun groupIdList() = listOf(SystemGroups.ALL_STOCK_ID, SystemGroups.HOLDING_STOCK_ID) +
        state.stockGroups.map { it.id }

    private fun groupNameList() = listOf(L10n.groupAllStocks, L10n.groupHoldingStocks) +
        state.stockGroups.map { it.name }

    private fun isSystemGroup(id: String) =
        id == SystemGroups.ALL_STOCK_ID || id == SystemGroups.HOLDING_STOCK_ID

    /** 隐秘模式切换：表格重绘，并按当前快照立即重刷行内分时盘口（不等下一轮轮询） */
    fun stealthRefresh() {
        refreshGroups()
        pushQuotesToPanels()
    }

    fun refreshGroups() {
        val ids = groupIdList(); val names = groupNameList()
        val prevId = currentGroupId
        updatingCombo = true
        try {
            groupCombo.removeAllItems()
            names.forEach { groupCombo.addItem(it) }
            val idx = ids.indexOf(prevId).takeIf { it >= 0 } ?: 0
            groupCombo.selectedIndex = idx
            currentGroupId = ids[idx]
        } finally {
            updatingCombo = false
        }
        loadRows()
    }

    private fun loadRows() {
        rows = state.getStocksForGroup(currentGroupId).map { it to quotes[it.symbol] }
        tableModel.fireTableDataChanged()
        applyRenderers()
        adjustRowHeights()
        syncInlineBookPanels()
        updateSummary()
    }

    /** 所有附注（封单/竞价/盘前盘后）均为同行小字，行高固定单行；展开行再叠加盘口高度 */
    private fun adjustRowHeights() {
        rows.forEachIndexed { modelRow, (s, _) ->
            val viewRow = try { table.convertRowIndexToView(modelRow) } catch (_: Exception) { modelRow }
            if (viewRow >= 0) {
                val h = if (expandedBookIds.contains(s.id)) 24 + IntradayBookPanel.PANEL_HEIGHT else 24
                table.setRowHeight(viewRow, h)
            }
        }
    }

    private fun updateSummary() {
        val summary = PortfolioCalc.summarize(rows.map { it.first }, quotes) { id ->
            state.getTradeRecordsForStock(id)
        }
        fun sign(v: Double) = if (v >= 0) "+" else ""
        val hasNonCny = summary.rows.any { CurrencyUtil.isNonCny(it.currency) }
        val fxText = if (hasNonCny) FxRateService.summaryText() else ""
        summaryLabel.text = buildString {
            append("${L10n.lblTotalValue} ${Fmt.value(summary.totalValueCny)}")
            append("   ${L10n.lblTotalPnl} ${sign(summary.totalPnlCny)}${Fmt.value(summary.totalPnlCny)}")
            append("   ${L10n.lblTodayPnl} ${sign(summary.todayPnlCny)}${Fmt.value(summary.todayPnlCny)}")
            if (fxText.isNotBlank()) append("   $fxText")
            if (summary.hasMissing) {
                append("   ${L10n.lblFxMissing}${summary.missingCurrencies.joinToString("/")}")
            }
        }
        summaryLabel.toolTipText = if (hasNonCny) FxRateService.statusText() else L10n.btnPortfolioPnl
        statusLabel.text = statusText(rows)

        // 推送全量持仓到 IDE 状态栏 widget（不受当前分组过滤影响）
        if (!state.enablePortfolioStatusBar) {
            PortfolioStatusWidget.update(0.0, 0.0, 0.0, emptyList())
            return
        }
        val all = PortfolioCalc.summarize(state.stocks.filter { it.quantity > 0 }, quotes) { id ->
            state.getTradeRecordsForStock(id)
        }
        PortfolioStatusWidget.update(
            totalValue = all.totalValueCny,
            totalPnl   = all.totalPnlCny,
            todayPnl   = all.todayPnlCny,
            holdings   = all.rows.map { r ->
                PortfolioStatusWidget.HoldingRow(
                    name      = r.stock.name,     symbol    = r.stock.symbol,
                    qty       = r.stock.quantity, price     = r.quote?.price ?: 0.0,
                    cost      = r.cost,            changePct = r.quote?.changePercent ?: 0.0,
                    pnl       = r.totalPnl,       todayPnl  = r.todayPnl,
                    currency  = r.currency,       rate      = r.rate ?: 0.0
                )
            }
        )
    }

    fun fetchQuotesAsync() {
        if (!panelActive || quoteRefreshPaused) return
        val symbols = rows.map { it.first.symbol }.distinct().ifEmpty { return }
        ApplicationManager.getApplication().executeOnPooledThread {
            val fetched = MarketDataService.getStockQuotes(symbols)
            SwingUtilities.invokeLater {
                // 请求在途期间用户可能已暂停：丢弃本次结果，保证暂停后列表不再跳动
                if (quoteRefreshPaused) return@invokeLater
                val selectedIds = selectedStockIds().toSet()
                quotes.putAll(fetched)
                PortfolioWatcherService.getInstance().onStockQuotes(fetched)
                rows = rows.map { (s, _) -> s to quotes[s.symbol] }
                tableModel.fireTableDataChanged()
                applyRenderers()
                adjustRowHeights()
                restoreSelection(selectedIds)
                pushQuotesToPanels()
                reanchorInlineBookPanels()
                updateSummary()
                aiPanel.updateContext(buildAiContext())
            }
        }
        // 财报日期异步加载（仅 A 股，低频：当日首次加载后缓存全天）
        fetchEarningsDatesAsync()
        // 偏离值异步计算（仅偏离列可见时触发）
        fetchDeviationsAsync()
    }

    /** 异步计算偏离值（仅当偏离值列可见）：日K与短线题材共用缓存，失败 60 秒后重试并保留旧值 */
    private fun fetchDeviationsAsync() {
        if (!panelActive || quoteRefreshPaused) return
        if (visibleCols.none { it.key in DEV_COL_KEYS }) return
        val symbols = rows.map { it.first.symbol }.distinct()
        if (symbols.isEmpty()) return
        if (!devFetching.compareAndSet(false, true)) return
        val prev = symbols.associateWith { StockDeviationService.cached(it) }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                StockDeviationService.getDeviations(symbols)
            } catch (_: Exception) {
            } finally {
                SwingUtilities.invokeLater {
                    devFetching.set(false)
                    val changed = symbols.any { StockDeviationService.cached(it) != prev[it] }
                    if (!changed || rows.isEmpty()) return@invokeLater
                    if (visibleCols.none { it.key in DEV_COL_KEYS }) return@invokeLater
                    val selectedIds = selectedStockIds().toSet()
                    tableModel.fireTableRowsUpdated(0, rows.size - 1)
                    restoreSelection(selectedIds)
                }
            }
        }
    }

    /** 异步加载当前行中 A 股的财报日期，设置到名称列 tooltip */
    private fun fetchEarningsDatesAsync() {
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).toString()
        if (earningsCacheDate != today) { earningsCache.clear(); earningsCacheDate = today }

        // 只处理 A 股（sh/sz/bj 前缀），且不在缓存中的
        val pending = rows.map { it.first }
            .filter { s ->
                (s.symbol.startsWith("sh") || s.symbol.startsWith("sz") || s.symbol.startsWith("bj")) &&
                !earningsCache.containsKey(s.symbol.drop(2))
            }
            .map { it.symbol.drop(2) }
            .distinct()

        if (pending.isEmpty()) { applyEarningsTooltips(); return }

        ApplicationManager.getApplication().executeOnPooledThread {
            val results = MarketDataService.getEarningsDates(pending)
            SwingUtilities.invokeLater {
                earningsCache.putAll(results)
                applyEarningsTooltips()
            }
        }
    }

    private fun applyEarningsTooltips() {
        // 行号会因删除/排序变化：先清空再按当前模型行重建，避免财报圆点标到别的股票上
        earningsTooltipMap.clear()
        earningsDotMap.clear()
        if (rows.isEmpty()) return
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
        val nameColIdx = visibleCols.indexOfFirst { it.key == "name" }.takeIf { it >= 0 } ?: return

        rows.forEachIndexed { modelRow, (s, _) ->
            val pureCode = when {
                s.symbol.startsWith("sh") || s.symbol.startsWith("sz") || s.symbol.startsWith("bj") -> s.symbol.drop(2)
                else -> return@forEachIndexed   // 港股/美股暂不支持
            }
            val (last, next) = earningsCache[pureCode] ?: return@forEachIndexed
            if (last == null && next == null) return@forEachIndexed

            val viewRow = try { table.convertRowIndexToView(modelRow) } catch (_: Exception) { modelRow }
            if (viewRow < 0) return@forEachIndexed

            // 计算距下次财报天数，临近30天高亮
            val daysToNext = next?.let {
                try { java.time.temporal.ChronoUnit.DAYS.between(today, java.time.LocalDate.parse(it)).toInt() }
                catch (_: Exception) { null }
            }

            val tip = buildString {
                append("<html>")
                if (next != null) {
                    val dim = UiTheme.dimHex()
                    val color = when {
                        daysToNext != null && daysToNext <= 7  -> "#f44336"   // 红色：一周内
                        daysToNext != null && daysToNext <= 30 -> "#ff9800"   // 橙色：一个月内
                        else -> dim
                    }
                    val daysStr = if (daysToNext != null) "（${daysToNext}天后）" else ""
                    append("<b style='color:$color'>${L10n.lblEarningsNext}：$next$daysStr</b>")
                }
                if (last != null) {
                    if (next != null) append("<br/>")
                    append("<span style='color:${UiTheme.dimHex()}'>${L10n.lblEarningsLast}：$last</span>")
                }
                append("</html>")
            }

            // 设置名称列该行的 tooltip（通过 JTable 的 cell renderer 不方便，
            // 改用 table.setToolTipText 在 mouseMoved 里动态设置）
            // 这里存入一个 map，由 mouseMoved 事件读取
            earningsTooltipMap[modelRow] = tip

            // 如果临近30天，在名称旁追加小红点标注
            if (daysToNext != null && daysToNext <= 30) {
                val dotColor = if (daysToNext <= 7) "#f44336" else "#ff9800"
                earningsDotMap[modelRow] = dotColor
            } else {
                earningsDotMap.remove(modelRow)
            }
        }
        // 仅 tooltip/圆点变化，数值未变：用 rowsUpdated 保留当前多选状态
        tableModel.fireTableRowsUpdated(0, rows.size - 1)
    }

    private fun buildAiContext(): String {
        val valid = rows.filter { (_, q) -> q != null }.ifEmpty { return "" }

        val holdings  = valid.filter { (s, _) -> s.quantity > 0 }
        val watchlist = valid.filter { (s, _) -> s.quantity <= 0 }

        val sb = StringBuilder()

        if (holdings.isNotEmpty()) {
            sb.appendLine("【我的持仓】（${holdings.size} 只）")
            for ((s, q) in holdings) {
                val chgSign = if (q!!.changePercent >= 0) "+" else ""
                val price   = q.price
                val records = state.getTradeRecordsForStock(s.id)
                val pnl     = PortfolioCalc.totalPnl(s, q, records)
                val pnlPct  = PortfolioCalc.pnlPercent(s, q, records)
                val pnlSign = if (pnl >= 0) "+" else ""
                sb.appendLine(
                    "- ${s.name}(${s.symbol}): ${"%.3f".format(price)}  " +
                    "$chgSign${"%.2f".format(q.changePercent)}%  " +
                    "成本${"%.3f".format(PortfolioCalc.displayCost(s, records))}  " +
                    "持仓${"%.0f".format(s.quantity)}股  " +
                    "盈亏$pnlSign${"%.2f".format(pnl)}($pnlSign${"%.2f".format(pnlPct)}%)"
                )
            }
        }

        if (watchlist.isNotEmpty()) {
            if (holdings.isNotEmpty()) sb.appendLine()
            sb.appendLine("【自选（未持仓）】（${watchlist.size} 只）")
            for ((s, q) in watchlist) {
                val sign = if (q!!.changePercent >= 0) "+" else ""
                sb.appendLine("- ${s.name}(${s.symbol}): ${"%.3f".format(q.price)}  $sign${"%.2f".format(q.changePercent)}%")
            }
        }

        return sb.toString().trim()
    }

    private fun scheduleRefresh() {
        refreshTimer?.stop()
        val intervalMs = state.refreshIntervalStock * 1000L
        refreshTimer = Timer(intervalMs.toInt()) { fetchQuotesAsync() }.also {
            it.isRepeats = true
            if (!quoteRefreshPaused) it.start()
        }
    }

    // ══════════════════════════════════════════════════════════════
    // 行内分时盘口
    // ══════════════════════════════════════════════════════════════

    private fun isCnSymbol(symbol: String) =
        symbol.startsWith("sh") || symbol.startsWith("sz") || symbol.startsWith("bj")

    /** 状态栏：A 股时段；自选含美股时追加美股时段（盘前/盘中/盘后/休市） */
    private fun statusText(rows: List<Pair<StockData, StockQuote?>>): String {
        val cn = MarketTimeUtil.getMarketStatusText()
        if (rows.none { ChartDataService.stockMarketOf(it.first.symbol) == "US" }) return cn
        val us = when (MarketDataService.currentUsSession()) {
            MarketDataService.UsSession.PRE     -> L10n.statusUsPre
            MarketDataService.UsSession.REGULAR -> L10n.statusUsOpen
            MarketDataService.UsSession.POST    -> L10n.statusUsPost
            MarketDataService.UsSession.CLOSED  -> L10n.statusUsClosed
        }
        return "$cn  ·  $us"
    }

    private fun isThsIndex(symbol: String) = MarketDataService.isThsSymbol(symbol)

    /** 展开行在单元格高度之外追加的面板高度（供 getCellRect 缩短单元格绘制区） */
    private fun inlineExtraForViewRow(viewRow: Int): Int {
        if (inlineBookPanels.isEmpty()) return 0
        val modelRow = try { table.convertRowIndexToModel(viewRow) } catch (_: Exception) { return 0 }
        if (modelRow !in rows.indices) return 0
        return if (expandedBookIds.contains(rows[modelRow].first.id)) IntradayBookPanel.PANEL_HEIGHT else 0
    }

    private fun toggleInlineBook(s: StockData) {
        if (!isCnSymbol(s.symbol)) return
        val expanding = !expandedBookIds.remove(s.id)
        if (expanding) expandedBookIds.add(s.id)
        persistExpandedBooks()
        adjustRowHeights()
        syncInlineBookPanels()
        if (expanding) {
            loadInlineBookBase(s.id)
            fetchBookSnapshots(force = true)
        }
        reanchorInlineBookPanels()
    }

    private fun persistExpandedBooks() {
        state.mutation {
            state.expandedBookIds.clear()
            state.expandedBookIds.addAll(expandedBookIds)
            state.notifyDataChanged()
        }
    }

    /** 按展开集合创建/回收面板；仅在面板可见时创建，避免启动时对隐藏标签页发请求 */
    private fun syncInlineBookPanels() {
        expandedBookIds.removeIf { id -> state.stocks.none { it.id == id } }
        val visibleIds = rows.map { it.first.id }.toSet()
        inlineBookPanels.keys.toList().forEach { id ->
            if (id !in expandedBookIds || id !in visibleIds) {
                inlineBookPanels.remove(id)?.let { table.remove(it) }
                bookBaseRetryAt.remove(id)
                inlineBookBaseAt.remove(id)
            }
        }
        if (!panelActive || !isShowing) {
            reanchorInlineBookPanels()
            return
        }
        rows.forEach { (s, _) ->
            if (!expandedBookIds.contains(s.id)) return@forEach
            val panel = inlineBookPanels.getOrPut(s.id) { createInlineBookPanel(s) }
            panel.setFrequency(state.refreshIntervalBook)
            panel.setPaused(quoteRefreshPaused)
        }
        reanchorInlineBookPanels()
    }

    private fun createInlineBookPanel(s: StockData): IntradayBookPanel {
        val panel = IntradayBookPanel()
        panel.onBaseStale = { loadInlineBookBase(s.id) }
        panel.setFrequency(state.refreshIntervalBook)
        panel.setPaused(quoteRefreshPaused)
        quotes[s.symbol]?.let { panel.setQuote(it) }
        table.add(panel)
        return panel
    }

    private fun loadInlineBookBase(id: String, force: Boolean = false) {
        val panel = inlineBookPanels[id] ?: return
        val symbol = rows.firstOrNull { it.first.id == id }?.first?.symbol
            ?: state.stocks.find { it.id == id }?.symbol ?: return
        if (!isCnSymbol(symbol)) return
        loadInlineBookBase(id, panel, symbol, force)
    }

    private fun loadInlineBookBase(id: String, panel: IntradayBookPanel, symbol: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (inlineBookPanels[id] !== panel) return
        if (bookBaseLoading.contains(id)) return
        if (!force && (bookBaseRetryAt[id] ?: 0) > now) return
        bookBaseLoading.add(id)
        // 冷却兜住"新交易日尚无分钟线"与失败重试：基准最迟 20 秒后再次拉取
        bookBaseRetryAt[id] = now + 20_000
        ApplicationManager.getApplication().executeOnPooledThread {
            val pts = try { ChartDataService.getStockIntraday(symbol) }
                      catch (_: Exception) { emptyList() }
            SwingUtilities.invokeLater {
                bookBaseLoading.remove(id)
                if (inlineBookPanels[id] !== panel) return@invokeLater
                if (pts.isEmpty()) {
                    // 已有基准时保留上一帧，刷新失败不应清空曲线
                    if (!panel.hasBase()) panel.setBase(null) else inlineBookBaseAt[id] = System.currentTimeMillis()
                } else {
                    panel.setBase(pts)
                    inlineBookBaseAt[id] = System.currentTimeMillis()
                }
            }
        }
    }

    private fun startBookPoller() {
        bookTimer?.stop()
        val sec = state.refreshIntervalBook.coerceIn(1, 60)
        bookTimer = Timer(sec * 1000) { tickBook() }.also {
            it.isRepeats = true
            it.start()
        }
        inlineBookPanels.values.forEach { it.setFrequency(sec) }
    }

    private fun tickBook() {
        if (inlineBookPanels.isEmpty()) return
        if (!panelActive || !isShowing || quoteRefreshPaused) return
        val auction = MarketDataService.isInAStockAuction()
        if (MarketTimeUtil.isStockMarketOpen() || auction) {
            fetchBookSnapshots()
            // 竞价期：五档/撮合价照常刷新，但分时基准仍是上一交易日，不重载以免闪烁
            if (auction) return
            // 实时拼接只补最后一分钟，基准超过 1 分钟未更新就会拉出长直线
            val now = System.currentTimeMillis()
            inlineBookPanels.keys.toList().forEach { id ->
                if (now - (inlineBookBaseAt[id] ?: 0L) >= inlineBookBaseRefreshMs) loadInlineBookBase(id)
            }
        } else inlineBookPanels.keys.toList().forEach { id ->
            if (inlineBookPanels[id]?.hasBase() != true) loadInlineBookBase(id)
        }
    }

    /** 单飞批量拉取展开行的 A 股快照；失败静默，保留上一帧 */
    private fun fetchBookSnapshots(force: Boolean = false) {
        if (inlineBookPanels.isEmpty()) return
        if (!force && (quoteRefreshPaused || !panelActive)) return
        if (!bookFetching.compareAndSet(false, true)) return
        val symbolById = inlineBookPanels.keys.mapNotNull { id ->
            state.stocks.find { it.id == id }?.symbol?.takeIf { isCnSymbol(it) }?.let { id to it }
        }.toMap()
        val symbols = symbolById.values.distinct()
        if (symbols.isEmpty()) {
            bookFetching.set(false)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            val fetched = try { MarketDataService.getAStockSnapshots(symbols, silent = true) }
                          catch (_: Exception) { emptyMap() }
            SwingUtilities.invokeLater {
                bookFetching.set(false)
                if (!panelActive && !force) return@invokeLater
                for ((id, sym) in symbolById) {
                    val q = fetched[sym] ?: continue
                    inlineBookPanels[id]?.setQuote(q)
                }
                reanchorInlineBookPanels()
            }
        }
    }

    private fun pushQuotesToPanels() {
        if (inlineBookPanels.isEmpty()) return
        rows.forEach { (s, q) -> if (q != null) inlineBookPanels[s.id]?.setQuote(q) }
    }

    /** 把面板放到展开行的单元格下方；排序/筛选/列宽/滚动后必须重新定位 */
    private fun reanchorInlineBookPanels() {
        if (inlineBookPanels.isEmpty()) return
        // 表格可能宽于视口（列多时出现横向滚动），面板按可视区铺满，保证五档始终可见
        val vis = table.visibleRect
        if (vis.width <= 0) return
        inlineBookPanels.forEach { (id, panel) ->
            val modelRow = rows.indexOfFirst { it.first.id == id }
            if (modelRow < 0) { panel.isVisible = false; return@forEach }
            val viewRow = try { table.convertRowIndexToView(modelRow) } catch (_: Exception) { -1 }
            if (viewRow < 0) { panel.isVisible = false; return@forEach }
            val rect = table.getCellRect(viewRow, 0, false)
            panel.setBounds(vis.x, rect.y + rect.height, vis.width, IntradayBookPanel.PANEL_HEIGHT)
            panel.isVisible = true
        }
    }

    private fun toggleRefreshPaused() {
        quoteRefreshPaused = !quoteRefreshPaused
        if (quoteRefreshPaused) {
            refreshTimer?.stop()
        } else {
            refreshTimer?.start()
            fetchQuotesAsync()
            fetchBookSnapshots(force = true)
        }
        inlineBookPanels.values.forEach { it.setPaused(quoteRefreshPaused) }
        chartPanel.setLivePaused(quoteRefreshPaused)
        updatePauseUi()
    }

    private fun updatePauseUi() {
        pauseBtn.text = if (quoteRefreshPaused) L10n.btnResumeRefresh else L10n.btnPauseRefresh
        pauseBtn.toolTipText = if (quoteRefreshPaused) L10n.tipResumeRefresh else L10n.tipPauseRefresh
        refreshBtn.isEnabled = !quoteRefreshPaused
        refreshBtn.toolTipText = if (quoteRefreshPaused) L10n.tipRefreshPaused else null
    }

    /** 工具窗口销毁时释放全部跨重建存活的注册与重资源（StocklitePanel.dispose 级联调用） */
    fun dispose() {
        refreshTimer?.stop()
        bookTimer?.stop()
        inlineBookPanels.values.forEach { table.remove(it) }
        inlineBookPanels.clear()
        bookBaseLoading.clear()
        bookBaseRetryAt.clear()
        inlineBookBaseAt.clear()
        chartPanel.disposeResources()
        aiPanel.dispose()
        state.removeColumnListener(this)
        state.removeLanguageListener(this)
        state.removeRefreshIntervalListener(this)
        state.removeDataChangeListener(this)
        FxRateService.removeListener(fxListener)
    }
}
