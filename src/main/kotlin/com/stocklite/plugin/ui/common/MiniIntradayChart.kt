package com.stocklite.plugin.ui.common

import com.intellij.ui.JBColor
import com.stocklite.plugin.service.ChartDataService.ChartPoint
import com.stocklite.plugin.service.IntradayLiveSeries
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.L10n
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Path2D
import java.time.Instant
import java.time.ZoneId
import javax.swing.JComponent
import javax.swing.UIManager
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 行内分时图（Java2D，无 JCEF）：昨收对称轴、现价线、均价线、分钟量柱与十字光标。
 * 横轴按 240 个交易分钟压缩午休；数据为空时显示占位文案。
 * 零轴线（昨收 0% 基准）与详情大图同规则：仅在昨收有效且设置开启时以虚线突出显示；
 * 无昨收时退化为纯价格坐标且不显示 ±% 刻度，集合竞价轴沿用同一判定。
 */
class MiniIntradayChart : JComponent() {

    private var points: List<ChartPoint> = emptyList()
    private var prevClose = 0.0
    private var emptyText: String? = null
    private var hoverPoint: ChartPoint? = null
    /** 竞价轴 9:15–9:25 的起止秒；为 0 时按 240 交易分钟绘制常规分时 */
    private var auctionStartSec = 0L
    private var auctionEndSec = 0L

    private val grid      = JBColor(Color(0xE4E7EC), Color(0x3A3D41))
    private val axisText  = JBColor(Color(0x7A828E), Color(0x9AA0A6))
    private val priceLine = JBColor(Color(0x2F6FDD), Color(0x74A8FF))
    private val avgLine   = JBColor(Color(0xE0A030), Color(0xE8B84A))
    private val crossLine = JBColor(Color(0x9AA0A6), Color(0x8A9099))
    /** 零轴线（昨收 0% 基准）：与详情大图 createPriceLine(0) 的 #666688 同色系，明显区别于浅灰网格 */
    private val zeroLine = JBColor(Color(0x666688), Color(0x9AA2C8))

