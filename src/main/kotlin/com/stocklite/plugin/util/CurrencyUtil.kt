package com.stocklite.plugin.util

/**
 * 持仓币种识别。集中在此处，美股重构完成后只需调整本映射，
 * 其他模块（换算、汇总、展示）均不感知具体代码规则。
 */
object CurrencyUtil {
    const val CNY = "CNY"
    const val HKD = "HKD"
    const val USD = "USD"

    /** 美股代码：字母开头，允许 BRK.B / BRK_B 这类点号/下划线后缀 */
    private val US_TICKER = Regex("""^[A-Z][A-Z0-9]{0,4}([.\-_][A-Z]{1,2})?$""")

    fun currencyOf(symbol: String): String {
        val s = symbol.trim()
        if (s.isEmpty()) return CNY
        val lower = s.lowercase()
        return when {
            lower.startsWith("sh") || lower.startsWith("sz") || lower.startsWith("bj") -> CNY
            lower.startsWith("hk") -> HKD
            lower.startsWith("nf_") -> CNY
            // 海外期货（hf_*）：本版本无持仓字段，仅预留；实盘接入时按合约归属再细分
            lower.startsWith("hf_") -> USD
            // 同花顺情绪指数（883404.THS）：点位数据，非金额持仓
            s.uppercase().endsWith(".THS") -> CNY
            US_TICKER.matches(s.uppercase()) -> USD
            // 加密交易对（BTC_USDT）等：无成本/数量字段，沿用人民币口径
            else -> CNY
        }
    }

    /** 币种符号：用于价格/金额标注 */
    fun symbolOf(currency: String): String = when (currency) {
        HKD -> "HK$"
        USD -> "US$"
        CNY -> "¥"
        else -> ""
    }

    fun isNonCny(currency: String): Boolean = currency != CNY

    /**
     * 交易录入价在「原币 ↔ 人民币」之间换算，仅支持涉及单一非人民币原币的方向。
     * [nativeToCnyRate] 为 1 原币折人民币；汇率缺失返回 null。
     */
    fun convertTradePrice(
        price: Double, fromCurrency: String, toCurrency: String, nativeToCnyRate: Double?
    ): Double? {
        if (fromCurrency == toCurrency) return price
        val rate = nativeToCnyRate?.takeIf { it > 0 } ?: return null
        return if (fromCurrency != CNY) price * rate else price / rate
    }

    /** 录入价（已折算原币）与现价的异常类型 */
    enum class PriceAnomaly { FX_MISMATCH, EXTREME }

    /**
     * 价格异常检测：FX_MISMATCH = 比值接近汇率量级（疑似币种选错），
     * EXTREME = 偏离超过 20 倍（疑似笔误）。现价未知（≤0）时不判定。
     */
    fun priceAnomaly(nativePrice: Double, marketPrice: Double): PriceAnomaly? {
        if (nativePrice <= 0 || marketPrice <= 0) return null
        val ratio = nativePrice / marketPrice
        return when {
            ratio in 5.0..10.0 || ratio in 0.10..0.20 -> PriceAnomaly.FX_MISMATCH
            ratio > 20.0 || ratio < 0.05 -> PriceAnomaly.EXTREME
            else -> null
        }
    }

    /**
     * 旧数据检测：美元股票成本价/现价比值接近 USD/CNY 汇率量级（4.5–12 倍），
     * 疑似历史记录把人民币金额按美元录入。港币与人民币量级接近，无法可靠区分。
     */
    fun looksLikeCnyEnteredCost(nativeCurrency: String, costPrice: Double, marketPrice: Double): Boolean {
        if (nativeCurrency != USD || costPrice <= 0 || marketPrice <= 0) return false
        return costPrice / marketPrice in 4.5..12.0
    }
}
