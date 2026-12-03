package com.stocklite.plugin.util

import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.TradeFeeProfileData

/**
 * 交易费用计算（口径与券商交割单一致）：
 * 佣金（双向，含最低佣金）、印花税（按方案方向）、过户费（双向）、规费（双向）。
 * 费用保持交易原币，只影响成本价与盈亏口径，不写入交易记录。
 */
object TradeFeeCalc {

    data class Breakdown(
        val commission: Double,
        val stampDuty: Double,
        val transferFee: Double,
        val regulatoryFee: Double
    ) {
        val total: Double get() = commission + stampDuty + transferFee + regulatoryFee
    }

    val ZERO = Breakdown(0.0, 0.0, 0.0, 0.0)

    /** 股票所属费用市场（CN/HK/US）；非股票代码返回空串（不收取费用） */
    fun marketOf(symbol: String): String =
        if (symbol.isNotBlank() && ChartDataService.isStockSymbol(symbol))
            ChartDataService.stockMarketOf(symbol)
        else ""

    /** 按当前设置计算某笔交易的总费用（原币）；未启用或非股票代码返回 0 */
    fun feeFor(tradeType: String, price: Double, quantity: Double, symbol: String): Breakdown {
        val market = marketOf(symbol)
        if (market.isEmpty()) return ZERO
        val state = runCatching { StockliteState.getInstance() }.getOrNull() ?: return ZERO
        if (!state.tradeFeeEnabled) return ZERO
        return feeFor(tradeType, price, quantity, state.feeProfileOf(market))
    }

    /** 纯函数版本（费率按方案生效，不考虑启用开关），便于分层复用与测试 */
    fun feeFor(
        tradeType: String,
        price: Double,
        quantity: Double,
        profile: TradeFeeProfileData
    ): Breakdown {
        if ((tradeType != "BUY" && tradeType != "SELL") || price <= 0 || quantity <= 0) return ZERO
        val amount = price * quantity
        // 佣金：费率 × 成交额，不足最低佣金按最低佣金收取（费率未配置时不收，避免误解锁最低收费）
        val commission = if (profile.commissionPercent > 0) {
            val raw = amount * profile.commissionPercent / 100.0
            round2(maxOf(raw, profile.minCommission.coerceAtLeast(0.0)))
        } else 0.0
        val stampDuty = if (profile.stampDutyPercent > 0 && sideMatches(profile.stampDutySide, tradeType))
            round2(amount * profile.stampDutyPercent / 100.0) else 0.0
        val transferFee = round2(amount * profile.transferPercent / 100.0)
        val regulatoryFee = round2(amount * profile.regulatoryPercent / 100.0)
        return Breakdown(commission, stampDuty, transferFee, regulatoryFee)
    }

    private fun sideMatches(side: String, tradeType: String): Boolean = when (side) {
        StockliteState.FEE_SIDE_BOTH -> true
        StockliteState.FEE_SIDE_BUY  -> tradeType == "BUY"
        else -> tradeType == "SELL"
    }

    /** 各费用项四舍五入到分，与券商交割单一致 */
    private fun round2(v: Double): Double =
        if (v <= 0.0) 0.0 else Math.round(v * 100.0) / 100.0
}
