package com.stocklite.plugin.service

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.stocklite.plugin.state.StockliteState
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import javax.swing.Icon
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.math.min

/**
 * 聊天新消息提醒：让 StockLite 工具窗口图标闪烁（类似 QQ 任务栏闪烁）。
 *
 * 在原图标右上角叠加红色圆点，每 500ms 切换一次；闪烁 30 秒后保留红点常亮，
 * 直到打开聊天页或关闭提醒才恢复原图标——避免短暂闪烁窗口被 IDE 重绘或用户分心错过。
 * 图标读写只在 EDT 进行。
 */
object ChatToolWindowFlasher {

    private const val FLASH_INTERVAL_MS = 500
    private const val FLASH_DURATION_MS = 30_000L
    private const val DOT_COLOR = 0xF04438
    private const val BASE_ICON_PATH = "/icons/stocklite.svg"

    private class FlashEntry(
        val toolWindow: ToolWindow,
        val normalIcon: Icon,
        val alertIcon: Icon
    )

    private val entries = LinkedHashMap<ToolWindow, FlashEntry>()
    private var timer: Timer? = null
    private var startedAt = 0L
    private var highlight = false

    fun start() = runOnEdt { startFlashing() }

    fun stop() = runOnEdt { stopFlashing() }

    private fun runOnEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) block()
        else ApplicationManager.getApplication().invokeLater(block)
    }

    private fun startFlashing() {
        startedAt = System.currentTimeMillis()
        highlight = true
        collectToolWindows()
        if (entries.isEmpty()) return
        applyIcons()
        if (timer?.isRunning != true) {
            timer = Timer(FLASH_INTERVAL_MS) { tick() }.also { it.start() }
        }
    }

    private fun stopFlashing() {
        timer?.stop()
        timer = null
        entries.values.forEach { entry -> restore(entry) }
        entries.clear()
    }

    private fun restore(entry: FlashEntry) {
        if (!entry.toolWindow.isDisposed) {
            entry.toolWindow.setIcon(entry.normalIcon)
        }
    }

    private fun tick() {
        val state = StockliteState.getInstance()
        // 关闭提醒或远程停用时彻底清除；闪烁时间到后只停止切换、保留红点常亮
        if (!state.enableChatMessageNotify || !ChatService.isAvailable()) {
            stopFlashing()
            return
        }
        collectToolWindows()
        if (entries.isEmpty()) {
            stopFlashing()
            return
        }
        if (System.currentTimeMillis() - startedAt >= FLASH_DURATION_MS) {
            timer?.stop()
            timer = null
            highlight = true
            applyIcons()
            return
        }
        highlight = !highlight
        applyIcons()
    }

    private fun fallbackIcon(): Icon? = runCatching {
        IconLoader.getIcon(BASE_ICON_PATH, ChatToolWindowFlasher::class.java.classLoader)
    }.getOrNull()

    private fun collectToolWindows() {
        val alive = HashSet<ToolWindow>()
        for (project in ProjectManager.getInstance().openProjects) {
            if (project.isDisposed) continue
            val tw = runCatching {
                ToolWindowManager.getInstance(project).getToolWindow(StealthTitleService.TOOL_WINDOW_ID)
            }.getOrNull() ?: continue
            if (tw.isDisposed) continue
            alive.add(tw)
            if (tw in entries) continue
            // 不用 tw.icon 直接作为唯一来源：新 UI 下偶发为 null，或上一次未恢复干净时
            // 会拿到 BadgeIcon（导致红点常驻且不再切换）；这两种情况用插件原始图标兜底
            val current = tw.icon
            val normal = when {
                current == null || current is BadgeIcon -> fallbackIcon() ?: current
                else -> current
            } ?: continue
            entries[tw] = FlashEntry(tw, normal, BadgeIcon(normal))
        }
        val stale = entries.keys.filter { it.isDisposed || it !in alive }
        for (tw in stale) {
            entries.remove(tw)?.let { restore(it) }
        }
    }

    private fun applyIcons() {
        entries.values.forEach { entry ->
            if (entry.toolWindow.isDisposed) return@forEach
            entry.toolWindow.setIcon(if (highlight) entry.alertIcon else entry.normalIcon)
        }
    }

    /** 在工具图标右上角叠加红点徽标（白边提高深浅主题下的对比度） */
    private class BadgeIcon(private val base: Icon) : Icon {
        override fun getIconWidth(): Int = base.iconWidth
        override fun getIconHeight(): Int = base.iconHeight

        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            base.paintIcon(c, g, x, y)
            val w = base.iconWidth
            val h = base.iconHeight
            if (w <= 0 || h <= 0) return
            val d = (min(w, h) * 0.6f).coerceAtLeast(6f).coerceAtMost(min(w, h).toFloat())
            val bx = x + w - d
            val by = y.toFloat()
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = Color.WHITE
                g2.fill(Ellipse2D.Float(bx, by, d, d))
                g2.color = Color(DOT_COLOR)
                val inset = (d * 0.16f).coerceAtLeast(1f)
                g2.fill(Ellipse2D.Float(bx + inset, by + inset, d - inset * 2, d - inset * 2))
            } finally {
                g2.dispose()
            }
        }
    }
}
