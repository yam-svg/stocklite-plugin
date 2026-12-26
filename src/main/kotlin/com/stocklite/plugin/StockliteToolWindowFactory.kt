package com.stocklite.plugin

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.Disposable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.ui.content.ContentFactory
import com.stocklite.plugin.service.StealthTitleService
import com.stocklite.plugin.settings.SettingsPreloader
import com.stocklite.plugin.settings.StockliteConfigurable
import com.stocklite.plugin.ui.StocklitePanel
import com.stocklite.plugin.ui.dialogs.DataSourceHealthDialog
import com.stocklite.plugin.ui.dialogs.OnboardingDialog
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.StealthName

class StockliteToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        // 自定义插件名立即生效（启动时可能尚未创建内容，这里补一次）
        StealthTitleService.getInstance().applyTo(project)

        val panel = StocklitePanel()
        // 内容保持空名：新 UI 下内容显示名会单独渲染成标题，非空时会与 stripeTitle 重复
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
        // 内容销毁时释放面板在 ApiLogger/State 里的监听，防止重开工具窗口后旧面板堆积空转
        Disposer.register(content, Disposable { panel.dispose() })

        // 新手指引按钮（?）：常驻入口，随时可重看隐藏功能清单
        val guideAction = object : AnAction(
            "Guide",
            "Open the beginner guide",
            AllIcons.General.ContextHelp
        ) {
            override fun update(e: AnActionEvent) {
                val name = StealthName.pluginName()
                e.presentation.text = "$name Guide"
                e.presentation.description = "Open the $name guide"
                e.presentation.isEnabled = true
            }
            override fun actionPerformed(e: AnActionEvent) {
                OnboardingDialog(project, panel, panel.currentComponent()).show()
            }
        }

        // 数据源连通性检测：位于"指引"左侧，随时确认各页行情源在当前网络下是否可用
        val healthAction = object : AnAction(
            "Data Source Status",
            "Check data source connectivity per tab",
            AllIcons.General.InspectionsOK
        ) {
            override fun update(e: AnActionEvent) {
                e.presentation.text = "${StealthName.pluginName()} ${L10n.healthActionText}"
                e.presentation.description = L10n.healthActionDesc
                e.presentation.isEnabled = true
            }
            override fun actionPerformed(e: AnActionEvent) {
                DataSourceHealthDialog().show()
            }
        }

        // 隐秘模式快捷开关（👁）：点击循环 关闭→全拼→首字母→关闭，配合设置页三态单选
        fun stealthState() = com.stocklite.plugin.state.StockliteState.getInstance()
        val stealthAction = object : AnAction(
            "Stealth Mode",
            "Cycle stealth mode: off -> full pinyin -> pinyin initials",
            AllIcons.Actions.Show
        ) {
            override fun update(e: AnActionEvent) {
                val tip = when (stealthState().stealthMode) {
                    "FULL" -> "Stealth: FULL pinyin (click -> initials)"
                    "ABBR" -> "Stealth: INITIALS (click -> off)"
                    else   -> "Stealth: off (click -> full pinyin)"
                }
                e.presentation.text = "${StealthName.pluginName()} Stealth Mode"
                e.presentation.description = tip
                e.presentation.isEnabled = true
            }
            override fun actionPerformed(e: AnActionEvent) {
                val st = stealthState()
                // 事务内读改写，避免另一窗口并发写入把切换结果覆盖回去
                st.mutation { st.stealthMode = com.stocklite.plugin.util.StealthName.cycle(st.stealthMode) }
                st.notifyStealthChanged()
            }
        }

        // 在工具窗口标题栏右侧添加设置齿轮按钮
        val settingsAction = object : AnAction(
            "Settings",
            "Open settings",
            AllIcons.General.Settings
        ) {
            override fun update(e: AnActionEvent) {
                val name = StealthName.pluginName()
                e.presentation.text = "$name Settings"
                e.presentation.description = "Open $name settings"
                e.presentation.isEnabled = true
            }
            override fun actionPerformed(e: AnActionEvent) {
                ShowSettingsUtil.getInstance()
                    .showSettingsDialog(project, StockliteConfigurable::class.java)
            }
        }

        (toolWindow as? ToolWindowEx)?.setTitleActions(
            listOf(healthAction, guideAction, stealthAction, settingsAction))

        // 后台预热设置页类：用户点开工具窗口后很可能马上点齿轮，提前把冷加载的磁盘 I/O
        // 移出 EDT，避免首次打开设置时卡顿十余秒。幂等，失败无副作用。
        SettingsPreloader.scheduleAsync()
    }
}