    init {
        isOpaque = false
        preferredSize = Dimension(330, 168)
        minimumSize = Dimension(220, 140)
        val mouse = object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) = updateHover(e.x)
            override fun mouseExited(e: MouseEvent) { hoverPoint = null; repaint() }
        }
        addMouseMotionListener(mouse)
        addMouseListener(mouse)
    }

    /**
     * @param auctionStartSec/auctionEndSec 非 0 时切换为集合竞价固定轴：
     *        9:15–9:25 内的点按时间等比例映射到 0..240 虚拟分钟，复用现有价格/量柱绘制。
     */
    fun setSeries(pts: List<ChartPoint>, prevCloseValue: Double, placeholder: String?,
                  auctionStartSec: Long = 0L, auctionEndSec: Long = 0L) {
        points = pts
        prevClose = prevCloseValue
        emptyText = placeholder
        this.auctionStartSec = auctionStartSec
        this.auctionEndSec = auctionEndSec
        if (pts.isEmpty()) hoverPoint = null
        repaint()
    }

    private fun isAuctionAxis() = auctionStartSec > 0 && auctionEndSec > auctionStartSec

    /** 是否有有效昨收基准：决定坐标系是否以昨收为 0%（与详情大图 baseline 模式一致） */
    private fun hasBaseline() = prevClose > 0

    /** 零轴线是否展示：昨收有效且设置中「日内走势图显示零轴线」开启；竞价轴沿用同一判定 */
    private fun zeroLineVisible() = hasBaseline() && StockliteState.getInstance().enableChartZeroLine

    /** 时间 → 横轴 0..240；竞价轴按 9:15–9:25 线性映射，常规轴按交易分钟压缩午休 */
    private fun axisMinute(epochSec: Long): Int =
        if (isAuctionAxis())
            ((epochSec - auctionStartSec).toDouble() / (auctionEndSec - auctionStartSec) *
                IntradayLiveSeries.CLOSE_MINUTE).roundToInt().coerceIn(0, IntradayLiveSeries.CLOSE_MINUTE)
        else IntradayLiveSeries.tradeMinute(epochSec)

    private fun updateHover(x: Int) {
        if (points.isEmpty()) return
        val padL = if (width < 300) NARROW_PAD_LEFT else PAD_LEFT
        val padR = if (width < 300) NARROW_PAD_RIGHT else PAD_RIGHT
        val plotL = padL
        val plotW = (width - padL - padR).coerceAtLeast(1)
        val minute = ((x - plotL).toDouble() / plotW * IntradayLiveSeries.CLOSE_MINUTE)
            .roundToInt().coerceIn(0, IntradayLiveSeries.CLOSE_MINUTE)
        val target = points.minByOrNull { abs(axisMinute(it.time) - minute) }
        if (target !== hoverPoint) {
            hoverPoint = target
            repaint()
        }
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val w = width
            val h = height
            // 窄图收窄左右刻度带，矮图压缩量柱与时间轴，保证曲线区不被挤没
            val padL = if (w < 300) NARROW_PAD_LEFT else PAD_LEFT
            val padR = if (w < 300) NARROW_PAD_RIGHT else PAD_RIGHT
            val plotL = padL
            val plotW = (w - padL - padR).coerceAtLeast(1)
            val plotT = 6
            val timeH = if (h < 120) 12 else 14
            val volH = (h * 0.2).toInt().coerceIn(14, 34)
            val priceH = (h - plotT - timeH - volH - 8).coerceAtLeast(20)
            val priceBottom = plotT + priceH
            val volTop = priceBottom + 8

            val base = axisFont(g2)
            g2.font = base

            if (points.isEmpty()) {
                g2.color = axisText
                val msg = emptyText ?: "加载中…"
                val fm = g2.fontMetrics
                g2.drawString(msg, (w - fm.stringWidth(msg)) / 2, h / 2)
                return
            }

            // ── 价格区间：有昨收基准时以其为轴心对称（零轴居中）；无基准时纯价格自适应 ──
            var hi = Double.NEGATIVE_INFINITY
            var lo = Double.POSITIVE_INFINITY
            for (p in points) {
                if (p.value.isFinite() && p.value > 0) { hi = maxOf(hi, p.value); lo = minOf(lo, p.value) }
                if (p.avg.isFinite() && p.avg > 0) { hi = maxOf(hi, p.avg); lo = minOf(lo, p.avg) }
            }
            if (!hi.isFinite() || !lo.isFinite() || hi <= 0) {
                g2.color = axisText
                g2.drawString("暂无分时数据", PAD_LEFT, h / 2)
                return
            }
            val baseline = hasBaseline()
            val center = if (baseline) prevClose else (hi + lo) / 2
            val half = if (baseline)
                maxOf(abs(hi - center), abs(center - lo), center * 0.002, 1e-4)
            else
                // 无昨收：按实际价格区间上下各留 15% 余量，避免曲线贴边
                maxOf((hi - lo) / 2 * 1.15, center * 0.002, 1e-4)
            val priceTopVal = center + half
            val priceBottomVal = center - half
            fun y(price: Double) =
                (plotT + (priceTopVal - price) / (2 * half) * priceH).toFloat()
            fun x(minute: Int) = (plotL + plotW.toDouble() * minute / IntradayLiveSeries.CLOSE_MINUTE).toFloat()

            /** 零轴线：深色虚线，画在面积填充之后、现价线之前，既不被半透明面积淹没也不遮挡曲线 */
            fun strokeZeroLine() {
                g2.color = zeroLine
                g2.stroke = BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                    10f, floatArrayOf(5f, 4f), 0f)
                val zy = y(center).toInt()
                g2.drawLine(plotL, zy, plotL + plotW, zy)
                g2.stroke = BasicStroke(1f)
            }

            // ── 网格与刻度 ──
            g2.stroke = BasicStroke(1f)
            val levels = if (priceH < 60)
                listOf(priceTopVal, center, priceBottomVal)
            else
                listOf(priceTopVal, center + half / 2, center, center - half / 2, priceBottomVal)
            // 零轴线：仅昨收有效且设置开启时单独绘制；普通网格一律浅灰实线
            val showZeroLine = zeroLineVisible()
            for (v in levels) {
                val yy = y(v)
                g2.color = grid
                g2.stroke = BasicStroke(1f)
                g2.drawLine(plotL, yy.toInt(), plotL + plotW, yy.toInt())
                g2.stroke = BasicStroke(1f)
                g2.color = axisText
                g2.drawString(fmtPrice(v), 1, yy.toInt() + 4)
                // ±% 刻度只在有昨收基准时有意义（坐标以昨收为 0%）；无基准时右侧留空
                if (baseline) {
                    val pct = (v - center) / center * 100
                    val pctStr = String.format(java.util.Locale.ROOT, "%+.2f%%", pct)
                    val tw = g2.fontMetrics.stringWidth(pctStr)
                    g2.drawString(pctStr, w - tw - 1, yy.toInt() + 4)
                }
            }
            for (m in if (isAuctionAxis()) listOf(120) else listOf(60, 120, 180)) {
                g2.color = grid
                g2.drawLine(x(m).toInt(), plotT, x(m).toInt(), priceBottom + volH + 4)
            }
            g2.color = axisText
            val labels = when {
                isAuctionAxis() -> AUCTION_TIME_LABELS
                plotW < 240 -> TIME_LABELS.filter { it.first == 0 || it.first == 120 || it.first == 240 }
                else -> TIME_LABELS
            }
            if (isAuctionAxis()) drawAuctionBadge(g2, plotL, plotT)
            for ((m, label, align) in labels) {
                val tw = g2.fontMetrics.stringWidth(label)
                val xx = when (align) {
                    0 -> x(m).toInt()
                    1 -> x(m).toInt() - tw
                    else -> x(m).toInt() - tw / 2
                }
                g2.drawString(label, xx, h - 3)
            }

            // ── 量柱 ──
            val maxVol = points.maxOfOrNull { p -> if (p.hasVolume) p.volume else 0.0 } ?: 0.0
            if (maxVol > 0) {
                val barW = (plotW / 240.0 * 0.72).coerceAtLeast(1.0)
                for (p in points) {
                    if (!p.hasVolume) continue
                    val bh = (p.volume / maxVol * volH).coerceAtLeast(0.5)
                    val up = !p.open.isFinite() || p.value >= p.open
                    g2.color = withAlpha(if (up) upColor() else downColor(), 150)
                    val xx = x(axisMinute(p.time)).toDouble()
                    g2.fillRect((xx - barW / 2).roundToInt(), (volTop + volH - bh).roundToInt(),
                        barW.roundToInt().coerceAtLeast(1), bh.roundToInt().coerceAtLeast(1))
                }
            }

            // ── 均价线（先画，避免压住现价线）──
            g2.stroke = BasicStroke(1f)
            g2.color = avgLine
            drawPolyline(g2, points.filter { it.hasAvg }.map { x(axisMinute(it.time)) to y(it.avg) })

            // ── 现价线 + 面积 ──
            val valid = points.filter { it.value.isFinite() && it.value > 0 }
            if (valid.isNotEmpty()) {
                // 竞价定格后可能只有一帧数据：从轴起点补一条水平线，避免图上只剩孤点
                val drawPts = if (isAuctionAxis() && valid.size == 1)
                    listOf(valid.first().copy(time = auctionStartSec), valid.first())
                else valid
                val line = Path2D.Float()
                drawPts.forEachIndexed { idx, p ->
                    val px = x(axisMinute(p.time))
                    val py = y(p.value)
                    if (idx == 0) line.moveTo(px, py) else line.lineTo(px, py)
                }
                val area = Path2D.Float(line)
                area.lineTo(x(axisMinute(drawPts.last().time)), (plotT + priceH).toFloat())
                area.lineTo(x(axisMinute(drawPts.first().time)), (plotT + priceH).toFloat())
                area.closePath()
                g2.color = withAlpha(priceLine, 28)
                g2.fill(area)
                // 零轴线压在面积之上、现价线之下，保证可见又不遮挡曲线
                if (showZeroLine) strokeZeroLine()
                g2.color = priceLine
                g2.stroke = BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.draw(line)
                g2.stroke = BasicStroke(1f)

                // 最新价标记：涨跌色以昨收为基准；无昨收时退化为首点，避免拿价格中点当基准
                val last = valid.last()
                val lx = x(axisMinute(last.time))
                val ly = y(last.value)
                val colorRef = if (baseline) prevClose else (valid.firstOrNull()?.value ?: center)
                g2.color = if (last.value >= colorRef) upColor() else downColor()
                g2.fillOval(lx.toInt() - 2, ly.toInt() - 2, 4, 4)
            }

            // ── 十字光标 ──
            val hp = hoverPoint
            if (hp != null) {
                val hx = x(axisMinute(hp.time))
                val hy = y(hp.value)
                g2.color = crossLine
                g2.stroke = BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER,
                    10f, floatArrayOf(2f, 3f), 0f)
                g2.drawLine(hx.toInt(), plotT, hx.toInt(), priceBottom + volH + 4)
                g2.stroke = BasicStroke(1f)
                g2.fillOval(hx.toInt() - 3, hy.toInt() - 3, 6, 6)
                drawHoverBox(g2, hp, w, plotT)
            }
        } finally {
            g2.dispose()
        }
    }

    private fun drawHoverBox(g2: Graphics2D, p: ChartPoint, w: Int, top: Int) {
        val minute = axisMinute(p.time)
        val clock = axisLabel(minute)
        // 无昨收基准时不显示涨跌幅：此时价格中点并非 0%，显示会误导
        val pctTxt = if (hasBaseline())
            "  ${String.format(java.util.Locale.ROOT, "%+.2f%%", (p.value - prevClose) / prevClose * 100)}"
        else ""
        val vol = if (p.hasVolume) "%.0f手".format(java.util.Locale.ROOT, p.volume / 100) else "--"
        val avg = if (p.hasAvg) fmtPrice(p.avg) else "--"
        val text = "$clock  ${fmtPrice(p.value)}$pctTxt  均$avg  量$vol"
        val fm = g2.fontMetrics
        val tw = fm.stringWidth(text) + 10
        val th = fm.height + 6
        val bx = (w - tw).coerceAtLeast(2)
        g2.color = JBColor(Color(0xFFFFFF), Color(0x2B2D30))
        g2.fillRoundRect(bx, top, tw, th, 4, 4)
        g2.color = grid
        g2.drawRoundRect(bx, top, tw, th, 4, 4)
        g2.color = axisText
        g2.drawString(text, bx + 5, top + fm.ascent + 3)
    }

    private fun drawPolyline(g2: Graphics2D, pts: List<Pair<Float, Float>>) {
        if (pts.size < 2) return
        val path = Path2D.Float()
        pts.forEachIndexed { idx, (px, py) ->
            if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        g2.draw(path)
    }

    private fun axisFont(g2: Graphics2D): Font {
        val base = UIManager.getFont("Label.font") ?: g2.font ?: Font(Font.SANS_SERIF, Font.PLAIN, 10)
        return base.deriveFont(10f)
    }

    // null 表示隐秘模式/素色设置：量柱与末点抹平为中性色，不回退红绿
    private fun upColor(): Color =
        QuoteRenderer.positiveColor(StockliteState.getInstance().colorScheme) ?: QuoteRenderer.FLAT
    private fun downColor(): Color =
        QuoteRenderer.negativeColor(StockliteState.getInstance().colorScheme) ?: QuoteRenderer.FLAT

    private fun withAlpha(c: Color, alpha: Int) = Color(c.red, c.green, c.blue, alpha)

    private fun fmtPrice(v: Double): String =
        if (v >= 1000) String.format(java.util.Locale.ROOT, "%.2f", v)
        else String.format(java.util.Locale.ROOT, "%.3f", v)

    /** 十字光标时间：竞价轴显示 9:15–9:25 实际时分秒，常规轴显示交易分钟对应时钟 */
    private fun axisLabel(minute: Int): String {
        if (isAuctionAxis()) {
            val sec = auctionStartSec +
                (minute.toDouble() / IntradayLiveSeries.CLOSE_MINUTE * (auctionEndSec - auctionStartSec)).toLong()
            val t = Instant.ofEpochSecond(sec).atZone(CN_ZONE).toLocalTime()
            return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", t.hour, t.minute, t.second)
        }
        return minuteLabel(minute)
    }

    private fun minuteLabel(minute: Int): String {
        val total = if (minute <= 120) 9 * 60 + 30 + minute else 13 * 60 + (minute - 120)
        return String.format(java.util.Locale.ROOT, "%02d:%02d", total / 60, total % 60)
    }

    /** 竞价图左上角阶段标注，避免与普通分时图混淆 */
    private fun drawAuctionBadge(g2: Graphics2D, x: Int, y: Int) {
        val t = Instant.ofEpochSecond(points.lastOrNull()?.time ?: return).atZone(CN_ZONE).toLocalTime()
        val m = t.hour * 60 + t.minute
        val phase = when {
            m >= 9 * 60 + 25 -> L10n.auctionFrozen
            m >= 9 * 60 + 20 -> L10n.auctionNoCancel
            else -> L10n.auctionCanCancel
        }
        val text = "${L10n.auctionTitle} $phase"
        val fm = g2.fontMetrics
        val tw = fm.stringWidth(text) + 10
        val th = fm.height + 4
        g2.color = withAlpha(UIManager.getColor("Table.background") ?: Color.WHITE, 230)
        g2.fillRoundRect(x + 2, y + 2, tw, th, 4, 4)
        g2.color = axisText
        g2.drawString(text, x + 7, y + 2 + fm.ascent + 1)
    }

    private companion object {
        private val CN_ZONE = ZoneId.of("Asia/Shanghai")
        const val PAD_LEFT = 46
        const val PAD_RIGHT = 48
        const val NARROW_PAD_LEFT = 38
        const val NARROW_PAD_RIGHT = 40
        // (交易分钟, 文本, 0=左对齐 1=右对齐 2=居中)
        val TIME_LABELS = listOf(
            Triple(0, "09:30", 0),
            Triple(60, "10:30", 2),
            Triple(120, "11:30/13:00", 2),
            Triple(180, "14:00", 2),
            Triple(240, "15:00", 1)
        )
        val AUCTION_TIME_LABELS = listOf(
            Triple(0, "09:15", 0),
            Triple(120, "09:20", 2),
            Triple(240, "09:25", 1)
        )
    }
}
