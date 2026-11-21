package com.stocklite.plugin.ui.common

import com.stocklite.plugin.state.StockFundFlowTrend
import com.stocklite.plugin.util.L10n
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.UIManager
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * 资金分时双轴图：左轴为累计主力净流入（亿），右轴为股价涨跌幅（%）。
 * 纯 Java2D 绘制，不依赖 JCEF / CDN；颜色跟随 IDE 主题，曲线沿用行情软件常用橙/蓝。
 * x 轴为压缩后的交易分钟（0 = 09:30，120 = 11:30/13:00，240 = 15:00）。
 */
class FundFlowTrendChart : JComponent() {

    companion object {
        private val NET_COLOR = Color(227, 154, 68)
        private val PRICE_COLOR = Color(76, 125, 238)
        private const val MAX_MINUTE = 240
        /** 轴标签画在绘图区内侧，绘图区左右顶格，与上方内容同宽 */
        private const val LABEL_INSET = 4.0
        private const val PLOT_TOP = 26.0
        private const val PLOT_BOTTOM = 18.0
    }

    private var date = ""
    private var points: List<StockFundFlowTrend.Point> = emptyList()
    private var hoverX: Int? = null

    init {
        isOpaque = false
        preferredSize = Dimension(560, 190)
        minimumSize = Dimension(320, 140)
        cursor = Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR)
        val mouse = object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent?) {
                hoverX = e?.x
                repaint()
            }

            override fun mouseDragged(e: MouseEvent?) {
                hoverX = e?.x
                repaint()
            }

            override fun mouseExited(e: MouseEvent?) {
                if (hoverX != null) {
                    hoverX = null
                    repaint()
                }
            }
        }
        addMouseMotionListener(mouse)
        addMouseListener(mouse)
    }

    fun setData(trend: StockFundFlowTrend) {
        date = trend.date
        points = trend.points
        hoverX = null
        repaint()
    }

    fun clear() {
        date = ""
        points = emptyList()
        hoverX = null
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        if (points.size < 2) return
        val left = 0.0
        val right = (width - 1).toDouble()
        val top = PLOT_TOP
        val bottom = height - PLOT_BOTTOM
        if (right - left < 40 || bottom - top < 40) return

        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)

            val textColor = UIManager.getColor("Label.foreground") ?: Color.BLACK
            val dimColor = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
            val panelBg = UIManager.getColor("Panel.background") ?: Color.WHITE
            val gridColor = UIManager.getColor("Separator.foreground") ?: Color.GRAY

            val hasPct = points.any { it.pct.isFinite() }
            val netValues = points.map { it.mainNet / 1e8 }
            var rawMin = min(0.0, netValues.min())
            var rawMax = max(0.0, netValues.max())
            if (rawMax - rawMin < 0.02) {
                rawMax += 0.01
                rawMin -= 0.01
            }
            val step = niceStep((rawMax - rawMin) / 4.0)
            val netMin = floor(rawMin / step) * step
            val netMax = ceil(rawMax / step) * step
            val netTicks = ((netMax - netMin) / step).roundToInt().coerceIn(2, 8)

            val pctMax = if (hasPct) {
                points.mapNotNull { p -> p.pct.takeIf { it.isFinite() }?.let { abs(it) } }
                    .maxOrNull()?.takeIf { it > 0.0 } ?: 0.5
            } else 0.0

            val xOf: (Int) -> Double = { minute ->
                left + (right - left) * minute.coerceIn(0, MAX_MINUTE) / MAX_MINUTE
            }
            val netY: (Double) -> Double = { v ->
                bottom - (v - netMin) / (netMax - netMin) * (bottom - top)
            }
            val pctY: (Double) -> Double = { v ->
                bottom - (v + pctMax) / (2.0 * pctMax) * (bottom - top)
            }

            // ── 网格（含 0 轴与午休分隔）──
            g2.stroke = BasicStroke(
                1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f,
                floatArrayOf(4f, 4f), 0f
            )
            for (i in 0..netTicks) {
                val v = netMin + step * i
                g2.color = if (abs(v) < step / 1000.0) withAlpha(gridColor, 150)
                            else withAlpha(gridColor, 90)
                val y = netY(v)
                g2.draw(Line2D.Double(left, y, right, y))
            }
            val lunchX = xOf(120)
            g2.color = withAlpha(gridColor, 90)
            g2.draw(Line2D.Double(lunchX, top, lunchX, bottom))

            // ── 累计主力净流入面积 + 曲线 ──
            val area = Path2D.Double()
            area.moveTo(xOf(points.first().minute), bottom)
            val netPath = Path2D.Double()
            for ((i, p) in points.withIndex()) {
                val x = xOf(p.minute)
                val y = netY(p.mainNet / 1e8)
                if (i == 0) netPath.moveTo(x, y) else netPath.lineTo(x, y)
                area.lineTo(x, y)
            }
            area.lineTo(xOf(points.last().minute), bottom)
            area.closePath()
            g2.color = Color(NET_COLOR.red, NET_COLOR.green, NET_COLOR.blue, 44)
            g2.fill(area)
            g2.stroke = BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2.color = NET_COLOR
            g2.draw(netPath)

            if (hasPct) {
                val pricePath = Path2D.Double()
                var started = false
                for (p in points) {
                    if (!p.pct.isFinite()) continue
                    val x = xOf(p.minute)
                    val y = pctY(p.pct)
                    if (!started) {
                        pricePath.moveTo(x, y)
                        started = true
                    } else pricePath.lineTo(x, y)
                }
                if (started) {
                    g2.stroke = BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                    g2.color = PRICE_COLOR
                    g2.draw(pricePath)
                }
            }

            // ── 轴刻度文字：画在绘图区内侧，左右顶格，与上方内容同宽 ──
            g2.font = baseFont().deriveFont(Font.PLAIN, 11f)
            val fm = g2.fontMetrics
            for (i in 0..netTicks) {
                val v = netMin + step * i
                val label = if (abs(v) < step / 1000.0) 0.0 else v
                drawAxisText(g2, "%.2f亿".format(label), left + LABEL_INSET,
                    netY(v) + fm.ascent / 2.0 - 2.0, fm, dimColor, panelBg)
            }
            if (hasPct) {
                for (i in 0..netTicks) {
                    val v = -pctMax + 2.0 * pctMax * i / netTicks
                    val text = "%.2f%%".format(if (abs(v) < 1e-9) 0.0 else v)
                    drawAxisText(g2, text, right - LABEL_INSET - fm.stringWidth(text),
                        pctY(v) + fm.ascent / 2.0 - 2.0, fm, dimColor, panelBg)
                }
            }

            // ── x 轴标签 ──
            g2.color = dimColor
            val yLabel = (height - 5).toFloat()
            g2.drawString("09:30", left.toFloat(), yLabel)
            val midText = "11:30/13:00"
            g2.drawString(midText, (lunchX - fm.stringWidth(midText) / 2.0).toFloat(), yLabel)
            val endText = "15:00"
            g2.drawString(endText, (right - fm.stringWidth(endText)).toFloat(), yLabel)

            drawLegend(g2, hasPct)

            hoverX?.let { hx ->
                if (hx in left.toInt()..right.toInt()) {
                    drawHover(
                        g2, hx.toDouble(), left, right, top, bottom,
                        netY, pctY, hasPct, textColor, dimColor, panelBg, gridColor
                    )
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private fun drawLegend(g2: Graphics2D, hasPct: Boolean) {
        val items = ArrayList<Pair<String, Color>>(2)
        items += L10n.flowChartMainNet to NET_COLOR
        if (hasPct) items += L10n.flowChartPrice to PRICE_COLOR
        g2.font = baseFont().deriveFont(Font.PLAIN, 12f)
        val fm = g2.fontMetrics
        val dimColor = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
        val dot = 7
        val gapDot = 6
        val gapItem = 18
        var total = 0
        for ((i, item) in items.withIndex()) {
            total += dot + gapDot + fm.stringWidth(item.first)
            if (i < items.lastIndex) total += gapItem
        }
        var x = (width - total) / 2
        val baseline = 15f
        for (item in items) {
            g2.color = item.second
            g2.fillOval(x, (baseline - fm.ascent / 2.0 - dot / 2.0).roundToInt(), dot, dot)
            x += dot + gapDot
            g2.color = dimColor
            g2.drawString(item.first, x.toFloat(), baseline)
            x += fm.stringWidth(item.first) + gapItem
        }
    }

    private fun drawHover(
        g2: Graphics2D,
        hx: Double,
        left: Double,
        right: Double,
        top: Double,
        bottom: Double,
        netY: (Double) -> Double,
        pctY: (Double) -> Double,
        hasPct: Boolean,
        textColor: Color,
        dimColor: Color,
        panelBg: Color,
        gridColor: Color
    ) {
        val minute = ((hx - left) / (right - left) * MAX_MINUTE).roundToInt().coerceIn(0, MAX_MINUTE)
        val p = points.minByOrNull { abs(it.minute - minute) } ?: return
        val x = left + (right - left) * p.minute.coerceIn(0, MAX_MINUTE) / MAX_MINUTE

        g2.stroke = BasicStroke(
            1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f,
            floatArrayOf(3f, 3f), 0f
        )
        g2.color = withAlpha(gridColor, 160)
        g2.draw(Line2D.Double(x, top, x, bottom))

        val ny = netY(p.mainNet / 1e8)
        g2.color = NET_COLOR
        g2.fillOval((x - 3).roundToInt(), (ny - 3).roundToInt(), 6, 6)
        if (hasPct && p.pct.isFinite()) {
            g2.color = PRICE_COLOR
            val py = pctY(p.pct)
            g2.fillOval((x - 3).roundToInt(), (py - 3).roundToInt(), 6, 6)
        }

        val timeText = buildString {
            if (date.length >= 10) append(date.substring(5)).append(' ')
            append(minuteLabel(p.minute))
        }
        val netText = "${L10n.flowChartMainNet} ${signedAmount(p.mainNet / 1e8)}"
        val pctText = "${L10n.flowChartPrice} ${if (p.pct.isFinite()) signedPct(p.pct) else "—"}"

        g2.font = baseFont().deriveFont(Font.PLAIN, 11f)
        val fm = g2.fontMetrics
        val lineH = fm.height + 2
        val padX = 8
        val dot = 6
        val boxW = maxOf(
            fm.stringWidth(timeText),
            dot + 4 + fm.stringWidth(netText),
            if (hasPct) dot + 4 + fm.stringWidth(pctText) else 0
        ) + padX * 2
        val boxH = lineH * (if (hasPct) 3 else 2) + 8
        var bx = x + 12.0
        if (bx + boxW > width - 4) bx = x - boxW - 12.0
        bx = bx.coerceIn(2.0, (width - boxW - 2).coerceAtLeast(2).toDouble())
        val by = top + 2.0

        g2.color = panelBg
        g2.fill(RoundRectangle2D.Double(bx, by, boxW.toDouble(), boxH.toDouble(), 6.0, 6.0))
        g2.stroke = BasicStroke(1f)
        g2.color = withAlpha(gridColor, 170)
        g2.draw(RoundRectangle2D.Double(bx, by, boxW.toDouble(), boxH.toDouble(), 6.0, 6.0))

        var ty = by + 4 + fm.ascent
        g2.color = dimColor
        g2.drawString(timeText, (bx + padX).toFloat(), ty.toFloat())
        ty += lineH
        var tx = bx + padX
        g2.color = NET_COLOR
        g2.fillOval(tx.roundToInt(), (ty - dot + 1).roundToInt(), dot, dot)
        tx += dot + 4
        g2.color = textColor
        g2.drawString(netText, tx.toFloat(), ty.toFloat())
        if (hasPct) {
            ty += lineH
            tx = bx + padX
            g2.color = PRICE_COLOR
            g2.fillOval(tx.roundToInt(), (ty - dot + 1).roundToInt(), dot, dot)
            tx += dot + 4
            g2.color = textColor
            g2.drawString(pctText, tx.toFloat(), ty.toFloat())
        }
    }

    private fun baseFont(): Font =
        font ?: UIManager.getFont("Label.font") ?: Font("Dialog", Font.PLAIN, 12)

    /** 轴标签带同底色小垫片，压在曲线/面积上仍清晰 */
    private fun drawAxisText(
        g2: Graphics2D,
        text: String,
        x: Double,
        baseline: Double,
        fm: FontMetrics,
        color: Color,
        bg: Color
    ) {
        g2.color = withAlpha(bg, 200)
        g2.fill(
            RoundRectangle2D.Double(
                x - 2.0, baseline - fm.ascent,
                fm.stringWidth(text) + 4.0, fm.ascent + 3.0, 4.0, 4.0
            )
        )
        g2.color = color
        g2.drawString(text, x.toFloat(), baseline.toFloat())
    }

    private fun minuteLabel(minute: Int): String {
        val m = if (minute <= 120) 570 + minute else 780 + (minute - 120)
        return "%02d:%02d".format(m / 60, m % 60)
    }

    private fun signedAmount(v: Double): String =
        if (v >= 0) "+%.2f亿".format(v) else "-%.2f亿".format(abs(v))

    private fun signedPct(v: Double): String =
        if (v >= 0) "+%.2f%%".format(v) else "-%.2f%%".format(abs(v))

    private fun withAlpha(c: Color, alpha: Int): Color =
        Color(c.red, c.green, c.blue, alpha.coerceIn(0, 255))

    /** 1 / 1.5 / 2 / 2.5 / 5 × 10^n，用于让坐标刻度落在整齐数值（1.5 贴合行情软件习惯） */
    private fun niceStep(raw: Double): Double {
        if (!raw.isFinite() || raw <= 0.0) return 1.0
        val exp = floor(log10(raw))
        val base = 10.0.pow(exp)
        val f = raw / base
        val nice = when {
            f <= 1.0 -> 1.0
            f <= 1.5 -> 1.5
            f <= 2.0 -> 2.0
            f <= 2.5 -> 2.5
            f <= 5.0 -> 5.0
            else -> 10.0
        }
        return nice * base
    }
}
