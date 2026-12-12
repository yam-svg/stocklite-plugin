package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.TradeInput
import com.stocklite.plugin.state.TradeRecordData
import com.stocklite.plugin.ui.common.DatePickerField
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.TimePickerField
import com.stocklite.plugin.ui.common.TradeCurrencyBinding
import com.stocklite.plugin.ui.common.TradeCurrencyUi
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.util.CurrencyUtil
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.PortfolioCalc
import com.stocklite.plugin.util.StealthName
import com.stocklite.plugin.util.TradeFeeCalc
import com.stocklite.plugin.util.TradeMarkerUtil
import com.stocklite.plugin.util.TradeTimeUtil
import java.awt.*
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import javax.swing.*

class AddTradeRecordDialog(
    private val stock: StockData,
    private val currentPrice: Double = 0.0,
    private val existing: TradeRecordData? = null,
    private val onSave: (TradeInput) -> Unit
) : DialogWrapper(null, true) {

    private val nativeCurrency = PortfolioCalc.currencyOf(stock.symbol)
    private val isEdit get() = existing != null

    private val typeCombo  = JComboBox(arrayOf(L10n.tradeTypeBuy, L10n.tradeTypeSell))
    private val priceField = JTextField("", 12)
    private val qtyField   = JTextField("", 12)
    private val dateField  = DatePickerField(TradeTimeUtil.today())
    private val timeField  = TimePickerField()
    private val nowBtn     = JButton(L10n.btnNowTrade).apply {
        isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
        font = font.deriveFont(11f)
        foreground = UiTheme.DIM_FG
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addActionListener {
            val now = TradeTimeUtil.now()
            dateField.date = now.toLocalDate()
            timeField.time = now.toLocalTime()
        }
    }
    private val noteField  = JTextField("", 12)
    private val hintLabel  = JLabel().apply {
        font = font.deriveFont(10.5f)
        foreground = UiTheme.DIM_FG
    }

    private val currencyCombo: JComboBox<TradeCurrencyUi.Option>? =
        if (TradeCurrencyUi.isSelectable(nativeCurrency))
            JComboBox(TradeCurrencyUi.optionsFor(nativeCurrency))
        else null
    private val currencyBinding = currencyCombo?.let {
        TradeCurrencyBinding(it, priceField, nativeCurrency) { updateHint() }
    }

    private val inputCurrency: String
        get() = currencyBinding?.current ?: nativeCurrency

    init {
        title = if (isEdit) L10n.dlgEditTradeTitle else L10n.dlgAddTradeTitle
        prefill()
        // 初始化提示文字（对应默认选中的类型/币种）
        updateHint()
        typeCombo.addActionListener { updateHint() }
        // 价格/数量变化时实时刷新预计费用
        val feeHintListener = object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent?) = updateHint()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent?) = updateHint()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent?) = updateHint()
        }
        priceField.document.addDocumentListener(feeHintListener)
        qtyField.document.addDocumentListener(feeHintListener)
        // 价格确认（失焦/回车）或日期变更后，自动按成交价匹配当日首个触及时刻填入时间
        dateField.onDateChanged = { autoLocateTime() }
        priceField.addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent) = autoLocateTime()
        })
        priceField.addActionListener { autoLocateTime() }
        // 时间弹层打开时展示“按价匹配”的候选时刻
        timeField.onPopupOpen = { onTimePickerOpen() }
        init()
    }

    private fun prefill() {
        val rec = existing
        if (rec != null) {
            typeCombo.selectedIndex = if (rec.tradeType == "SELL") 1 else 0
            val p = if (rec.inputPrice > 0) rec.inputPrice else rec.price
            if (p > 0) priceField.text = TradeCurrencyUi.plainPrice(p)
            qtyField.text = TradeCurrencyUi.plainPrice(rec.quantity)
            if (rec.tradeAt > 0) {
                val zdt = Instant.ofEpochMilli(rec.tradeAt).atZone(TradeTimeUtil.SHANGHAI)
                dateField.date = zdt.toLocalDate()
                if (TradeTimeUtil.hasTimeOfDay(rec.tradeAt)) timeField.time = zdt.toLocalTime()
            }
            noteField.text = rec.note
            rec.currency.takeIf { it.isNotBlank() }?.let { currencyBinding?.select(it) }
        } else if (currentPrice > 0) {
            priceField.text = TradeCurrencyUi.plainPrice(currentPrice)
        }
    }

    private fun updateHint() {
        val accent = if (UiTheme.isBright()) "#4A5B8C" else "#aaaacc"
        val info = if (UiTheme.isBright()) "#3D5F8C" else "#6f86b3"
        val dim = UiTheme.dimHex()
        val base = if (typeCombo.selectedIndex == 0) {
            // 买入
            """<b style='color:$accent'>买入</b>：增加持仓数量，自动重算加权平均成本价。<br>
            例：持有 100 股成本 50，再买 50 股 @ 60，<br>
            新均价 = (100×50 + 50×60) / 150 = <b style='color:$accent'>53.33</b>"""
        } else if (StockliteState.getInstance().costBasisMode == StockliteState.COST_BASIS_DILUTED) {
            // 卖出（摊薄口径）
            """<b style='color:$accent'>卖出</b>：减少持仓数量，摊薄成本按累计净投入重算。<br>
            卖出盈利超过剩余成本时，摊薄成本可能为负；<br>
            可在设置 → 持仓成本口径中切换显示方式。"""
        } else {
            // 卖出（加权平均口径）
            """<b style='color:$accent'>卖出</b>：减少持仓数量，成本价保持不变。<br>
            今日盈亏 = (现价 - 成本价) × 持仓数量，<br>
            卖出本身不影响成本，仅减少持有份额。"""
        }
        val fx = if (currencyBinding == null || inputCurrency == nativeCurrency) "" else {
            val name = L10n.currencyName(nativeCurrency)
            val rate = TradeCurrencyUi.nativeRate(nativeCurrency)
            if (rate != null)
                "<div style='margin-top:6px;color:$info'>${L10n.tradeFxConvertInfo(name, TradeCurrencyUi.rateText(rate))}</div>"
            else
                "<div style='margin-top:6px;color:#c08a3e'>${L10n.tradeFxMissing(name)}</div>"
        }
        val feeTip = feeEstimateHtml()
        val timeTip = "<div style='margin-top:6px;color:$info'>${L10n.tradeTimeTip}</div>"
        hintLabel.text = "<html><div style='width:300px;color:$dim'>$base$fx$feeTip$timeTip</div></html>"
    }

    /** 当前输入下的预计交易费用（按设置中的市场方案，原币计）；不满足条件时为空 */
    private fun feeEstimateHtml(): String {
        val info = if (UiTheme.isBright()) "#3D5F8C" else "#6f86b3"
        val inputPrice = priceField.text.trim().toDoubleOrNull() ?: return ""
        val qty = qtyField.text.trim().toDoubleOrNull() ?: return ""
        if (inputPrice <= 0 || qty <= 0) return ""
        val nativePrice = if (inputCurrency == nativeCurrency) inputPrice else {
            val rate = TradeCurrencyUi.nativeRate(nativeCurrency) ?: return ""
            CurrencyUtil.convertTradePrice(inputPrice, inputCurrency, nativeCurrency, rate) ?: return ""
        }
        val type = if (typeCombo.selectedIndex == 0) "BUY" else "SELL"
        val fee = TradeFeeCalc.feeFor(type, nativePrice, qty, stock.symbol)
        if (fee.total <= 0.0) return ""
        val parts = buildList {
            if (fee.commission > 0) add("${L10n.feeCommissionShort} ${Fmt.value(fee.commission)}")
            if (fee.stampDuty > 0) add("${L10n.feeStampShort} ${Fmt.value(fee.stampDuty)}")
            if (fee.transferFee > 0) add("${L10n.feeTransferShort} ${Fmt.value(fee.transferFee)}")
            if (fee.regulatoryFee > 0) add("${L10n.feeRegulatoryShort} ${Fmt.value(fee.regulatoryFee)}")
        }
        return "<div style='margin-top:6px;color:$info'>" +
            "${L10n.tradeFeeEstimate(Fmt.value(fee.total), parts.joinToString(" + "))}</div>"
    }

    override fun createCenterPanel(): JComponent {
        val form = JPanel(GridBagLayout())
        val gbc = GridBagConstraints().apply {
            insets = Insets(4, 6, 4, 6); anchor = GridBagConstraints.WEST
        }
        fun row(label: String, comp: JComponent, r: Int) {
            gbc.gridx = 0; gbc.gridy = r; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0.0
            form.add(JLabel(label), gbc)
            gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0
            form.add(comp, gbc)
        }
        // 标题行：股票名+代码
        gbc.gridx = 0; gbc.gridy = 0; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL
        form.add(JLabel("<html><b>${StealthName.display(stock.alias.ifBlank { stock.name })}</b>  <span style='color:${UiTheme.dimHex()}'>${stock.symbol}</span></html>"), gbc)
        gbc.gridwidth = 1

        var r = 1
        row(L10n.dlgTradeTypeLbl,  typeCombo,  r++)
        row(L10n.dlgTradePriceLbl, priceField, r++)
        currencyCombo?.let { row(L10n.dlgTradeCurrencyLbl, it, r++) }
        row(L10n.dlgTradeQtyLbl,   qtyField,   r++)
        // 日期与时间同行：日期占主宽度，右侧时间选择器 + “现在”
        val dateTimeRow = JPanel(BorderLayout(6, 0)).apply {
            add(dateField, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                add(timeField)
                add(nowBtn)
            }, BorderLayout.EAST)
        }
        row(L10n.dlgTradeDateLbl,  dateTimeRow, r++)
        row(L10n.dlgTradeNoteLbl,  noteField,  r++)

        // 说明区域
        val hintPanel = JPanel(BorderLayout()).apply {
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, UiTheme.BORDER),
                BorderFactory.createEmptyBorder(8, 6, 4, 6)
            )
            add(hintLabel, BorderLayout.CENTER)
        }

        val panel = JPanel(BorderLayout(0, 0)).apply {
            preferredSize = Dimension(420, if (currencyCombo != null) 375 else 345)
            add(form,      BorderLayout.CENTER)
            add(hintPanel, BorderLayout.SOUTH)
        }
        return panel
    }

    /** 输入价按当前选择的币种折算成本币价；失败返回 null，非静默时弹窗提示 */
    private fun toNativePrice(inputPrice: Double, silent: Boolean = false): Double? {
        fun fail(msg: String): Double? {
            if (!silent) JOptionPane.showMessageDialog(contentPane, msg)
            return null
        }
        val cur = inputCurrency
        if (cur == nativeCurrency) return inputPrice
        if (!StockliteState.getInstance().fxEnabled) return fail(L10n.validationFxDisabled())
        val rate = TradeCurrencyUi.nativeRate(nativeCurrency)
            ?: return fail(L10n.tradeFxMissing(L10n.currencyName(nativeCurrency)))
        return CurrencyUtil.convertTradePrice(inputPrice, cur, nativeCurrency, rate)
            ?: fail(L10n.tradeFxMissing(L10n.currencyName(nativeCurrency)))
    }

    private var lastLocateKey: Pair<Double, LocalDate>? = null
    private var candidateKey: Pair<Double, LocalDate>? = null
    private var locateSeq = 0
    private var autoTime: LocalTime? = null

    /**
     * 价格/日期确定后自动按成交价匹配当日首个触及时刻；
     * 只填空白或上次自动填的时间，不覆盖用户手动选择的时间。
     */
    private fun autoLocateTime() {
        if (!ChartDataService.supportsIntradayLookup(stock.symbol)) return
        val inputPrice = priceField.text.trim().toDoubleOrNull() ?: return
        if (inputPrice <= 0) return
        val date = dateField.date
        val key = inputPrice to date
        if (key == lastLocateKey && timeField.time != null) return
        lastLocateKey = key
        val nativePrice = toNativePrice(inputPrice, silent = true) ?: return
        loadTouchData(nativePrice, date, fillTime = true)
    }

    /** 时间弹层打开：价格/日期未查询过时异步拉取候选时刻（不主动回填时间） */
    private fun onTimePickerOpen() {
        if (!ChartDataService.supportsIntradayLookup(stock.symbol)) {
            timeField.setCandidates(emptyList(), L10n.timeCandidatesUnsupported); return
        }
        val inputPrice = priceField.text.trim().toDoubleOrNull()
        if (inputPrice == null || inputPrice <= 0) {
            timeField.setCandidates(emptyList(), L10n.timeCandidatesNeedPrice); return
        }
        val nativePrice = toNativePrice(inputPrice, silent = true) ?: run {
            timeField.setCandidates(emptyList()); return
        }
        val date = dateField.date
        if (candidateKey == (nativePrice to date)) return
        timeField.setCandidates(null)
        loadTouchData(nativePrice, date, fillTime = false)
    }

    /**
     * 拉取当日触及时刻：候选区展示按窗口聚合后的代表时刻；
     * fillTime 为 true 时顺带把首个触及时刻回填到时间框（不覆盖手动选择）。
     * 请求失败不缓存结果，下次打开弹层会按最新价格/日期重试。
     */
    private fun loadTouchData(nativePrice: Double, date: LocalDate, fillTime: Boolean) {
        val seq = ++locateSeq
        ApplicationManager.getApplication().executeOnPooledThread {
            val points = runCatching { ChartDataService.getIntradayForDate(stock.symbol, date) }
                .getOrNull()
            if (points == null) {
                SwingUtilities.invokeLater {
                    if (seq != locateSeq || !isShowing) return@invokeLater
                    timeField.setCandidates(emptyList(), L10n.timeCandidatesFetchFailed)
                }
                return@executeOnPooledThread
            }
            val pairs = points.map { it.time to it.value }
            val hit = if (fillTime) TradeMarkerUtil.firstTouchTime(pairs, nativePrice) else null
            val clusters = TradeMarkerUtil.touchClusters(pairs, nativePrice)
                .map { Instant.ofEpochSecond(it).atZone(TradeTimeUtil.SHANGHAI).toLocalTime() }
            SwingUtilities.invokeLater {
                if (seq != locateSeq || !isShowing) return@invokeLater
                candidateKey = nativePrice to date
                timeField.setCandidates(clusters)
                if (hit == null) return@invokeLater
                val cur = timeField.time
                if (cur == null || cur == autoTime) {
                    val t = Instant.ofEpochSecond(hit).atZone(TradeTimeUtil.SHANGHAI).toLocalTime()
                    timeField.time = t
                    autoTime = t
                }
            }
        }
    }

    override fun doOKAction() {
        val inputPrice = priceField.text.trim().toDoubleOrNull()
        if (inputPrice == null || inputPrice <= 0) {
            JOptionPane.showMessageDialog(contentPane, L10n.validationTradePricePositive()); return
        }
        val qty = qtyField.text.trim().toDoubleOrNull()
        if (qty == null || qty <= 0) {
            JOptionPane.showMessageDialog(contentPane, L10n.validationTradeQtyPositive()); return
        }
        val tradeAt = TradeTimeUtil.toEpochMs(dateField.date, timeField.time ?: LocalTime.MIDNIGHT)
        val cur = inputCurrency
        val cnyInput = cur != nativeCurrency
        val rate: Double? = if (!cnyInput) null else {
            if (!StockliteState.getInstance().fxEnabled) {
                JOptionPane.showMessageDialog(contentPane, L10n.validationFxDisabled()); return
            }
            TradeCurrencyUi.nativeRate(nativeCurrency) ?: run {
                JOptionPane.showMessageDialog(
                    contentPane, L10n.tradeFxMissing(L10n.currencyName(nativeCurrency))
                ); return
            }
        }
        val nativePrice = CurrencyUtil.convertTradePrice(inputPrice, cur, nativeCurrency, rate ?: 1.0)
            ?: run {
                JOptionPane.showMessageDialog(
                    contentPane, L10n.tradeFxMissing(L10n.currencyName(nativeCurrency))
                ); return
            }
        if (!TradeCurrencyUi.confirmPriceAnomaly(contentPane, nativePrice, currentPrice, nativeCurrency)) return

        val typeStr = if (typeCombo.selectedIndex == 0) "BUY" else "SELL"
        onSave(TradeInput(
            tradeType     = typeStr,
            inputPrice    = inputPrice,
            inputCurrency = cur,
            nativePrice   = nativePrice,
            fxRate        = if (cnyInput) rate ?: 0.0 else 0.0,
            quantity      = qty,
            tradeAt       = tradeAt,
            note          = noteField.text.trim()
        ))
        super.doOKAction()
    }
}
