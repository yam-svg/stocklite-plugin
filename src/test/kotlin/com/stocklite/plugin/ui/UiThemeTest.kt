package com.stocklite.plugin.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.JBColor
import com.intellij.util.ui.UIUtil
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.UiTheme
import java.awt.Color
import javax.swing.UIManager

/**
 * 回归测试：主题色统一出口的调色板在任意 IDE 主题下都应可读。
 * 1.27 之前界面只按深色主题定色，浅色主题下出现灰字贴白底看不清的问题；
 * 这里按当前测试主题校验对比度与配色推导关系（明暗两个分支共用同一套断言）。
 */
class UiThemeTest : BasePlatformTestCase() {

    private fun parseHex(hex: String): Color {
        assertTrue("非法颜色格式: $hex", Regex("^#[0-9a-f]{6}$").matches(hex))
        return Color(hex.substring(1).toInt(16))
    }

    /** WCAG 相对亮度 */
    private fun luminance(c: Color): Double {
        fun ch(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a); val lb = luminance(b)
        val hi = maxOf(la, lb); val lo = minOf(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    fun testChartPaletteValuesAreValidCssColors() {
        val p = UiTheme.chartPalette()
        listOf(
            p.bg, p.fg, p.dim, p.grid, p.border, p.priceLine, p.dayLine,
            p.monoUp, p.monoDown, p.maShort, p.avgLine
        ).forEach { parseHex(it) }
        assertTrue("dayLblBg 应为 rgba: ${p.dayLblBg}",
            Regex("^rgba\\(\\d+,\\d+,\\d+,0\\.\\d{2}\\)$").matches(p.dayLblBg))
        assertTrue("hlLblBg 应为 rgba: ${p.hlLblBg}",
            Regex("^rgba\\(\\d+,\\d+,\\d+,0\\.\\d{2}\\)$").matches(p.hlLblBg))
    }

    fun testChartPaletteFollowsCurrentTheme() {
        val p = UiTheme.chartPalette()
        val expectedBg = UiTheme.resolve(UIUtil.getPanelBackground())
        val expectedFg = UiTheme.resolve(
            UIManager.getColor("Label.foreground") ?: UIUtil.getLabelForeground()
        )
        assertEquals(UiTheme.hex(expectedBg), p.bg)
        assertEquals(UiTheme.hex(expectedFg), p.fg)
        // 黑白涨跌方案在浅色主题下要反转为深色字，否则白底白字不可见
        assertEquals(UiTheme.hex(QuoteRenderer.MONO_UP), p.monoUp)
        assertEquals(UiTheme.hex(QuoteRenderer.MONO_DOWN), p.monoDown)
        if (UiTheme.isBright()) {
            assertEquals("#b8860b", p.maShort)
            assertEquals("#b8860b", p.avgLine)
        } else {
            assertEquals("#f5c518", p.maShort)
            assertEquals("#e8c547", p.avgLine)
        }
    }

    fun testTextIsReadableAgainstBackground() {
        val p = UiTheme.chartPalette()
        val bg = parseHex(p.bg)
        assertTrue("主文字对比度不足: fg=${p.fg} bg=${p.bg}",
            contrast(parseHex(p.fg), bg) >= 4.5)
        assertTrue("错误提示对比度不足: ${UiTheme.hex(UiTheme.ERROR_FG)}",
            contrast(UiTheme.resolve(UiTheme.ERROR_FG), bg) >= 3.0)
    }

    fun testGridColorsBlendBetweenBackgroundAndForeground() {
        val p = UiTheme.chartPalette()
        val bg = parseHex(p.bg)
        val fg = parseHex(p.fg)
        listOf("grid" to p.grid, "border" to p.border, "priceLine" to p.priceLine).forEach { (name, hex) ->
            val c = parseHex(hex)
            assertTrue("$name 与背景过近: bg=${p.bg} $name=$hex",
                contrast(c, bg) >= 1.1)
            assertTrue("$name 超出底色与前景的混合范围: bg=${p.bg} fg=${p.fg} $name=$hex",
                c.red in minOf(bg.red, fg.red)..maxOf(bg.red, fg.red) &&
                c.green in minOf(bg.green, fg.green)..maxOf(bg.green, fg.green) &&
                c.blue in minOf(bg.blue, fg.blue)..maxOf(bg.blue, fg.blue))
        }
    }

    fun testJbColorResolvesPerTheme() {
        val pair = JBColor(Color(0x112233), Color(0xAABBCC))
        val resolved = UiTheme.resolve(pair)
        if (UiTheme.isBright()) {
            assertEquals(Color(0x112233), resolved)
            assertEquals("#112233", UiTheme.hex(pair))
        } else {
            assertEquals(Color(0xAABBCC), resolved)
            assertEquals("#aabbcc", UiTheme.hex(pair))
        }
    }

    fun testChartPaletteDimMatchesThemeDisabledForeground() {
        val palette = UiTheme.chartPalette()
        val themeDisabled = UIManager.getColor("Label.disabledForeground")
        if (themeDisabled != null) {
            // 主题提供了禁用文字色时调色板应忠实采用，保证与 IDE 内其他次要文字一致
            assertEquals(UiTheme.hex(themeDisabled), palette.dim)
        } else {
            // 缺失时回退为前景/背景混合，语义是可读的次要文字
            assertTrue("回退的次要文字与背景过近",
                contrast(parseHex(palette.dim), parseHex(palette.bg)) >= 3.0)
        }
    }
}
