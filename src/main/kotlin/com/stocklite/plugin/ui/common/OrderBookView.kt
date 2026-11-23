package com.stocklite.plugin.ui.common

import com.intellij.ui.JBColor
import com.stocklite.plugin.state.OrderBook
import com.stocklite.plugin.state.OrderBookLevel
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.L10n
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JComponent
import javax.swing.UIManager

/**
 * 五档盘口：宽布局为卖五→卖一、分隔线、买一→买五（价格按昨收着色，量以手右对齐）；
 * 紧凑布局把卖盘/买盘拆成左右两栏各 5 行，用于面板宽度不足时横向摆放。
 */
class OrderBookView : JComponent() {

    private var book: OrderBook? = null
    private var prevClose = 0.0
    private var compact = false

    private val divider   = JBColor(Color(0xB9BEC6), Color(0x6A7078))
    private val axisText  = JBColor(Color(0x7A828E), Color(0x9AA0A6))
    private val flat      = JBColor(Color(0x555C66), Color(0xB0B6BF))

    init {
        isOpaque = false
        preferredSize = Dimension(176, 168)
        minimumSize = Dimension(150, 140)
    }

    fun setData(bookValue: OrderBook?, prevCloseValue: Double) {
        book = bookValue
        prevClose = prevCloseValue
        repaint()
    }

    fun setCompact(value: Boolean) {
        if (compact == value) return
        compact = value
        preferredSize = if (value) Dimension(0, COMPACT_HEIGHT) else Dimension(176, 168)
        minimumSize = if (value) Dimension(240, 60) else Dimension(150, 140)
        revalidate()
        repaint()
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            val baseFont = UIManager.getFont("Label.font")
                ?: g2.font ?: Font(Font.SANS_SERIF, Font.PLAIN, 11)
            g2.font = baseFont.deriveFont(if (compact) 10f else 11f)
            if (compact) paintCompact(g2) else paintFull(g2)
        } finally {
            g2.dispose()
        }
    }

    private fun paintFull(g2: Graphics2D) {
        val fm = g2.fontMetrics
        val w = width
        val labelX = 6
        val priceRight = (w * 0.55).toInt()
        val volRight = w - 6

        val b = book
        if (b == null || (b.bids.isEmpty() && b.asks.isEmpty())) {
            g2.color = axisText
            val msg = L10n.lblBookEmpty
            g2.drawString(msg, (w - fm.stringWidth(msg)) / 2, height / 2)
            return
        }

        // 表头已移到面板顶部行：10 档均分整个高度且档内垂直居中，首档紧贴表头；
        // 卖/买两组之间额外留出分组间隔放分界线
        val topPad = 2
        val bottomPad = 2
        val groupGap = 8
        val rowH = ((height - topPad - bottomPad - groupGap).toDouble() / 10).coerceIn(11.0, 22.0)
        val textShift = ((rowH - fm.ascent - fm.descent) / 2 + fm.ascent).toInt()
        // 卖五 → 卖一
        val asks = b.asks
        for (i in 4 downTo 0) {
            val baseline = topPad + (rowH * (4 - i)).toInt() + textShift
            drawLevel(g2, "卖${i + 1}", asks.getOrNull(i), baseline, labelX, priceRight, volRight)
        }
        // 买卖分界：画在两组之间的分组间隔中部
        val divideY = (topPad + rowH * 5 + groupGap / 2).toInt()
        g2.color = divider
        g2.drawLine(4, divideY, w - 4, divideY)
        // 买一 → 买五
        val bids = b.bids
        for (i in 0 until 5) {
            val baseline = topPad + (rowH * (5 + i) + groupGap).toInt() + textShift
            drawLevel(g2, "买${i + 1}", bids.getOrNull(i), baseline, labelX, priceRight, volRight)
        }
    }

    private fun paintCompact(g2: Graphics2D) {
        val fm = g2.fontMetrics
        val w = width
        val h = height

        val b = book
        if (b == null || (b.bids.isEmpty() && b.asks.isEmpty())) {
            g2.color = axisText
            val msg = L10n.lblBookEmpty
            g2.drawString(msg, (w - fm.stringWidth(msg)) / 2, h / 2)
            return
        }

        // 不再画表头：5 行均分整个高度
        val top = 2
        val rowH = ((h - top - 2) / 5).coerceIn(11, 20)
        val colGap = 14
        val leftX = 2
        val colW = ((w - colGap) / 2 - leftX).coerceAtLeast(80)
        val rightX = leftX + colW + colGap

        g2.color = divider
        val mid = leftX + colW + colGap / 2
        g2.drawLine(mid, top, mid, h - 2)

        for (i in 0 until 5) {
            val baseline = top + rowH * (i + 1) - (rowH - fm.ascent) / 3
            drawCompactLevel(g2, "卖${5 - i}", b.asks.getOrNull(4 - i), leftX, colW, baseline)
            drawCompactLevel(g2, "买${i + 1}", b.bids.getOrNull(i), rightX, colW, baseline)
        }
    }

    private fun drawLevel(g2: Graphics2D, label: String, level: OrderBookLevel?,
                          baseline: Int, labelX: Int, priceRight: Int, volRight: Int) {
        val fm = g2.fontMetrics
        g2.color = axisText
        g2.drawString(label, labelX, baseline)
        if (level == null) return
        g2.color = priceColor(level.price)
        val price = String.format(java.util.Locale.ROOT, "%.3f", level.price)
        g2.drawString(price, priceRight - fm.stringWidth(price), baseline)
        g2.color = flat
        val vol = String.format(java.util.Locale.ROOT, "%,d", level.lots)
        g2.drawString(vol, volRight - fm.stringWidth(vol), baseline)
    }

    /** 紧凑栏内：档位左对齐、价格介于档位与量之间右对齐、量右对齐 */
    private fun drawCompactLevel(g2: Graphics2D, label: String, level: OrderBookLevel?,
                                 x: Int, colW: Int, baseline: Int) {
        val fm = g2.fontMetrics
        g2.color = axisText
        g2.drawString(label, x + 2, baseline)
        if (level == null) return
        g2.color = priceColor(level.price)
        val price = String.format(java.util.Locale.ROOT, "%.3f", level.price)
        g2.drawString(price, x + (colW * 0.64).toInt() - fm.stringWidth(price), baseline)
        g2.color = flat
        val vol = String.format(java.util.Locale.ROOT, "%,d", level.lots)
        g2.drawString(vol, x + colW - 4 - fm.stringWidth(vol), baseline)
    }

    private fun priceColor(price: Double): Color {
        if (prevClose <= 0) return flat
        // 正负色为 null 表示隐秘模式/素色设置，抹平为中性灰（不能回退红绿，否则隐秘失效）
        return when {
            price > prevClose -> QuoteRenderer.positiveColor(StockliteState.getInstance().colorScheme)
                ?: flat
            price < prevClose -> QuoteRenderer.negativeColor(StockliteState.getInstance().colorScheme)
                ?: flat
            else -> flat
        }
    }

    companion object {
        const val COMPACT_HEIGHT = 84
    }
}
