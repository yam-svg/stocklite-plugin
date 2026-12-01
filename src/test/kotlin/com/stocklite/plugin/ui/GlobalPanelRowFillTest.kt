package com.stocklite.plugin.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.stocklite.plugin.state.GlobalIndexQuote
import com.stocklite.plugin.state.StockliteState
import java.awt.BorderLayout
import java.awt.Container
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JViewport
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel

/**
 * 回归测试：大屏下行数不足时，表格保持原有行高并按内容高度收缩，
 * A股大盘概览紧跟表格下方，多余空白留在面板底部而不是表格视口内部；
 * 行数多于可用高度时表格压缩并出现滚动条。
 */
class GlobalPanelRowFillTest : BasePlatformTestCase() {

    fun testTableShrinksToContentAndLeavesBlankBelow() {
        withPanel { panel, table, scroll, stack, root ->
            injectQuotes(panel, table, 19)
            layout(root, stack)

            assertEquals("单元格高度不应被改动", 24, table.rowHeight)

            val content = contentHeight(table, scroll)
            assertTrue(
                "表格滚动区应收缩到内容高度: scrollH=${scroll.height} contentH=$content",
                kotlin.math.abs(scroll.height - content) <= 1
            )

            val below = stack.components[2]
            assertEquals("大盘概览应紧贴表格下方", scroll.y + scroll.height, below.y)
            assertTrue(
                "多余空白应留在面板底部: belowBottom=${below.y + below.height} stackH=${stack.height}",
                below.y + below.height < stack.height
            )

            val extent = viewportOf(table).extentSize.height
            assertTrue(
                "视口高度应恰好容纳全部行且无多余空白: extent=$extent rowsH=${table.rowHeight * 19}",
                kotlin.math.abs(extent - table.rowHeight * 19) <= 2
            )
        }
    }

    fun testTableCompressesWhenRowsExceedSpace() {
        withPanel { panel, table, scroll, stack, root ->
            injectQuotes(panel, table, 80)
            layout(root, stack)

            assertEquals(24, table.rowHeight)
            val content = contentHeight(table, scroll)
            assertTrue(
                "行数超出可用高度时表格应压缩: scrollH=${scroll.height} contentH=$content stackH=${stack.height}",
                scroll.height < content
            )
            assertTrue("应出现垂直滚动条", scroll.verticalScrollBar.isVisible)
            val below = stack.components[2]
            assertEquals("大盘概览应紧贴表格下方", scroll.y + scroll.height, below.y)
        }
    }

    /** 表格滚动区自然高度：表头 + 可见行×行高 + 边框 */
    private fun contentHeight(table: JTable, scroll: JScrollPane): Int {
        val rows = table.rowSorter?.viewRowCount ?: table.rowCount
        val headerH = scroll.columnHeader?.preferredSize?.height ?: 0
        return table.rowHeight * rows + headerH + scroll.insets.top + scroll.insets.bottom
    }

    private fun withPanel(
        block: (GlobalPanel, JTable, JScrollPane, JPanel, JPanel) -> Unit
    ) {
        ensureStateService()
        val panel = onEdtGet { GlobalPanel() }
        try {
            // 阻止定时刷新：构造函数里已发起的那次抓取需等它结束，避免其回调覆盖注入数据
            setField(panel, "windowVisible", false)
            val inFlight = field(panel, "fetchInFlight") as AtomicBoolean
            val deadline = System.currentTimeMillis() + 90_000
            while (inFlight.get() && System.currentTimeMillis() < deadline) Thread.sleep(100)
            repeat(3) { onEdt {} } // 让已排队的行情回调先执行完

            val table  = field(panel, "table") as JTable
            val scroll = field(panel, "tableScroll") as JScrollPane
            val stack  = field(panel, "centerStack") as JPanel
            val root = JPanel(BorderLayout())
            onEdt {
                root.add(panel, BorderLayout.CENTER)
                root.setSize(1000, 900)
                layoutTree(root)
            }
            // 空表时滚动区只占表头高度（视口高度为 0），用容器尺寸确认根布局已生效
            val laidOut = onEdtGet { stack.height > 0 && scroll.width > 0 }
            assertTrue("根布局未生效: stackH=${stack.height} scrollW=${scroll.width}", laidOut)
            block(panel, table, scroll, stack, root)
        } finally {
            onEdt { panel.dispose() }
        }
    }

    private fun injectQuotes(panel: GlobalPanel, table: JTable, count: Int) {
        val quotes = (1..count).map {
            GlobalIndexQuote("SYM$it", "指数$it", 1000.0 + it, it * 0.1, true, "US")
        }
        onEdt {
            setField(panel, "quotes", quotes)
            (table.model as AbstractTableModel).fireTableDataChanged()
        }
        repeat(5) { Thread.sleep(50) }
        val rows = onEdtGet { table.rowCount }
        assertEquals("注入后表格行数不符", count, rows)
    }

    private fun layout(root: JPanel, stack: JPanel) {
        repeat(3) {
            onEdt {
                root.setSize(1000, 900)
                stack.revalidate()
                layoutTree(root)
            }
            Thread.sleep(50)
        }
    }

    private fun viewportOf(table: JTable): JViewport = table.parent as JViewport

    /** 测试环境未加载插件描述符时服务为 null，用测试框架工具在运行期注册（反射避免编译期依赖） */
    private fun ensureStateService() {
        val app = ApplicationManager.getApplication()
        if (app.getService(StockliteState::class.java) != null) return
        val register = Class.forName("com.intellij.testFramework.ServiceContainerUtil")
            .getMethod(
                "registerServiceInstance",
                com.intellij.openapi.components.ComponentManager::class.java,
                Class::class.java,
                Any::class.java
            )
        register.invoke(null, app, StockliteState::class.java, StockliteState())
    }

    private fun layoutTree(c: Container) {
        c.doLayout()
        c.components.filterIsInstance<Container>().forEach { layoutTree(it) }
    }

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun onEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeAndWait(block)
    }

    private fun <T> onEdtGet(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) return block()
        var result: T? = null
        SwingUtilities.invokeAndWait { result = block() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
