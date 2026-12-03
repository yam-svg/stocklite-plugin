package com.stocklite.plugin.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

/** 分时图 B/S 标记：有时刻按时间定位，无时刻按价格反查。 */
class TradeMarkerUtilTest {

    private val day: LocalDate = LocalDate.of(2026, 12, 3)

    private fun at(time: LocalTime): Long = TradeTimeUtil.toEpochMs(day, time)

    private fun trade(type: String, price: Double, atMs: Long) =
        TradeMarkerUtil.TradeLite(atMs, type, price, 100.0)

    // 分时两点：10:00 @10.0，11:00 @11.0
    private val points = listOf(
        at(LocalTime.of(10, 0)) / 1000 to 10.0,
        at(LocalTime.of(11, 0)) / 1000 to 11.0,
    )

    @Test
    fun `time-aware trade hits first point at or after trade time`() {
        // 价格 9.0 若按价格反查会命中 10:00 点；按时间（10:30）应命中 11:00 点
        val markers = TradeMarkerUtil.matchIntraday(
            listOf(trade("BUY", 9.0, at(LocalTime.of(10, 30)))), points
        )
        assertEquals(1, markers.size)
        assertEquals(points[1].first, markers[0].time)
    }

    @Test
    fun `time-aware trade exactly at point time hits that point`() {
        val markers = TradeMarkerUtil.matchIntraday(
            listOf(trade("SELL", 10.0, at(LocalTime.of(10, 0)))), points
        )
        assertEquals(points[0].first, markers[0].time)
    }

    @Test
    fun `date-only trade falls back to price matching`() {
        val markers = TradeMarkerUtil.matchIntraday(
            listOf(trade("BUY", 10.0, at(LocalTime.MIDNIGHT))), points
        )
        assertEquals(1, markers.size)
        assertEquals(points[0].first, markers[0].time)
    }

    @Test
    fun `date-only trade on earlier day is ignored`() {
        val yesterday = TradeTimeUtil.toEpochMs(day.minusDays(1), LocalTime.MIDNIGHT)
        val markers = TradeMarkerUtil.matchIntraday(listOf(trade("BUY", 10.0, yesterday)), points)
        assertTrue(markers.isEmpty())
    }

    @Test
    fun `pre-open time of same day clamps to first point`() {
        val markers = TradeMarkerUtil.matchIntraday(
            listOf(trade("BUY", 0.0, at(LocalTime.of(9, 0)))), points
        )
        assertEquals(points[0].first, markers[0].time)
    }

    @Test
    fun `after-last-point time of same day clamps to last point`() {
        val markers = TradeMarkerUtil.matchIntraday(
            listOf(trade("BUY", 0.0, at(LocalTime.of(12, 0)))), points
        )
        assertEquals(points[1].first, markers[0].time)
    }

    @Test
    fun `time-aware trade outside rolling window is ignored`() {
        val twoDaysAgo = TradeTimeUtil.toEpochMs(day.minusDays(2), LocalTime.of(20, 0))
        val markers = TradeMarkerUtil.matchIntraday(listOf(trade("BUY", 0.0, twoDaysAgo)), points)
        assertTrue(markers.isEmpty())
    }

    @Test
    fun `rolling window matches previous-day trade by time`() {
        val points2 = listOf(
            TradeTimeUtil.toEpochMs(day.minusDays(1), LocalTime.of(14, 0)) / 1000 to 10.0,
            at(LocalTime.of(10, 0)) / 1000 to 11.0,
        )
        val tradeMs = TradeTimeUtil.toEpochMs(day.minusDays(1), LocalTime.of(20, 0))
        val markers = TradeMarkerUtil.matchIntraday(listOf(trade("BUY", 0.0, tradeMs)), points2)
        assertEquals(1, markers.size)
        assertEquals(points2[1].first, markers[0].time)
    }

