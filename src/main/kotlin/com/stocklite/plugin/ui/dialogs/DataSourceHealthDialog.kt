package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.DataSourceHealthService
import com.stocklite.plugin.service.DataSourceHealthService.Effective
import com.stocklite.plugin.service.DataSourceHealthService.Health
import com.stocklite.plugin.service.DataSourceHealthService.Market
import com.stocklite.plugin.service.DataSourceHealthService.Role
import com.stocklite.plugin.service.DataSourceHealthService.SourceHealth
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.StealthName
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseEvent
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.swing.Action
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/**
 * 数据源连通性检测弹窗（工具窗口标题栏"数据源状态"图标的入口）。
 * 分股票 / 基金 / 期货 / 加密 / 全球 / 板块六个页签，每页列出该页对接的数据源及其角色，
 * 打开即后台实探一轮，逐行标注可用性、耗时与失败原因，并标出当前正在使用的源。
 */
class DataSourceHealthDialog : DialogWrapper(null, true) {

    private val testBtn = JButton(L10n.healthBtnTest)
    private val toast   = JLabel("").apply {
        font = font.deriveFont(11f)
        foreground = UiTheme.DIM_FG
    }
    private val tabs = JBTabbedPane()
    private val models = LinkedHashMap<Market, HealthTableModel>()
    private var probing = false

    init {
        title = StealthName.uiText(L10n.healthDlgTitle)
        init()
        // 先铺占位行：打开即见各页源清单，"生效中"按已有真实流量先行标出
        applyRows(DataSourceHealthService.pending())
        testBtn.addActionListener { startProbe() }
        startProbe()
    }

    /** 只读弹窗：只保留关闭按钮 */
    override fun createActions(): Array<Action> =
        arrayOf(cancelAction.also { it.putValue(Action.NAME, L10n.btnClose) })

    override fun createCenterPanel(): JComponent {
        for (market in Market.entries) {
            val model = HealthTableModel()
            models[market] = model
            tabs.addTab(StealthName.uiText(marketTitle(market)), tableOf(model))
        }
        val top = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(testBtn)
            add(toast)
        }
        val hint = JLabel(L10n.healthHint).apply {
            font = font.deriveFont(11f)
            foreground = UiTheme.DIM_FG
        }
        return JPanel(BorderLayout(0, 6)).apply {
            add(top, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
            add(hint, BorderLayout.SOUTH)
            preferredSize = Dimension(780, 460)
        }
    }

    /** 全量实探（约 21 个端点并发，最慢约 5~10 秒），回来一次性回填六页 */
    private fun startProbe() {
        if (probing) return
        probing = true
        testBtn.isEnabled = false
        toast.text = L10n.healthTesting
        ApplicationManager.getApplication().executeOnPooledThread {
            val all = DataSourceHealthService.probeAll()
            SwingUtilities.invokeLater {
                probing = false
                testBtn.isEnabled = true
                applyRows(all)
                val ok = all.values.sumOf { list -> list.count { it.health == Health.OK } }
                val total = all.values.sumOf { it.size }
                toast.text = L10n.healthCheckedAt(LocalTime.now().format(TIME_FMT)) +
                    "  ·  " + L10n.healthSummary(ok, total)
            }
        }
    }

    private fun applyRows(all: Map<Market, List<SourceHealth>>) {
        models.forEach { (market, model) -> model.setRows(all[market] ?: emptyList()) }
    }

    private fun tableOf(model: HealthTableModel): JComponent {
        val table = object : JBTable(model) {
            // 悬浮显示端点与原始错误，便于用户把信息复制给作者排查
            override fun getToolTipText(e: MouseEvent): String? {
                val row = rowAtPoint(e.point)
                if (row < 0) return null
                return tableTooltip(model.rowAt(convertRowIndexToModel(row)))
            }
        }
        table.rowHeight = 22
        table.setShowGrid(false)
        table.intercellSpacing = Dimension(0, 0)
        table.tableHeader.reorderingAllowed = false
        val widths = intArrayOf(104, 104, 96, 120, 72, 72)
        widths.forEachIndexed { i, w -> table.columnModel.getColumn(i).preferredWidth = w }
        val renderer = HealthCellRenderer()
        for (i in 0 until model.columnCount) table.columnModel.getColumn(i).cellRenderer = renderer
        return JBScrollPane(table)
    }

