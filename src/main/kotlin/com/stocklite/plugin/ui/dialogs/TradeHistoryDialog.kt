package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.service.PnlChartService
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.TradeRecordData
import com.stocklite.plugin.ui.InlineChartPanel
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.TradeCurrencyUi
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.ui.common.viewColumn
import com.stocklite.plugin.util.CurrencyUtil
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.PortfolioCalc
import com.stocklite.plugin.util.StealthName
import com.stocklite.plugin.util.TradeFeeCalc
import com.stocklite.plugin.util.TradeTimeUtil
import java.awt.*
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import com.stocklite.plugin.ui.common.TriStateRowSorter

class TradeHistoryDialog(
    private val stock: StockData,
    private val onRecordsChanged: () -> Unit = {}
) : DialogWrapper(true) {

    private val state = StockliteState.getInstance()
    private val nativeCurrency = PortfolioCalc.currencyOf(stock.symbol)

    private var records: MutableList<TradeRecordData> = mutableListOf()

    /** 当前现价（异步拉取），用于录入预填、价格校验与旧数据检测 */
    @Volatile private var currentPrice = 0.0

    private val COL_DATE     = 0
    private val COL_TYPE     = 1
    private val COL_PRICE    = 2
    private val COL_CURRENCY = 3
    private val COL_QTY      = 4
    private val COL_FEE      = 5
    private val COL_NOTE     = 6

    private val tableModel = object : AbstractTableModel() {
        override fun getRowCount() = records.size
        override fun getColumnCount() = 7
        override fun getColumnName(col: Int) = when (col) {
            COL_DATE     -> L10n.colTradeDate
            COL_TYPE     -> L10n.colTradeType
            COL_PRICE    -> L10n.colTradePrice
            COL_CURRENCY -> L10n.colCurrency
            COL_QTY      -> L10n.colTradeQty
            COL_FEE      -> L10n.colTradeFee
            COL_NOTE     -> L10n.colTradeNote
            else -> ""
        }
        override fun isCellEditable(r: Int, c: Int) = false
        override fun getColumnClass(col: Int): Class<*> = when (col) {
            COL_PRICE, COL_QTY, COL_FEE -> Double::class.javaObjectType
            else -> String::class.java
        }
        override fun getValueAt(row: Int, col: Int): Any {
            val r = records[row]
            return when (col) {
                COL_DATE  -> if (r.tradeAt > 0) TradeTimeUtil.formatDateTime(r.tradeAt) else "--"
                COL_TYPE  -> when (r.tradeType) {
                    "BUY"    -> L10n.tradeTypeBuy
                    "SELL"   -> L10n.tradeTypeSell
                    "ADJUST" -> L10n.tradeTypeAdjust
                    else     -> r.tradeType
                }
                // 价格列展示用户实际录入的金额（旧数据无录入价时回退原币价）
                COL_PRICE    -> if (r.inputPrice > 0) r.inputPrice else r.price
                COL_CURRENCY -> {
                    val code = r.currency.ifBlank { nativeCurrency }
                    CurrencyUtil.symbolOf(code).ifBlank { code }
                }
                COL_QTY   -> r.quantity
                COL_FEE   -> feeOf(r)
                COL_NOTE  -> r.note
                else -> ""
            }
        }
    }

    /** 按当前费用方案实时计算的单笔费用（原币） */
    private fun feeOf(r: TradeRecordData): Double =
        TradeFeeCalc.feeFor(r.tradeType, r.price, r.quantity, r.symbol.ifBlank { stock.symbol }).total

    private val table       = JBTable(tableModel)
    private val addBtn      = JButton(L10n.btnAddTrade2)
    private val summaryLbl  = JLabel("").apply { font = font.deriveFont(11f); foreground = UiTheme.DIM_FG }
    private val pnlChartPanel = InlineChartPanel()
    private val pnlStatusLbl  = JLabel(L10n.chartLoading, SwingConstants.CENTER).apply {
        font = font.deriveFont(12f); foreground = UiTheme.DIM_FG
    }

    init {
        title = "${StealthName.display(stock.alias.ifBlank { stock.name })}  ${L10n.dlgTradeHistory}"
        isModal = true
        init()
        loadRecords()
        setupTable()
        fetchCurrentPrice()
    }

    override fun createCenterPanel(): JComponent {
        val outer = JPanel(BorderLayout()).apply {
            preferredSize = Dimension(680, 420)
        }

        // ── Tab 1：交易明细 ──
        summaryLbl.text = buildSummary()
        val detailTab = JPanel(BorderLayout(0, 6)).apply {
            border = BorderFactory.createEmptyBorder(8, 8, 4, 8)
            add(summaryLbl, BorderLayout.NORTH)
            add(JBScrollPane(table).apply { border = BorderFactory.createEmptyBorder() }, BorderLayout.CENTER)
        }

        // ── Tab 2：盈亏走势 ──
        val pnlTab = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(4, 4, 4, 4)
            add(pnlStatusLbl,  BorderLayout.NORTH)
            add(pnlChartPanel, BorderLayout.CENTER)
        }

        val tabs = JTabbedPane()
        tabs.addTab(L10n.tabTradeDetail, detailTab)
        tabs.addTab(L10n.tabPnlChart,    pnlTab)

        // 切换到盈亏走势时懒加载
        tabs.addChangeListener {
            if (tabs.selectedIndex == 1 && pnlChartPanel.preferredSize.height == 0) {
                loadPnlChart()
            }
        }

        outer.add(tabs, BorderLayout.CENTER)
        return outer
    }

    override fun createActions(): Array<Action> =
        arrayOf(cancelAction.also { it.putValue(Action.NAME, L10n.btnClose) })

    override fun createSouthAdditionalPanel(): JPanel =
        JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply { add(addBtn) }

    private fun buildSummary(): String {
        val buyQty  = records.filter { it.tradeType == "BUY"  }.sumOf { it.quantity }
        val sellQty = records.filter { it.tradeType == "SELL" }.sumOf { it.quantity }
        val feeSum  = records.sumOf { feeOf(it) }
        val feeNote = if (feeSum > 0) " ｜ ${L10n.tradeFeeSum(Fmt.value(feeSum))}" else ""
        val base = "${L10n.tradeTypeBuy} ${Fmt.qty(buyQty)} 股 / ${L10n.tradeTypeSell} ${Fmt.qty(sellQty)} 股 / 共 ${records.size} 条记录$feeNote"
        // 旧数据检测：成本价与现价比值接近汇率量级时，提示可能曾按人民币录入
        if (CurrencyUtil.looksLikeCnyEnteredCost(nativeCurrency, stock.costPrice, currentPrice)) {
            val times = String.format(java.util.Locale.ROOT, "%.1f", stock.costPrice / currentPrice)
            return "$base　｜　${L10n.tradeLegacyCnyHint(times)}"
        }
        return base
    }

    private fun setupTable() {
        table.autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
        table.rowHeight = 24
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.rowSorter = TriStateRowSorter(tableModel)

        // 列宽
        table.columnModel.getColumn(COL_DATE).preferredWidth     = 124
        table.columnModel.getColumn(COL_TYPE).preferredWidth     = 56
        table.columnModel.getColumn(COL_PRICE).preferredWidth    = 88
        table.columnModel.getColumn(COL_CURRENCY).preferredWidth = 56
        table.columnModel.getColumn(COL_QTY).preferredWidth      = 80
        table.columnModel.getColumn(COL_FEE).preferredWidth      = 64
        table.columnModel.getColumn(COL_NOTE).preferredWidth     = 130

        // 居中
        val center = DefaultTableCellRenderer().also { it.horizontalAlignment = SwingConstants.CENTER }
        for (i in 0..6) table.columnModel.getColumn(i).cellRenderer = center

        // 价格列：人民币录入的记录悬浮显示折算后的原币价
        table.toolTipText = ""
        table.viewColumn(COL_PRICE)?.cellRenderer = object : DefaultTableCellRenderer() {
            init { horizontalAlignment = SwingConstants.CENTER }
            override fun getTableCellRendererComponent(
                t: JTable?, v: Any?, sel: Boolean, foc: Boolean, row: Int, col: Int
            ): Component {
                val comp = super.getTableCellRendererComponent(t, v, sel, foc, row, col) as JLabel
                comp.toolTipText = null
                val modelRow = try { t?.convertRowIndexToModel(row) ?: -1 } catch (_: Exception) { -1 }
                if (modelRow in records.indices) {
                    val rec = records[modelRow]
                    if (rec.inputPrice > 0 && rec.currency.isNotBlank() &&
                        rec.currency != nativeCurrency && rec.fxRate > 0
                    ) {
                        val entered = "${CurrencyUtil.symbolOf(rec.currency)}${Fmt.price(rec.inputPrice)}"
                        val native = "${CurrencyUtil.symbolOf(nativeCurrency)}${Fmt.price(rec.price)}"
                        comp.toolTipText = L10n.tradeConvertedTip(
                            entered, TradeCurrencyUi.rateText(rec.fxRate), native
                        )
                    }
                }
                return comp
            }
        }

        // 费用列：无费用显示 "--"，悬浮显示按费用项拆分明细
        table.viewColumn(COL_FEE)?.cellRenderer = object : DefaultTableCellRenderer() {
            init { horizontalAlignment = SwingConstants.CENTER }
            override fun getTableCellRendererComponent(
                t: JTable?, v: Any?, sel: Boolean, foc: Boolean, row: Int, col: Int
            ): Component {
                val comp = super.getTableCellRendererComponent(t, v, sel, foc, row, col) as JLabel
                val fee = (v as? Double) ?: 0.0
                comp.text = if (fee > 0) Fmt.value(fee) else "--"
                comp.toolTipText = null
                val modelRow = try { t?.convertRowIndexToModel(row) ?: -1 } catch (_: Exception) { -1 }
                if (fee > 0 && modelRow in records.indices) {
                    val r = records[modelRow]
                    val b = TradeFeeCalc.feeFor(r.tradeType, r.price, r.quantity,
                        r.symbol.ifBlank { stock.symbol })
                    comp.toolTipText = listOf(
                        L10n.feeCommissionShort to b.commission,
                        L10n.feeStampShort to b.stampDuty,
                        L10n.feeTransferShort to b.transferFee,
                        L10n.feeRegulatoryShort to b.regulatoryFee
                    ).filter { it.second > 0 }
                        .joinToString("  ") { "${it.first} ${Fmt.value(it.second)}" }
                }
                return comp
            }
        }

        // 类型列着色
        val scheme = StockliteState.getInstance().colorScheme
        val up = QuoteRenderer.positiveColor(scheme)
        val dn = QuoteRenderer.negativeColor(scheme)
        table.columnModel.getColumn(COL_TYPE).cellRenderer =
            object : DefaultTableCellRenderer() {
                init { horizontalAlignment = SwingConstants.CENTER }
                override fun getTableCellRendererComponent(
                    t: JTable?, v: Any?, sel: Boolean, foc: Boolean, row: Int, col: Int
                ): Component {
                    val comp = super.getTableCellRendererComponent(t, v, sel, foc, row, col)
                    if (!sel) foreground = when (v?.toString()) {
                        L10n.tradeTypeBuy  -> up ?: QuoteRenderer.FLAT
                        L10n.tradeTypeSell -> dn ?: QuoteRenderer.FLAT
                        else               -> QuoteRenderer.FLAT
                    }
                    return comp
                }
            }

        // 右键删除
        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isRightMouseButton(e)) return
                val row = table.rowAtPoint(e.point).takeIf { it >= 0 } ?: return
                table.setRowSelectionInterval(row, row)
                val modelRow = table.convertRowIndexToModel(row)
                if (modelRow < 0 || modelRow >= records.size) return
                val popup = JPopupMenu()
                popup.add(JMenuItem(L10n.btnEdit).also { mi ->
                    // ADJUST 为持仓编辑自动生成的成本调整记录，不提供编辑
                    mi.isEnabled = records[modelRow].tradeType != "ADJUST"
                    mi.addActionListener { openEditDialog(records[modelRow]) }
                })
                popup.add(JMenuItem(L10n.btnDelete).also { mi ->
                    mi.addActionListener {
                        val rec = records[modelRow]
                        state.deleteTradeRecord(rec.id)
                        loadRecords()
                        onRecordsChanged()
                    }
                })
                popup.show(table, e.x, e.y)
            }
        })

        addBtn.addActionListener {
            AddTradeRecordDialog(stock, currentPrice = currentPrice) { input ->
                try {
                    state.addTradeRecordAndSync(stock.id, stock.symbol, stock.name, input)
                    loadRecords()
                    onRecordsChanged()
                } catch (ex: IllegalArgumentException) {
                    JOptionPane.showMessageDialog(contentPane, ex.message,
                        L10n.dlgConfirmTitle, JOptionPane.ERROR_MESSAGE)
                }
            }.show()
        }
    }

    private fun openEditDialog(rec: TradeRecordData) {
        AddTradeRecordDialog(stock, currentPrice = currentPrice, existing = rec) { input ->
            try {
                state.updateTradeRecord(rec.id, input)
                loadRecords()
                onRecordsChanged()
            } catch (ex: IllegalArgumentException) {
                JOptionPane.showMessageDialog(contentPane, ex.message,
                    L10n.dlgConfirmTitle, JOptionPane.ERROR_MESSAGE)
            }
        }.show()
    }

    /** 拉取现价用于录入预填与价格合理性校验；失败不影响功能 */
    private fun fetchCurrentPrice() {
        ApplicationManager.getApplication().executeOnPooledThread {
            val price = runCatching {
                MarketDataService.getStockQuotes(listOf(stock.symbol))[stock.symbol]?.price ?: 0.0
            }.getOrDefault(0.0)
            SwingUtilities.invokeLater {
                if (price > 0) {
                    currentPrice = price
                    summaryLbl.text = buildSummary()
                }
            }
        }
    }

    private fun loadRecords() {
        records = state.getTradeRecordsForStock(stock.id).toMutableList()
        tableModel.fireTableDataChanged()
        summaryLbl.text = buildSummary()
    }

    private fun loadPnlChart() {
        if (stock.quantity <= 0) { pnlStatusLbl.text = L10n.pnlNoRecords; return }
        val recs = state.getTradeRecordsForStock(stock.id)
        pnlStatusLbl.text = L10n.chartLoading

        ApplicationManager.getApplication().executeOnPooledThread {
            val kline = ChartDataService.getHistoryKLine(stock.symbol, "daily", 9999)
            val pnlList = PnlChartService.calcStockPnl(stock, recs, kline)
            val points  = PnlChartService.toChartPoints(pnlList)
            val latestPnl = pnlList.lastOrNull()?.pnl ?: 0.0

            SwingUtilities.invokeLater {
                pnlStatusLbl.text = ""
                if (points.isEmpty()) { pnlStatusLbl.text = L10n.chartNoData; return@invokeLater }
                pnlChartPanel.showPnlChart(
                    stock.alias.ifBlank { stock.name }, points, latestPnl
                )
            }
        }
    }

    override fun dispose() {
        pnlChartPanel.disposeResources()
        super.dispose()
    }
}
