package com.stocklite.plugin.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.ShortTermService
import com.stocklite.plugin.service.ShortTermService.ShortTermStock
import com.stocklite.plugin.service.ShortTermService.ShortTermTheme
import com.stocklite.plugin.service.ShortTermService.ThemeKind
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.QuoteColumnType
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.ui.common.TriStateRowSorter
import com.stocklite.plugin.ui.common.centerTableHeader
import com.stocklite.plugin.ui.common.viewColumn
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.StealthName
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JSplitPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.RowSorter
import javax.swing.SortOrder
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.ToolTipManager
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.plaf.basic.BasicSplitPaneDivider
import javax.swing.plaf.basic.BasicSplitPaneUI
import javax.swing.table.AbstractTableModel
import javax.swing.table.JTableHeader
import javax.swing.table.TableColumn

/**
 * 短线题材标签页：上半部分列出当前市场正在炒作的概念题材与名称派系（热榜 + AI 聚合），
 * 点击题材行展开成分股：今日/5/10/20/30 日涨幅、区间偏离值、连板与距涨停空间，点击个股看分时。
 */
class ShortTermPanel : JPanel(BorderLayout()),
    StockliteState.LanguageListener,
    StockliteState.FeatureToggleListener {

    private val state get() = StockliteState.getInstance()
    private val shZone get() = ZoneId.of("Asia/Shanghai")

    private var snapshot: ShortTermService.ShortTermSnapshot? = null
    private var themeRows: List<ShortTermTheme> = emptyList()
    private var stockRows: List<ShortTermStock> = emptyList()
    private var currentThemeId: String? = null
    private var themeFetching = false
    private var lastLoadFailed = false
    private var panelActive = true
    private var refreshTimer: Timer? = null

    private var expanding = false
    private var pendingTheme: ShortTermTheme? = null
    private var stockLoading = false
    private var updatingSelection = false

    private val statusLabel = JLabel("--").apply {
        font = font.deriveFont(11f); foreground = UiTheme.DIM_FG
    }
    private val hintLabel = JLabel().apply { font = font.deriveFont(11f); foreground = UiTheme.DIM_FG }
    private val searchField = JTextField(12)
    private lateinit var refreshBtn: JButton

    private val chartPanel = InlineChartPanel()

    /** 表头悬停说明（列 key → 文案），随语言切换在 updateTexts 中重建 */
    private var themeHeaderTips: Map<String, String> = emptyMap()
    private var stockHeaderTips: Map<String, String> = emptyMap()

    // ══════════════════ 列定义 ══════════════════

    private data class Col(val key: String, val title: () -> String, val type: QuoteColumnType)

    private val themeCols get() = listOf(
        Col("name",    { L10n.colTheme },       QuoteColumnType.PLAIN),
        Col("kind",    { L10n.colCategory },    QuoteColumnType.PLAIN),
        Col("score",   { L10n.colHeat },        QuoteColumnType.PLAIN),
        Col("zt",      { L10n.colZtCount },     QuoteColumnType.PLAIN),
        Col("maxLb",   { L10n.colMaxLianban },  QuoteColumnType.PLAIN),
        Col("avg",     { L10n.colAvgChange },   QuoteColumnType.PCT),
        Col("members", { L10n.colMemberCount }, QuoteColumnType.PLAIN),
        Col("reason",  { L10n.colReason },      QuoteColumnType.PLAIN),
    )

    private val stockCols get() = listOf(
        Col("name",     { L10n.colName },      QuoteColumnType.PLAIN),
        Col("chg",      { L10n.colChangePct }, QuoteColumnType.PCT),
        Col("g5",       { L10n.colGain5 },     QuoteColumnType.PCT),
        Col("g10",      { L10n.colGain10 },    QuoteColumnType.PCT),
        Col("g20",      { L10n.colGain20 },    QuoteColumnType.PCT),
        Col("g30",      { L10n.colGain30 },    QuoteColumnType.PCT),
        Col("dev10",    { L10n.colDev10 },     QuoteColumnType.PCT),
        Col("lianban",  { L10n.colLianban },   QuoteColumnType.PLAIN),
        Col("upSpace",  { L10n.colUpSpace },   QuoteColumnType.PLAIN),
        Col("industry", { L10n.colIndustry },  QuoteColumnType.PLAIN),
    )

    private fun kindLabel(kind: ThemeKind): String = when (kind) {
        ThemeKind.CONCEPT -> L10n.shortTermCatConcept
        ThemeKind.FACTION -> L10n.shortTermCatFaction
        ThemeKind.AI      -> L10n.shortTermCatAi
    }

    private fun themeValueAt(t: ShortTermTheme, key: String): Any? = when (key) {
        "name"    -> t.name
        "kind"    -> kindLabel(t.kind)
        "score"   -> t.score
        "zt"      -> t.ztCount
        "maxLb"   -> t.maxLianban
        "avg"     -> t.avgChangePct
        "members" -> t.members.size
        "reason"  -> t.reason
        else      -> ""
    }

    private fun stockValueAt(s: ShortTermStock, key: String): Any? = when (key) {
        "name"     -> stockDisplayName(s)
        "chg"      -> s.changePct
        "g5"       -> s.gain5
        "g10"      -> s.gain10
        "g20"      -> s.gain20
        "g30"      -> s.gain30
        "dev10"    -> s.dev10
        "lianban"  -> s.lianban
        "upSpace"  -> s.upSpacePct
        "industry" -> s.industry.ifBlank { "--" }
        else       -> ""
    }

    private fun stockDisplayName(s: ShortTermStock): String {
        val name = StealthName.display(s.name)
        return if (state.showStockCodeInName) "$name (${s.symbol})" else name
    }

    private val themeModel = object : AbstractTableModel() {
        override fun getRowCount() = themeRows.size
        override fun getColumnCount() = themeCols.size
        override fun getColumnName(col: Int) = themeCols[col].title()
        override fun getValueAt(row: Int, col: Int) = themeValueAt(themeRows[row], themeCols[col].key)
    }

    private val stockModel = object : AbstractTableModel() {
        override fun getRowCount() = stockRows.size
        override fun getColumnCount() = stockCols.size
        override fun getColumnName(col: Int) = stockCols[col].title()
        override fun getValueAt(row: Int, col: Int) = stockValueAt(stockRows[row], stockCols[col].key)
    }

    private val themeTable = JBTable(themeModel)
    private val stockTable = JBTable(stockModel)

    /** 隐秘模式切换：股票名与自选代码显示可能变化，重刷即可 */
    fun stealthRefresh() {
        themeModel.fireTableDataChanged()
        stockModel.fireTableDataChanged()
    }

    // ══════════════════ 渲染器 ══════════════════

    /** 连板数：0 显示 "-"，≥2 连板按涨色高亮；模型值保持 Int 以便数值排序 */
    private inner class LianbanRenderer : QuoteRenderer(QuoteColumnType.PLAIN) {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): Component {
            val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            val n = (value as? Number)?.toInt() ?: 0
            text = if (n > 0) L10n.shortTermLianbanValue(n) else "--"
            if (!isSelected) {
                foreground = if (n >= 2)
                    QuoteRenderer.positiveColor(state.colorScheme) ?: table.foreground
                else QuoteRenderer.FLAT
            }
            return comp
        }
    }

    /** 距涨停空间：无涨跌语义，固定一位小数百分比 */
    private inner class UpSpaceRenderer : QuoteRenderer(QuoteColumnType.PLAIN) {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): Component {
            val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            text = when (value) {
                is Number -> "%.1f%%".format(value.toDouble())
                else      -> "--"
            }
            return comp
        }
    }

    /** 股票名单元格：悬停显示代码、概念标签、封板资金与首封时间 */
    private inner class StockNameRenderer : QuoteRenderer(QuoteColumnType.PLAIN) {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): Component {
            val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            toolTipText = null
            val modelRow = try { table.convertRowIndexToModel(row) } catch (_: Exception) { -1 }
            val s = stockRows.getOrNull(modelRow)
            if (s != null && !isSelected) {
                val tip = StringBuilder()
                tip.append("${s.name} (${s.symbol})")
                if (s.tags.isNotEmpty()) tip.append("\n").append(s.tags.take(6).joinToString(" / "))
                if (s.limitUp) {
                    tip.append("\n").append(L10n.shortTermStockLimitUp(s.lianban))
                    s.sealFund?.let { tip.append("\n").append(L10n.shortTermSealFund(fmtYuan(it))) }
                    s.firstSeal?.let { tip.append("  ").append(L10n.shortTermFirstSeal(it)) }
                    if (s.openTimes > 0) tip.append("\n").append(L10n.shortTermOpenTimes(s.openTimes))
                }
                s.hotRank?.let { tip.append("\n").append(L10n.shortTermHotRank(it)) }
                devTip(s)?.let { tip.append("\n\n").append(it) }
                toolTipText = htmlTip(tip.toString())
            }
            return comp
        }
    }

    private fun devTip(s: ShortTermStock): String? {
        val d20 = s.dev20?.let { "20日 ${pctText(it)}" }
        val d30 = s.dev30?.let { "30日 ${pctText(it)}" }
        val extra = listOfNotNull(d20, d30)
        return if (extra.isEmpty()) null else L10n.shortTermDevExtra(extra.joinToString("　"))
    }

    private fun pctText(v: Double) = String.format(java.util.Locale.ROOT, "%+.2f%%", v)

    private fun htmlTip(raw: String): String =
        "<html>" + raw.replace("\n", "<br>") + "</html>"

    private fun fmtYuan(v: Double): String {
        val abs = kotlin.math.abs(v)
        return when {
            abs >= 1e8 -> "%.2f亿".format(v / 1e8)
            abs >= 1e4 -> "%.1f万".format(v / 1e4)
            else       -> "%.0f".format(v)
        }
    }

    // ══════════════════ 构建 ══════════════════

    init {
        state.addLanguageListener(this)
        state.addFeatureToggleListener(this)

        refreshBtn = JButton(L10n.btnRefresh).apply { addActionListener { fetchAsync(force = true) } }
        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = rebuildThemeRows()
            override fun removeUpdate(e: DocumentEvent) = rebuildThemeRows()
            override fun changedUpdate(e: DocumentEvent) = rebuildThemeRows()
        })

        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(refreshBtn); add(searchField); add(hintLabel); add(statusLabel)
        }

        setupThemeTable()
        setupStockTable()

        val split = JSplitPane(JSplitPane.VERTICAL_SPLIT,
            JBScrollPane(themeTable).apply { border = BorderFactory.createEmptyBorder() },
            JBScrollPane(stockTable).apply { border = BorderFactory.createEmptyBorder() }).apply {
            resizeWeight = 0.45
            isContinuousLayout = true
            dividerSize = 8
            border = BorderFactory.createEmptyBorder()
            // 与新股页一致：默认的圆点把柄太显眼，换成与主题边框同色的细线，拖拽逻辑不变
            ui = object : BasicSplitPaneUI() {
                override fun createDefaultDivider() =
                    object : BasicSplitPaneDivider(this) {
                        override fun paint(g: Graphics) {
                            g.color = JBColor.border()
                            g.drawLine(0, height / 2, width, height / 2)
                        }
                    }
            }
        }
        SwingUtilities.invokeLater { split.setDividerLocation(0.45) }

        add(toolbar, BorderLayout.NORTH)
        add(split, BorderLayout.CENTER)
        add(chartPanel, BorderLayout.SOUTH)

        updateTexts()
        refreshEmptyText()
        if (state.enableShortTermPanel) scheduleRefresh()

        addHierarchyListener {
            val showing = isShowing
            if (showing != panelActive) {
                panelActive = showing
                if (showing) fetchAsync()
            }
        }
    }

    private fun newThemeSorter() = TriStateRowSorter(themeModel).also { s ->
        themeCols.forEachIndexed { i, c ->
            if (c.key !in setOf("name", "kind", "reason")) s.setComparator(i, TriStateRowSorter.numericComparator)
        }
        s.sortKeys = listOf(RowSorter.SortKey(2, SortOrder.DESCENDING))
    }

    private fun newStockSorter() = TriStateRowSorter(stockModel).also { s ->
        stockCols.forEachIndexed { i, c ->
            if (c.key !in setOf("name", "industry")) s.setComparator(i, TriStateRowSorter.numericComparator)
        }
        s.sortKeys = listOf(RowSorter.SortKey(1, SortOrder.DESCENDING))
    }

    private fun setupThemeTable() {
        themeTable.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        themeTable.rowHeight = 24
        themeTable.fillsViewportHeight = true
        themeTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        installHeaderTips(themeTable, { themeCols }, { themeHeaderTips })
        centerTableHeader(themeTable)
        themeTable.rowSorter = newThemeSorter()
        themeTable.selectionModel.addListSelectionListener { e ->
            if (e.valueIsAdjusting || updatingSelection) return@addListSelectionListener
            val viewRow = themeTable.selectedRow
            if (viewRow < 0) return@addListSelectionListener
            val modelRow = try { themeTable.convertRowIndexToModel(viewRow) } catch (_: Exception) { -1 }
            themeRows.getOrNull(modelRow)?.let { expandTheme(it) }
        }
        themeTable.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent)  { if (SwingUtilities.isRightMouseButton(e)) showThemeMenu(e) }
            override fun mouseReleased(e: MouseEvent) { if (SwingUtilities.isRightMouseButton(e)) showThemeMenu(e) }
        })
        themeTable.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                themeTable.cursor = if (themeTable.rowAtPoint(e.point) >= 0)
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
            }
        })
    }

    private fun setupStockTable() {
        stockTable.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        stockTable.rowHeight = 24
        stockTable.fillsViewportHeight = true
        stockTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        installHeaderTips(stockTable, { stockCols }, { stockHeaderTips })
        centerTableHeader(stockTable)
        stockTable.rowSorter = newStockSorter()
        // 与股票页一致：点涨跌幅单元格才弹分时图，避免点任意行都抢着换图
        stockTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isRightMouseButton(e)) return
                val viewRow = stockTable.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                val viewCol = stockTable.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
                if (stockColKeyAt(viewCol) != "chg") return
                val modelRow = try { stockTable.convertRowIndexToModel(viewRow) } catch (_: Exception) { -1 }
                val s = stockRows.getOrNull(modelRow) ?: return
                chartPanel.showChart(
                    displayName   = s.name,
                    displaySymbol = s.symbol,
                    changePercent = s.changePct ?: 0.0,
                    prevClose     = 0.0,
                    fetchData     = { ChartDataService.getStockIntraday(s.symbol) },
                    market        = "CN"
                )
            }
            override fun mousePressed(e: MouseEvent)  { if (SwingUtilities.isRightMouseButton(e)) showStockMenu(e) }
            override fun mouseReleased(e: MouseEvent) { if (SwingUtilities.isRightMouseButton(e)) showStockMenu(e) }
        })
        stockTable.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val viewCol = stockTable.columnAtPoint(e.point)
                stockTable.cursor = if (viewCol >= 0 && stockColKeyAt(viewCol) == "chg")
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
            }
        })
    }

    /** 视图列 → 列 key（用户拖动列头后视图顺序 ≠ 模型顺序） */
    private fun stockColKeyAt(viewCol: Int): String? = try {
        stockCols.getOrNull(stockTable.columnModel.getColumn(viewCol).modelIndex)?.key
    } catch (_: Exception) { null }

    /** 表头逐列悬停说明：JTable 自带的 header.toolTipText 只支持整条表头，自定义 header 才能按列显示 */
    private fun installHeaderTips(table: JTable, cols: () -> List<Col>, tips: () -> Map<String, String>) {
        val header = object : JTableHeader(table.columnModel) {
            override fun getToolTipText(e: MouseEvent): String? {
                val viewCol = columnAtPoint(e.point)
                if (viewCol < 0) return null
                val key = try {
                    cols().getOrNull(table.columnModel.getColumn(viewCol).modelIndex)?.key
                } catch (_: Exception) { null } ?: return null
                return tips()[key]
            }
        }
        table.tableHeader = header
        ToolTipManager.sharedInstance().registerComponent(header)
    }

    /** 列宽：题材/逻辑吃掉剩余宽度，数值列收窄 */
    private fun applyColumnWidths() {
        val w = mutableMapOf(
            "name" to 140, "kind" to 56, "score" to 52, "zt" to 50, "maxLb" to 60,
            "avg" to 66, "members" to 52, "reason" to 160,
            "chg" to 62, "g5" to 58, "g10" to 58, "g20" to 58, "g30" to 58,
            "dev10" to 66, "lianban" to 50, "upSpace" to 64, "industry" to 80)
        themeCols.forEachIndexed { i, c ->
            themeTable.viewColumn(i)?.let { col: TableColumn ->
                col.preferredWidth = w[c.key] ?: 80
                if (c.key == "reason") col.minWidth = 100
            }
        }
        stockCols.forEachIndexed { i, c ->
            stockTable.viewColumn(i)?.preferredWidth = w[c.key] ?: 70
        }
    }

    // ══════════════════ 数据 ══════════════════

    fun fetchAsync(force: Boolean = false) {
        if (!panelActive || themeFetching) return
        themeFetching = true
        refreshEmptyText()
        statusLabel.foreground = UiTheme.DIM_FG
        statusLabel.text = L10n.shortTermLoading
        ApplicationManager.getApplication().executeOnPooledThread {
            val snap = ShortTermService.getSnapshot(force) { msg ->
                SwingUtilities.invokeLater { if (themeFetching) statusLabel.text = msg }
            }
            SwingUtilities.invokeLater {
                themeFetching = false
                lastLoadFailed = snap == null
                if (snap == null) {
                    statusLabel.text = L10n.shortTermLoadFailed
                    statusLabel.foreground = QuoteRenderer.negativeColor(state.colorScheme) ?: Color(0xE53935)
                } else {
                    snapshot = snap
                    rebuildThemeRows(keepSelection = true)
                    updateStatusText()
                }
                refreshEmptyText()
            }
        }
    }

    private fun rebuildThemeRows(keepSelection: Boolean = false) {
        val snap = snapshot ?: return
        val keepId = if (keepSelection) currentThemeId else null
        val q = searchField.text.trim()
        themeRows = if (q.isEmpty()) snap.themes else snap.themes.filter { t ->
            t.name.contains(q, ignoreCase = true) || t.reason.contains(q, ignoreCase = true) ||
                t.members.any { it.name.contains(q, ignoreCase = true) || it.code.contains(q) }
        }
        themeModel.fireTableDataChanged()
        refreshEmptyText()
        if (themeRows.isEmpty()) {
            stockRows = emptyList()
            stockModel.fireTableDataChanged()
            return
        }
        val targetId = keepId?.takeIf { id -> themeRows.any { it.id == id } } ?: themeRows.first().id
        selectThemeById(targetId, expand = true)
    }

    /** 按题材 id 选中行；fireTableDataChanged 后行号映射会变，必须反查 */
    private fun selectThemeById(id: String, expand: Boolean) {
        val idx = themeRows.indexOfFirst { it.id == id }
        if (idx < 0) return
        val viewIdx = try { themeTable.convertRowIndexToView(idx) } catch (_: Exception) { idx }
        if (viewIdx < 0) return
        updatingSelection = true
        try {
            themeTable.setRowSelectionInterval(viewIdx, viewIdx)
            // 刷新保留选中时排序可能变化，选区默认不会自动滚动，必须手动滚回视野
            themeTable.scrollRectToVisible(themeTable.getCellRect(viewIdx, 0, true))
        } finally {
            updatingSelection = false
        }
        if (expand) expandTheme(themeRows[idx])
    }

    private fun expandTheme(theme: ShortTermTheme) {
        if (currentThemeId != theme.id) {
            currentThemeId = theme.id
            chartPanel.close()
            stockRows = emptyList()
            stockModel.fireTableDataChanged()
        }
        if (expanding) {
            pendingTheme = theme
            return
        }
        expanding = true
        stockLoading = true
        refreshEmptyText()
        ApplicationManager.getApplication().executeOnPooledThread {
            val stocks = try {
                ShortTermService.getThemeStocks(theme) { msg ->
                    SwingUtilities.invokeLater { if (currentThemeId == theme.id) statusLabel.text = msg }
                }
            } catch (_: Exception) { emptyList() }
            SwingUtilities.invokeLater {
                expanding = false
                stockLoading = false
                if (currentThemeId == theme.id) {
                    stockRows = stocks
                    stockModel.fireTableDataChanged()
                    stockTable.rowSorter = newStockSorter()
                    applyColumnWidths()
                    updateStatusText()
                }
                refreshEmptyText()
                pendingTheme?.let {
                    pendingTheme = null
                    expandTheme(it)
                }
            }
        }
    }

    private fun updateStatusText() {
        val snap = snapshot ?: return
        val today = LocalDate.now(shZone).toString()
        val suffix = when {
            snap.aiUsed -> " · " + L10n.shortTermAiOn
            else -> ""
        }
        val dateNote = if (snap.tradeDate != today) " · " + L10n.shortTermPrevDay(snap.tradeDate) else ""
        statusLabel.text = L10n.shortTermSummary(
            snap.themes.size, snap.ztCount, snap.maxLianban) + suffix + dateNote +
            " · " + L10n.lblLastUpdate + " " + LocalTime.now(shZone).format(
                java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        statusLabel.foreground = UiTheme.DIM_FG
        statusLabel.toolTipText = "<html>" + listOfNotNull(snap.note, L10n.shortTermDataTip)
            .joinToString("<br>") + "</html>"
    }

    private fun refreshEmptyText() {
        themeTable.emptyText.text = when {
            themeFetching && snapshot == null -> L10n.shortTermLoading
            lastLoadFailed && themeRows.isEmpty() -> L10n.shortTermLoadFailed
            themeRows.isEmpty() && snapshot != null && searchField.text.isNotBlank() -> L10n.shortTermNoMatch
            else -> L10n.shortTermEmpty
        }
        stockTable.emptyText.text = when {
            stockLoading -> L10n.shortTermStocksLoading
            currentThemeId == null -> L10n.shortTermStocksHint
            else -> L10n.shortTermStocksEmpty
        }
    }

    // ══════════════════ 右键菜单 ══════════════════

    private fun showThemeMenu(e: MouseEvent) {
        val viewRow = themeTable.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
        themeTable.setRowSelectionInterval(viewRow, viewRow)
        val modelRow = themeTable.convertRowIndexToModel(viewRow)
        val t = themeRows.getOrNull(modelRow) ?: return
        val popup = JPopupMenu()
        popup.add(JMenuItem(L10n.btnCopyName).also { mi ->
            mi.addActionListener {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(t.name), null)
            } })
        if (t.members.isNotEmpty()) {
            popup.add(JMenuItem(L10n.shortTermCopyMembers).also { mi ->
                mi.addActionListener {
                    val text = t.members.joinToString("\n") { "${it.code} ${it.name}" }
                    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
                } })
        }
        popup.show(themeTable, e.x, e.y)
    }

    private fun showStockMenu(e: MouseEvent) {
        val viewRow = stockTable.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
        stockTable.setRowSelectionInterval(viewRow, viewRow)
        val modelRow = stockTable.convertRowIndexToModel(viewRow)
        val s = stockRows.getOrNull(modelRow) ?: return
        val popup = JPopupMenu()
        popup.add(JMenuItem(L10n.btnOpenBrowser).also { mi ->
            mi.addActionListener { BrowserUtil.browse(stockUrl(s.symbol)) } })
        popup.add(JMenuItem(L10n.btnCopySymbol).also { mi ->
            mi.addActionListener {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(s.code), null)
            } })
        popup.add(JMenuItem(L10n.btnCopyName).also { mi ->
            mi.addActionListener {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(s.name), null)
            } })
        popup.show(stockTable, e.x, e.y)
    }

    private fun stockUrl(symbol: String): String = when {
        symbol.startsWith("bj") -> "https://quote.eastmoney.com/bj/${symbol.removePrefix("bj")}.html"
        else -> "https://quote.eastmoney.com/${symbol.uppercase()}.html"
    }

    // ══════════════════ 文案与生命周期 ══════════════════

    private fun updateTexts() {
        refreshBtn.text = L10n.btnRefresh
        hintLabel.text = L10n.shortTermExpandHint
        searchField.toolTipText = L10n.shortTermFilterHint
        themeHeaderTips = mapOf(
            "name"    to L10n.shortTermTipTheme,
            "kind"    to L10n.shortTermTipCategory,
            "score"   to L10n.shortTermTipHeat,
            "zt"      to L10n.shortTermTipZt,
            "maxLb"   to L10n.shortTermTipMaxLb,
            "avg"     to L10n.shortTermTipAvg,
            "members" to L10n.shortTermTipMembers,
            "reason"  to L10n.shortTermTipReason,
        )
        stockHeaderTips = mapOf(
            "name"     to L10n.shortTermTipStockName,
            "chg"      to L10n.shortTermTipChg,
            "g5"       to L10n.shortTermTipGain5,
            "g10"      to L10n.shortTermTipGain10,
            "g20"      to L10n.shortTermTipGain20,
            "g30"      to L10n.shortTermTipGain30,
            "dev10"    to L10n.shortTermTipDev10,
            "lianban"  to L10n.shortTermTipLianban,
            "upSpace"  to L10n.shortTermTipUpSpace,
            "industry" to L10n.shortTermTipIndustry,
        )
        themeModel.fireTableStructureChanged()
        stockModel.fireTableStructureChanged()
        themeTable.rowSorter = newThemeSorter()
        stockTable.rowSorter = newStockSorter()
        themeCols.forEachIndexed { i, col ->
            themeTable.viewColumn(i)?.cellRenderer = QuoteRenderer(col.type)
        }
        stockCols.forEachIndexed { i, col ->
            stockTable.viewColumn(i)?.cellRenderer = when (col.key) {
                "name"    -> StockNameRenderer()
                "lianban" -> LianbanRenderer()
                "upSpace" -> UpSpaceRenderer()
                else      -> QuoteRenderer(col.type)
            }
        }
        applyColumnWidths()
        statusLabel.toolTipText = L10n.shortTermDataTip
        stockModel.fireTableDataChanged()
        currentThemeId?.let { id -> if (themeRows.any { it.id == id }) selectThemeById(id, expand = false) }
        updateStatusText()
        refreshEmptyText()
        revalidate(); repaint()
    }

    override fun onLanguageChanged() = updateTexts()

    override fun onFeatureToggleChanged() {
        if (state.enableShortTermPanel) {
            if (refreshTimer == null) scheduleRefresh()
            fetchAsync()
        } else {
            refreshTimer?.stop()
            refreshTimer = null
        }
    }

    private fun scheduleRefresh() {
        refreshTimer = Timer(60_000) { fetchAsync() }.also { it.isRepeats = true; it.start() }
    }

    fun dispose() {
        refreshTimer?.stop()
        chartPanel.disposeResources()
        state.removeLanguageListener(this)
        state.removeFeatureToggleListener(this)
    }
}
