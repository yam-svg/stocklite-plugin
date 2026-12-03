package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.UIUtil
import com.stocklite.plugin.settings.StockliteConfigurable
import com.stocklite.plugin.ui.StocklitePanel
import com.stocklite.plugin.util.L10n
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.Action
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants
import javax.swing.SwingUtilities

/**
 * 分标签页的新手指引：把藏在右键菜单、特定列点击、默认关闭开关后面的功能
 * 按当前 Tab 分组展示，"去看看"直达对应标签页或设置页。
 * 入口：工具窗口标题栏 ? 按钮，打开时自动定位到当前选中的标签页。
 */
class OnboardingDialog(
    private val project: Project,
    private val root: StocklitePanel,
    private val initialComponent: JComponent? = null
) : DialogWrapper(true) {

    init {
        title = L10n.onbTitle
        isResizable = true
        init()
    }

    /** 只读清单无"确定"语义，只保留关闭按钮（按钮文案与其余对话框一致） */
    override fun createActions(): Array<Action> =
        arrayOf(cancelAction.also { it.putValue(Action.NAME, L10n.btnClose) })

    private fun openSettings(): () -> Unit = {
        ShowSettingsUtil.getInstance().showSettingsDialog(project, StockliteConfigurable::class.java)
    }

    /** 跳转标签页；目标页因功能开关未启用而不在选项卡中时，降级为打开设置页引导开启 */
    private fun tabJump(target: JComponent): () -> Unit = {
        if (!root.selectTab(target)) openSettings()()
    }

    private data class Tip(
        val title: String,
        val detail: String,
        val buttonLabel: String? = null,
        val jump: (() -> Unit)? = null
    )

    /** [component] 用于把当前标签页映射到对应指引页；通用页为 null */
    private data class Page(
        val title: String,
        val component: JComponent?,
        val tips: List<Tip>
    )

    private fun pages(): List<Page> = listOf(
        Page(L10n.onbTabGeneral, null, listOf(
            Tip(L10n.onbN1, L10n.onbN1Tip, L10n.onbBtnSettings, openSettings()),
            Tip(L10n.onbN2, L10n.onbN2Tip, L10n.onbBtnSettings, openSettings()),
            Tip(L10n.onbN3, L10n.onbN3Tip, L10n.onbBtnSettings, openSettings()),
            Tip(L10n.onbN4, L10n.onbN4Tip, L10n.onbBtnSettings, openSettings()),
            Tip(L10n.onbN5, L10n.onbN5Tip, L10n.onbBtnSettings, openSettings()),
        )),
        Page(L10n.onbTabStock, root.stockPanel, listOf(
            Tip(L10n.onbS1,  L10n.onbS1Tip,  L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS2,  L10n.onbS2Tip,  L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS3,  L10n.onbS3Tip,  L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS4,  L10n.onbS4Tip,  L10n.onbBtnSettings, openSettings()),
            Tip(L10n.onbS5,  L10n.onbS5Tip,  L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS6,  L10n.onbS6Tip,  L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS7,  L10n.onbS7Tip,  L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS8,  L10n.onbS8Tip,  L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS9,  L10n.onbS9Tip,  L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS10, L10n.onbS10Tip, L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS11, L10n.onbS11Tip, L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS12, L10n.onbS12Tip, L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS13, L10n.onbS13Tip, L10n.onbBtnStockTab, tabJump(root.stockPanel)),
            Tip(L10n.onbS14, L10n.onbS14Tip, L10n.onbBtnStockTab, tabJump(root.stockPanel)),
        )),
        Page(L10n.onbTabGlobal, root.globalPanel, listOf(
            Tip(L10n.onbG1, L10n.onbG1Tip, L10n.onbBtnGlobalTab, tabJump(root.globalPanel)),
            Tip(L10n.onbG2, L10n.onbG2Tip, L10n.onbBtnGlobalTab, tabJump(root.globalPanel)),
            Tip(L10n.onbG3, L10n.onbG3Tip, L10n.onbBtnGlobalTab, tabJump(root.globalPanel)),
            Tip(L10n.onbG4, L10n.onbG4Tip, L10n.onbBtnGlobalTab, tabJump(root.globalPanel)),
            Tip(L10n.onbG5, L10n.onbG5Tip, L10n.onbBtnGlobalTab, tabJump(root.globalPanel)),
            Tip(L10n.onbG6, L10n.onbG6Tip, L10n.onbBtnGlobalTab, tabJump(root.globalPanel)),
            Tip(L10n.onbG7, L10n.onbG7Tip, L10n.onbBtnGlobalTab, tabJump(root.globalPanel)),
            Tip(L10n.onbG8, L10n.onbG8Tip, L10n.onbBtnSettings, openSettings()),
        )),
        Page(L10n.onbTabFund, root.fundPanel, listOf(
            Tip(L10n.onbF1, L10n.onbF1Tip, L10n.onbBtnFundTab, tabJump(root.fundPanel)),
            Tip(L10n.onbF2, L10n.onbF2Tip, L10n.onbBtnFundTab, tabJump(root.fundPanel)),
        )),
        Page(L10n.onbTabFuture, root.futurePanel, listOf(
            Tip(L10n.onbU1, L10n.onbU1Tip, L10n.onbBtnFutureTab, tabJump(root.futurePanel)),
            Tip(L10n.onbU2, L10n.onbU2Tip, L10n.onbBtnFutureTab, tabJump(root.futurePanel)),
        )),
        Page(L10n.onbTabIpo, root.ipoPanel, listOf(
            Tip(L10n.onbI1, L10n.onbI1Tip, L10n.onbBtnIpoTab, tabJump(root.ipoPanel)),
            Tip(L10n.onbI2, L10n.onbI2Tip, L10n.onbBtnIpoTab, tabJump(root.ipoPanel)),
        )),
        Page(L10n.onbTabSector, root.sectorPanel, listOf(
            Tip(L10n.onbC1, L10n.onbC1Tip, L10n.onbBtnSectorTab, tabJump(root.sectorPanel)),
            Tip(L10n.onbC2, L10n.onbC2Tip, L10n.onbBtnSectorTab, tabJump(root.sectorPanel)),
        )),
    )

    override fun createCenterPanel(): JComponent {
        val allPages = pages()
        val tabs = JBTabbedPane()
        allPages.forEach { tabs.addTab(it.title, pagePanel(it)) }
        val initialIndex = allPages.indexOfFirst {
            it.component != null && it.component === initialComponent
        }
        tabs.selectedIndex = if (initialIndex >= 0) initialIndex else 0

        val intro = JLabel("<html><body style='width:600px'>${L10n.onbIntro}</body></html>").apply {
            foreground = UIUtil.getLabelDisabledForeground()
            border = BorderFactory.createEmptyBorder(0, 8, 8, 8)
        }
        return JPanel(BorderLayout()).apply {
            add(intro, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
            preferredSize = Dimension(680, 520)
        }
    }

    /** 每页独立滚动，避免股票页 14 条把对话框撑得过高或压缩行高 */
    private fun pagePanel(page: Page): JComponent {
        val list = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = BorderFactory.createEmptyBorder(8, 6, 8, 6)
        }
        page.tips.forEach { tip ->
            list.add(row(tip))
            list.add(Box.createVerticalStrut(6))
        }
        list.add(Box.createVerticalGlue())
        return JBScrollPane(list).apply {
            border = BorderFactory.createEmptyBorder()
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
        }
    }

    /** 单条指引：标题+说明压进同一个 HTML JLabel；行高锁死首选高度，滚动时不被压缩 */
    private fun row(tip: Tip): JComponent {
        val row = JPanel(BorderLayout(10, 0)).apply {
            border = BorderFactory.createEmptyBorder(6, 6, 6, 6)
        }
        val label = JLabel(
            "<html><body style='width:510px'>" +
            "<b>${tip.title}</b><br>" +
            "<span style='color:#8a8a8a'>${tip.detail}</span>" +
            "</body></html>"
        )
        row.add(label, BorderLayout.CENTER)

        if (tip.buttonLabel != null && tip.jump != null) {
            val btn = JButton(tip.buttonLabel)
            btn.addActionListener {
                close(0)
                SwingUtilities.invokeLater { tip.jump() }
            }
            row.add(btn, BorderLayout.EAST)
        }

        val h = row.preferredSize.height.coerceAtLeast(48)
        row.minimumSize = Dimension(0, h)
        row.maximumSize = Dimension(Int.MAX_VALUE, h)
        return row
    }
}
