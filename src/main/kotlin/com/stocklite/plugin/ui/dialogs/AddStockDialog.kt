package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockGroupData
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.state.StockSearchResult
import com.stocklite.plugin.ui.InlineChartPanel
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.TradeCurrencyBinding
import com.stocklite.plugin.ui.common.TradeCurrencyUi
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.util.CurrencyUtil
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.PortfolioCalc
import java.awt.*
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import javax.swing.*

class AddStockDialog(
    private val defaultGroupId: String,
    private val groups: List<StockGroupData>,
    private val existingStock: StockData?,
    private val existingSymbols: Set<String> = emptySet(),
    private val onSave: (symbol: String, name: String, groupIds: List<String>, costPrice: Double, qty: Double) -> Unit
) : DialogWrapper(null, true) {

    // 搜索区
    private val searchField  = JTextField(20)
    private val searchBtn    = JButton(L10n.btnSearch)
    private val resultModel  = DefaultListModel<StockSearchResult>()
    private val resultList   = JBList(resultModel)
    private val existsHint   = JLabel(" ").apply {
        foreground = JBColor(Color(0xB26A00), Color(0xd6a03a))
        font = font.deriveFont(11f)
        isVisible = false
    }

    private fun isExistingSymbol(symbol: String) =
        existingSymbols.any { it.equals(symbol, ignoreCase = true) }

    // 数据填写区
    private val symbolLabel  = JLabel("--")
    private val nameLabel    = JLabel("--")
    private val aliasField   = JTextField("", 12)
    private val costField    = JTextField("0.00", 12)
    private val qtyField     = JTextField("0", 12)
    // 建仓成本币种（原币 / 人民币）；A 股无需选择，选中股票后按市场重建选项
    private val currencyCombo   = JComboBox(TradeCurrencyUi.optionsFor(CurrencyUtil.CNY))
    private val currencyBinding = TradeCurrencyBinding(currencyCombo, costField, CurrencyUtil.CNY)
    private val currencyRow     = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
        add(JLabel(L10n.dlgCostCurrencyLbl))
        add(currencyCombo)
        isVisible = false
    }
    private val groupChecks  = linkedMapOf<String, JCheckBox>()
    private val groupListPanel = JPanel(GridLayout(0, 2, 8, 2)).apply {
        border = BorderFactory.createEmptyBorder(2, 2, 2, 2)
    }
    private val groupScroll  = JBScrollPane(groupListPanel).apply {
        preferredSize = Dimension(320, 30)
        verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
    }

    // 编辑模式下成本可直接修改（自动生成成本调整记录）；数量仍为只读，通过交易记录修改
    private val isEditMode   get() = existingStock != null
    private val qtyValueLbl  = JLabel("0")

    // 行情卡 + 图表
    private val quoteCard    = QuoteCard()
    private val chartPanel   = InlineChartPanel()
    private var loadSeq      = 0   // 防止乱序回调覆盖最新结果

    private var selectedResult: StockSearchResult? = null

    init {
        title = if (existingStock == null) L10n.dlgAddStock else L10n.dlgEditStock
        init()
        setupGroups()
        if (existingStock != null) {
            prefillExisting()
            fetchQuoteAndChart(existingStock.symbol)
        }
        isOKActionEnabled = existingStock != null
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout(8, 8))
        // 编辑页没有搜索区，窗口可以更紧凑
        panel.preferredSize = if (existingStock == null) Dimension(620, 700) else Dimension(620, 620)

        // 搜索栏（编辑模式下隐藏）
        if (existingStock == null) {
            val searchBar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0))
            searchBar.add(JLabel(L10n.dlgSearch))
            searchBar.add(searchField)
            searchBar.add(searchBtn)

            resultList.selectionMode = ListSelectionModel.SINGLE_SELECTION
            resultList.cellRenderer = ListCellRenderer { _, value, _, isSelected, _ ->
                val dup = value != null && isExistingSymbol(value.symbol)
                JLabel("${value?.name}  (${value?.symbol})" + if (dup) "  ·  ${L10n.biStExists}" else "").apply {
                    isOpaque = true
                    if (isSelected) { background = UIManager.getColor("List.selectionBackground") }
                    if (dup) foreground = JBColor(Color(0xB26A00), Color(0xd6a03a))
                }
            }

            val searchPanel = JPanel(BorderLayout(4, 4))
            searchPanel.add(searchBar, BorderLayout.NORTH)
            searchPanel.add(JBScrollPane(resultList).apply { preferredSize = Dimension(580, 120) }, BorderLayout.CENTER)
            searchPanel.add(existsHint, BorderLayout.SOUTH)
            panel.add(searchPanel, BorderLayout.NORTH)

            resultList.addListSelectionListener {
                resultList.selectedValue?.let { r ->
                    selectedResult = r
                    symbolLabel.text = r.symbol
                    nameLabel.text   = r.name
                    val dup = isExistingSymbol(r.symbol)
                    isOKActionEnabled = !dup
                    existsHint.isVisible = dup
                    if (dup) existsHint.text = L10n.dlgStockAlreadyAdded
                    // 股票切换后按市场重建币种选项；A 股（人民币）隐藏币种选择
                    val prevCur = currencyBinding.current
                    val native = PortfolioCalc.currencyOf(r.symbol)
                    currencyBinding.resetFor(native)
                    // 已填成本若为人民币金额，随币种复位折算回新市场原币，避免静默改变含义
                    val cost = costField.text.toDoubleOrNull()
                    if (cost != null && cost > 0 && prevCur != native &&
                        (prevCur == CurrencyUtil.CNY || native == CurrencyUtil.CNY)
                    ) {
                        val conv = CurrencyUtil.convertTradePrice(
                            cost, prevCur, native, TradeCurrencyUi.nativeRate(native)
                        )
                        costField.text = TradeCurrencyUi.plainPrice(conv ?: cost)
                    }
                    currencyRow.isVisible = TradeCurrencyUi.isSelectable(native)
                    searchPanel.revalidate(); searchPanel.repaint()
                    fetchQuoteAndChart(r.symbol)
                }
            }

            searchBtn.addActionListener { doSearch() }
            searchField.addKeyListener(object : KeyAdapter() {
                override fun keyPressed(e: KeyEvent) {
                    if (e.keyCode == KeyEvent.VK_ENTER) {
                        doSearch()
                        e.consume()
                    }
                }
            })
        }

        // 行情卡 + 图表的中间区
        val quoteAndChart = JPanel(BorderLayout(0, 0))
        quoteAndChart.add(quoteCard, BorderLayout.NORTH)
        quoteAndChart.add(chartPanel, BorderLayout.CENTER)

        // 表单
        val form = buildForm()

        val center = JPanel(BorderLayout(0, 6))
        // 表单固定在底部，剩余高度全部交给图表，避免表单下方出现大片空白
        center.add(quoteAndChart, BorderLayout.CENTER)
        center.add(form,          BorderLayout.SOUTH)

        panel.add(center, BorderLayout.CENTER)
        return panel
    }

    private fun buildForm(): JPanel {
        val form = JPanel(GridBagLayout())
        val gbc = GridBagConstraints().apply {
            insets = Insets(4, 4, 4, 4); anchor = GridBagConstraints.WEST
        }

        fun label(text: String, x: Int, y: Int, anchor: Int = GridBagConstraints.WEST) {
            gbc.gridx = x; gbc.gridy = y; gbc.gridwidth = 1
            gbc.weightx = 0.0; gbc.fill = GridBagConstraints.NONE
            gbc.anchor = anchor
            form.add(JLabel(text), gbc)
            gbc.anchor = GridBagConstraints.WEST
        }

        fun comp(component: JComponent, x: Int, y: Int, span: Int = 1, weight: Double = 0.0,
                 fill: Int = GridBagConstraints.HORIZONTAL) {
            gbc.gridx = x; gbc.gridy = y; gbc.gridwidth = span
            gbc.weightx = weight; gbc.fill = fill
            form.add(component, gbc)
            gbc.gridwidth = 1; gbc.weightx = 0.0
        }

        // 代码 / 名称并排，节省一行高度
        label(L10n.dlgSymbolLbl, 0, 0)
        comp(symbolLabel, 1, 0, fill = GridBagConstraints.NONE)
        label(L10n.dlgNameLbl, 2, 0)
        comp(nameLabel, 3, 0, weight = 1.0, fill = GridBagConstraints.NONE)

        var row = 1
        if (existingStock != null) {
            label(L10n.dlgAliasLbl, 0, row)
            comp(aliasField, 1, row, span = 3)
            row++
        }

        // 成本价 / 持仓数量并排，充分利用横向空间
        val costComp: JComponent
        val qtyComp: JComponent
        if (isEditMode) {
            val s = existingStock!!
            costField.columns = 8
            costField.toolTipText = L10n.dlgCostEditHint
            val tradeLink = JButton("<html><u>${L10n.btnTradeHistory}</u></html>").apply {
                isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                font = font.deriveFont(11f)
                foreground = java.awt.Color(0x6895d6)
                toolTipText = L10n.tradeEditHint
                addActionListener {
                    TradeHistoryDialog(s) {
                        val native = PortfolioCalc.currencyOf(s.symbol)
                        currencyBinding.select(native)
                        costField.text = TradeCurrencyUi.plainPrice(s.costPrice)
                        qtyValueLbl.text = s.quantity.toString()
                    }.show()
                }
            }
            costComp = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0)).apply {
                add(costField); add(tradeLink)
            }
            qtyComp = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0)).apply {
                add(qtyValueLbl)
                add(JLabel("<html><span style='color:${UiTheme.dimHex()}'>${L10n.tradeEditHint}</span></html>").apply {
                    font = font.deriveFont(10.5f)
                })
            }
        } else {
            costComp = costField
            qtyComp  = qtyField
        }
        label(L10n.dlgCostLbl, 0, row)
        comp(costComp, 1, row, weight = 1.0)
        label(L10n.dlgQtyLbl, 2, row)
        comp(qtyComp, 3, row, weight = 1.0)
        row++

        // 非人民币股票编辑时同样允许按原币/人民币录入成本
        comp(currencyRow, 0, row, span = 4, weight = 1.0)
        row++

        label(L10n.dlgGroupMultiLbl, 0, row, GridBagConstraints.NORTHWEST)
        comp(groupScroll, 1, row, span = 3, weight = 1.0)

        return form
    }

    // ── 行情卡 ────────────────────────────────────────────────────────────

    private inner class QuoteCard : JPanel(BorderLayout()) {
        private val priceLabel  = JLabel("--", SwingConstants.LEFT)
        private val changeLbl   = JLabel("--")
        private val metaLabel   = JLabel("--")   // 昨收 / 今开 / 高 / 低

        init {
            isVisible = false
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, UiTheme.BORDER),
                BorderFactory.createEmptyBorder(6, 8, 6, 8)
            )
            priceLabel.font  = priceLabel.font.deriveFont(Font.BOLD, 18f)
            changeLbl.font   = changeLbl.font.deriveFont(Font.BOLD, 13f)
            metaLabel.font   = metaLabel.font.deriveFont(11f)
            metaLabel.foreground = UiTheme.DIM_FG

            val top = JPanel(FlowLayout(FlowLayout.LEFT, 10, 0))
            top.add(priceLabel)
            top.add(changeLbl)
            add(top,       BorderLayout.NORTH)
            add(metaLabel, BorderLayout.SOUTH)
        }

        fun showLoading() {
            isVisible = true
            priceLabel.text  = L10n.dlgQuoteLoading
            priceLabel.foreground = UiTheme.DIM_FG
            changeLbl.text   = ""
            metaLabel.text   = ""
            revalidate(); repaint()
        }

        fun showQuote(q: StockQuote) {
            isVisible = true
            val scheme = try { StockliteState.getInstance().colorScheme } catch (_: Exception) { "RED_UP" }
            val pct = q.changePercent
            val neutral = UiTheme.DIM_FG
            val color = if (pct >= 0) QuoteRenderer.positiveColor(scheme) ?: neutral
                        else QuoteRenderer.negativeColor(scheme) ?: neutral
            priceLabel.text      = Fmt.price(q.price)
            priceLabel.foreground = color
            changeLbl.text       = Fmt.pct(pct)
            changeLbl.foreground  = color

            metaLabel.text = buildString {
                append("${L10n.dlgQuotePrevClose} ${Fmt.price(q.prevClose)}")
                // 拉取到开高低时展示（需从行情 API 补充，当前 StockQuote 暂无 open/high/low 字段，故省略）
            }
            revalidate(); repaint()
        }

        fun hideCard() {
            isVisible = false
            revalidate(); repaint()
        }
    }

    // ── 行情 + 图表异步加载 ───────────────────────────────────────────────

    private fun fetchQuoteAndChart(symbol: String) {
        val seq = ++loadSeq
        quoteCard.showLoading()
        // 图表先显示（立即以空状态展开，等数据回填）
        chartPanel.showChart(
            displayName   = symbolLabel.text.ifBlank { symbol },
            displaySymbol = symbol,
            changePercent = 0.0,
            prevClose     = 0.0,
            fetchData     = { ChartDataService.getStockIntraday(symbol) },
            market        = ChartDataService.stockMarketOf(symbol)
        )
        ApplicationManager.getApplication().executeOnPooledThread {
            val quotes = MarketDataService.getStockQuotes(listOf(symbol))
            val q = quotes[symbol]
            SwingUtilities.invokeLater {
                if (seq != loadSeq) return@invokeLater
                if (q != null) {
                    quoteCard.showQuote(q)
                    // 当 costField 仍为默认值 0.00 时，自动预填当前价（按当前所选币种）
                    if (!isEditMode && (costField.text.toDoubleOrNull() ?: 0.0) == 0.0) {
                        costField.text = prefillCostText(q.price, symbol)
                    }
                    // 重新触发图表以带入 prevClose（基线涨跌幅计算需要）
                    chartPanel.showChart(
                        displayName   = nameLabel.text.ifBlank { symbol },
                        displaySymbol = symbol,
                        changePercent = q.changePercent,
                        prevClose     = q.prevClose,
                        fetchData     = { ChartDataService.getStockIntraday(symbol) },
                        market        = ChartDataService.stockMarketOf(symbol)
                    )
                } else {
                    quoteCard.hideCard()
                }
            }
        }
    }

    // ── 以下原有逻辑保持不变 ─────────────────────────────────────────────

    /** 现价预填：按当前所选币种换算后展示 */
    private fun prefillCostText(nativePrice: Double, symbol: String): String {
        val native = PortfolioCalc.currencyOf(symbol)
        val cur = currencyBinding.current
        if (cur == native) return TradeCurrencyUi.plainPrice(nativePrice)
        val rate = TradeCurrencyUi.nativeRate(native)
        val conv = CurrencyUtil.convertTradePrice(nativePrice, native, cur, rate)
        return TradeCurrencyUi.plainPrice(conv ?: nativePrice)
    }

    private fun doSearch() {
        val kw = searchField.text.trim().ifEmpty { return }
        searchBtn.isEnabled = false
        resultModel.clear()
        ApplicationManager.getApplication().executeOnPooledThread {
            val results = MarketDataService.searchStocks(kw)
            SwingUtilities.invokeLater {
                results.forEach { resultModel.addElement(it) }
                searchBtn.isEnabled = true
                if (results.isEmpty()) JOptionPane.showMessageDialog(null, L10n.dlgNoStockFound)
            }
        }
    }

    private fun setupGroups() {
        groupListPanel.removeAll()
        groupChecks.clear()
        if (groups.isEmpty()) {
            groupListPanel.add(JLabel("<html><span style='color:${UiTheme.dimHex()}'>${L10n.dlgNoGroupsHint}</span></html>").apply {
                font = font.deriveFont(11f)
            })
        } else {
            groups.forEach { g ->
                val cb = JCheckBox(g.name).apply {
                    isOpaque = false
                    isSelected = g.id == defaultGroupId
                }
                groupChecks[g.id] = cb
                groupListPanel.add(cb)
            }
        }
        // 两列布局，高度按行数自适应；分组过多时滚动
        val rows = if (groups.isEmpty()) 1 else (groups.size + 1) / 2
        groupScroll.preferredSize = Dimension(320, (rows * 24 + 6).coerceAtMost(120))
        groupListPanel.revalidate()
        groupScroll.revalidate()
        groupScroll.repaint()
    }

    private fun selectedGroupIds(): List<String> =
        groups.mapNotNull { g -> g.id.takeIf { groupChecks[it]?.isSelected == true } }

    private fun prefillExisting() {
        val s = existingStock!!
        symbolLabel.text  = s.symbol
        nameLabel.text    = s.name
        aliasField.text   = s.alias
        val native = PortfolioCalc.currencyOf(s.symbol)
        currencyBinding.resetFor(native)
        currencyRow.isVisible = TradeCurrencyUi.isSelectable(native)
        costField.text    = TradeCurrencyUi.plainPrice(s.costPrice)
        qtyValueLbl.text  = s.quantity.toString()
        qtyField.text     = s.quantity.toString()
        val own = s.memberGroupIds().toSet()
        groupChecks.forEach { (id, cb) -> cb.isSelected = id in own }
    }

    /** 解析成本输入并换算为市场原币；校验失败时弹窗并返回 null */
    private fun resolveCostInput(symbol: String, allowBlank: Boolean): Double? {
        val raw = costField.text.trim()
        val cost = raw.toDoubleOrNull()
        if (cost == null) {
            if (allowBlank && raw.isEmpty()) return 0.0
            JOptionPane.showMessageDialog(contentPane, L10n.validationCostPositive()); return null
        }
        if (!cost.isFinite() || cost < 0) {
            JOptionPane.showMessageDialog(contentPane, L10n.validationCostPositive()); return null
        }
        val native = PortfolioCalc.currencyOf(symbol)
        if (cost > 0 && currencyBinding.current != native) {
            if (!StockliteState.getInstance().fxEnabled) {
                JOptionPane.showMessageDialog(contentPane, L10n.validationFxDisabled()); return null
            }
            val rate = TradeCurrencyUi.nativeRate(native)
            if (rate == null) {
                JOptionPane.showMessageDialog(
                    contentPane, L10n.tradeFxMissing(L10n.currencyName(native))
                ); return null
            }
            return CurrencyUtil.convertTradePrice(cost, currencyBinding.current, native, rate) ?: cost
        }
        return cost
    }

    override fun doOKAction() {
        val symbol = existingStock?.symbol ?: selectedResult?.symbol ?: return
        val name   = existingStock?.name   ?: selectedResult?.name   ?: return
        if (!isEditMode && isExistingSymbol(symbol)) {
            isOKActionEnabled = false
            existsHint.isVisible = true
            existsHint.text = L10n.dlgStockAlreadyAdded
            return
        }
        val gids   = selectedGroupIds()
        if (groups.isNotEmpty() && gids.isEmpty()) {
            JOptionPane.showMessageDialog(contentPane, L10n.validationSelectGroup())
            return
        }
        existingStock?.let { StockliteState.getInstance().setStockAlias(it.id, aliasField.text.trim()) }

        if (isEditMode) {
            val s = existingStock!!
            val cost = resolveCostInput(symbol, allowBlank = false) ?: return
            onSave(symbol, name, gids, cost, s.quantity)
        } else {
            val cost = resolveCostInput(symbol, allowBlank = true) ?: return
            val qty  = qtyField.text.toDoubleOrNull()  ?: 0.0
            onSave(symbol, name, gids, cost, qty)
        }
        super.doOKAction()
    }

    override fun dispose() {
        chartPanel.disposeResources()
        super.dispose()
    }
}
