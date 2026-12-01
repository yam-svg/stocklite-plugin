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
}
