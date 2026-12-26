package com.stocklite.plugin.ui.common

import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.util.Locale
import javax.swing.UIManager

/**
 * 主题色统一出口：Swing 组件用 JBColor（按当前主题动态解析），
 * JCEF 图表 HTML 无法使用动态色，构建时经 [chartPalette] 解析成固定 hex。
 * 明暗判定走 JBColor.isBright()（按主题背景亮度），不枚举具体主题名，
 * 第三方明/暗主题与高对比度主题同样适用。
 */
object UiTheme {

    /** 次要文字灰（原深色主题 #888aaa 的浅色对应值） */
    val DIM_FG   = JBColor(Color(0x6C707E), Color(0x888AAA))
    /** 主文字（替代只在深色下可见的 #cdd6f4） */
    val TEXT_FG  = JBColor(Color(0x1F2328), Color(0xCDD6F4))
    /** 细分隔线/边框（原 #3a3a5a） */
    val BORDER   = JBColor(Color(0xD0D4DA), Color(0x3A3A5A))
    /** 图表面板底色（原 #1e1e2e） */
    val BG       = JBColor(Color(0xF7F8FA), Color(0x1E1E2E))
    /** 选中项底色（原 #3a3a5a） */
    val BG_SEL   = JBColor(Color(0xDCE0E6), Color(0x3A3A5A))
    /** 禁用态文字（原 #555568） */
    val FG_OFF   = JBColor(Color(0xB0B4BC), Color(0x555568))
    /** 错误提示（原 #f38ba8） */
    val ERROR_FG = JBColor(Color(0xC62828), Color(0xF38BA8))
    /** 警告/降级提示（备源生效、可达但无数据等中间态） */
    val WARN_FG  = JBColor(Color(0xC88A00), Color(0xE0A030))

    fun isBright(): Boolean = JBColor.isBright()

    /** IDE 面板底色：图表头部与 K 线 HTML 背景同源，随主题切换自动解析 */
    fun panelBg(): Color = UIUtil.getPanelBackground()

    /**
     * 面板底色向文字色轻微混合后的主题同色系底色：
     * 用于图表面板头部等需要与背景稍作区分的位置，明暗主题下都沿用当前主题色系。
     */
    fun panelBgTint(ratio: Double): Color {
        val bg = resolve(UIUtil.getPanelBackground())
        val fg = resolve(UIManager.getColor("Label.foreground") ?: UIUtil.getLabelForeground())
        return blend(bg, fg, ratio)
    }

    /** JBColor/动态色按当前主题解析成固定 RGB */
    fun resolve(c: Color): Color = Color(c.red, c.green, c.blue)

    fun hex(c: Color): String {
        val r = resolve(c)
        return String.format(Locale.ROOT, "#%02x%02x%02x", r.red, r.green, r.blue)
    }

    fun dimHex(): String  = hex(DIM_FG)

    /**
     * 图表 HTML 调色板：背景/前景/网格/边框/虚线等全部由当前主题实际颜色推导，
     * 浅色与深色主题下都与 IDE 界面保持同一色系。
     */
    data class ChartPalette(
        val bg: String,        // 页面与图表背景
        val fg: String,        // 主文字
        val dim: String,       // 次要文字（信息栏、悬浮提示灰字）
        val grid: String,      // 网格线
        val border: String,    // 坐标轴边框
        val priceLine: String, // 昨收/0% 基准虚线
        val dayLine: String,   // 五日分时日期分隔线
        val dayLblBg: String,  // 五日日期标签底色
        val hlLblBg: String,   // 可见区间最高/最低标签底色
        val monoUp: String,    // BLACK_UP 方案：涨
        val monoDown: String,  // BLACK_UP 方案：跌
        val maShort: String,   // MA5 线（浅色下加深，避免发白）
        val avgLine: String    // 日内均价线（同上）
    )

    fun chartPalette(): ChartPalette {
        val bright = isBright()
        val bg = resolve(UIUtil.getPanelBackground())
        val fg = resolve(UIManager.getColor("Label.foreground") ?: UIUtil.getLabelForeground())
        val dim = resolve(UIManager.getColor("Label.disabledForeground") ?: blend(fg, bg, 0.45))
        return ChartPalette(
            bg = hexOf(bg),
            fg = hexOf(fg),
            dim = hexOf(dim),
            grid = hexOf(blend(bg, fg, 0.07)),
            border = hexOf(blend(bg, fg, 0.20)),
            priceLine = hexOf(blend(bg, fg, 0.42)),
            dayLine = hexOf(blend(bg, fg, 0.20)),
            dayLblBg = rgba(bg, 0.78),
            hlLblBg = rgba(blend(bg, fg, 0.10), 0.90),
            monoUp = hex(QuoteRenderer.MONO_UP),
            monoDown = hex(QuoteRenderer.MONO_DOWN),
            maShort = if (bright) "#b8860b" else "#f5c518",
            avgLine = if (bright) "#b8860b" else "#e8c547"
        )
    }

    private fun hexOf(c: Color): String =
        String.format(Locale.ROOT, "#%02x%02x%02x", c.red, c.green, c.blue)

    private fun rgba(c: Color, alpha: Double): String =
        String.format(Locale.ROOT, "rgba(%d,%d,%d,%.2f)", c.red, c.green, c.blue, alpha)

    private fun blend(a: Color, b: Color, ratio: Double): Color {
        val r = ratio.coerceIn(0.0, 1.0)
        return Color(
            (a.red   * (1 - r) + b.red   * r).toInt(),
            (a.green * (1 - r) + b.green * r).toInt(),
            (a.blue  * (1 - r) + b.blue  * r).toInt()
        )
    }
}
