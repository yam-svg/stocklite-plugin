package com.stocklite.plugin.util

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.intellij.util.concurrency.AppExecutorUtil
import com.stocklite.plugin.state.StockliteState
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 新版本检查：启动后立即查询一次 JetBrains Marketplace 的最新版本，之后每 4 小时后台复查，
 * 若高于当前安装版本则发一次气泡通知；每个版本只提醒一次。
 *
 * 去重依赖 [StockliteState.lastNotifiedUpdateVersion]（随共享状态持久化），
 * 写入走 mutation 事务，多窗口同时启动也只会有一个窗口弹提醒。
 * 周期任务挂在平台的应用级调度线程池上，随 IDE 退出自动结束，无自建线程。
 */
object UpdateChecker {

    private const val PLUGIN_ID = "com.stocklite.plugin"
    private const val LATEST_UPDATE_API = "https://plugins.jetbrains.com/api/plugins/32115/updates?size=1"

    /** 复查间隔：几小时一次，IDE 长期不重启也能收到提醒 */
    private const val CHECK_INTERVAL_HOURS = 4L

    /** 周期任务只注册一次（多个项目窗口触发 StartupActivity 时不会重复调度） */
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
            // 网络请求最长 10 秒，不在调度线程上阻塞，转交应用线程池执行
            AppExecutorUtil.getAppExecutorService().execute { checkIfEnabled() }
        }, 0, CHECK_INTERVAL_HOURS, TimeUnit.HOURS)
    }

    /** 设置页重新打开开关时立即补查一次，不必等下一轮周期 */
    fun checkNowAsync() {
        AppExecutorUtil.getAppExecutorService().execute { checkIfEnabled() }
    }

    /** 开关关闭时本次跳过；重新打开后下一轮周期检查自动恢复生效 */
    private fun checkIfEnabled() {
        // 网络不可达 / 接口异常时静默忽略，等下一轮
        try {
            if (!StockliteState.getInstance().enableUpdateNotify) return
            checkNow()
        } catch (_: Throwable) {}
    }

    fun checkNow() {
        val current = currentVersion() ?: return
        val body = HttpUtil.get(LATEST_UPDATE_API, label = "版本更新检查") ?: return
        // 接口返回按发布时间倒序的数组，第一项即最新版本
        val latest = Regex("\"version\"\\s*:\\s*\"([^\"]+)\"")
            .find(body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (!isNewer(latest, current)) return

        // 事务内复核并落盘：其他窗口已经提醒过的版本不再重复弹
        val firstTime = StockliteState.getInstance().mutation {
            val state = StockliteState.getInstance()
            if (state.lastNotifiedUpdateVersion == latest) false
            else { state.lastNotifiedUpdateVersion = latest; true }
        }
        if (!firstTime) return
        if (!AlertManager.notifyNewVersion(latest, current)) {
            // 通知通道不可用（极少见）：撤销标记，下一轮检查重试
            StockliteState.getInstance().mutation {
                val state = StockliteState.getInstance()
                if (state.lastNotifiedUpdateVersion == latest) state.lastNotifiedUpdateVersion = ""
            }
        }
    }

    fun currentVersion(): String? =
        PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID))?.version

    fun marketplaceUrl(): String = "https://plugins.jetbrains.com/plugin/32115-stocklite/versions"

    /** 数字段比较，忽略 "-SNAPSHOT" 等后缀，缺失段按 0 计（1.23 == 1.23.0） */
    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.trim().substringBefore('-').split('.')
            .map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val diff = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (diff != 0) return diff > 0
        }
        return false
    }
}
