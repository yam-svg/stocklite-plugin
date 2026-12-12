package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.ui.DialogWrapper
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.TradeInput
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
import com.stocklite.plugin.util.TradeTimeUtil
import java.awt.*
import java.time.LocalTime
import javax.swing.*

/**
 * 清仓确认对话框：卖出全部持仓。
 * - 卖出类型和数量只读（固定为 SELL + 全部持仓）
 * - 价格预填当前实时价，用户可修改，支持按市场原币或人民币录入
 * - 日期默认今天，用户可修改
 */
class ClosePositionDialog(
    private val stock: StockData,
    private val currentPrice: Double,
    private val onConfirm: (TradeInput) -> Unit
) : DialogWrapper(null, true) {

    private val nativeCurrency = PortfolioCalc.currencyOf(stock.symbol)

    private val priceField = JTextField(
        if (currentPrice > 0) TradeCurrencyUi.plainPrice(currentPrice) else "", 12
    )
    private val dateField = DatePickerField(TradeTimeUtil.today())
    private val timeField = TimePickerField()
    private val nowBtn = JButton(L10n.btnNowTrade).apply {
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
    private val noteField = JTextField("清仓", 12)
    private val previewLbl = JLabel(" ")

    private val currencyCombo: JComboBox<TradeCurrencyUi.Option>? =
        if (TradeCurrencyUi.isSelectable(nativeCurrency))
            JComboBox(TradeCurrencyUi.optionsFor(nativeCurrency))
        else null
    private val currencyBinding = currencyCombo?.let {
        TradeCurrencyBinding(it, priceField, nativeCurrency) { updatePreview() }
    }

    private val inputCurrency: String
        get() = currencyBinding?.current ?: nativeCurrency

    init {
        title = L10n.dlgClosePosition
        init()
        updatePreview()
        priceField.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent?) = updatePreview()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent?) = updatePreview()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent?) = updatePreview()
        })
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(GridBagLayout()).apply { preferredSize = Dimension(420, 300) }
        val gbc = GridBagConstraints().apply {
            insets = Insets(4, 6, 4, 6); anchor = GridBagConstraints.WEST
        }

        fun row(label: String, comp: JComponent, r: Int) {
            gbc.gridx = 0; gbc.gridy = r; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0.0
            panel.add(JLabel(label), gbc)
            gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0
            panel.add(comp, gbc); gbc.weightx = 0.0
        }

        // 标题：股票名 + 代码
        gbc.gridx = 0; gbc.gridy = 0; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL
        panel.add(JLabel(
            "<html><b>${StealthName.display(stock.alias.ifBlank { stock.name })}</b>  " +
            "<span style='color:${UiTheme.dimHex()}'>${stock.symbol}</span></html>"
        ), gbc)
        gbc.gridwidth = 1

        // 只读行：类型 + 数量
        gbc.gridx = 0; gbc.gridy = 1; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0.0
        panel.add(JLabel(L10n.dlgTradeTypeLbl), gbc)
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0
        panel.add(JLabel("<html><b style='color:#e05555'>${L10n.tradeTypeSell}</b></html>"), gbc)
        gbc.weightx = 0.0

        gbc.gridx = 0; gbc.gridy = 2; gbc.fill = GridBagConstraints.NONE
        panel.add(JLabel(L10n.dlgTradeQtyLbl), gbc)
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0
        panel.add(JLabel(
            "<html><b>${Fmt.qty(stock.quantity)}</b>  " +
            "<span style='color:${UiTheme.dimHex()}'>（全部持仓）</span></html>"
        ), gbc); gbc.weightx = 0.0

        var r = 3
        row(L10n.dlgTradePriceLbl, priceField, r++)
        currencyCombo?.let { row(L10n.dlgTradeCurrencyLbl, it, r++) }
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

        // 预览盈亏提示（随价格/币种变化刷新）
        gbc.gridx = 0; gbc.gridy = r; gbc.gridwidth = 2
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.insets = Insets(8, 6, 4, 6)
        panel.add(previewLbl, gbc)
        gbc.gridwidth = 1; gbc.insets = Insets(4, 6, 4, 6)

        return panel
    }

    /** 输入价折算为原币后预估实现盈亏 */
    private fun updatePreview() {
        if (stock.costPrice <= 0 || stock.quantity <= 0) {
            previewLbl.text = " "
            return
        }
        val inputPrice = priceField.text.trim().toDoubleOrNull()
        if (inputPrice == null || inputPrice <= 0) {
            previewLbl.text = " "
            return
        }
        val cur = inputCurrency
        val nativePrice = if (cur == nativeCurrency) inputPrice else {
            val rate = TradeCurrencyUi.nativeRate(nativeCurrency)
            if (rate == null) {
                previewLbl.text = "<html><span style='color:#c08a3e'>" +
                    L10n.tradeFxMissing(L10n.currencyName(nativeCurrency)) + "</span></html>"
                return
            }
            CurrencyUtil.convertTradePrice(inputPrice, cur, nativeCurrency, rate) ?: inputPrice
        }
        // 卖出费用按当前费用方案预估，净盈亏 = 价差盈亏 − 卖出费用
        val fee    = TradeFeeCalc.feeFor("SELL", nativePrice, stock.quantity, stock.symbol).total
        val pnl    = (nativePrice - stock.costPrice) * stock.quantity - fee
        val pnlPct = pnl / (stock.costPrice * stock.quantity) * 100
        val sign   = if (pnl >= 0) "+" else ""
        val color  = if (pnl >= 0) "#4caf50" else "#e05555"
        val feeNote = if (fee > 0)
            "<span style='color:${UiTheme.dimHex()}'>（已扣费用 ${Fmt.value(fee)}）</span>" else ""
        previewLbl.text = "<html><span style='color:${UiTheme.dimHex()}'>预计实现盈亏：</span>" +
            "<b style='color:$color'>$sign${Fmt.value(pnl)}（$sign${"%.2f".format(pnlPct)}%）</b>$feeNote</html>"
    }

    override fun doOKAction() {
        val inputPrice = priceField.text.trim().toDoubleOrNull()
        if (inputPrice == null || inputPrice <= 0) {
            JOptionPane.showMessageDialog(contentPane, L10n.validationTradePricePositive()); return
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

        onConfirm(TradeInput(
            tradeType     = "SELL",
            inputPrice    = inputPrice,
            inputCurrency = cur,
            nativePrice   = nativePrice,
            fxRate        = if (cnyInput) rate ?: 0.0 else 0.0,
            quantity      = stock.quantity,
            tradeAt       = tradeAt,
            note          = noteField.text.trim()
        ))
        super.doOKAction()
    }
}
