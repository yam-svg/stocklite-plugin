package com.stocklite.plugin.util

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs

/**
 * 交易记录 → K 线买卖点标记（B/S）的纯匹配逻辑。
 * 不依赖任何 IDE/图表类，输入输出均为简单数据类型，便于独立单测。
 */
object TradeMarkerUtil {

    private val shZone: ZoneId = ZoneId.of("Asia/Shanghai")

    /** 输入：一笔交易的精简视图 */
    data class TradeLite(val tradeAt: Long, val type: String, val price: Double, val quantity: Double)

    /** 输出：聚合到某根 K 线上的同类交易标记 */
    data class Marker(
        val time: Long,            // 命中的 K 线 bar time（与 ChartPoint.time 对齐）
        val type: String,          // "BUY" | "SELL"
        val trades: List<TradeLite> // 同一根 K 线上的同类交易（可能多笔）
    )

    /**
     * 把交易按交易日对齐到 K 线 bar：
     * - 优先精确命中交易日对应的 bar；
     * - 非交易日（周末/节假日）顺延到其后最近一根 bar；
     * - 晚于最后一根 bar 的交易丢弃（图上无对应位置）。
     * 结果按 time 升序、同 bar 内先 BUY 后 SELL，满足 lightweight-charts setMarkers 的排序要求。
     */
    fun match(trades: List<TradeLite>, barTimes: List<Long>): List<Marker> {
        if (trades.isEmpty() || barTimes.isEmpty()) return emptyList()
        val bars = barTimes.distinct().sorted()
        val barDays = bars.map { Instant.ofEpochSecond(it).atZone(shZone).toLocalDate() }

        // 交易日 → bar 下标：精确命中 > 顺延到下一交易日 > 丢弃（超出数据右边界）
        fun dayOf(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(shZone).toLocalDate()
        val grouped = LinkedHashMap<Pair<Long, String>, MutableList<TradeLite>>()
        for (t in trades) {
            if (t.tradeAt <= 0L) continue
            if (t.type != "BUY" && t.type != "SELL") continue
            val day = dayOf(t.tradeAt)
            val idx = barDays.indexOfFirst { it == day }
                .takeIf { it >= 0 }
                ?: barDays.indexOfFirst { it.isAfter(day) }
                .takeIf { it >= 0 }
                ?: continue  // 交易日晚于全部 K 线，无处可标
            grouped.getOrPut(bars[idx] to t.type) { mutableListOf() }.add(t)
        }
        return grouped.entries
            .map { (k, v) -> Marker(k.first, k.second, v.sortedBy { it.tradeAt }) }
            .sortedWith(compareBy({ it.time }, { if (it.type == "BUY") 0 else 1 }))
    }

    /**
     * 日内（分时）图买卖点标记：
     * - 记录带成交时刻（tradeAt 非当天 0 点）时按时间定位：取第一个不早于成交时刻的分时点；
     *   时刻在窗口外时，同日交易夹到窗口首/尾点（如开盘前录入、行情延迟），跨日交易丢弃。
     * - 记录只精确到日时按成交价反查日内曲线：
     *   价格有效取第一个相差不超过 max(1 分钱, 0.1%) 的分时点（价格曲线首次触及处）；
     *   全天未触及（价填偏或数据缺口）则标在全天价格最接近该值的位置；
     *   价格未填（<=0）时标在开盘第一个点。
     * 输入 points 为分时点的 (time, price)，time 为秒级时间戳。
     */
    fun matchIntraday(trades: List<TradeLite>, points: List<Pair<Long, Double>>): List<Marker> {
        if (trades.isEmpty() || points.isEmpty()) return emptyList()
        val lastDay = Instant.ofEpochSecond(points.last().first).atZone(shZone).toLocalDate()
        val spanStartMs = points.first().first * 1000L
        val spanEndMs   = points.last().first * 1000L
        fun dayOf(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(shZone).toLocalDate()
        val grouped = LinkedHashMap<Pair<Long, String>, MutableList<TradeLite>>()
        for (t in trades) {
            if (t.tradeAt <= 0L) continue
            if (t.type != "BUY" && t.type != "SELL") continue
            val day = dayOf(t.tradeAt)
            val idx = if (TradeTimeUtil.hasTimeOfDay(t.tradeAt)) {
                when {
                    t.tradeAt in spanStartMs..spanEndMs ->
                        points.indexOfFirst { it.first * 1000L >= t.tradeAt }
                    t.tradeAt < spanStartMs ->
                        if (day == lastDay) 0 else continue
                    else ->
                        if (day == lastDay) points.lastIndex else continue
                }
            } else {
                if (day != lastDay) continue  // 只精确到日：只标当天交易，历史交易归 K 线周期展示
                if (t.price > 0) {
                    val tol = maxOf(0.01, t.price * 0.001)
                    val touch = points.indexOfFirst { (_, p) -> p > 0 && abs(p - t.price) <= tol }
                    if (touch >= 0) touch
                    else points.indices.minByOrNull { i -> abs(points[i].second - t.price) } ?: 0
                } else 0
            }
            grouped.getOrPut(points[idx].first to t.type) { mutableListOf() }.add(t)
        }
        return grouped.entries
            .map { (k, v) -> Marker(k.first, k.second, v.sortedBy { it.tradeAt }) }
            .sortedWith(compareBy({ it.time }, { if (it.type == "BUY") 0 else 1 }))
    }

    /**
     * 按成交价反查首个触及时刻（秒级时间戳）：
     * 取第一个与 [price] 相差不超过 max(1 分钱, 0.1%) 的分时点；
     * 全天未触及返回 null（不做最近点回退，价格定位需要真实匹配）。
     */
    fun firstTouchTime(points: List<Pair<Long, Double>>, price: Double): Long? {
        if (price <= 0 || points.isEmpty()) return null
        val tol = maxOf(0.01, price * 0.001)
        return points.firstOrNull { (_, p) -> p > 0 && abs(p - price) <= tol }?.first
    }

    /**
     * 按成交价聚合触及时刻：相差不超过 [windowSec] 的连续触及时刻视为同一段价格拉扯，
     * 每段取首末时刻中点（四舍五入到分钟）作为代表；全天未触及返回空列表。
     */
    fun touchClusters(points: List<Pair<Long, Double>>, price: Double, windowSec: Long = 600): List<Long> {
        if (price <= 0 || points.isEmpty()) return emptyList()
        val tol = maxOf(0.01, price * 0.001)
        val hits = points.filter { (_, p) -> p > 0 && abs(p - price) <= tol }
            .map { it.first }
            .sorted()
        if (hits.isEmpty()) return emptyList()
        val reps = ArrayList<Long>()
        var start = hits.first()
        var last = start
        for (t in hits.drop(1)) {
            if (t - last <= windowSec) {
                last = t
            } else {
                reps.add((start + last) / 2)
                start = t
                last = t
            }
        }
        reps.add((start + last) / 2)
        return reps.map { (it + 30) / 60 * 60 }
    }
}
