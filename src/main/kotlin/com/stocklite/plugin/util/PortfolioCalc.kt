package com.stocklite.plugin.util

import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.service.FxRateService
import com.stocklite.plugin.state.StockData
import com.stocklite.plugin.state.StockQuote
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
        val marketValue: Double,
        val dayPnl: Double,
        val totalPnl: Double,
        val todayPnl: Double
    ) {
        val marketValueCny: Double? get() = rate?.let { marketValue * it }
        val dayPnlCny: Double? get() = rate?.let { dayPnl * it }
        val totalPnlCny: Double? get() = rate?.let { totalPnl * it }
        val todayPnlCny: Double? get() = rate?.let { todayPnl * it }
        val costCny: Double? get() = rate?.let { stock.costPrice * stock.quantity * it }
    }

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
        val unrealized = if (price > 0) (price - stock.costPrice) * stock.quantity else 0.0
        val totalPnl = MarketTimeUtil.calcRealizedPnl(records) + unrealized
        val todayPnl = MarketTimeUtil.calcTodayPnl(stock, quote, records)
        return Row(stock, quote, currency, rate, marketValue, dayPnl, totalPnl, todayPnl)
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
        val price = quote?.price ?: 0.0
        val unrealized = if (price > 0) (price - stock.costPrice) * stock.quantity else 0.0
        val total = MarketTimeUtil.calcRealizedPnl(records) + unrealized
        val rate = FxRateService.rateOf(currencyOf(stock.symbol)) ?: return 0.0
        return total * rate
    }
}
