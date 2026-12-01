package com.stocklite.plugin.service

import com.intellij.util.concurrency.AppExecutorUtil
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.AlertManager
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 反馈回复气泡提醒：定时拉取本机反馈，发现作者的新回复时弹一次气泡通知。
 *
 * 每条反馈的回复只提醒一次，去重依赖 [StockliteState.feedbackReplyNotifiedIds]
 * （随共享状态持久化，跨窗口/重启保留）；设置页「我的反馈」加载时也会把已展示的
 * 回复标记为已提醒，避免用户刚在设置里看到回复又弹气泡。
 *
 * 与 UpdateChecker 相同：周期任务挂在应用级调度线程池上，随 IDE 退出自动结束，无自建线程。
 */
object FeedbackReplyWatcher {

    /** 反馈回复是低频事件，10 分钟轮询一次足够 */
    private const val CHECK_INTERVAL_MINUTES = 10L

    /** 周期任务只注册一次（多个项目窗口触发 StartupActivity 时不会重复调度） */
    private val started = AtomicBoolean(false)

    fun start() {
        if (!started.compareAndSet(false, true)) return
        AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
            // 网络请求可能阻塞数秒，不在调度线程上执行，转交应用线程池
            AppExecutorUtil.getAppExecutorService().execute { checkNow() }
        }, 1, CHECK_INTERVAL_MINUTES, TimeUnit.MINUTES)
    }

    /** 拉取并提醒尚未通知过的回复；网络/接口异常时静默忽略，等下一轮 */
    fun checkNow() {
        try {
            if (!FeedbackService.configured) return
            val items = FeedbackService.fetchMine() ?: return
            val replied = items.filter { it.reply.isNotBlank() }
            if (replied.isEmpty()) return

            val state = StockliteState.getInstance()
            if (replied.none { it.id !in state.feedbackReplyNotifiedIds }) return

            // 事务内复核并落盘：其他窗口已提醒过的回复不重复弹
            val fresh = state.mutation {
                val s = StockliteState.getInstance()
                val pending = replied.filter { it.id !in s.feedbackReplyNotifiedIds }
                if (pending.isEmpty()) null
                else {
                    pending.forEach { s.feedbackReplyNotifiedIds.add(it.id) }
                    pending
                }
            } ?: return

            val latest = fresh.maxByOrNull { it.repliedTime }
            if (!AlertManager.notifyFeedbackReply(latest?.reply.orEmpty(), fresh.size)) {
                // 通知通道不可用（极少见）：撤销标记，下一轮检查重试
                state.mutation {
                    val s = StockliteState.getInstance()
                    fresh.forEach { s.feedbackReplyNotifiedIds.remove(it.id) }
                }
            }
        } catch (_: Throwable) {}
    }
}
