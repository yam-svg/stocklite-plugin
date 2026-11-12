package com.stocklite.plugin.ui.common

import com.intellij.ui.JBColor
import com.stocklite.plugin.state.StockliteState
import java.awt.Color
import java.awt.Component
import javax.swing.JLabel
import javax.swing.JTable
import javax.swing.SwingConstants
import javax.swing.table.DefaultTableCellRenderer

enum class QuoteColumnType { PLAIN, PRICE, PRICE4, QTY, PCT, VALUE, PNL, DIRECTION }

open class QuoteRenderer(private val colType: QuoteColumnType = QuoteColumnType.PLAIN) :
    DefaultTableCellRenderer() {

    companion object {
        val RED   = JBColor(Color(0xE53935), Color(0xFF6B6B))
        val GREEN = JBColor(Color(0x2E9D4F), Color(0x66BB6A))
        val FLAT  = JBColor(Color(0x888888), Color(0xAAAAAA))
        // 黑涨灰跌：单色去刺激方案，深色主题下反白保证可见
        val MONO_UP   = JBColor(Color(0x1A1A1A), Color(0xE6E6E6))
        val MONO_DOWN = JBColor(Color(0x6E6E6E), Color(0x9C9C9C))

        /** 根据当前颜色设置返回"正值"颜色；隐秘模式下强制不着色（抹平涨跌色，同 mns 做法） */
        fun positiveColor(scheme: String): Color? = when {
            com.stocklite.plugin.util.StealthName.active() -> null
            scheme == "RED_UP"   -> RED
            scheme == "RED_DOWN" -> GREEN
            scheme == "BLACK_UP" -> MONO_UP
            scheme == "CUSTOM"   -> customUpColor()
            else       -> null   // NONE：不着色
        }

        /** 根据当前颜色设置返回"负值"颜色；隐秘模式下强制不着色 */
        fun negativeColor(scheme: String): Color? = when {
            com.stocklite.plugin.util.StealthName.active() -> null
            scheme == "RED_UP"   -> GREEN
            scheme == "RED_DOWN" -> RED
            scheme == "BLACK_UP" -> MONO_DOWN
            scheme == "CUSTOM"   -> customDownColor()
            else       -> null   // NONE：不着色
        }

        // ── 自定义配色：一对涨/跌色，浅色与深色主题共用；图表统一取其 hex ──
        fun customUpColor(): Color = customColor(up = true)
        fun customDownColor(): Color = customColor(up = false)
        fun customUpHex(): String = hex(customUpColor())
        fun customDownHex(): String = hex(customDownColor())

        private fun customColor(up: Boolean): Color {
            val st = StockliteState.getInstance()
            return parseHex(
                if (up) st.customUpColor else st.customDownColor,
                if (up) Color(0xE53935) else Color(0x2E9D4F)
            )
        }

        fun hex(color: Color): String =
            String.format(java.util.Locale.ROOT, "#%02X%02X%02X", color.red, color.green, color.blue)

        /** 图表的半透明填充色：#RRGGBB → rgba(r,g,b,a) */
        fun rgba(hex: String, alpha: Double): String {
            val c = parseHex(hex, Color.BLACK)
            return String.format(java.util.Locale.ROOT, "rgba(%d,%d,%d,%.2f)", c.red, c.green, c.blue, alpha)
        }

        /** 解析 #RRGGBB（也接受不带 #），非法值回退到 fallback，避免导入脏数据导致渲染异常 */
        fun parseHex(raw: String, fallback: Color): Color {
            val s = raw.trim().removePrefix("#")
            if (s.length != 6) return fallback
            return try { Color(Integer.parseInt(s, 16)) } catch (_: Exception) { fallback }
        }
    }

    init {
        horizontalAlignment = SwingConstants.CENTER
    }

    override fun getTableCellRendererComponent(
        table: JTable, value: Any?,
        isSelected: Boolean, hasFocus: Boolean,
        row: Int, column: Int
    ): Component {
        val comp = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column) as JLabel

        val numVal = when (value) {
            is Double -> value
            is String -> value.replace(",", "").replace("%", "").replace("+", "").toDoubleOrNull()
            else -> null
        }

        if (!isSelected) {
            val scheme = StockliteState.getInstance().colorScheme
            foreground = when (colType) {
                QuoteColumnType.PCT, QuoteColumnType.PNL -> when {
                    numVal == null || numVal == 0.0                          -> FLAT
                    numVal > 0 -> positiveColor(scheme) ?: table.foreground
                    else       -> negativeColor(scheme) ?: table.foreground
                }
                QuoteColumnType.DIRECTION -> when (value?.toString()) {
                    "多" -> positiveColor(scheme) ?: table.foreground
                    "空" -> negativeColor(scheme) ?: table.foreground
                    else -> table.foreground
                }
                else -> table.foreground
            }
        }

        text = when (colType) {
            QuoteColumnType.PLAIN     -> value?.toString() ?: ""
            QuoteColumnType.PRICE     -> if (numVal != null) Fmt.price(numVal) else value?.toString() ?: ""
            QuoteColumnType.PRICE4    -> if (numVal != null) Fmt.nav(numVal) else value?.toString() ?: ""
            QuoteColumnType.QTY       -> if (numVal != null) Fmt.qty(numVal) else value?.toString() ?: ""
            QuoteColumnType.PCT       -> if (numVal != null) Fmt.pct(numVal) else value?.toString() ?: ""
            QuoteColumnType.VALUE     -> if (numVal != null) Fmt.value(numVal) else value?.toString() ?: ""
            QuoteColumnType.PNL       -> if (numVal != null) Fmt.value(numVal) else value?.toString() ?: ""
            QuoteColumnType.DIRECTION -> value?.toString() ?: ""
        }

        return comp
    }
}
