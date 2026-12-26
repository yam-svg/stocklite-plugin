package com.stocklite.plugin.ui.common

import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseMotionAdapter
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.UIManager

/**
 * 涨跌分布柱状图（自绘）：11 段等宽柱，柱顶家数、柱下区间标签，底部为涨/平/跌比例条。
 *
 * 配色按"距涨跌停的远近"固定深浅（涨停/跌停最深，越靠近平盘越浅），不随家数变化——
 * 盘中家数频繁跳动时颜色保持稳定，小柱也不会被混成背景色。
 * 家数数值统一用正文色，避免与柱体同色后看不清。
 *
 * 无颜色方案（涨跌色返回 null 或两侧同色）自动切单色：两侧都用正文色，靠亮度区分，
 * 涨侧整体更浅、跌侧更深，全程不出现红绿。
 */
class MarketDistChart : JComponent() {

    data class Segment(val label: String, val count: Int, val clickable: Boolean = false)

    private var segments: List<Segment> = emptyList()
    /** 涨/平/跌家数：来自涨跌家数接口，展示用比例条；未设置时不绘制 */
    private var ratio: Triple<Int, Int, Int>? = null

    private var upColor: Color = Color(0xD93636)
    private var downColor: Color = Color(0x2E9E4F)
    private var flatColor: Color = Color(0x8A93A0)
    private var textColor: Color = UiTheme.TEXT_FG
    private var dimColor: Color = UiTheme.DIM_FG
    private var bgColor: Color = UiTheme.BG
    /** 涨跌同色（无颜色方案）：由 [setPalette] 自动判定 */
    private var mono = false
    private var hoverIndex = -1

    /** 参数为段下标：0=涨停，10=跌停 */
    var onSegmentClick: ((Int) -> Unit)? = null

