package com.stocklite.plugin.ui

import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelListener
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.Scrollable
import javax.swing.UIManager

/**
 * 单行可横向滚动的标签条，替代 JTabbedPane 自带的标签区。
 *
 * 平台 2023.3 的 DarculaTabbedPaneUI 在 SCROLL_TAB_LAYOUT 下会与
 * ensureSelectedTabIsVisible 互相触发无限重排（StackOverflowError，标签条整体画不出来），
 * WRAP_TAB_LAYOUT 又会把放不下的标签折成多行。这里改为自绘单行标签加水平滚动，
 * 内容区仍由 HeaderlessTabbedPane 管理。
 */
internal class ScrollableTabStrip(private val onPick: (Int) -> Unit) : JPanel(BorderLayout()) {

    private val row = TabRow()
    private val scroll = JBScrollPane(
        row,
        JBScrollPane.VERTICAL_SCROLLBAR_NEVER,
        JBScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED,
    ).apply {
        border = JBUI.Borders.empty()
        viewportBorder = null
        isOpaque = false
        viewport.isOpaque = false
        // 不显示滚动条，但保留滚动模型：NEVER 策略会被 JBViewport 强制钉在原点、无法滚动
        horizontalScrollBar.preferredSize = Dimension(0, 0)
    }

    private var titles: List<String> = emptyList()
    private var selected = -1

    init {
        isOpaque = false
        border = BorderFactory.createMatteBorder(0, 0, 1, 0, JBColor.border())
        add(scroll, BorderLayout.CENTER)

        // 滚轮/触控板在标签条上直接横向滚动；放不下时才有意义
        val wheel = MouseWheelListener { e ->
            if (maxScrollX() > 0) {
                scrollBy((e.preciseWheelRotation * JBUI.scale(48)).toInt())
                e.consume()
            }
        }
        scroll.addMouseWheelListener(wheel)
        scroll.viewport.addMouseWheelListener(wheel)
        row.addMouseWheelListener(wheel)

        // 首次布局/宽度变化后把当前选中标签滚回视野
        row.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) = scrollSelectedIntoView()
        })
    }

    /** 按最新标题重建标签项（结构/文案变化时调用），并同步选中态 */
    fun update(newTitles: List<String>, selectedIndex: Int) {
        if (newTitles != titles || row.componentCount != newTitles.size) {
            titles = newTitles
            rebuild()
        }
        select(selectedIndex)
    }

    fun select(index: Int) {
        if (index !in 0 until row.componentCount) return
        selected = index
        for (i in 0 until row.componentCount) {
            (row.getComponent(i) as TabItem).selected = i == index
        }
        scrollSelectedIntoView()
    }

    private fun rebuild() {
        row.removeAll()
        titles.forEach { title ->
            val item = TabItem(title)
            item.addMouseListener(object : MouseAdapter() {
                override fun mousePressed(e: MouseEvent) {
                    val i = row.getComponentZOrder(item)
                    if (i >= 0) onPick(i)
                }
            })
            row.add(item)
        }
        row.revalidate()
        row.repaint()
    }

    private fun scrollSelectedIntoView() {
        if (selected !in 0 until row.componentCount) return
        val item = row.getComponent(selected) as? JComponent ?: return
        val vp = scroll.viewport
        val extent = vp.extentSize.width
        if (extent <= 0 || item.width <= 0) return
        val cur = vp.viewPosition.x
        val x = item.x
        when {
            x < cur -> vp.viewPosition = Point(x, 0)
            x + item.width > cur + extent -> vp.viewPosition = Point(x + item.width - extent, 0)
        }
    }

    private fun maxScrollX(): Int {
        val vp = scroll.viewport
        val content = vp.view?.preferredSize?.width ?: return 0
        return (content - vp.extentSize.width).coerceAtLeast(0)
    }

    private fun scrollBy(dx: Int) {
        val vp = scroll.viewport
        if (maxScrollX() <= 0) return
        val x = (vp.viewPosition.x + dx).coerceIn(0, maxScrollX())
        if (x != vp.viewPosition.x) vp.viewPosition = Point(x, 0)
    }

    private class TabRow : JPanel(), Scrollable {
        init {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
        }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

        /** 最小宽度只保底一小段，避免标签总宽把工具窗口的最小宽度顶大、无法收缩 */
        override fun getMinimumSize(): Dimension = Dimension(JBUI.scale(60), preferredSize.height)

        override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
            JBUI.scale(24)

        override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
            (visibleRect.width - JBUI.scale(24)).coerceAtLeast(JBUI.scale(24))

        /** 始终保持自然宽度：放得下时左侧对齐留白，放不下时保留完整宽度交给横向滚动 */
        override fun getScrollableTracksViewportWidth(): Boolean = false

        override fun getScrollableTracksViewportHeight(): Boolean = true
    }

    private inner class TabItem(text: String) : JLabel(text) {
        var selected = false
            set(value) {
                if (field != value) {
                    field = value
                    repaint()
                }
            }

        private var hovered = false

        init {
            isOpaque = false
            font = JBUI.Fonts.label()
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = JBUI.Borders.empty(7, 12, 8, 12)
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent?) { hovered = true; repaint() }
                override fun mouseExited(e: MouseEvent?) { hovered = false; repaint() }
            })
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                if (hovered && !selected) {
                    val hover = UIManager.getColor("TabbedPane.hoverColor")
                    if (hover != null) {
                        g2.color = hover
                        g2.fillRoundRect(0, 0, width, height, JBUI.scale(6), JBUI.scale(6))
                    }
                }
                if (selected) {
                    g2.color = UIManager.getColor("Link.activeForeground") ?: Color(85, 140, 230)
                    val inset = JBUI.scale(6)
                    val h = JBUI.scale(2)
                    g2.fillRoundRect(inset, height - h, (width - 2 * inset).coerceAtLeast(1), h, h, h)
                }
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }
}

/** 不绘制自带标签区的 JTabbedPane：标签条由 ScrollableTabStrip 负责 */
internal class HeaderlessTabbedPane : javax.swing.JTabbedPane() {
    override fun updateUI() {
        setUI(HeaderlessTabbedPaneUI())
    }
}

private class HeaderlessTabbedPaneUI : javax.swing.plaf.basic.BasicTabbedPaneUI() {

    /** 只保留 JComponent.update 的背景填充；标签区与内容边框都交给外层组件 */
    override fun paint(g: Graphics?, c: JComponent?) {}

    override fun calculateTabAreaHeight(tabPlacement: Int, runCount: Int, maxTabHeight: Int): Int = 0
    override fun calculateTabAreaWidth(tabPlacement: Int, runCount: Int, maxTabWidth: Int): Int = 0
    override fun getContentBorderInsets(tabPlacement: Int): java.awt.Insets = EMPTY_INSETS

    /** 标签区为 0 高度，禁止命中测试把内容顶部的点击误判为点标签 */
    override fun tabForCoordinate(pane: javax.swing.JTabbedPane, x: Int, y: Int): Int = -1

    private companion object {
        val EMPTY_INSETS = java.awt.Insets(0, 0, 0, 0)
    }
}