    private fun tableTooltip(h: SourceHealth?): String? {
        if (h == null) return null
        val url = h.def.target.url
        if (url.isEmpty()) return null
        val sb = StringBuilder(url)
        if (h.httpCode > 0) sb.append("\nHTTP ").append(h.httpCode)
        if (h.elapsedMs > 0) sb.append("  ·  ").append(h.elapsedMs).append("ms")
        if (h.health == Health.DOWN || h.health == Health.NO_DATA) {
            sb.append("\n").append(noteOf(h))
        }
        return sb.toString()
    }

    private class HealthTableModel : AbstractTableModel() {
        private val rows = mutableListOf<SourceHealth>()

        fun setRows(list: List<SourceHealth>) {
            rows.clear(); rows.addAll(list); fireTableDataChanged()
        }

        fun rowAt(i: Int): SourceHealth? = rows.getOrNull(i)

        override fun getRowCount(): Int = rows.size
        override fun getColumnCount(): Int = 7

        override fun getColumnName(column: Int): String = when (column) {
            0 -> L10n.healthColMark
            1 -> L10n.healthColActive
            2 -> L10n.healthColSource
            3 -> L10n.healthColScope
            4 -> L10n.healthColRole
            5 -> L10n.healthColLatency
            else -> L10n.healthColNote
        }

        override fun getValueAt(row: Int, column: Int): Any {
            val h = rows[row]
            return when (column) {
                0 -> when (h.health) {
                    Health.OK      -> L10n.healthOk
                    Health.NO_DATA -> L10n.healthNoData
                    Health.DOWN    -> L10n.healthDown
                    Health.PROBING -> L10n.healthProbing
                }
                1 -> when (h.effective) {
                    Effective.ACTUAL   -> L10n.healthActiveNow
                    Effective.INFERRED -> L10n.healthActiveGuess
                    Effective.NONE     -> "—"
                }
                2 -> L10n.netSourceName(h.def.id)
                3 -> L10n.healthScopeName(h.def.scope)
                4 -> roleName(h.def.role)
                5 -> if (h.health == Health.PROBING) "—" else L10n.healthLatency(h.elapsedMs)
                else -> noteOf(h)
            }
        }
    }

    private class HealthCellRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean,
            hasFocus: Boolean, row: Int, column: Int
        ): Component {
            val label = super.getTableCellRendererComponent(
                table, value, isSelected, hasFocus, row, column) as JLabel
            val h = (table.model as? HealthTableModel)?.rowAt(row)
            label.foreground = when {
                isSelected -> table.selectionForeground ?: UiTheme.TEXT_FG
                column == 0 -> when (h?.health) {
                    Health.OK      -> QuoteRenderer.GREEN
                    Health.NO_DATA -> UiTheme.WARN_FG
                    Health.DOWN    -> QuoteRenderer.RED
                    else           -> UiTheme.DIM_FG
                }
                column == 1 -> when (h?.effective) {
                    Effective.ACTUAL   -> QuoteRenderer.GREEN
                    Effective.INFERRED -> UiTheme.DIM_FG
                    else               -> UiTheme.FG_OFF
                }
                column >= 5 -> UiTheme.DIM_FG
                else -> UiTheme.TEXT_FG
            }
            return label
        }
    }

    private companion object {
        val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")
    }
}

private fun marketTitle(market: Market): String = when (market) {
    Market.STOCK  -> L10n.tabStock
    Market.FUND   -> L10n.tabFund
    Market.FUTURE -> L10n.tabFuture
    Market.CRYPTO -> L10n.tabCrypto
    Market.GLOBAL -> L10n.tabGlobal
    Market.SECTOR -> L10n.tabSector
}

private fun roleName(role: Role): String = when (role) {
    Role.PRIMARY  -> L10n.healthRolePrimary
    Role.BACKUP   -> L10n.healthRoleBackup
    Role.FALLBACK -> L10n.healthRoleFallback
    Role.ONLY     -> L10n.healthRoleOnly
}

private fun noteOf(h: SourceHealth): String = when (h.health) {
    Health.DOWN    -> L10n.healthReason(h.errorKind.name, h.httpCode, h.message)
    Health.NO_DATA -> L10n.healthNoDataNote
    else           -> ""
}