    @Test
    fun `markers stay sorted by time then buy before sell`() {
        // 10:05 / 10:15 都落在同一根分时点（11:00）上，同 bar 内 BUY 应排在 SELL 前
        val trades = listOf(
            trade("SELL", 0.0, at(LocalTime.of(10, 15))),
            trade("BUY", 0.0, at(LocalTime.of(10, 5))),
        )
        val markers = TradeMarkerUtil.matchIntraday(trades, points)
        assertEquals(2, markers.size)
        assertEquals(points[1].first, markers[0].time)
        assertEquals("BUY", markers[0].type)
        assertEquals(points[1].first, markers[1].time)
        assertEquals("SELL", markers[1].type)
    }

    @Test
    fun `first touch time returns first point within tolerance`() {
        val dayPoints = listOf(
            at(LocalTime.of(9, 31)) / 1000 to 10.50,
            at(LocalTime.of(9, 35)) / 1000 to 10.00,
            at(LocalTime.of(10, 0)) / 1000 to 10.00,
        )
        assertEquals(
            dayPoints[1].first,
            TradeMarkerUtil.firstTouchTime(dayPoints, 10.005)
        )
    }

    @Test
    fun `first touch time uses at least one cent tolerance`() {
        // 0.1% 容差对小价格不足 1 分钱，需按 1 分钱兜底
        val dayPoints = listOf(at(LocalTime.of(9, 31)) / 1000 to 3.00)
        assertEquals(dayPoints[0].first, TradeMarkerUtil.firstTouchTime(dayPoints, 3.005))
    }

    @Test
    fun `first touch time returns null when price never touched`() {
        val dayPoints = listOf(at(LocalTime.of(9, 31)) / 1000 to 10.0)
        assertEquals(null, TradeMarkerUtil.firstTouchTime(dayPoints, 12.0))
    }

    @Test
    fun `first touch time returns null for invalid inputs`() {
        assertEquals(null, TradeMarkerUtil.firstTouchTime(emptyList(), 10.0))
        assertEquals(null, TradeMarkerUtil.firstTouchTime(points, 0.0))
    }

    private fun sec(time: LocalTime): Long = at(time) / 1000

    @Test
    fun `touch clusters merge nearby hits and split distant ones`() {
        val dayPoints = listOf(
            at(LocalTime.of(9, 31)) / 1000 to 10.00,
            at(LocalTime.of(9, 33)) / 1000 to 10.00,
            at(LocalTime.of(9, 36)) / 1000 to 10.01,
            at(LocalTime.of(10, 30)) / 1000 to 10.00,
            at(LocalTime.of(10, 32)) / 1000 to 10.00,
        )
        val clusters = TradeMarkerUtil.touchClusters(dayPoints, 10.005)
        // 第一段 9:31~9:36 中点 9:33:30 → 9:34；第二段 10:30~10:32 中点 10:31
        assertEquals(listOf(sec(LocalTime.of(9, 34)), sec(LocalTime.of(10, 31))), clusters)
    }

    @Test
    fun `touch clusters use ten-minute window boundary`() {
        val within = listOf(
            at(LocalTime.of(9, 30)) / 1000 to 10.0,
            at(LocalTime.of(9, 40)) / 1000 to 10.0,
        )
        assertEquals(listOf(sec(LocalTime.of(9, 35))), TradeMarkerUtil.touchClusters(within, 10.0))

        val beyond = listOf(
            at(LocalTime.of(9, 30)) / 1000 to 10.0,
            at(LocalTime.of(9, 41)) / 1000 to 10.0,
        )
        assertEquals(
            listOf(sec(LocalTime.of(9, 30)), sec(LocalTime.of(9, 41))),
            TradeMarkerUtil.touchClusters(beyond, 10.0)
        )
    }

    @Test
    fun `touch clusters empty when price never touched or inputs invalid`() {
        assertEquals(emptyList<Long>(), TradeMarkerUtil.touchClusters(points, 12.0))
        assertEquals(emptyList<Long>(), TradeMarkerUtil.touchClusters(emptyList(), 10.0))
        assertEquals(emptyList<Long>(), TradeMarkerUtil.touchClusters(points, 0.0))
    }
}
