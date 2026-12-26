package com.stocklite.plugin.ui

import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager

/**
 * 可换行的流式布局：按当前可用宽度计算真实行数与首选高度，避免 FlowLayout 放在
 * BorderLayout.NORTH 里换行后高度不撑开、后续行被父容器裁剪的问题。
 */
internal class WrapFlowLayout(private val hgap: Int, private val vgap: Int) : LayoutManager {

    override fun addLayoutComponent(name: String, comp: Component) {}
    override fun removeLayoutComponent(comp: Component) {}

    override fun preferredLayoutSize(target: Container): Dimension = synchronized(target.treeLock) {
        val ins = target.insets
        val avail = availableWidth(target)
        var x = 0
        var y = vgap
        var rowHeight = 0
        var maxRowWidth = 0
        for (c in target.components) {
            if (!c.isVisible) continue
            val ps = c.preferredSize
            if (x > 0 && x + ps.width > avail) {
                if (x - hgap > maxRowWidth) maxRowWidth = x - hgap
                x = 0
                y += rowHeight + vgap
                rowHeight = 0
            }
            x += ps.width + hgap
            if (ps.height > rowHeight) rowHeight = ps.height
        }
        if (x > 0 && x - hgap > maxRowWidth) maxRowWidth = x - hgap
        val height = y + rowHeight + vgap
        Dimension(maxRowWidth + ins.left + ins.right, height + ins.top + ins.bottom)
    }

    override fun minimumLayoutSize(target: Container): Dimension = synchronized(target.treeLock) {
        val ins = target.insets
        var maxW = 0
        for (c in target.components) {
            if (!c.isVisible) continue
            val w = c.preferredSize.width
            if (w > maxW) maxW = w
        }
        Dimension(maxW + ins.left + ins.right, preferredLayoutSize(target).height)
    }

    override fun layoutContainer(target: Container) {
        synchronized(target.treeLock) {
            val ins = target.insets
            val avail = (target.width - ins.left - ins.right).coerceAtLeast(1)
            var x = ins.left
            var y = ins.top + vgap
            var rowHeight = 0
            for (c in target.components) {
                if (!c.isVisible) continue
                val ps = c.preferredSize
                val advance = x - ins.left
                if (advance > 0 && advance + ps.width > avail) {
                    x = ins.left
                    y += rowHeight + vgap
                    rowHeight = 0
                }
                c.setBounds(x, y, ps.width, ps.height)
                x += ps.width + hgap
                if (ps.height > rowHeight) rowHeight = ps.height
            }
        }
    }

    private fun availableWidth(target: Container): Int {
        val ins = target.insets
        var p = target.parent
        while (p != null) {
            if (p.width > 0) {
                val pi = p.insets
                return (p.width - pi.left - pi.right - ins.left - ins.right).coerceAtLeast(1)
            }
            p = p.parent
        }
        if (target.width > 0) return (target.width - ins.left - ins.right).coerceAtLeast(1)
        return Int.MAX_VALUE / 4
    }
}
