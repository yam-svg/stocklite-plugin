package com.stocklite.plugin.util

import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.FxRateService
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.TradeRecordData

/**
 * 持仓计算的唯一口径：StockPanel、状态栏轮询、状态栏弹层共用。
 * 行内数值保持原币，另提供 CNY 折算值；汇总只累加汇率可用的部分。
 */
object PortfolioCalc {

    data class Row(
        val stock: StockData,
        val quote: StockQuote?,
        val currency: String,
        /** 1 单位原币折合人民币；null = 汇率缺失 */
        val rate: Double?,
        /** 展示口径的成本单价（AVG=加权均价；DILUTED=摊薄成本，可能为负） */
        val cost: Double,
        /** 成本基数：AVG 为 cost×数量，DILUTED 为累计净投入（可能为负） */
        val costBasis: Double,
        val marketValue: Double,
        val dayPnl: Double,
        val totalPnl: Double,
        val todayPnl: Double
    ) {
        val marketValueCny: Double? get() = rate?.let { marketValue * it }
        val dayPnlCny: Double? get() = rate?.let { dayPnl * it }
        val totalPnlCny: Double? get() = rate?.let { totalPnl * it }
        val todayPnlCny: Double? get() = rate?.let { todayPnl * it }
        val costCny: Double? get() = rate?.let { costBasis * it }
    }

    /**
     * 成本口径计算中间结果：
     * - unitCost 展示单价；basis 成本基数；diluted=true 表示 basis 为累计净投入。
     */
    data class CostInfo(val unitCost: Double, val basis: Double, val diluted: Boolean)

    data class Summary(
        val rows: List<Row>,
        val totalValueCny: Double,
        val totalPnlCny: Double,
        val todayPnlCny: Double,
        val totalCostCny: Double,
        val missingCurrencies: Set<String>
    ) {
        val hasMissing: Boolean get() = missingCurrencies.isNotEmpty()
        val pnlPercent: Double get() = if (totalCostCny > 0) totalPnlCny / totalCostCny * 100.0 else 0.0
    }

    /**
     * 股票统一走 ChartDataService.stockMarketOf（美股重构后的唯一市场判定），
     * 非股票代码（hf_/nf_/THS/加密对）仍由 CurrencyUtil 兜底识别。
     */
    fun currencyOf(symbol: String): String {
        if (ChartDataService.isStockSymbol(symbol)) {
            return when (ChartDataService.stockMarketOf(symbol)) {
                "HK" -> CurrencyUtil.HKD
                "US" -> CurrencyUtil.USD
                else -> CurrencyUtil.CNY
            }
        }
        return CurrencyUtil.currencyOf(symbol)
    }

    fun row(stock: StockData, quote: StockQuote?, records: List<TradeRecordData>): Row {
        val currency = currencyOf(stock.symbol)
        val rate = FxRateService.rateOf(currency)
        val price = quote?.price ?: 0.0
        val prev = quote?.prevClose ?: 0.0
        val marketValue = price * stock.quantity
        val dayPnl = if (price > 0 && prev > 0) (price - prev) * stock.quantity else 0.0
        val mode = StockliteState.getInstance().costBasisMode
        val info = costInfo(stock, records, mode)
        val totalPnl =
            if (price > 0) totalPnlWith(stock, price, records, info)
            else MarketTimeUtil.calcRealizedPnl(records)
        val todayPnl = MarketTimeUtil.calcTodayPnl(stock, quote, records)
        return Row(stock, quote, currency, rate, info.unitCost, info.basis, marketValue, dayPnl, totalPnl, todayPnl)
    }

    /**
     * 成本口径解析：
     * - AVG：直接使用 StockData.costPrice（移动加权均价），卖出不改变成本；
     * - DILUTED：按交易记录回放累计净投入，unitCost = 净投入 ÷ 当前持仓，可能为负。
     * 无交易记录（手工录入持仓）或记录与当前持仓不一致时回退 AVG，避免展示错乱。
     */
    fun costInfo(
        stock: StockData,
        records: List<TradeRecordData>,
        mode: String = StockliteState.getInstance().costBasisMode
    ): CostInfo {
        val avg = CostInfo(stock.costPrice, stock.costPrice * stock.quantity, false)
        if (mode != StockliteState.COST_BASIS_DILUTED) return avg
        val basis = dilutedBasis(stock, records) ?: return avg
        // 已清仓：没有剩余持仓成本单价，展示为 0（渲染成 "--"），净投入仍用于累计盈亏
        if (stock.quantity <= 0.0) return CostInfo(0.0, basis, true)
        return CostInfo(basis / stock.quantity, basis, true)
    }

    /** 展示口径的成本单价 */
    fun displayCost(stock: StockData, records: List<TradeRecordData>): Double =
        costInfo(stock, records).unitCost

