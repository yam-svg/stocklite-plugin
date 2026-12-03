package com.stocklite.plugin.ui

import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidget.TextPresentation
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBScrollPane
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.util.StealthName
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseEvent
import com.intellij.util.Consumer
import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.*
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

class PortfolioStatusWidget : StatusBarWidget, TextPresentation {

    data class HoldingRow(
        val name: String, val symbol: String,
        val qty: Double, val price: Double, val cost: Double,
        val changePct: Double, val pnl: Double, val todayPnl: Double,
        /** 原币种；rate = 1 单位原币折合人民币（0 表示汇率缺失） */
        val currency: String = "CNY", val rate: Double = 1.0
    )

    companion object {
        const val ID = "StockLite.Portfolio"

        @Volatile private var totalPnl   = 0.0
        @Volatile private var todayPnl   = 0.0
        @Volatile private var totalValue = 0.0
        @Volatile private var holdings: List<HoldingRow> = emptyList()

        private val instances = CopyOnWriteArrayList<PortfolioStatusWidget>()

        fun update(totalValue: Double, totalPnl: Double, todayPnl: Double, holdings: List<HoldingRow>) {
            this.totalValue = totalValue
            this.totalPnl   = totalPnl
            this.todayPnl   = todayPnl
            this.holdings   = holdings
            SwingUtilities.invokeLater {
                instances.forEach { it.statusBar?.updateWidget(ID) }
            }
        }
    }

    private var statusBar: StatusBar? = null

    override fun ID() = ID
    override fun getPresentation(): TextPresentation = this
    override fun install(statusBar: StatusBar) { this.statusBar = statusBar; instances.add(this) }
    override fun dispose() { statusBar = null; instances.remove(this) }

    // ── TextPresentation ──

    override fun getText(): String {
        if (holdings.none { it.qty > 0 }) return ""
        // 状态栏在工具窗口组件树之外，StealthChrome 遍历不到，读取时即时转换
        return StealthName.uiText("持仓  ${Fmt.sign(totalPnl)}${Fmt.value(totalPnl)}  今日 ${Fmt.sign(todayPnl)}${Fmt.value(todayPnl)}")
    }

    override fun getTooltipText() = "${StealthName.pluginName()} 持仓概览，点击查看详情"
    override fun getAlignment()   = Component.LEFT_ALIGNMENT

    override fun getClickConsumer() = Consumer<MouseEvent> { e -> showPopover(e) }