    init {
        isOpaque = false
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val i = indexAt(e.x)
                if (i >= 0 && segments.getOrNull(i)?.clickable == true) onSegmentClick?.invoke(i)
            }
            override fun mouseExited(e: MouseEvent) = setHover(-1)
        })
        addMouseMotionListener(object : MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) = setHover(indexAt(e.x).takeIf { isClickable(it) } ?: -1)
        })
    }

    fun setSegments(list: List<Segment>) {
        segments = list
        // 数据刷新会清掉悬浮态，光标也要复位，否则指针移走后仍停留在手型
        hoverIndex = -1
        cursor = Cursor.getDefaultCursor()
        repaint()
    }

    fun setRatio(up: Int, flat: Int, down: Int) {
        ratio = if (up + flat + down > 0) Triple(up, flat, down) else null
        repaint()
    }

    /**
     * 设置配色：涨/跌色为 null（涨跌幅颜色选了"无颜色"）或两侧同色时进入单色模式。
     * [text] 用于家数数值与单色柱，[dim] 用于普通区间标签。
     */
    fun setPalette(up: Color?, down: Color?, text: Color, dim: Color) {
        mono = up == null || down == null || up == down
        upColor = up ?: text
        downColor = down ?: text
        textColor = text
        dimColor = dim
        flatColor = dim
        bgColor = UiTheme.panelBg()
        repaint()
    }

    override fun getPreferredSize(): Dimension =
        Dimension(320, PAD_V + VALUE_H + BAR_H + LABEL_H + PAD_V + RATIO_H)

    private fun isClickable(i: Int): Boolean = segments.getOrNull(i)?.clickable == true

    private fun indexAt(x: Int): Int {
        if (segments.isEmpty() || width <= 0) return -1
        return (x.toDouble() / (width.toDouble() / segments.size)).toInt().coerceIn(0, segments.size - 1)
    }

    private fun setHover(i: Int) {
        if (i == hoverIndex) return
        hoverIndex = i
        cursor = if (i >= 0) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
        repaint()
    }

    override fun paintComponent(g0: Graphics) {
        val g = g0.create() as Graphics2D
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            if (segments.isEmpty()) return
            val colW = width.toDouble() / segments.size
            // 未挂到父容器时 getFont() 为 null（如离屏绘制），退回主题标签字体
            val baseFont = font ?: UIManager.getFont("Label.font") ?: Font(Font.DIALOG, Font.PLAIN, 11)
            val size = if (colW >= 34) 10f else 9f
            val plainFont = baseFont.deriveFont(size)
            val boldFont = baseFont.deriveFont(Font.BOLD, size)
            g.font = plainFont
            val fm = g.fontMetrics
            val maxCount = segments.maxOf { it.count }.coerceAtLeast(1)
            // 顶部预留「柱顶家数」一行 + 2px 间距：最高柱的家数也要完整落在柱体上方，不能压进柱子里
            val barTop = PAD_V + fm.height + 2
            val barBottom = (height - RATIO_H - PAD_V - fm.height - 2).coerceAtLeast(barTop + 1)
            val barMaxH = barBottom - barTop
            val barW = (colW - 5).toInt().coerceAtLeast(3)

            segments.forEachIndexed { i, seg ->
                val cx = (colW * i + colW / 2).toInt()
                val color = barColor(i)
                val bh = if (seg.count > 0)
                    (barMaxH.toLong() * seg.count / maxCount).toInt().coerceAtLeast(3) else 0
                // 柱（圆角，与图形头部圆角风格一致）
                if (bh > 0) {
                    g.color = color
                    g.fill(RoundRectangle2D.Float(
                        (cx - barW / 2).toFloat(), (barBottom - bh).toFloat(),
                        barW.toFloat(), bh.toFloat(), 2f, 2f
                    ))
                }
                // 柱顶家数：统一正文色，避免与柱体同色导致看不清
                // 基线下限只保证文字不被组件上边缘裁掉，不能设成柱体内部，否则最高柱的数字会压在柱子上
                val valueBaseline = (barBottom - bh - 2).coerceAtLeast(fm.ascent + PAD_V)
                drawCentered(g, seg.count.toString(), cx, valueBaseline, textColor, plainFont)
                // 区间标签：可点击段用涨跌色加粗（单色方案下即正文色），其余用次要文字色
                val clickable = seg.clickable
                val labelColor = if (clickable) labelColorOf(i) else dimColor
                val labelBaseline = barBottom + 2 + fm.ascent
                drawCentered(g, seg.label, cx, labelBaseline, labelColor,
                    if (clickable) boldFont else plainFont)
                if (clickable && i == hoverIndex) {
                    val tw = g.fontMetrics.stringWidth(seg.label)
                    g.color = labelColor
                    g.drawLine(cx - tw / 2, labelBaseline + 1, cx + tw / 2, labelBaseline + 1)
                }
            }
            drawRatio(g)
        } finally {
            g.dispose()
        }
    }

    /** 底部涨/平/跌比例条：三段按接口家数占比铺满宽度 */
    private fun drawRatio(g: Graphics2D) {
        val r = ratio ?: return
        val total = (r.first + r.second + r.third).coerceAtLeast(1)
        val y = height - RATIO_H
        val old = g.clip
        g.clip = RoundRectangle2D.Float(
            0f, y.toFloat(), width.toFloat(), RATIO_H.toFloat(),
            RATIO_H.toFloat(), RATIO_H.toFloat()
        )
        val upW = width * r.first / total
        val flatW = width * r.second / total
        g.color = if (mono) blend(bgColor, textColor, 0.45) else upColor
        g.fillRect(0, y, upW, RATIO_H)
        g.color = blend(bgColor, flatColor, 0.55)
        g.fillRect(upW, y, flatW, RATIO_H)
        g.color = if (mono) blend(bgColor, textColor, 0.85) else downColor
        g.fillRect(upW + flatW, y, width - upW - flatW, RATIO_H)
        g.clip = old
    }

    /** 距涨跌停越近越深：固定色阶，不随家数变化 */
    private fun barColor(index: Int): Color {
        if (index == 5) return blend(bgColor, flatColor, 0.55)
        val base = if (index < 5) upColor else downColor
        val depth = when (index) {
            0 -> 1.0; 1 -> 0.85; 2 -> 0.72; 3 -> 0.58; 4 -> 0.45
            6 -> 0.45; 7 -> 0.58; 8 -> 0.72; 9 -> 0.85
            else -> 1.0
        }
        val t = if (mono) {
            // 单色：涨侧整体偏浅、跌侧偏深，再叠加远近深浅
            (if (index < 5) 0.32 else 0.62) + 0.30 * depth
        } else {
            0.45 + 0.55 * depth
        }
        return blend(bgColor, base, t.coerceIn(0.0, 1.0))
    }

    private fun labelColorOf(index: Int): Color =
        if (mono) textColor else if (index < 5) upColor else downColor

    private fun blend(base: Color, color: Color, t: Double): Color {
        val r = t.coerceIn(0.0, 1.0)
        return Color(
            (base.red   * (1 - r) + color.red   * r).toInt(),
            (base.green * (1 - r) + color.green * r).toInt(),
            (base.blue  * (1 - r) + color.blue  * r).toInt()
        )
    }

    private fun drawCentered(g: Graphics2D, text: String, cx: Int, baseline: Int,
                             color: Color, font: Font) {
        g.font = font
        g.color = color
        g.drawString(text, cx - g.fontMetrics.stringWidth(text) / 2, baseline)
    }

    private companion object {
        const val VALUE_H = 14
        const val BAR_H = 82
        const val LABEL_H = 15
        const val RATIO_H = 6
        const val PAD_V = 3
    }
}
