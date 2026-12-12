package com.stocklite.plugin.ui

import com.intellij.ide.ui.LafManager
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.stocklite.plugin.service.ChartDataService
import java.awt.Component
import java.awt.Container
import java.time.LocalDate
import java.util.TimeZone
import javax.swing.JLabel

/**
 * 回归测试：IDE 明/暗主题切换时，界面按新主题重绘：
 * - 盈亏日历重建日历格（HTML/JBColor 颜色需重新解析）
 * - 图表面板收到主题事件后安全重载（JCEF 不可用时降级不抛错）
 * - dispose 后监听断开，不再响应主题事件
 */
class ThemeSwitchListenerTest : BasePlatformTestCase() {

    private fun fireThemeChange() {
        ApplicationManager.getApplication().messageBus
            .syncPublisher(LafManagerListener.TOPIC)
            .lookAndFeelChanged(LafManager.getInstance())
        UIUtil.dispatchAllInvocationEvents()
    }

    private fun all(c: Component): List<Component> =
        listOf(c) + ((c as? Container)?.components?.flatMap { all(it) } ?: emptyList())

    fun testPnlCalendarRerendersOnThemeChange() {
        val panel = PnlCalendarPanel()
        val today = LocalDate.now(TimeZone.getTimeZone("Asia/Shanghai").toZoneId())
        panel.setData(
            mapOf(today to 123.0),
            mapOf(today to listOf(DayStockRow("测试股", 123.0, 1.23)))
        )
        val dayNum = today.dayOfMonth.toString()
        fun labels() = all(panel).filterIsInstance<JLabel>()
        val before = labels()
        assertTrue("日历应渲染出日期格", before.any { it.text == dayNum })

        fireThemeChange()

        val after = labels()
        assertEquals("重绘后标签数量应保持一致", before.size, after.size)
        assertTrue("主题切换后日期格组件应重建", after.any { n -> before.none { it === n } })
        assertTrue("重绘后日期格内容应保留", after.any { it.text == dayNum })

        panel.disposeResources()
    }

    fun testInlineChartHandlesThemeChangeWithoutBrowser() {
        val panel = InlineChartPanel()
        panel.showPnlChart("主题测试", emptyList<ChartDataService.ChartPoint>(), 88.0)

        fun header() = all(panel).filterIsInstance<JLabel>()
            .firstOrNull { it.text?.contains("主题测试") == true }
        assertTrue("头部应展示图表名称", header() != null)

        fireThemeChange()
        assertTrue("主题切换后头部应保留", header() != null)

        panel.disposeResources()
        fireThemeChange()
    }
}
