package com.stocklite.plugin.service

import com.stocklite.plugin.service.ChartDataService.ChartPoint
import java.time.Instant
import java.time.ZoneId

/**
 * 分时基准 + 实时快照 → 当日分时序列。
 *
 * 基准为新浪 1 分钟 K（last bar 可能仍在形成）；实时 bar 由累计成交量/额差值算出，
 * 因此基准与快照之间不会重复计入同一分钟的量。横轴按 240 个交易分钟压缩午休：
 * 9:30→0、11:30→120、13:00→120、15:00→240，盘后时间一律钳到 240。
 */
object IntradayLiveSeries {

    private val CN_ZONE = ZoneId.of("Asia/Shanghai")
    const val CLOSE_MINUTE = 240

    /** 交易分钟（0..240），自 9:30 起算，午休不占宽度 */
    fun tradeMinute(epochSec: Long): Int {
        val t = Instant.ofEpochMilli(epochSec * 1000).atZone(CN_ZONE).toLocalTime()
        val m = t.hour * 60 + t.minute
        return when {
            m <= 9 * 60 + 30 -> 0
            m <= 11 * 60 + 30 -> (m - (9 * 60 + 30)).coerceAtMost(120)
            m <= 13 * 60 -> 120
            m <= 15 * 60 -> 120 + (m - 13 * 60)
            else -> CLOSE_MINUTE
        }
    }

    fun dayKey(epochSec: Long): String =
        Instant.ofEpochMilli(epochSec * 1000).atZone(CN_ZONE).toLocalDate().toString()

    /**
     * 合并实时快照。base 须为同一交易日的 1 分钟序列（getStockIntraday 的返回）。
     * quoteTimeMs <= 0 时按当前时间处理。
     */
    fun merge(
        base: List<ChartPoint>,
        price: Double,
        prevClose: Double,
        cumVolumeShares: Long?,
        cumAmountYuan: Double?,
        quoteTimeMs: Long
    ): List<ChartPoint> {
        if (price <= 0) return base
        val qSec = if (quoteTimeMs > 0) quoteTimeMs / 1000 else System.currentTimeMillis() / 1000
        val liveMin = tradeMinute(qSec).coerceIn(0, CLOSE_MINUTE)

        val before = base.filter { tradeMinute(it.time) < liveMin }
        var cumVol = 0.0
        var cumAmt = 0.0
        for (p in before) {
            if (!p.volume.isFinite() || p.volume <= 0) continue
            val nextVol = cumVol + p.volume
            cumAmt = if (p.avg.isFinite() && p.avg > 0) p.avg * nextVol else cumAmt + p.value * p.volume
            cumVol = nextVol
        }

        val sameBar = base.firstOrNull { tradeMinute(it.time) == liveMin }
        // 基准已含更晚的分钟（基准刷新晚于快照）：快照没新信息，直接展示基准，避免重复计量
        if (base.any { tradeMinute(it.time) > liveMin }) return base
        val lastBefore = before.lastOrNull()
        val open = sameBar?.open?.takeIf { it.isFinite() && it > 0 } ?: lastBefore?.value ?: price
        var high = maxOf(open, price, sameBar?.high?.takeIf { it.isFinite() } ?: price)
        var low  = minOf(open, price, sameBar?.low?.takeIf { it.isFinite() } ?: price)
        if (sameBar != null && sameBar.value > 0) {
            high = maxOf(high, sameBar.value)
            low  = minOf(low, sameBar.value)
        }

        val vol = when {
            cumVolumeShares != null && cumVolumeShares > 0 ->
                (cumVolumeShares - cumVol).takeIf { it > 0 } ?: Double.NaN
            sameBar != null -> sameBar.volume
            else -> Double.NaN
        }
        val avg = if (cumAmountYuan != null && cumVolumeShares != null &&
                      cumAmountYuan > 0 && cumVolumeShares > 0)
            cumAmountYuan / cumVolumeShares
        else sameBar?.avg ?: Double.NaN

        val live = ChartPoint(qSec, price, open, high, low, vol, avg, prevClose)
        return before + live
    }
}
