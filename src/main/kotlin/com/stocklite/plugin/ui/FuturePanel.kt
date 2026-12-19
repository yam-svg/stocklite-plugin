package com.stocklite.plugin.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.Messages
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.AiAnalysisService
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.service.PortfolioWatcherService
import com.stocklite.plugin.state.*
import com.stocklite.plugin.ui.common.QuoteColumnType
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.centerTableHeader
import com.stocklite.plugin.ui.common.viewColumn
import com.stocklite.plugin.ui.dialogs.AddFutureDialog
import com.stocklite.plugin.ui.dialogs.ManageGroupsDialog
import com.intellij.ide.BrowserUtil
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.MarketTimeUtil
import com.stocklite.plugin.util.StealthName
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import javax.swing.*
import javax.swing.event.TableColumnModelEvent
import javax.swing.event.TableColumnModelListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter
import com.stocklite.plugin.ui.common.TriStateRowSorter

class FuturePanel : JPanel(BorderLayout()),
    StockliteState.LanguageListener,
    StockliteState.RefreshIntervalListener,
    StockliteState.DataChangeListener {

    private val chartPanel = InlineChartPanel()
    private val aiPanel    = AiAnalysisPanel(AiAnalysisService.promptForFuture)
    private val state get() = StockliteState.getInstance()
    private var currentGroupId = SystemGroups.ALL_FUTURE_ID
    private var rows: List<Pair<FutureData, FutureQuote?>> = emptyList()
    private val quotes = mutableMapOf<String, FutureQuote>()

    private data class ColDef(
        val key: String, val title: String, val type: QuoteColumnType,
        val getValue: (FutureData, FutureQuote?) -> Any
    )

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

    private companion object {
        /** 分组列多标签分隔符：渲染与点击命中计算共用，保证两者排版一致 */
        const val GROUP_TAG_SEP = " · "
    }

    private val allCols get() = listOf(
        ColDef("name",         L10n.colName,      QuoteColumnType.PLAIN) { f, _  -> StealthName.display(f.alias.ifBlank { f.name }) },
        ColDef("group",        L10n.colGroup,     QuoteColumnType.PLAIN) { f, _  ->
            groupTagsOf(f).joinToString(GROUP_TAG_SEP) { it.second }
        },
        ColDef("symbol",       L10n.colSymbol,    QuoteColumnType.PLAIN) { f, _  -> f.symbol },
        ColDef("price",        L10n.colPrice,     QuoteColumnType.PRICE) { _, q  -> q?.price ?: 0.0 },
        ColDef("changePercent",L10n.colChangePct, QuoteColumnType.PCT)   { _, q  -> q?.changePercent ?: 0.0 },
    )

    private val tableModel = object : AbstractTableModel() {
        override fun getRowCount()           = rows.size
        override fun getColumnCount()        = allCols.size
        override fun getColumnName(col: Int) = allCols[col].title
        override fun isCellEditable(r: Int, c: Int) = false
        override fun getColumnClass(col: Int): Class<*> =
            if (allCols[col].type != QuoteColumnType.PLAIN) Double::class.java else String::class.java
        override fun getValueAt(row: Int, col: Int): Any {
            val (f, q) = rows[row]
            return allCols[col].getValue(f, q)
        }
    }

    private val table      = JBTable(tableModel)
    private val groupCombo = JComboBox<String>()
    private var updatingCombo = false
    private val statusLabel  = JLabel(MarketTimeUtil.getMarketStatusText())
    private var panelActive  = true
    private var refreshTimer: Timer? = null

    private lateinit var groupLbl:   JLabel
    private lateinit var manageBtn:  JButton
    private lateinit var addBtn:     JButton
    private lateinit var upBtn:      JButton
    private lateinit var downBtn:    JButton
    private lateinit var refreshBtn: JButton
    private lateinit var filterField: SearchTextField

    init {
        seedDefaults()
        state.addLanguageListener(this)
        state.addRefreshIntervalListener(this)
        state.addDataChangeListener(this)
        setupTable()
        table.rowSorter = TriStateRowSorter(tableModel)
        buildUI()
        refreshGroups()
        scheduleRefresh()
        addHierarchyListener { _ ->
            val showing = isShowing
            if (showing != panelActive) {
                panelActive = showing
                if (showing) fetchQuotesAsync()
            }
        }
    }

    override fun onDataChanged() { refreshGroups() }

    override fun onLanguageChanged() {
        tableModel.fireTableStructureChanged()
        table.rowSorter = TriStateRowSorter(tableModel)
        applyRenderers()
        refreshGroups()
        groupLbl.text   = L10n.lblGroup
        manageBtn.text  = L10n.btnManageGroups
        addBtn.text     = L10n.btnAddFuture
        refreshBtn.text = L10n.btnRefresh
        statusLabel.text = MarketTimeUtil.getMarketStatusText()
        revalidate(); repaint()
    }

    override fun onRefreshIntervalChanged() {
        refreshTimer?.stop()
        scheduleRefresh()
    }

    /**
     * 首次使用时内置一组常见期货（新浪外盘代码），安装后标签页即有数据可看。
     * futuresDefaultsSeeded 置位后不再播种，用户删除的内置合约不会复活。
     * 在注册数据监听之前调用，避免播种过程中的 notify 打到未完成的 UI。
     */
    private fun seedDefaults() = state.mutation {
        if (state.futuresDefaultsSeeded) return@mutation
        state.futuresDefaultsSeeded = true
        if (state.futures.isNotEmpty() || state.futureGroups.isNotEmpty()) return@mutation
        val group = state.createFutureGroup(L10n.futureDefaultGroup)
        state.createFuture("hf_NQ",  "纳斯达克100", group.id)
        state.createFuture("hf_OIL", "布伦特原油",  group.id)
    }

    // 用户拖动列头后视图顺序 ≠ 模型顺序，套用渲染器/列宽必须经 viewColumn 映射，否则挂错列
    private fun applyRenderers() {
        allCols.forEachIndexed { i, col ->
            table.viewColumn(i)?.cellRenderer = when (col.key) {
                "group" -> GroupRenderer()
                else    -> QuoteRenderer(col.type)
            }
        }
        // Restore column widths
        allCols.forEachIndexed { i, col ->
            val saved = state.getColumnWidth("future.${col.key}")
            if (saved != null) table.viewColumn(i)?.preferredWidth = saved
        }
        table.viewColumn(0)?.preferredWidth = state.getColumnWidth("future.name") ?: 120
    }

    private fun installColumnWidthListener() {
        table.columnModel.addColumnModelListener(object : TableColumnModelListener {
            override fun columnMarginChanged(e: javax.swing.event.ChangeEvent) {
                allCols.forEachIndexed { i, col ->
                    val w = table.viewColumn(i)?.width ?: 0
                    if (w > 0) state.setColumnWidth("future.${col.key}", w)
                }
            }
            override fun columnAdded(e: TableColumnModelEvent) {}
            override fun columnRemoved(e: TableColumnModelEvent) {}
            override fun columnMoved(e: TableColumnModelEvent) {}
            override fun columnSelectionChanged(e: javax.swing.event.ListSelectionEvent) {}
        })
    }

    private fun setupTable() {
        applyRenderers()
        installColumnWidthListener()
        table.autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
        table.rowHeight = 24
        table.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        centerTableHeader(table)

        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isRightMouseButton(e)) return
                val viewRow = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                val viewCol = table.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
                val modelRow = table.convertRowIndexToModel(viewRow)
                if (modelRow < 0 || modelRow >= rows.size) return
                val (f, q) = rows[modelRow]
                // 分组列：点在标签上→按该分组筛选；点在空白处→维护分组/切换系统视图
                if (columnKeyAt(viewCol) == "group") {
                    val gid = groupTagAt(f, viewRow, viewCol, e.point)
                    if (gid != null) switchToGroup(gid) else showGroupPopup(f, e)
                    return
                }
                if (table.getColumnName(viewCol) != L10n.colChangePct) return
                chartPanel.showChart(
                    displayName   = f.alias.ifBlank { f.name },
                    displaySymbol = f.symbol,
                    changePercent = q?.changePercent ?: 0.0,
                    prevClose     = q?.prevClose ?: 0.0,
                    fetchData     = { ChartDataService.getFutureIntraday(f.symbol) }
                )
            }
            override fun mousePressed(e: MouseEvent)  { if (SwingUtilities.isRightMouseButton(e)) showContextMenu(e) }
            override fun mouseReleased(e: MouseEvent) { if (SwingUtilities.isRightMouseButton(e)) showContextMenu(e) }
        })
        table.addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val col = table.columnAtPoint(e.point)
                val isGroupCol = col >= 0 && columnKeyAt(col) == "group"
                table.cursor = if (isGroupCol || (col >= 0 && table.getColumnName(col) == L10n.colChangePct))
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                else Cursor.getDefaultCursor()
                table.toolTipText = if (isGroupCol) L10n.tipGroupCell else null
            }
        })

        com.stocklite.plugin.ui.common.TableRowDragHandler.install(table) { from, to ->
            moveRowTo(from, to)
        }
    }

    private fun showContextMenu(e: MouseEvent) {
        val viewRow = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
        table.setRowSelectionInterval(viewRow, viewRow)
        val modelRow = table.convertRowIndexToModel(viewRow)
        if (modelRow < 0 || modelRow >= rows.size) return
        val (f, q) = rows[modelRow]

        val popup = JPopupMenu()
        popup.add(JMenuItem(L10n.menuRename).also { it.addActionListener {
            val input = JOptionPane.showInputDialog(this@FuturePanel, L10n.dlgAliasPrompt, f.alias.ifBlank { f.name })
            if (input != null) {  // null=取消；空串=恢复默认名称
                state.setFutureAlias(f.id, input.trim().takeIf { a -> a != f.name } ?: "")
                loadRows()
            }
        }})
        popup.add(JCheckBoxMenuItem(
            L10n.menuStatusBarCarousel,
            state.isInStatusBarCarousel(StatusBarCarouselData.KIND_FUTURE, f.symbol)
        ).apply {
            toolTipText = L10n.tipStatusBarCarousel
            addActionListener {
                StockliteState.getInstance()
                    .setStatusBarCarousel(StatusBarCarouselData.KIND_FUTURE, f.symbol, isSelected)
            }
        })
        // 分组子菜单：合约只归属一个分组，勾选即切换，取消则移出分组
        popup.add(JMenu(L10n.colGroup).also { menu ->
            groupToggleItems(listOf(f.id)).forEach { menu.add(it) }
            if (state.futureGroups.isNotEmpty()) menu.addSeparator()
            menu.add(newGroupMenuItem(listOf(f.id)))
        })
        popup.add(JMenuItem(L10n.btnDelete).also { it.addActionListener {
            if (JOptionPane.showConfirmDialog(this@FuturePanel, L10n.dlgConfirmDelete(f.name),
                    L10n.dlgConfirmTitle, JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                state.deleteFuture(f.id); loadRows()
            }
        }})
        popup.addSeparator()
        popup.add(JMenuItem(L10n.btnCopySymbol).also { it.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(f.symbol), null)
        }})
        popup.add(JMenuItem(L10n.btnCopyName).also { it.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(f.name), null)
        }})
        popup.add(JMenuItem(L10n.btnOpenBrowser).also { it.addActionListener {
            BrowserUtil.browse(buildFutureUrl(f.symbol))
        }})
        if (state.enableAiDeepAnalysis) {
            popup.addSeparator()
            popup.add(JMenuItem(L10n.btnAiDeepAnalysis).also { it.addActionListener {
                val ctx = buildString {
                    appendLine("名称：${f.name}"); appendLine("合约：${f.symbol}")
                    if (q != null) {
                        val sign = if (q.changePercent >= 0) "+" else ""
                        appendLine("现价：${"%.2f".format(q.price)}")
                        appendLine("涨跌幅：$sign${"%.2f".format(q.changePercent)}%")
                        if (q.prevClose > 0) appendLine("昨结算：${"%.2f".format(q.prevClose)}")
                    }
                }.trim()
                com.stocklite.plugin.ui.dialogs.AiDeepAnalysisDialog(
                    displayTitle = "${f.name} (${f.symbol})",
                    itemContext  = ctx
                ).show()
            }})
        }
        popup.show(table, e.x, e.y)
    }

    private fun buildFutureUrl(symbol: String): String {
        val sym = symbol.trim()
        // 东方财富期货行情页：国内 nf_IF2506 → IF2506，国际 hf_GC → GC，统一大写
        val contract = when {
            sym.startsWith("nf_") -> sym.removePrefix("nf_").uppercase()
            sym.startsWith("hf_") -> sym.removePrefix("hf_").uppercase()
            else -> sym.uppercase()
        }
        return "https://quote.eastmoney.com/qihuo/$contract.html"
    }

    private fun buildUI() {
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
        groupLbl   = JLabel(L10n.lblGroup)
        manageBtn  = JButton(L10n.btnManageGroups)
        addBtn     = JButton(L10n.btnAddFuture)
        upBtn      = JButton("↑")
        downBtn    = JButton("↓")
        refreshBtn = JButton(L10n.btnRefresh)
        filterField = SearchTextField().also { it.preferredSize = Dimension(120, 26) }

        upBtn.isVisible   = false
        downBtn.isVisible = false

        toolbar.add(groupLbl); toolbar.add(groupCombo)
        toolbar.add(refreshBtn)
        toolbar.add(manageBtn); toolbar.add(addBtn)
        toolbar.add(upBtn);    toolbar.add(downBtn)
        toolbar.add(JLabel(L10n.lblFilter)); toolbar.add(filterField)

        val bottomBar = JPanel(FlowLayout(FlowLayout.LEFT, 12, 2))
        bottomBar.add(statusLabel)

        val centerWrapper = JPanel(BorderLayout())
        centerWrapper.add(JBScrollPane(table), BorderLayout.CENTER)
        centerWrapper.add(chartPanel, BorderLayout.SOUTH)

        val mainWrapper = JPanel(BorderLayout())
        mainWrapper.add(centerWrapper, BorderLayout.CENTER)
        mainWrapper.add(aiPanel,       BorderLayout.SOUTH)

        add(toolbar,     BorderLayout.NORTH)
        add(mainWrapper, BorderLayout.CENTER)
        add(bottomBar,   BorderLayout.SOUTH)

        filterField.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = updateFilter()
        })

        groupCombo.addActionListener {
            if (updatingCombo) return@addActionListener
            val idx = groupCombo.selectedIndex.takeIf { it >= 0 } ?: return@addActionListener
            currentGroupId = groupIdList()[idx]; loadRows(); fetchQuotesAsync()
        }

        manageBtn.addActionListener {
            ManageGroupsDialog(groups = state.futureGroups,
                onCreate = { name -> state.createFutureGroup(name) },
                onRename = { id, name -> state.updateFutureGroup(id, name) },
                onDelete = { id -> state.deleteFutureGroup(id) },
                onDone   = { refreshGroups() }).show()
        }

        addBtn.addActionListener {
            AddFutureDialog(
                groupId = currentGroupId.takeIf { it != SystemGroups.ALL_FUTURE_ID }
                    ?: state.futureGroups.firstOrNull()?.id ?: "",
                groups  = state.futureGroups
            ) { symbol, name, groupId ->
                state.createFuture(symbol, name, groupId)
                loadRows(); fetchQuotesAsync()
            }.show()
        }

        upBtn.addActionListener   { moveRow(-1) }
        downBtn.addActionListener { moveRow(+1) }
        refreshBtn.addActionListener { fetchQuotesAsync() }

        table.selectionModel.addListSelectionListener {
            val hasSelection = table.selectedRow >= 0
            upBtn.isVisible   = hasSelection
            downBtn.isVisible = hasSelection
            toolbar.revalidate(); toolbar.repaint()
        }
    }

    private fun updateFilter() {
        val text = filterField.text.trim()
        val sorter = table.rowSorter as? TableRowSorter<*> ?: return
        sorter.rowFilter = if (text.isEmpty()) null else RowFilter.regexFilter("(?i)${Regex.escape(text)}")
    }

    private fun moveRow(delta: Int) {
        val viewRow   = table.selectedRow.takeIf { it >= 0 } ?: return
        val modelRow  = table.convertRowIndexToModel(viewRow)
        val targetIdx = modelRow + delta
        val items     = state.getFuturesForGroup(currentGroupId)
        if (targetIdx < 0 || targetIdx >= items.size) return
        val movingId = items[modelRow].id
        val targetId = items[targetIdx].id
        state.mutation {
            state.futures.sortedBy { it.sortOrder }.forEachIndexed { i, f -> f.sortOrder = i }
            val fresh = state.getFuturesForGroup(currentGroupId)
            val movingIdx = fresh.indexOfFirst { it.id == movingId }
            val targetPos = fresh.indexOfFirst { it.id == targetId }
            if (movingIdx < 0 || targetPos < 0) return@mutation
            val a = fresh[movingIdx]; val b = fresh[targetPos]
            val tmp = a.sortOrder
            state.futures.find { it.id == a.id }?.sortOrder = b.sortOrder
            state.futures.find { it.id == b.id }?.sortOrder = tmp
            state.notifyDataChanged()
        }
        (table.rowSorter as? TableRowSorter<*>)?.sortKeys = emptyList()
        loadRows()
        val newRow = targetIdx.coerceIn(0, tableModel.rowCount - 1)
        table.setRowSelectionInterval(newRow, newRow)
        table.scrollRectToVisible(table.getCellRect(newRow, 0, true))
    }

    private fun moveRowTo(fromModelRow: Int, toModelRow: Int) {
        val items = state.getFuturesForGroup(currentGroupId)
        if (fromModelRow !in items.indices || toModelRow !in items.indices) return
        val fromId = items[fromModelRow].id
        val toId   = items[toModelRow].id
        state.mutation {
            state.futures.sortedBy { it.sortOrder }.forEachIndexed { i, f -> f.sortOrder = i }
            val groupItems = state.getFuturesForGroup(currentGroupId)
            val fromIdx = groupItems.indexOfFirst { it.id == fromId }
            val toIdx   = groupItems.indexOfFirst { it.id == toId }
            if (fromIdx < 0 || toIdx < 0) return@mutation
            val sortOrders = groupItems.map { g -> state.futures.find { it.id == g.id }!!.sortOrder }.sorted()
            val mutable = groupItems.toMutableList()
            mutable.add(toIdx, mutable.removeAt(fromIdx))
            mutable.forEachIndexed { i, data -> state.futures.find { it.id == data.id }?.sortOrder = sortOrders[i] }
            state.notifyDataChanged()
        }
        loadRows()
        val newRow = toModelRow.coerceIn(0, tableModel.rowCount - 1)
        table.setRowSelectionInterval(newRow, newRow)
        table.scrollRectToVisible(table.getCellRect(newRow, 0, true))
    }

    // ══════════════════════════════════════════════════════════════
    // 列表内分组维护（分组列 / 右键子菜单）
    // ══════════════════════════════════════════════════════════════

    /** 合约所属分组（name 供渲染；已不存在的分组自动忽略） */
    private fun groupTagsOf(f: FutureData): List<Pair<String, String>> =
        state.futureGroups.find { it.id == f.groupId }?.let { listOf(f.groupId to it.name) } ?: emptyList()

    /** 视图列 → 列 key（allCols 为模型序，需先做视图/模型换算） */
    private fun columnKeyAt(viewCol: Int): String? =
        allCols.getOrNull(table.convertColumnIndexToModel(viewCol))?.key

    /** 命中测试：分组列中鼠标落在哪个标签上，返回分组 id；未命中（空白处）返回 null */
    private fun groupTagAt(f: FutureData, viewRow: Int, viewCol: Int, p: Point): String? {
        val tags = groupTagsOf(f)
        if (tags.isEmpty()) return null
        // 按纯文本累计宽度判断命中区（渲染 HTML 不改变字形宽度，与纯文本一致）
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
     * 点击分组列空白处：顶部为系统视图（不可勾选，仅切换）；
     * 中部为用户分组的勾选项；底部可新建分组。
     */
    private fun showGroupPopup(f: FutureData, e: MouseEvent) {
        val popup = JPopupMenu()
        popup.add(JMenuItem(L10n.groupAllFutures).apply {
            addActionListener { switchToGroup(SystemGroups.ALL_FUTURE_ID) }
        })
        popup.addSeparator()
        groupToggleItems(listOf(f.id)).forEach { popup.add(it) }
        if (state.futureGroups.isNotEmpty()) popup.addSeparator()
        popup.add(newGroupMenuItem(listOf(f.id)))
        popup.show(table, e.x, e.y)
    }

    /** 生成分组勾选项：合约单归属，勾选即设为该组，取消当前组即移出分组 */
    private fun groupToggleItems(targets: List<String>): List<JMenuItem> {
        val st = state
        return st.futureGroups.map { g ->
            val allIn = targets.all { id -> futureGroupIdOf(id) == g.id }
            JCheckBoxMenuItem(g.name, allIn).apply {
                addActionListener {
                    targets.forEach { id -> st.setFutureGroup(id, if (allIn) "" else g.id) }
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
                val g = st.createFutureGroup(name)
                targets.forEach { id -> st.setFutureGroup(id, g.id) }
            }
        }
    }

    private fun futureGroupIdOf(id: String): String? = state.futures.find { it.id == id }?.groupId

    private fun groupIdList() = listOf(SystemGroups.ALL_FUTURE_ID) + state.futureGroups.map { it.id }
    private fun groupNameList() = listOf(L10n.groupAllFutures) + state.futureGroups.map { it.name }

    fun refreshGroups() {
        val ids = groupIdList(); val names = groupNameList()
        val prevId = currentGroupId
        updatingCombo = true
        try {
            groupCombo.removeAllItems()
            names.forEach { groupCombo.addItem(it) }
            val idx = ids.indexOf(prevId).takeIf { it >= 0 } ?: 0
            groupCombo.selectedIndex = idx; currentGroupId = ids[idx]
        } finally { updatingCombo = false }
        loadRows()
    }

    private fun loadRows() {
        rows = state.getFuturesForGroup(currentGroupId).map { it to quotes[it.symbol] }
        tableModel.fireTableDataChanged()
        statusLabel.text = MarketTimeUtil.getMarketStatusText()
    }

    fun fetchQuotesAsync() {
        if (!panelActive) return
        val symbols = rows.map { it.first.symbol }.distinct().ifEmpty { return }
        ApplicationManager.getApplication().executeOnPooledThread {
            val fetched = MarketDataService.getFutureQuotes(symbols)
            SwingUtilities.invokeLater {
                PortfolioWatcherService.getInstance().onFutureQuotes(fetched)
                quotes.putAll(fetched)
                rows = rows.map { (f, _) -> f to quotes[f.symbol] }
                tableModel.fireTableDataChanged()
                statusLabel.text = MarketTimeUtil.getMarketStatusText()
                aiPanel.updateContext(buildAiContext())
            }
        }
    }

    private fun buildAiContext(): String {
        val valid = rows.filter { (_, q) -> q != null }.ifEmpty { return "" }
        val sb = StringBuilder("期货行情（共 ${valid.size} 个合约）:\n")
        for ((f, q) in valid) {
            val sign = if (q!!.changePercent >= 0) "+" else ""
            sb.appendLine("- ${f.name}(${f.symbol}): ${"%.2f".format(q.price)}  $sign${"%.2f".format(q.changePercent)}%")
        }
        return sb.toString().trim()
    }

    private fun scheduleRefresh() {
        val intervalMs = state.refreshIntervalStock * 1000L  // futures use stock interval
        refreshTimer = Timer(intervalMs.toInt()) { fetchQuotesAsync() }.also {
            it.isRepeats = true; it.start()
        }
    }

    /** 工具窗口销毁时释放全部跨重建存活的注册与重资源（StocklitePanel.dispose 级联调用） */
    fun dispose() {
        refreshTimer?.stop()
        chartPanel.disposeResources()
        aiPanel.dispose()
        state.removeLanguageListener(this)
        state.removeRefreshIntervalListener(this)
        state.removeDataChangeListener(this)
    }
}
