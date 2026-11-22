package com.stocklite.plugin.util

import java.awt.Component
import java.awt.Container
import javax.swing.AbstractButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JTable

/**
 * 隐秘模式的界面文字转换器：遍历组件树，把按钮、标签、表格表头文案经
 * StealthName.uiText 转拼音（标签页标题不在子组件里，由 StocklitePanel 单独刷）。
 *
 * 原文存在组件 clientProperty：关档/换档时无损还原；若业务方在两次刷新之间
 * 自己更新了文案（当前文本 ≠ 上次写入的），则把当前文本当作新原文，不会叠加转换。
 * 表头只改 headerValue 不动 TableModel.getColumnName——点击/悬浮逻辑靠
 * getColumnName 比对 L10n 原串识别列，不能污染。
 *
 * 标签/按钮首次遍历时挂一次 text 变更监听：行情刷新会周期性重写汇总栏、
 * 状态标签和按钮计数等动态文案，若无监听，这些文案在隐秘模式开启数秒后会
 * 退回原文；挂了监听则每次 setText 都重新按当前档位转换。
 */
object StealthChrome {

    private const val RAW     = "stocklite.stealth.raw"    // 原始文案
    private const val SHOWN   = "stocklite.stealth.shown"  // 上次由本类写入的文案
    private const val WATCHED = "stocklite.stealth.watched" // 已挂 text 监听

    fun refresh(vararg roots: Component) = roots.forEach { walk(it) }

    private fun walk(c: Component) {
        when (c) {
            is JTable -> refreshHeaders(c)
            is AbstractButton -> watchText(c, { c.text }, { c.text = it })
            is JLabel -> watchText(c, { c.text }, { c.text = it })
        }
        if (c is Container) c.components.forEach { walk(it) }
    }

    /** 转换当前文案；首次调用时挂 text 监听，让业务后续动态改写也能自动跟随隐秘档位 */
    private fun watchText(comp: JComponent, get: () -> String?, set: (String) -> Unit) {
        if (comp.getClientProperty(WATCHED) == null) {
            comp.putClientProperty(WATCHED, true)
            comp.addPropertyChangeListener("text") { applyText(comp, get(), set) }
        }
        applyText(comp, get(), set)
    }

    private fun applyText(comp: JComponent, current: String?, set: (String) -> Unit) {
        val out = syncText(comp, current) ?: return
        if (out != current) set(out)
    }

    /** 维护 raw/shown 标记并返回当前应展示的文本 */
    private fun syncText(comp: JComponent, current: String?): String? {
        if (current == null) {
            comp.putClientProperty(RAW, null)
            comp.putClientProperty(SHOWN, null)
            return null
        }
        val shown = comp.getClientProperty(SHOWN) as? String
        // 当前文本不是我们写的 → 视为业务新原文（如状态标签刷新）
        val raw = if (shown == null || current != shown) current
                  else comp.getClientProperty(RAW) as? String ?: current
        comp.putClientProperty(RAW, raw)
        return StealthName.uiText(raw).also { comp.putClientProperty(SHOWN, it) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun refreshHeaders(t: JTable) {
        val raws  = t.getClientProperty("$RAW.hdr")   as? MutableMap<Int, String> ?: HashMap()
        val shown = t.getClientProperty("$SHOWN.hdr") as? MutableMap<Int, String> ?: HashMap()
        for (i in 0 until t.columnCount) {
            val col = t.columnModel.getColumn(i)
            val cur = col.headerValue?.toString() ?: continue
            // 列显隐重建后 headerValue 回到原串，同样按新原文收养
            val raw = if (shown[i] == null || cur != shown[i]) cur else raws[i] ?: cur
            raws[i] = raw
            val out = StealthName.uiText(raw)
            shown[i] = out
            if (out != cur) col.headerValue = out
        }
        t.putClientProperty("$RAW.hdr", raws)
        t.putClientProperty("$SHOWN.hdr", shown)
        t.tableHeader?.repaint()
    }
}
