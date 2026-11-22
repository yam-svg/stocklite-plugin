package com.stocklite.plugin.ui.common

import com.intellij.ui.JBColor
import com.stocklite.plugin.util.L10n
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.UIManager

/**
 * 五档列表头：放在面板顶部行、五档列正上方。
 * 与 OrderBookView 使用同一套列几何（档位左对齐、价格右对齐于 55%、量右对齐），保证表头与数值对齐。
 */
class BookCaptionView : JComponent() {

    private val axisText = JBColor(java.awt.Color(0x7A828E), java.awt.Color(0x9AA0A6))

    init {
        isOpaque = false
        preferredSize = Dimension(180, 20)
        minimumSize = Dimension(120, 16)
        // 与面板 bookWrap 的左内边距保持一致，表头才能压在五档列上
        border = BorderFactory.createEmptyBorder(0, 8, 0, 0)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.font = (UIManager.getFont("Label.font") ?: g2.font ?: Font(Font.SANS_SERIF, Font.PLAIN, 11))
                .deriveFont(11f)
            val fm = g2.fontMetrics
            val ins = insets
            val x0 = ins.left
            val innerW = (width - ins.left - ins.right).coerceAtLeast(40)
            val priceRight = x0 + (innerW * 0.55).toInt()
            val volRight = x0 + innerW - 6
            val baseline = (height + fm.ascent - fm.descent) / 2
            g2.color = axisText
            g2.drawString(L10n.lblBookColLevel, x0 + 6, baseline)
            val price = L10n.lblBookColPrice
            g2.drawString(price, priceRight - fm.stringWidth(price), baseline)
            val vol = L10n.lblBookColVol
            g2.drawString(vol, volRight - fm.stringWidth(vol), baseline)
        } finally {
            g2.dispose()
        }
    }
}
