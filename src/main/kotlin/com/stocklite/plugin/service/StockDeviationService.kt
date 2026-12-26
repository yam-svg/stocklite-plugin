package com.stocklite.plugin.service

import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 个股区间偏离值：N 个交易日累计涨幅 − 同期基准指数涨幅，与短线题材页同口径。
 * 日K取自 ChartDataService（前复权收盘价），与短线题材共用 10 分钟缓存；
 * 基准指数按市场映射：沪市→上证指数、深市→深证成指、北交所→北证50、港股→恒生指数、美股→标普500。
 */
object StockDeviationService {

    data class Deviation(
        val dev5: Double? = null,
        val dev10: Double? = null,
        val dev20: Double? = null,
        val dev30: Double? = null
    ) {
        val hasValue: Boolean get() = dev5 != null || dev10 != null || dev20 != null || dev30 != null
    }

    private const val KLINE_TTL_MS = 10 * 60_000L
    private const val FAIL_RETRY_MS = 60_000L
    private const val KLINE_COUNT = 61
    private const val BENCH_SH = "sh000001"
    private const val BENCH_SZ = "sz399001"
    private const val BENCH_BJ = "bj899050"
    private const val BENCH_HK = "hkHSI"
    private const val BENCH_US = "^GSPC"

    private val shZone = ZoneId.of("Asia/Shanghai")

    private data class BarsCache(val at: Long, val bars: List<ChartDataService.ChartPoint>)
    private val barsCache = ConcurrentHashMap<String, BarsCache>()

    private data class DevCacheEntry(val at: Long, val value: Deviation, val hasFreshData: Boolean)
    private val devCache = ConcurrentHashMap<String, DevCacheEntry>()

    /** 最近一次计算出的偏离值（可能为上次成功值；未计算过返回 null），供渲染线程直接读取 */
    fun cached(symbol: String): Deviation? = devCache[symbol]?.value

    /**
     * 刷新并返回给定标的的偏离值（阻塞，仅限后台线程调用）。
     * 成功结果缓存 10 分钟；失败 60 秒后重试，期间保留上次成功值。
     */
    fun getDeviations(symbols: List<String>): Map<String, Deviation> {
        if (symbols.isEmpty()) return emptyMap()
        val now = System.currentTimeMillis()
        val result = mutableMapOf<String, Deviation>()
        val pending = mutableListOf<String>()
        for (s in symbols.distinct()) {
            val e = devCache[s]
            val ttl = if (e != null && e.hasFreshData) KLINE_TTL_MS else FAIL_RETRY_MS
            if (e != null && now - e.at < ttl) result[s] = e.value else pending += s
        }
        if (pending.isEmpty()) return result

        val benchmarks = pending.mapNotNull { benchmarkOf(it) }
            .flatMap { b -> if (b == BENCH_BJ) listOf(b, BENCH_SZ) else listOf(b) }
            .distinct()
        val needFetch = (pending + benchmarks).distinct().filter { isBarsStale(it, now) }
        if (needFetch.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(minOf(6, needFetch.size))
            try {
                val tasks = needFetch.map { sym -> pool.submit(Callable { dailyBars(sym) }) }
                tasks.forEach { runCatching { it.get() } }
            } finally {
                pool.shutdownNow()
            }
        }

        val doneAt = System.currentTimeMillis()
        for (s in pending) {
            val computed = computeDeviation(s, doneAt)
            val prev = devCache[s]?.value
            val value = if (computed.hasValue) computed else prev ?: computed
            devCache[s] = DevCacheEntry(doneAt, value, computed.hasValue)
            result[s] = value
        }
        return result
    }

    /** 共享日K缓存（10 分钟），短线题材页与偏离值共用，避免重复拉取 */
    internal fun dailyBars(symbol: String): List<ChartDataService.ChartPoint> {
        val cached = barsCache[symbol]
        val now = System.currentTimeMillis()
        if (cached != null && now - cached.at < KLINE_TTL_MS) return cached.bars
        val bars = runCatching { ChartDataService.getHistoryKLine(symbol, "daily", KLINE_COUNT) }
            .getOrDefault(emptyList())
        if (bars.isNotEmpty()) barsCache[symbol] = BarsCache(now, bars)
        return bars
    }