    /**
     * 摊薄口径的累计净投入（Σ买入 − Σ卖出）。
     * 手工编辑持仓自动生成的减仓记录价格为 0，按当时加权成本回填，避免净投入被少减。
     * 返回 null 表示记录不足以还原当前持仓，调用方回退加权口径。
     */
    private fun dilutedBasis(stock: StockData, records: List<TradeRecordData>): Double? {
        if (records.isEmpty()) return null
        var qty = 0.0
        var basis = 0.0
        var seen = false
        for (r in records.sortedBy { it.tradeAt }) {
            when (r.tradeType) {
                "BUY" -> {
                    qty += r.quantity
                    basis += r.price * r.quantity +
                        TradeFeeCalc.feeFor("BUY", r.price, r.quantity, r.symbol).total
                    seen = true
                }
                "SELL" -> {
                    val sold = minOf(r.quantity, qty)
                    if (sold <= 0.0) continue
                    val sellPrice = if (r.price > 0) r.price else basis / qty
                    basis -= sellPrice * sold -
                        TradeFeeCalc.feeFor("SELL", r.price, sold, r.symbol).total
                    qty -= sold
                    seen = true
                }
                "ADJUST" -> {
                    basis = r.price * qty
                    seen = true
                }
            }
        }
        if (!seen || kotlin.math.abs(qty - stock.quantity) > 1e-6) return null
        return basis
    }

    /** 持仓总盈亏：AVG=已实现+浮动；DILUTED=市值−净投入（两种口径结果一致，仅拆分不同） */
    fun totalPnl(
        stock: StockData,
        quote: StockQuote?,
        records: List<TradeRecordData>,
        mode: String = StockliteState.getInstance().costBasisMode
    ): Double {
        val price = quote?.price ?: 0.0
        if (price <= 0.0) return MarketTimeUtil.calcRealizedPnl(records)
        val info = costInfo(stock, records, mode)
        return totalPnlWith(stock, price, records, info)
    }

    private fun totalPnlWith(
        stock: StockData,
        price: Double,
        records: List<TradeRecordData>,
        info: CostInfo
    ): Double =
        if (info.diluted) price * stock.quantity - info.basis
        else MarketTimeUtil.calcRealizedPnl(records) + (price - info.unitCost) * stock.quantity

    /** 持仓收益率%；摊薄口径净投入 ≤ 0 时无意义，返回 0（渲染为 "--"） */
    fun pnlPercent(
        stock: StockData,
        quote: StockQuote?,
        records: List<TradeRecordData>,
        mode: String = StockliteState.getInstance().costBasisMode
    ): Double {
        val info = costInfo(stock, records, mode)
        if (info.basis <= 0.0) return 0.0
        val price = quote?.price ?: 0.0
        val pnl =
            if (price > 0) totalPnlWith(stock, price, records, info)
            else MarketTimeUtil.calcRealizedPnl(records)
        return pnl / info.basis * 100.0
    }

    fun summarize(
        stocks: List<StockData>,
        quotes: Map<String, StockQuote>,
        recordsOf: (String) -> List<TradeRecordData>
    ): Summary {
        val rows = stocks.map { s -> row(s, quotes[s.symbol], recordsOf(s.id)) }
        val missing = rows.filter { it.rate == null }.map { it.currency }.toSortedSet()
        return Summary(
            rows = rows,
            totalValueCny = rows.sumOf { it.marketValueCny ?: 0.0 },
            totalPnlCny = rows.sumOf { it.totalPnlCny ?: 0.0 },
            todayPnlCny = rows.sumOf { it.todayPnlCny ?: 0.0 },
            totalCostCny = rows.sumOf { it.costCny ?: 0.0 },
            missingCurrencies = missing
        )
    }

    /** 单行市值的 CNY 折算（列渲染用，汇率缺失返回 0，由渲染器显示为 "--"） */
    fun marketValueCny(stock: StockData, quote: StockQuote?): Double {
        val c = currencyOf(stock.symbol)
        val rate = FxRateService.rateOf(c) ?: return 0.0
        return (quote?.price ?: 0.0) * stock.quantity * rate
    }

    fun dayPnlCny(stock: StockData, quote: StockQuote?): Double {
        val price = quote?.price ?: 0.0
        val prev = quote?.prevClose ?: 0.0
        if (price <= 0 || prev <= 0) return 0.0
        val rate = FxRateService.rateOf(currencyOf(stock.symbol)) ?: return 0.0
        return (price - prev) * stock.quantity * rate
    }

    fun totalPnlCny(stock: StockData, quote: StockQuote?, records: List<TradeRecordData>): Double {
        val total = totalPnl(stock, quote, records)
        val rate = FxRateService.rateOf(currencyOf(stock.symbol)) ?: return 0.0
        return total * rate
    }
}
