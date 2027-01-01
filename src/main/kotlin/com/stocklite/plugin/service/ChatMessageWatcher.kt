package com.stocklite.plugin.service

import com.intellij.util.concurrency.AppExecutorUtil
import com.stocklite.plugin.state.StockliteState
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 聊天室新消息提醒后台检查：开启「新消息图标闪烁提醒」后定时拉取快照，
 * 发现他人新消息时让工具窗口图标闪烁。
 *
 * 已读基线仅保存在本次 IDE 会话内：首次成功拉取只建立基线不提醒，
 * 重启后也不会补弹离线期间的历史消息；聊天页可见时由其自身轮询并标记已读，
 * 后台不再重复请求。
 */
object ChatMessageWatcher {

    /** 与服务端快照的 s-maxage=5 CDN 缓存对齐，尽量缩短新消息到提醒的延迟 */
    private const val CHECK_INTERVAL_SECONDS = 5L
    private const val MAX_SEEN_IDS = 500

    private val started = AtomicBoolean(false)
    /** 当前正在展示聊天页的面板（多窗口各持一个 token） */
    private val viewers = ConcurrentHashMap.newKeySet<Any>()

    private var baselineReady = false
    private val seenIds = LinkedHashSet<String>()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
            // 网络请求可能阻塞数秒，不在调度线程上执行，转交应用线程池
            AppExecutorUtil.getAppExecutorService().execute { checkNow() }
        }, 3, CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS)
    }

    /** 聊天页展示状态由面板维护：展示时面板会自行轮询并把消息标记为已读 */
    fun setViewing(token: Any, viewing: Boolean) {
        if (viewing) {
            viewers.add(token)
            ChatToolWindowFlasher.stop()
        } else {
            viewers.remove(token)
        }
    }

    private fun isViewing(): Boolean = viewers.isNotEmpty()

    /** 关闭/开启提醒时重置基线：重新开启后只提醒开启之后到达的新消息 */
    @Synchronized
    fun resetBaseline() {
        baselineReady = false
        seenIds.clear()
    }

    /** 聊天页已展示或本人已发出的消息均视为已读 */
    @Synchronized
    fun markSeen(messages: Collection<ChatService.ChatMessage>) {
        if (messages.isEmpty()) return
        baselineReady = true
        messages.forEach { addSeen(it.id) }
    }

    private fun addSeen(id: String) {
        if (id.isBlank() || !seenIds.add(id)) return
        if (seenIds.size > MAX_SEEN_IDS) {
            val it = seenIds.iterator()
            if (it.hasNext()) {
                it.next()
                it.remove()
            }
        }
    }

    private fun checkNow() {
        try {
            if (isViewing()) return
            val state = StockliteState.getInstance()
            if (!state.enableChatMessageNotify || !state.enableChatPanel) return
            if (!ChatService.isRemoteEnabled()) return
            // 协议版本校验放在快照之后：快照自带 config，避免刚启动时 cachedConfig 未就绪
            // 而本地已同意过非默认版本导致本检查永久提前返回、提醒完全不触发
            // 需要本机用户名过滤自己发的消息；身份未缓存时补查一次
            if (state.chatUsername.isBlank()) runCatching { ChatService.ensureProfile() }
            val snap = ChatService.fetchSnapshot() ?: return
            if (state.chatNoticeAcceptedVersion != snap.config.noticeVersion) return
            if (!snap.config.enabled || isViewing()) return
            val self = StockliteState.getInstance().chatUsername
            if (collectNew(snap.messages, self)) ChatToolWindowFlasher.start()
        } catch (_: Throwable) {}
    }

    @Synchronized
    private fun collectNew(messages: List<ChatService.ChatMessage>, selfUsername: String): Boolean {
        val valid = messages.filter { it.id.isNotBlank() }
        if (valid.isEmpty()) return false
        if (!baselineReady) {
            baselineReady = true
            valid.forEach { addSeen(it.id) }
            return false
        }
        val hasNew = valid.any {
            it.id !in seenIds && (selfUsername.isBlank() || it.username != selfUsername)
        }
        valid.forEach { addSeen(it.id) }
        return hasNew
    }
}