    /** 截至最后一个交易日的 N 日累计涨幅（%） */
    internal fun gain(bars: List<ChartDataService.ChartPoint>, n: Int): Double? =
        gainAt(bars, bars.size - 1, n)

    internal fun devOf(gain: Double?, indexGain: Double?): Double? =
        if (gain != null && indexGain != null) gain - indexGain else null

    private fun gainAt(bars: List<ChartDataService.ChartPoint>, end: Int, n: Int): Double? {
        if (end < n || end >= bars.size) return null
        val last = bars[end].value
        val base = bars[end - n].value
        if (!last.isFinite() || !base.isFinite() || last <= 0 || base <= 0) return null
        return (last / base - 1) * 100
    }

    private fun isBarsStale(symbol: String, now: Long): Boolean {
        val c = barsCache[symbol] ?: return true
        return now - c.at >= KLINE_TTL_MS
    }

    /** 基准指数：A 股按市场对应宽基指数，港股对恒指，美股对标普500；非股票返回 null */
    private fun benchmarkOf(symbol: String): String? {
        val s = symbol.trim()
        return when {
            s.startsWith("sh") -> BENCH_SH
            s.startsWith("sz") -> BENCH_SZ
            s.startsWith("bj") -> BENCH_BJ
            s.startsWith("hk") -> BENCH_HK
            s.equals(MarketDataService.THS_SENTIMENT_SYMBOL, ignoreCase = true) -> null
            ChartDataService.isStockSymbol(s) -> BENCH_US
            else -> null
        }
    }

    private fun computeDeviation(symbol: String, now: Long): Deviation {
        val benchmark = benchmarkOf(symbol) ?: return Deviation()
        // 本轮刷新失败时缓存里可能残留过期日K：只采用本轮成功取到的数据，失败则保留上次结果并短周期重试
        val bars = barsCache[symbol]?.takeIf { now - it.at < KLINE_TTL_MS }?.bars.orEmpty()
        val idxBars = (barsCache[benchmark]?.takeIf { now - it.at < KLINE_TTL_MS }
            ?: if (benchmark == BENCH_BJ) barsCache[BENCH_SZ]?.takeIf { now - it.at < KLINE_TTL_MS } else null)
            ?.bars.orEmpty()
        if (bars.isEmpty() || idxBars.isEmpty()) return Deviation()

        var stockEnd = bars.size - 1
        var idxEnd = idxBars.indexOfLast { dayOf(it.time) == dayOf(bars[stockEnd].time) }
        if (idxEnd < 0) {
            // 两端最新交易日不一致（如一方当日 bar 尚未入库）：按最新共同交易日对齐
            val idxLastDay = dayOf(idxBars.last().time)
            stockEnd = bars.indexOfLast { dayOf(it.time) == idxLastDay }
            if (stockEnd < 0) return Deviation()
            idxEnd = idxBars.size - 1
        }
        return Deviation(
            dev5 = alignedDev(bars, stockEnd, idxBars, idxEnd, 5),
            dev10 = alignedDev(bars, stockEnd, idxBars, idxEnd, 10),
            dev20 = alignedDev(bars, stockEnd, idxBars, idxEnd, 20),
            dev30 = alignedDev(bars, stockEnd, idxBars, idxEnd, 30)
        )
    }

    private fun alignedDev(
        bars: List<ChartDataService.ChartPoint>, stockEnd: Int,
        idxBars: List<ChartDataService.ChartPoint>, idxEnd: Int, n: Int
    ): Double? {
        val stockGain = gainAt(bars, stockEnd, n) ?: return null
        val indexGain = gainAt(idxBars, idxEnd, n) ?: return null
        return devOf(stockGain, indexGain)
    }

    /** 统一按上海时区取交易日，兼容各数据源的时间戳口径 */
    private fun dayOf(epochSec: Long): Long =
        Instant.ofEpochSecond(epochSec).atZone(shZone).toLocalDate().toEpochDay()
}