    private fun showPopover(trigger: MouseEvent) {
        val h = holdings.filter { it.qty > 0 }
        if (h.isEmpty()) return
        val scheme = StockliteState.getInstance().colorScheme

        // ── 持仓汇总行 ──
        val summaryPanel = JPanel(FlowLayout(FlowLayout.LEFT, 12, 6))
        fun colorLabel(text: String, v: Double): JLabel {
            val lbl = JLabel(StealthName.uiText(text))  // 弹层每次点击重建，构建时取最新档位
            lbl.foreground = when {
                v > 0 -> QuoteRenderer.positiveColor(scheme) ?: lbl.foreground
                v < 0 -> QuoteRenderer.negativeColor(scheme) ?: lbl.foreground
                else  -> QuoteRenderer.FLAT
            }
            return lbl
        }
        // 摊薄口径下净投入可能为负：汇总收益率的分母只累计正成本，避免负数抵消
        val totalCost   = h.sumOf { if (it.rate > 0) (it.cost * it.qty * it.rate).coerceAtLeast(0.0) else 0.0 }
        val totalPnlPct = if (totalCost > 0) totalPnl / totalCost * 100.0 else 0.0

        summaryPanel.add(JLabel("总市值 ${Fmt.value(totalValue)}"))
        summaryPanel.add(colorLabel("总盈亏 ${Fmt.sign(totalPnl)}${Fmt.value(totalPnl)}", totalPnl))
        summaryPanel.add(colorLabel("收益率 ${Fmt.pct(totalPnlPct)}", totalPnlPct))
        summaryPanel.add(colorLabel("今日盈亏 ${Fmt.sign(todayPnl)}${Fmt.value(todayPnl)}", todayPnl))
        // 非人民币持仓按币种给出折算小计；汇率缺失时明确提示而非按 1:1 混算
        h.filter { it.currency != "CNY" }
            .groupBy { it.currency }
            .forEach { (currency, rows) ->
                val missing = rows.any { it.rate <= 0 }
                val subtitle = if (missing) "$currency 汇率缺失"
                    else "$currency 折算 ${Fmt.value(rows.sumOf { it.price * it.qty * it.rate })}"
                summaryPanel.add(JLabel(subtitle))
            }

        // ── 持仓明细表 ──
        val cols = arrayOf("名称", "代码", "币种", "现价", "成本价", "数量", "涨跌幅", "持仓盈亏", "收益率", "今日盈亏").map { StealthName.uiText(it) }.toTypedArray()
        val model = object : AbstractTableModel() {
            override fun getRowCount()    = h.size
            override fun getColumnCount() = cols.size
            override fun getColumnName(c: Int) = cols[c]
            override fun getColumnClass(c: Int) = if (c < 3) String::class.java else Double::class.java
            override fun getValueAt(row: Int, col: Int): Any = h[row].let { r ->
                when (col) {
                    0 -> StealthName.display(r.name); 1 -> r.symbol; 2 -> r.currency
                    3 -> r.price; 4 -> r.cost; 5 -> r.qty; 6 -> r.changePct
                    7 -> r.pnl
                    8 -> if (r.cost > 0 && r.qty > 0) r.pnl / (r.cost * r.qty) * 100.0 else 0.0
                    9 -> r.todayPnl
                    else -> ""
                }
            }
        }
        val table = JTable(model)
        table.setDefaultRenderer(Double::class.java, object : DefaultTableCellRenderer() {
            override fun getTableCellRendererComponent(
                t: JTable, value: Any?, sel: Boolean, focus: Boolean, row: Int, col: Int
            ): Component {
                val lbl = super.getTableCellRendererComponent(t, value, sel, focus, row, col) as JLabel
                val v   = value as? Double ?: 0.0
                lbl.horizontalAlignment = SwingConstants.CENTER
                // 成本价、数量不参与涨跌着色
                if (!sel && col != 4 && col != 5) lbl.foreground = when {
                    v > 0 -> QuoteRenderer.positiveColor(scheme) ?: t.foreground
                    v < 0 -> QuoteRenderer.negativeColor(scheme) ?: t.foreground
                    else  -> QuoteRenderer.FLAT
                }
                lbl.text = when (col) {
                    3, 4 -> Fmt.price(v)
                    5 -> Fmt.qty(v)
                    6, 8 -> Fmt.pct(v)
                    7, 9 -> if (v == 0.0) "--" else "${Fmt.sign(v)}${Fmt.value(v)}"
                    else -> Fmt.value(v)
                }
                return lbl
            }
        })
        table.setDefaultRenderer(String::class.java, DefaultTableCellRenderer())
        val centeredRenderer = DefaultTableCellRenderer().also { it.horizontalAlignment = SwingConstants.CENTER }
        table.columnModel.getColumn(1).cellRenderer = centeredRenderer
        table.columnModel.getColumn(2).cellRenderer = centeredRenderer
        table.rowHeight = 24
        table.tableHeader.reorderingAllowed = false
        table.setShowGrid(false)
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.columnModel.getColumn(0).preferredWidth = 100
        table.columnModel.getColumn(1).preferredWidth = 80
        table.columnModel.getColumn(2).preferredWidth = 56
        for (i in 3..9) table.columnModel.getColumn(i).preferredWidth = 80

        val tableHeight = minOf(h.size * 24 + table.tableHeader.preferredSize.height + 4, 280)
        val scroll = JBScrollPane(table)
        scroll.preferredSize = Dimension(820, tableHeight)

        val panel = JPanel(BorderLayout())
        panel.add(summaryPanel, BorderLayout.NORTH)
        panel.add(scroll, BorderLayout.CENTER)

        val popup = JBPopupFactory.getInstance()
            .createComponentPopupBuilder(panel, null)
            .setTitle("${StealthName.pluginName()} 持仓详情")
            .setResizable(true)
            .setMovable(true)
            .createPopup()

        popup.show(RelativePoint(trigger.component, java.awt.Point(trigger.x, 0)))
    }
}
