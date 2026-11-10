package com.stocklite.plugin.service

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

data class ApiLogEntry(
    val id: Long,
    val time: String,
    val label: String,
    val method: String,       // GET / POST
    val url: String,
    val referer: String?,
    val requestBody: String?, // POST 请求体（敏感字段已脱敏）
    val success: Boolean,
    val statusCode: Int,
    val durationMs: Long,
    val responseBody: String?
)

object ApiLogger {

    private const val MAX_ENTRIES = 500
    private const val MAX_BODY_LEN = 4096

    private val entries = ArrayDeque<ApiLogEntry>()
    private var counter = 0L
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /**
     * 行情轮询会在一瞬间打多条日志。逐条 invokeLater 会把 EDT 事件队列刷满，
     * 这里合并成「一次待处理通知」：同一帧内多少条日志，监听器只回调一次。
     */
    private val notifyScheduled = AtomicBoolean(false)

    @Synchronized
    fun log(
        label: String,
        method: String,
        url: String,
        referer: String?,
        requestBody: String?,
        success: Boolean,
        statusCode: Int,
        durationMs: Long,
        body: String?
    ) {
        val truncate = { s: String? ->
            s?.let { if (it.length > MAX_BODY_LEN) it.substring(0, MAX_BODY_LEN) + "\n…(truncated)" else it }
        }
        val now = java.time.LocalTime.now()
        val entry = ApiLogEntry(
            id           = ++counter,
            time         = String.format("%02d:%02d:%02d", now.hour, now.minute, now.second),
            label        = label,
            method       = method,
            url          = url,
            referer      = referer,
            requestBody  = truncate(requestBody),
            success      = success,
            statusCode   = statusCode,
            durationMs   = durationMs,
            responseBody = truncate(body)
        )
        entries.addFirst(entry)
        while (entries.size > MAX_ENTRIES) entries.removeLast()
        notifyListeners()
    }

    @Synchronized
    fun getAll(): List<ApiLogEntry> = entries.toList()

    @Synchronized
    fun clear() {
        entries.clear()
        notifyListeners()
    }

    fun addListener(fn: () -> Unit)    { listeners.add(fn) }
    fun removeListener(fn: () -> Unit) { listeners.remove(fn) }

    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        if (!notifyScheduled.compareAndSet(false, true)) return
        SwingUtilities.invokeLater {
            notifyScheduled.set(false)
            listeners.forEach { it() }
        }
    }
}
