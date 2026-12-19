package com.stocklite.plugin.settings

import com.intellij.openapi.application.ApplicationManager

/**
 * 预热设置页相关类，避免首次打开设置时 EDT 冷加载冻结。
 *
 * 根因：ShowSettingsUtil 在 EDT 上调用 ConfigurableEP.createElement 实例化
 * StockliteConfigurable，紧随其后的 createComponent/reset 又会触发该类及其传递依赖
 * （L10n / QuoteRenderer / StockliteState / MarketDataService / 各 Service / 对话框）
 * 的首次加载。慢盘上这一连串读 jar + 验证可让 EDT 卡住十余秒（freeze 报告里
 * "Class loading 42%、CPU 1%"正是磁盘 I/O 打满、CPU 空转的典型特征）。
 *
 * 这里在后台线程提前把这些类加载并初始化，把磁盘 I/O 移出 EDT。
 * 幂等、吞所有异常：预热失败绝不能影响设置功能本身。
 */
object SettingsPreloader {

    @Volatile
    private var warmed: Boolean = false

    /** 与 StockliteConfigurable 直接引用、或其方法体首访即加载的类。 */
    private val CLASS_NAMES = arrayOf(
        // 工具层
        "com.stocklite.plugin.util.L10n",
        "com.stocklite.plugin.util.StealthName",
        "com.stocklite.plugin.util.HttpUtil",
        "com.stocklite.plugin.util.UpdateChecker",
        // 状态层
        "com.stocklite.plugin.state.StockliteState",
        "com.stocklite.plugin.state.Models",
        "com.stocklite.plugin.state.StockliteDataStore",
        // UI 渲染 / 组件
        "com.stocklite.plugin.ui.common.QuoteRenderer",
        "com.stocklite.plugin.ui.PortfolioStatusWidget",
        // 服务层
        "com.stocklite.plugin.service.ChatService",
        "com.stocklite.plugin.service.FeedbackService",
        "com.stocklite.plugin.service.UsageStatsService",
        "com.stocklite.plugin.service.AiAnalysisService",
        "com.stocklite.plugin.service.MarketDataService",
        "com.stocklite.plugin.service.BackupService",
        "com.stocklite.plugin.service.BackupPayloadCodec",
        // 设置页内会打开的对话框
        "com.stocklite.plugin.ui.dialogs.ChatAgreementDialog",
        "com.stocklite.plugin.ui.dialogs.CloudBackupDialog",
        "com.stocklite.plugin.ui.dialogs.ImportExportDialog",
        "com.stocklite.plugin.ui.dialogs.DonateDialog",
        "com.stocklite.plugin.ui.dialogs.GlobalIndexPickerDialog",
        // 最后加载设置页本身（含其匿名内部类，initialize=true 触发 companion <clinit>）
        "com.stocklite.plugin.settings.StockliteConfigurable",
    )

    fun warmUp() {
        if (warmed) return
        synchronized(this) {
            if (warmed) return
            warmed = true
            val cl = StockliteConfigurable::class.java.classLoader
            for (name in CLASS_NAMES) {
                try {
                    Class.forName(name, true, cl)
                } catch (_: Throwable) {
                    // 单个类加载失败不影响其余预热，更不能影响设置功能
                }
            }
        }
    }

    /** 在线程池里异步预热；delayMs > 0 时先休眠，避开 IDE 启动/工具窗口构建的 I/O 高峰。 */
    fun scheduleAsync(delayMs: Long = 0L) {
        try {
            ApplicationManager.getApplication().executeOnPooledThread {
                try {
                    if (delayMs > 0) Thread.sleep(delayMs)
                    warmUp()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }
}
