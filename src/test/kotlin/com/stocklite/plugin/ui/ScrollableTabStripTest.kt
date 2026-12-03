package com.stocklite.plugin.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Component
import java.awt.Container
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.plaf.basic.BasicTabbedPaneUI

class ScrollableTabStripTest : BasePlatformTestCase() {

    private fun layoutTree(c: Component) {
        (c as? Container)?.let {
            it.doLayout()
            it.components.filterNotNull().forEach(::layoutTree)
        }
    }

    private fun all(c: Component): List<Component> =
        listOf(c) + ((c as? Container)?.components?.flatMap { all(it) } ?: emptyList())

    private fun viewport(strip: ScrollableTabStrip): JViewport =
        all(strip).filterIsInstance<JViewport>().first()

    private fun hBar(strip: ScrollableTabStrip): javax.swing.JScrollBar =
        all(strip).filterIsInstance<JScrollPane>().first().horizontalScrollBar

    fun testTitlesRenderAsSingleRowItems() {
        val strip = ScrollableTabStrip { }
        strip.update(listOf("股票", "基金", "期货"), 1)
        strip.setSize(600, 40)
        layoutTree(strip)
        val labels = all(strip).filterIsInstance<JLabel>()
        assertEquals(listOf("股票", "基金", "期货"), labels.map { it.text })
        // 选中/未选中文字颜色一致
        assertEquals(1, labels.map { it.foreground }.distinct().size)
    }

    fun testFitsWideEnoughWithoutScrollbar() {
        val strip = ScrollableTabStrip { }
        strip.update(listOf("股票", "基金"), 0)
        strip.setSize(900, 40)
        layoutTree(strip)
        assertFalse(hBar(strip).isVisible)
        assertEquals(0, viewport(strip).viewPosition.x)
    }

    fun testOverflowScrollsWithoutVisibleScrollbar() {
        val strip = ScrollableTabStrip { }
        strip.update((0 until 14).map { "标签页$it" }, 0)
        strip.setSize(300, 40)
        layoutTree(strip)
        val vp = viewport(strip)
        assertEquals("滚动条不应占据高度", 0, hBar(strip).height)
        assertTrue("内容超宽时应可滚动", vp.view.preferredSize.width > vp.extentSize.width)

        strip.select(13)
        layoutTree(strip)
        assertTrue(vp.viewPosition.x > 0)
    }

    fun testSelectOutOfRangeIsIgnored() {
        val strip = ScrollableTabStrip { }
        strip.update(listOf("股票", "基金"), 0)
        strip.select(5)
        strip.setSize(400, 40)
        layoutTree(strip)
        assertEquals(2, all(strip).filterIsInstance<JLabel>().size)
        strip.select(1)
        layoutTree(strip)
        assertEquals(0, viewport(strip).viewPosition.x)
    }

    fun testHeaderlessPaneContentStartsAtTop() {
        val pane = HeaderlessTabbedPane()
        val content = JPanel()
        pane.addTab("A", content)
        pane.addTab("B", JPanel())
        pane.setSize(400, 300)
        pane.doLayout()
        assertEquals(0, content.y)
        assertEquals(400, content.width)
        assertEquals(300, content.height)
        assertEquals(-1, (pane.ui as BasicTabbedPaneUI).tabForCoordinate(pane, 10, 5))
    }
}
