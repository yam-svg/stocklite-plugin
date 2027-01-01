package com.stocklite.plugin

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.StartupActivity
import com.stocklite.plugin.service.BreadthWatcherService
import com.stocklite.plugin.service.ChatMessageWatcher
import com.stocklite.plugin.service.FeedbackReplyWatcher
import com.stocklite.plugin.service.ForecastWatcherService
import com.stocklite.plugin.service.FundNavWatcherService
import com.stocklite.plugin.service.FxWatcherService
import com.stocklite.plugin.service.PortfolioWatcherService
import com.stocklite.plugin.service.StealthTitleService
import com.stocklite.plugin.service.StockAlertWatcherService
import com.stocklite.plugin.service.UsageStatsService
import com.stocklite.plugin.settings.SettingsPreloader
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.AlertManager
import com.stocklite.plugin.util.UpdateChecker

/**
 * IDE 启动时（首个项目打开后）触发后台监听服务实例化。
 *
 * ApplicationService 默认懒加载：只有代码显式调用 getService() 才会实例化。
 * 本类通过 postStartupActivity 在项目打开时访问两个服务，
 * 触发其 init 块执行（启动轮询计时器），
 * 使价格提醒与基金净值通知在面板不打开的情况下也能正常工作。
 */
class StockliteStartupActivity : StartupActivity.DumbAware {
    override fun runActivity(project: Project) {
        val app = ApplicationManager.getApplication()
        // 仅访问服务以触发实例化；init 块内的 Timer 负责后续轮询
        app.getService(FundNavWatcherService::class.java)
        app.getService(StockAlertWatcherService::class.java)
        app.getService(PortfolioWatcherService::class.java)
        app.getService(FxWatcherService::class.java)
        app.getService(BreadthWatcherService::class.java)
        app.getService(ForecastWatcherService::class.java)

        // 聊天室仅新安装默认打开：老用户升级保持原有开关，新装用户关闭后也不再自动开启
        enableChatTabByDefaultForNewInstall()

        // 自定义插件名：实例化服务注册监听，并把本次打开的窗口标题切到持久化的显示名
        app.getService(StealthTitleService::class.java).applyTo(project)

        // 新手指引入口气泡：仅新安装首次启动出现一次。
        // 新老用户以 hadPersistedConfig 判定（老用户升级时 stocklite.xml 存在、loadState 会置位），
        // 不能用"数据是否为空"——面板的内置数据播种同样会写入数据。
        showOnboardingHintOnceForNewUsers()

        // 新版本气泡提醒：启动即查一次，之后每 4 小时后台复查；每个版本只提醒一次
        UpdateChecker.start()

        // 反馈回复气泡提醒：每 10 分钟后台检查一次；每条反馈的回复只提醒一次
        FeedbackReplyWatcher.start()

        // 聊天新消息提醒：开启后后台定时检查，发现新消息时闪烁工具窗口图标
        ChatMessageWatcher.start()

        // 匿名使用统计：启动后延时上报一次，之后每 5 分钟心跳；关闭时服务内部直接跳过
        app.getService(UsageStatsService::class.java)

        // 设置页类预热：避开 IDE 启动 I/O 高峰后在后台加载，确保用户首次打开
        // 设置（无论从齿轮还是 IDE 设置入口）时 EDT 不再承担冷加载的磁盘开销。
        SettingsPreloader.scheduleAsync(delayMs = 12_000)
    }

    private fun enableChatTabByDefaultForNewInstall() {
        val state = StockliteState.getInstance()
        if (!state.shouldEnableChatTabByDefault()) return
        val changed = state.mutation {
            if (!state.shouldEnableChatTabByDefault()) return@mutation false
            state.chatAutoEnabledOnce = true
            val wasEnabled = state.enableChatPanel
            state.enableChatPanel = true
            !wasEnabled
        }
        if (changed) {
            // 状态事务在启动线程执行，标签页同步需要回到 EDT
            ApplicationManager.getApplication().invokeLater {
                state.notifyFeatureToggleChanged()
            }
        }
    }

    private fun showOnboardingHintOnceForNewUsers() {
        val state = StockliteState.getInstance()
        if (state.onboardingHintShown) return
        val shouldShow = !state.hadPersistedConfig
        // 事务内复核置位，避免两窗口同时首次启动各弹一次、且标记被并发覆盖丢失
        state.mutation {
            if (state.onboardingHintShown) return@mutation
            state.onboardingHintShown = true
        }
        if (shouldShow) AlertManager.notifyOnboardingHint()
    }
}
