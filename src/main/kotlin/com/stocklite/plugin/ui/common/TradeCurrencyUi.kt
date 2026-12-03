package com.stocklite.plugin.ui.common

import com.stocklite.plugin.service.FxRateService
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.CurrencyUtil
import com.stocklite.plugin.util.L10n
import java.awt.Component
import java.awt.Toolkit
import java.math.BigDecimal
import java.util.Locale
import javax.swing.JComboBox
import javax.swing.JOptionPane
import javax.swing.JTextField

/** 交易录入的币种选择与价格换算（原币 ↔ 人民币），录入/编辑/清仓/建仓共用。 */
object TradeCurrencyUi {

    data class Option(val code: String) {
        override fun toString(): String =
            "${L10n.currencyName(code)} (${CurrencyUtil.symbolOf(code)})"
    }

    /** 美元/港币等非人民币股票才需要选币种 */
    fun isSelectable(nativeCurrency: String): Boolean = CurrencyUtil.isNonCny(nativeCurrency)

    fun optionsFor(nativeCurrency: String): Array<Option> =
        if (isSelectable(nativeCurrency)) arrayOf(Option(nativeCurrency), Option(CurrencyUtil.CNY))
        else arrayOf(Option(CurrencyUtil.CNY))

    /** 换算汇率：1 原币折人民币；折算关闭或缺失返回 null */
    fun nativeRate(nativeCurrency: String): Double? {
        if (nativeCurrency == CurrencyUtil.CNY) return 1.0
        if (!StockliteState.getInstance().fxEnabled) return null
        return FxRateService.rateOf(nativeCurrency)?.takeIf { it > 0 }
    }

    /** 价格输入框的显示格式：最多 4 位小数、去尾零、禁用科学计数法 */
    fun plainPrice(v: Double): String =
        BigDecimal.valueOf(Math.round(v * 10000.0) / 10000.0).stripTrailingZeros().toPlainString()

    /** 汇率展示文本，如 7.2134 */
    fun rateText(rate: Double): String =
        String.format(Locale.ROOT, "%.4f", rate).trimEnd('0').trimEnd('.')

    /**
     * 录入价（已折算原币）与现价的异常确认，返回 true 表示可以继续保存。
     * 现价未知（≤0）时不做校验。
     */
    fun confirmPriceAnomaly(
        parent: Component, nativePrice: Double, marketPrice: Double, nativeCurrency: String
    ): Boolean {
        if (marketPrice <= 0) return true
        val anomaly = CurrencyUtil.priceAnomaly(nativePrice, marketPrice) ?: return true
        val sym = CurrencyUtil.symbolOf(nativeCurrency)
        val converted = sym + Fmt.price(nativePrice)
        val market = sym + Fmt.price(marketPrice)
        val msg = when (anomaly) {
            CurrencyUtil.PriceAnomaly.FX_MISMATCH ->
                L10n.tradePriceConfirmFx(converted, market, nativePrice / marketPrice)
            CurrencyUtil.PriceAnomaly.EXTREME ->
                L10n.tradePriceConfirmExtreme(converted, market)
        }
        return JOptionPane.showConfirmDialog(
            parent, msg, L10n.dlgTradeConfirmTitle,
            JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE
        ) == JOptionPane.YES_OPTION
    }
}

/**
 * 币种下拉与价格框联动：切换币种时按汇率自动换算框内金额；
 * 汇率不可用则回退原选择，避免金额被静默改变含义。
 */
class TradeCurrencyBinding(
    val combo: JComboBox<TradeCurrencyUi.Option>,
    private val priceField: JTextField,
    nativeCurrency: String,
    private val onChanged: () -> Unit = {}
) {
    var nativeCurrency: String = nativeCurrency
        private set
    var current: String = nativeCurrency
        private set
    private var adjusting = false

    init {
        combo.addActionListener { onComboSelected() }
    }

    /** 切换股票（仅建仓对话框需要）：按新的原币重建选项并复位为原币 */
    fun resetFor(native: String) {
        adjusting = true
        nativeCurrency = native
        current = native
        combo.removeAllItems()
        TradeCurrencyUi.optionsFor(native).forEach { combo.addItem(it) }
        combo.selectedItem = TradeCurrencyUi.Option(native)
        adjusting = false
        onChanged()
    }

    /** 初始选中指定币种（编辑旧记录时）；不可用时回退原币 */
    fun select(currency: String) {
        val valid = currency == nativeCurrency ||
            (TradeCurrencyUi.isSelectable(nativeCurrency) && currency == CurrencyUtil.CNY)
        val target = if (valid) currency else nativeCurrency
        adjusting = true
        combo.selectedItem = TradeCurrencyUi.Option(target)
        current = target
        adjusting = false
    }

    private fun onComboSelected() {
        if (adjusting) return
        val next = (combo.selectedItem as? TradeCurrencyUi.Option)?.code ?: return
        if (next == current) return
        val price = priceField.text.trim().toDoubleOrNull()
        if (price != null && price > 0) {
            val converted = CurrencyUtil.convertTradePrice(
                price, current, next, TradeCurrencyUi.nativeRate(nativeCurrency)
            )
            if (converted == null) {
                adjusting = true
                combo.selectedItem = TradeCurrencyUi.Option(current)
                adjusting = false
                Toolkit.getDefaultToolkit().beep()
                onChanged()
                return
            }
            priceField.text = TradeCurrencyUi.plainPrice(converted)
        }
        current = next
        onChanged()
    }
}
