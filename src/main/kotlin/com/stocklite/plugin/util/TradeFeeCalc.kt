package com.stocklite.plugin.util

import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.TradeFeeProfileData

/**
 * 交易费用计算（口径与券商交割单一致）：
 * 佣金（双向，含最低佣金）、印花税（方向法定：A股/美股仅卖出、港股双向）、
 * 过户费（双向）、规费（双向）。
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

    /**
     * 状态来源（启用开关与市场方案）。默认读取 IDE 全局服务；
     * 单测无 IDE 容器时注入普通 [StockliteState] 以覆盖启用费用后的集成口径。
     */
    @Volatile
    internal var stateProvider: (() -> StockliteState?)? = null

    private fun currentState(): StockliteState? =
        stateProvider?.invoke() ?: runCatching { StockliteState.getInstance() }.getOrNull()

    /** 股票所属费用市场（CN/HK/US）；非股票代码返回空串（不收取费用） */
    fun marketOf(symbol: String): String =
        if (symbol.isNotBlank() && ChartDataService.isStockSymbol(symbol))
            ChartDataService.stockMarketOf(symbol)
        else ""

    /** 按当前设置计算某笔交易的总费用（原币）；未启用或非股票代码返回 0 */
    fun feeFor(tradeType: String, price: Double, quantity: Double, symbol: String): Breakdown {
        val market = marketOf(symbol)
        if (market.isEmpty()) return ZERO
        val state = currentState() ?: return ZERO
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
        val stampDuty = if (profile.stampDutyPercent > 0 && stampDutyApplies(profile.market, tradeType))
            round2(amount * profile.stampDutyPercent / 100.0) else 0.0
        val transferFee = round2(amount * profile.transferPercent / 100.0)
        val regulatoryFee = round2(amount * profile.regulatoryPercent / 100.0)
        return Breakdown(commission, stampDuty, transferFee, regulatoryFee)
    }

    /** 印花税/税类费用的法定方向：港股买卖双向；A股印花税与美股 SEC 费仅卖出 */
    private fun stampDutyApplies(market: String, tradeType: String): Boolean =
        if (market == StockliteState.FEE_MARKET_HK) true else tradeType == "SELL"

    /** 各费用项四舍五入到分，与券商交割单一致 */
    private fun round2(v: Double): Double =
        if (v <= 0.0) 0.0 else Math.round(v * 100.0) / 100.0
}
