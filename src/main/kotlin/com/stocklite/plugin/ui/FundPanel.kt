package com.stocklite.plugin.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.Messages
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.AiAnalysisService
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.state.*
import com.stocklite.plugin.ui.common.QuoteColumnType
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.dialogs.AddFundDialog
import com.stocklite.plugin.ui.dialogs.ManageGroupsDialog
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.centerTableHeader
import com.stocklite.plugin.ui.common.viewColumn
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.MarketTimeUtil
import com.stocklite.plugin.util.StealthName
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import com.intellij.ide.BrowserUtil
import javax.swing.*
import javax.swing.event.TableColumnModelEvent
import javax.swing.event.TableColumnModelListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableRowSorter
import com.stocklite.plugin.ui.common.TriStateRowSorter

class FundPanel : JPanel(BorderLayout()),
    StockliteState.ColumnSettingsListener,
    StockliteState.LanguageListener,
    StockliteState.RefreshIntervalListener,
    StockliteState.FundQuotesRefreshListener,
    StockliteState.DataChangeListener {

    private val chartPanel = InlineChartPanel()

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

    private data class ColDef(
        val key: String, val title: String, val type: QuoteColumnType,
        val getValue: (FundData, FundQuote?) -> Any
    )

    private val allCols get() = listOf(
        ColDef("name",         L10n.colName,       QuoteColumnType.PLAIN)  { f, _  -> StealthName.display(f.alias.ifBlank { f.name }) },
        ColDef("group",        L10n.colGroup,      QuoteColumnType.PLAIN)  { f, _  ->
            groupTagsOf(f).joinToString(GROUP_TAG_SEP) { it.second }
        },
        ColDef("nav",          L10n.colNav,         QuoteColumnType.PRICE4) { _, q  -> q?.nav ?: 0.0 },
        ColDef("changePercent",L10n.colOfficialChg, QuoteColumnType.PCT)    { _, q  -> q?.changePercent ?: 0.0 },
        ColDef("navDate",      L10n.colNavDate,     QuoteColumnType.PLAIN)  { _, q  ->
            val d = q?.date ?: return@ColDef "--"
            if (d.length >= 10) d.substring(5) else d
        },
        ColDef("code",         L10n.colSymbol,     QuoteColumnType.PLAIN)        { f, _  -> f.code },
        ColDef("shares",       L10n.colShares,     QuoteColumnType.QTY)          { f, _  -> f.shares },
        ColDef("costNav",      L10n.colCostNav,    QuoteColumnType.PRICE4)       { f, _  -> f.costNav },
        ColDef("marketValue",  L10n.colValue,      QuoteColumnType.VALUE)        { f, q  ->
            if (f.shares > 0) (q?.nav ?: 0.0) * f.shares else 0.0
        },
        ColDef("dayPnl",       L10n.colDayPnl,     QuoteColumnType.PNL)          { f, q  ->
            val n   = q?.nav ?: 0.0
            val chg = q?.changePercent ?: 0.0
            // 官方涨跌幅是最新净值相对上一净值的涨跌，反推上一净值 prevNav=nav/(1+chg/100)，盈亏=(nav-prevNav)*份额
            if (f.shares > 0 && n > 0 && chg > -100.0) n * f.shares * (1 - 100.0 / (100.0 + chg)) else 0.0
        },
        ColDef("pnl",          L10n.colPnl,        QuoteColumnType.PNL)          { f, q  ->
            val n = q?.nav ?: 0.0
            if (f.shares > 0 && n > 0) (n - f.costNav) * f.shares else 0.0
        },
        ColDef("pnlPercent",   L10n.colPnlPct,    QuoteColumnType.PCT)          { f, q  ->
            val n = q?.nav ?: 0.0
            if (f.shares > 0 && n > 0 && f.costNav > 0) (n - f.costNav) / f.costNav * 100.0 else 0.0
        },
    )

    private var visibleCols: List<ColDef> = emptyList()
    private val state get() = StockliteState.getInstance()
    private var currentGroupId = SystemGroups.ALL_FUND_ID
    private var rows: List<Pair<FundData, FundQuote?>> = emptyList()
    private val quotes = mutableMapOf<String, FundQuote>()

    private val tableModel = object : AbstractTableModel() {
        override fun getRowCount()           = rows.size
        override fun getColumnCount()        = visibleCols.size
        override fun getColumnName(col: Int) = visibleCols[col].title
        override fun isCellEditable(r: Int, c: Int) = false
        override fun getColumnClass(col: Int): Class<*> =
            if (col < visibleCols.size && visibleCols[col].type != QuoteColumnType.PLAIN)
                Double::class.java else String::class.java
        override fun getValueAt(row: Int, col: Int): Any {
            val (f, q) = rows[row]
            return visibleCols[col].getValue(f, q)
        }
    }

    private val aiPanel      = AiAnalysisPanel(AiAnalysisService.promptForFund)
    private val table        = JBTable(tableModel)
    private val groupCombo   = JComboBox<String>()
    private var updatingCombo = false
    private val summaryLabel = JLabel("${L10n.lblTotalValue} --   ${L10n.lblTotalPnl} --")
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
        state.addColumnListener(this)
        state.addLanguageListener(this)
        state.addRefreshIntervalListener(this)
        state.addFundQuotesListener(this)
        state.addDataChangeListener(this)
        rebuildVisibleCols()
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

    /**
     * 首次使用时内置两只知名场外基金，安装后标签页即有数据可看。
     * fundsDefaultsSeeded 置位后不再播种，用户删除的内置基金不会复活。
     * 在注册数据监听之前调用，避免播种过程中的 notify 打到未完成的 UI。
     */
    private fun seedDefaults() {
        if (state.fundsDefaultsSeeded) return
        state.mutation {
            if (state.fundsDefaultsSeeded) return@mutation
            state.fundsDefaultsSeeded = true
            if (state.funds.isNotEmpty() || state.fundGroups.isNotEmpty()) return@mutation
            val group = state.createFundGroup(L10n.fundDefaultGroup)
            state.createFund("161725", "招商中证白酒指数(LOF)A", group.id, 0.0, 0.0)
            state.createFund("110011", "易方达优质精选混合",     group.id, 0.0, 0.0)
        }
    }

    override fun onColumnSettingsChanged() { rebuildVisibleCols(); loadRows(); restoreColumnWidths() }

    override fun onDataChanged() { refreshGroups() }

    override fun onLanguageChanged() {
        rebuildVisibleCols()
        refreshGroups()
        groupLbl.text   = L10n.lblGroup
        manageBtn.text  = L10n.btnManageGroups
        addBtn.text     = L10n.btnAddFund
        refreshBtn.text = L10n.btnRefresh
        updateSummary()
        revalidate(); repaint()
    }

    override fun onRefreshIntervalChanged() {
        refreshTimer?.stop()
        scheduleRefresh()
    }

    override fun onFundQuotesRefreshed(incoming: Map<String, FundQuote>) {
        quotes.putAll(incoming)
        loadRows()
    }

    private fun rebuildVisibleCols() {
        val enabled = state.effectiveFundColumns()
        // 设置页保证至少勾选一列；这里再兜底按名称列显示，避免历史/导入的空配置生成零列表格
        visibleCols = allCols.filter { it.key in enabled }.ifEmpty { allCols.take(1) }
        tableModel.fireTableStructureChanged()
        table.rowSorter = TriStateRowSorter(tableModel)
        applyRenderers()
        restoreColumnWidths()
        installColumnWidthListener()
    }

    // 用户拖动列头后视图顺序 ≠ 模型顺序，套用渲染器/列宽必须经 viewColumn 映射，否则挂错列
    private fun applyRenderers() {
        visibleCols.forEachIndexed { i, col ->
            table.viewColumn(i)?.cellRenderer = when (col.key) {
                "group" -> GroupRenderer()
                else    -> QuoteRenderer(col.type)
            }
        }
        table.viewColumn(0)?.preferredWidth = 140
    }

    private fun restoreColumnWidths() {
        visibleCols.forEachIndexed { i, col ->
            val saved = state.getColumnWidth("fund.${col.key}")
            if (saved != null) table.viewColumn(i)?.preferredWidth = saved
        }
    }

    private fun installColumnWidthListener() {
        table.columnModel.addColumnModelListener(object : TableColumnModelListener {
            override fun columnMarginChanged(e: javax.swing.event.ChangeEvent) {
                visibleCols.forEachIndexed { i, col ->
                    val w = table.viewColumn(i)?.width ?: 0
                    if (w > 0) state.setColumnWidth("fund.${col.key}", w)
                }
            }
            override fun columnAdded(e: TableColumnModelEvent) {}
            override fun columnRemoved(e: TableColumnModelEvent) {}
            override fun columnMoved(e: TableColumnModelEvent) {}
            override fun columnSelectionChanged(e: javax.swing.event.ListSelectionEvent) {}
        })
    }

    private fun setupTable() {
        table.autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
        table.rowHeight = 24
        table.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        centerTableHeader(table)
        installChangePctHeaderTip()

        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent)  { if (SwingUtilities.isRightMouseButton(e)) showContextMenu(e) }
            override fun mouseReleased(e: MouseEvent) { if (SwingUtilities.isRightMouseButton(e)) showContextMenu(e) }
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isRightMouseButton(e)) return
                val viewCol = table.columnAtPoint(e.point).takeIf { it >= 0 } ?: return
                val viewRow = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                val modelRow = table.convertRowIndexToModel(viewRow)
                if (modelRow < 0 || modelRow >= rows.size) return
                val (f, q) = rows[modelRow]
                // 分组列：点在标签上→按该分组筛选；点在空白处→维护分组/切换系统视图
                if (columnKeyAt(viewCol) == "group") {
                    val gid = groupTagAt(f, viewRow, viewCol, e.point)
                    if (gid != null) switchToGroup(gid) else showGroupPopup(f, e)
                    return
                }
                when (table.getColumnName(viewCol)) {
                    L10n.colName -> com.stocklite.plugin.ui.dialogs.FundHoldingsDialog(f.name, f.code).show()
                    L10n.colOfficialChg -> chartPanel.showChart(
                        displayName   = f.alias.ifBlank { f.name },
                        displaySymbol = f.code,
                        changePercent = q?.changePercent ?: 0.0,
                        prevClose     = 0.0,
                        fetchData     = null   // 基金无分时数据，仅支持日/周/月K
                    )
                }
            }
        })

        // 鼠标悬停在名称/涨跌幅/分组列时显示手型光标；分组列附操作提示，涨跌幅列附净值更新说明
        val clickableCols = setOf(L10n.colName, L10n.colOfficialChg)
        table.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val col = table.columnAtPoint(e.point)
                val isGroupCol = col >= 0 && columnKeyAt(col) == "group"
                table.cursor = if (isGroupCol || (col >= 0 && table.getColumnName(col) in clickableCols))
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                else Cursor.getDefaultCursor()
                table.toolTipText = when {
                    isGroupCol -> L10n.tipGroupCell
                    col >= 0 && columnKeyAt(col) == "changePercent" -> L10n.tipFundChangePct
                    else -> null
                }
            }
        })

        com.stocklite.plugin.ui.common.TableRowDragHandler.install(table) { from, to ->
            moveRowTo(from, to)
        }
    }

    /** 表头悬停：涨跌幅列说明国内基金与 QDII 的净值更新时点差异（JTable 自带 tooltip 只能整条表头共用） */
    private fun installChangePctHeaderTip() {
        val renderer = table.tableHeader.defaultRenderer
        val header = object : javax.swing.table.JTableHeader(table.columnModel) {
            override fun getToolTipText(e: MouseEvent): String? {
                val viewCol = columnAtPoint(e.point)
                return if (viewCol >= 0 && columnKeyAt(viewCol) == "changePercent") L10n.tipFundChangePct else null
            }
        }
        header.defaultRenderer = renderer
        table.tableHeader = header
        ToolTipManager.sharedInstance().registerComponent(header)
    }

    private fun showContextMenu(e: MouseEvent) {
        val viewRow = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
        table.setRowSelectionInterval(viewRow, viewRow)
        val modelRow = table.convertRowIndexToModel(viewRow)
        if (modelRow < 0 || modelRow >= rows.size) return
        val (f, q) = rows[modelRow]

        val popup = JPopupMenu()
        popup.add(JMenuItem(L10n.btnEdit).also { it.addActionListener {
            AddFundDialog(groupId = f.groupId, groups = state.fundGroups, existingFund = f) {
                _, _, groupId, costNav, shares ->
                state.updateFund(f.id, costNav, shares, groupId)
                loadRows(); fetchQuotesAsync()
            }.show()
        }})
        // 分组子菜单：基金只归属一个分组，勾选即切换，取消则移出分组
        popup.add(JMenu(L10n.colGroup).also { menu ->
            groupToggleItems(listOf(f.id)).forEach { menu.add(it) }
            if (state.fundGroups.isNotEmpty()) menu.addSeparator()
            menu.add(newGroupMenuItem(listOf(f.id)))
        })
        popup.add(JMenuItem(L10n.btnDelete).also { it.addActionListener {
            if (JOptionPane.showConfirmDialog(this@FundPanel, L10n.dlgConfirmDelete(f.name),
                    L10n.dlgConfirmTitle, JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                state.deleteFund(f.id); loadRows()
            }
        }})
        popup.addSeparator()
        popup.add(JMenuItem(L10n.btnCopySymbol).also { it.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(f.code), null)
        }})
        popup.add(JMenuItem(L10n.btnCopyName).also { it.addActionListener {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(f.name), null)
        }})
        popup.add(JMenuItem(L10n.btnOpenBrowser).also { it.addActionListener {
            BrowserUtil.browse("https://fund.eastmoney.com/${f.code}.html")
        }})
        if (state.enableAiDeepAnalysis) {
            popup.addSeparator()
            popup.add(JMenuItem(L10n.btnAiDeepAnalysis).also { it.addActionListener {
                com.stocklite.plugin.ui.dialogs.AiDeepAnalysisDialog(
                    displayTitle = "${f.name} (${f.code})",
                    itemContext  = buildFundItemContext(f, q)
                ).show()
            }})
        }
        popup.show(table, e.x, e.y)
    }

    private fun buildFundItemContext(f: com.stocklite.plugin.state.FundData,
                                     q: com.stocklite.plugin.state.FundQuote?): String {
        val sb = StringBuilder()
        sb.appendLine("名称：${f.name}")
        sb.appendLine("代码：${f.code}")
        if (q != null) {
            sb.appendLine("当前净值：${"%.4f".format(q.nav)}")
            val offSign = if (q.changePercent >= 0) "+" else ""
            sb.appendLine("官方涨跌：$offSign${"%.2f".format(q.changePercent)}%")
            if (!q.date.isNullOrBlank()) sb.appendLine("净值日期：${q.date}")
            if (f.costNav > 0) {
                sb.appendLine("成本净值：${"%.4f".format(f.costNav)}")
                val pnlPct = (q.nav - f.costNav) / f.costNav * 100
                val pSign  = if (pnlPct >= 0) "+" else ""
                sb.appendLine("持仓盈亏：$pSign${"%.2f".format(pnlPct)}%")
            }
        }
        return sb.toString().trim()
    }

    private fun buildUI() {
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4))
        groupLbl   = JLabel(L10n.lblGroup)
        manageBtn  = JButton(L10n.btnManageGroups)
        addBtn     = JButton(L10n.btnAddFund)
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
        bottomBar.add(summaryLabel); bottomBar.add(statusLabel)

        val centerWrapper = JPanel(BorderLayout())
        centerWrapper.add(JBScrollPane(table), BorderLayout.CENTER)
        centerWrapper.add(chartPanel,  BorderLayout.SOUTH)

        val bottomBar2 = JPanel(BorderLayout())
        bottomBar2.add(bottomBar, BorderLayout.NORTH)

        val mainWrapper = JPanel(BorderLayout())
        mainWrapper.add(centerWrapper, BorderLayout.CENTER)
        mainWrapper.add(bottomBar2,    BorderLayout.SOUTH)
        bottomBar2.add(aiPanel,        BorderLayout.CENTER)

        add(toolbar,     BorderLayout.NORTH)
        add(mainWrapper, BorderLayout.CENTER)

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
            ManageGroupsDialog(groups = state.fundGroups,
                onCreate = { name -> state.createFundGroup(name) },
                onRename = { id, name -> state.updateFundGroup(id, name) },
                onDelete = { id -> state.deleteFundGroup(id) },
                onDone   = { refreshGroups() }).show()
        }

        addBtn.addActionListener {
            AddFundDialog(
                groupId = currentGroupId.takeIf { !isSystemGroup(it) } ?: state.fundGroups.firstOrNull()?.id ?: "",
                groups  = state.fundGroups, existingFund = null
            ) { code, name, groupId, costNav, shares ->
                state.createFund(code, name, groupId, costNav, shares)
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
        val viewRow  = table.selectedRow.takeIf { it >= 0 } ?: return
        val modelRow = table.convertRowIndexToModel(viewRow)
        val items    = state.getFundsForGroup(currentGroupId)
        if (modelRow !in items.indices) return
        val movingId = items[modelRow].id
        var newRow = modelRow

        state.mutation {
            state.funds.sortedBy { it.sortOrder }.forEachIndexed { i, f -> f.sortOrder = i }
            val fresh = state.getFundsForGroup(currentGroupId)
            val cur = fresh.indexOfFirst { it.id == movingId }
            if (cur < 0) return@mutation
            val target = cur + delta
            if (target !in fresh.indices) return@mutation
            val a = fresh[cur]; val b = fresh[target]
            val tmp = a.sortOrder
            state.funds.find { it.id == a.id }?.sortOrder = b.sortOrder
            state.funds.find { it.id == b.id }?.sortOrder = tmp
            newRow = target
            state.notifyDataChanged()
        }

        (table.rowSorter as? TableRowSorter<*>)?.sortKeys = emptyList()
        loadRows()
        val row = newRow.coerceIn(0, tableModel.rowCount - 1)
        table.setRowSelectionInterval(row, row)
        table.scrollRectToVisible(table.getCellRect(row, 0, true))
    }

    private fun moveRowTo(fromModelRow: Int, toModelRow: Int) {
        val items = state.getFundsForGroup(currentGroupId)
        if (fromModelRow !in items.indices || toModelRow !in items.indices) return
        val movingId = items[fromModelRow].id
        val targetId = items[toModelRow].id

        state.mutation {
            state.funds.sortedBy { it.sortOrder }.forEachIndexed { i, f -> f.sortOrder = i }
            val groupItems = state.getFundsForGroup(currentGroupId)
            val from = groupItems.indexOfFirst { it.id == movingId }
            val to   = groupItems.indexOfFirst { it.id == targetId }
            if (from < 0 || to < 0) return@mutation
            val sortOrders = groupItems.map { g -> state.funds.find { it.id == g.id }!!.sortOrder }.sorted()
            val mutable = groupItems.toMutableList()
            mutable.add(to, mutable.removeAt(from))
            mutable.forEachIndexed { i, data -> state.funds.find { it.id == data.id }?.sortOrder = sortOrders[i] }
            state.notifyDataChanged()
        }

        loadRows()
        val row = toModelRow.coerceIn(0, tableModel.rowCount - 1)
        table.setRowSelectionInterval(row, row)
        table.scrollRectToVisible(table.getCellRect(row, 0, true))
    }

    // ══════════════════════════════════════════════════════════════
    // 列表内分组维护（分组列 / 右键子菜单）
    // ══════════════════════════════════════════════════════════════

    /** 基金所属分组（name 供渲染；已不存在的分组自动忽略） */
    private fun groupTagsOf(f: FundData): List<Pair<String, String>> =
        state.fundGroups.find { it.id == f.groupId }?.let { listOf(f.groupId to it.name) } ?: emptyList()

    /** 视图列 → 列 key（visibleCols 为模型序，需先做视图/模型换算） */
    private fun columnKeyAt(viewCol: Int): String? =
        visibleCols.getOrNull(table.convertColumnIndexToModel(viewCol))?.key

    /** 命中测试：分组列中鼠标落在哪个标签上，返回分组 id；未命中（空白处）返回 null */
    private fun groupTagAt(f: FundData, viewRow: Int, viewCol: Int, p: Point): String? {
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
     * 点击分组列空白处：顶部为系统视图（非真实分组，仅用于切换，不可勾选）；
     * 中部为用户分组的勾选项；底部可新建分组。
     */
    private fun showGroupPopup(f: FundData, e: MouseEvent) {
        val popup = JPopupMenu()
        listOf(
            SystemGroups.ALL_FUND_ID to L10n.groupAllFunds,
            SystemGroups.HOLDING_FUND_ID to L10n.groupHoldingFunds
        ).forEach { (gid, name) ->
            popup.add(JMenuItem(name).apply { addActionListener { switchToGroup(gid) } })
        }
        popup.addSeparator()
        groupToggleItems(listOf(f.id)).forEach { popup.add(it) }
        if (state.fundGroups.isNotEmpty()) popup.addSeparator()
        popup.add(newGroupMenuItem(listOf(f.id)))
        popup.show(table, e.x, e.y)
    }

    /** 生成分组勾选项：基金单归属，勾选即设为该组，取消当前组即移出分组 */
    private fun groupToggleItems(targets: List<String>): List<JMenuItem> {
        val st = state
        return st.fundGroups.map { g ->
            val allIn = targets.all { id -> fundGroupIdOf(id) == g.id }
            JCheckBoxMenuItem(g.name, allIn).apply {
                addActionListener {
                    targets.forEach { id -> st.setFundGroup(id, if (allIn) "" else g.id) }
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
                val g = st.createFundGroup(name)
                targets.forEach { id -> st.setFundGroup(id, g.id) }
            }
        }
    }

    private fun fundGroupIdOf(id: String): String? = state.funds.find { it.id == id }?.groupId

    private fun groupIdList() = listOf(SystemGroups.ALL_FUND_ID, SystemGroups.HOLDING_FUND_ID) +
        state.fundGroups.map { it.id }

    private fun groupNameList() = listOf(L10n.groupAllFunds, L10n.groupHoldingFunds) +
        state.fundGroups.map { it.name }

    private fun isSystemGroup(id: String) =
        id == SystemGroups.ALL_FUND_ID || id == SystemGroups.HOLDING_FUND_ID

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
        rows = state.getFundsForGroup(currentGroupId).map { it to quotes[it.code] }
        tableModel.fireTableDataChanged(); applyRenderers(); updateSummary()
    }

    private fun updateSummary() {
        val totalValue = rows.sumOf { (f, q) -> if (f.shares > 0) (q?.nav ?: 0.0) * f.shares else 0.0 }
        val totalPnl   = rows.sumOf { (f, q) ->
            val n = q?.nav ?: 0.0
            if (f.shares > 0 && n > 0) (n - f.costNav) * f.shares else 0.0
        }
        val todayPnl   = rows.sumOf { (f, q) ->
            if (f.shares <= 0 || q == null) return@sumOf 0.0
            val n = q.nav; if (n <= 0) return@sumOf 0.0
            val pct = q.changePercent / 100.0
            n / (1 + pct) * pct * f.shares
        }
        fun sign(v: Double) = if (v >= 0) "+" else ""
        summaryLabel.text = buildString {
            append("${L10n.lblTotalValue} ${Fmt.value(totalValue)}")
            append("   ${L10n.lblTotalPnl} ${sign(totalPnl)}${Fmt.value(totalPnl)}")
            append("   ${L10n.lblTodayPnl} ${sign(todayPnl)}${Fmt.value(todayPnl)}")
        }
        statusLabel.text  = MarketTimeUtil.getMarketStatusText()
    }

    fun fetchQuotesAsync() {
        if (!panelActive) return
        val codes = rows.map { it.first.code }.distinct().ifEmpty { return }
        ApplicationManager.getApplication().executeOnPooledThread {
            val fetched = MarketDataService.getFundQuotes(codes)
            SwingUtilities.invokeLater {
                quotes.putAll(fetched)
                rows = rows.map { (f, _) -> f to quotes[f.code] }
                tableModel.fireTableDataChanged(); applyRenderers(); updateSummary()
                aiPanel.updateContext(buildAiContext())
            }
        }
    }

    private fun scheduleRefresh() {
        val intervalMs = state.refreshIntervalFund * 1000L
        refreshTimer = Timer(intervalMs.toInt()) { fetchQuotesAsync() }.also {
            it.isRepeats = true; it.start()
        }
    }

    private fun buildAiContext(): String {
        if (rows.isEmpty()) return ""

        val holdings  = rows.filter { (f, _) -> f.shares > 0 }
        val watchlist = rows.filter { (f, _) -> f.shares <= 0 }

        val sb = StringBuilder()

        if (holdings.isNotEmpty()) {
            sb.appendLine("【我的基金持仓】（${holdings.size} 只）")
            for ((f, q) in holdings) {
                val nav    = q?.nav?.let { "%.4f".format(it) } ?: "--"
                val offChg = q?.changePercent?.let { val s = if (it >= 0) "+" else ""; "${s}${"%.2f".format(it)}%(官方)" } ?: ""
                val date   = q?.date?.let { "净值日期:$it" } ?: ""
                val pnlStr = if (q != null && f.costNav > 0) {
                    val pct    = (q.nav - f.costNav) / f.costNav * 100
                    val amount = (q.nav - f.costNav) * f.shares
                    val s      = if (pct >= 0) "+" else ""
                    "成本净值:${"%.4f".format(f.costNav)}  持有份额:${"%.2f".format(f.shares)}  盈亏:$s${"%.2f".format(amount)}($s${"%.2f".format(pct)}%)"
                } else ""
                sb.appendLine("- ${f.name}(${f.code}): 净值$nav  $offChg  $date  $pnlStr")
            }
        }

        if (watchlist.isNotEmpty()) {
            if (holdings.isNotEmpty()) sb.appendLine()
            sb.appendLine("【自选（未持仓）】（${watchlist.size} 只）")
            for ((f, q) in watchlist) {
                val nav    = q?.nav?.let { "%.4f".format(it) } ?: "--"
                val offChg = q?.changePercent?.let { val s = if (it >= 0) "+" else ""; "${s}${"%.2f".format(it)}%(官方)" } ?: ""
                val date   = q?.date?.let { "净值日期:$it" } ?: ""
                sb.appendLine("- ${f.name}(${f.code}): 净值$nav  $offChg  $date")
            }
        }

        return sb.toString().trim()
    }

    /** 工具窗口销毁时释放全部跨重建存活的注册与重资源（StocklitePanel.dispose 级联调用） */
    fun dispose() {
        refreshTimer?.stop()
        chartPanel.disposeResources()
        aiPanel.dispose()
        state.removeColumnListener(this)
        state.removeLanguageListener(this)
        state.removeRefreshIntervalListener(this)
        state.removeFundQuotesListener(this)
        state.removeDataChangeListener(this)
    }
}
