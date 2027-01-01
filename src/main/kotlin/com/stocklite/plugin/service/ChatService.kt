package com.stocklite.plugin.service

import com.intellij.openapi.application.ApplicationManager
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.HttpUtil
import com.stocklite.plugin.util.L10n
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 聊天室客户端：本机身份、快照轮询、历史翻页、发言与远程配置。
 *
 * 服务端（Vercel Edge Function）负责开关、封禁、5 秒间隔与内容过滤；
 * 本类只做本地体验优化（倒计时、去重、缓存最近一次配置），所有方法均为阻塞调用，
 * 必须在后台线程执行，只有 [applyConfig] 派发监听时才切回 EDT。
 *
 * 列表接口是固定 URL 的共享快照，服务端加了 CDN 缓存；客户端 5 秒轮询即可，
 * 不需要也不应该带游标参数，否则会击穿缓存。向上翻历史走独立接口。
 */
object ChatService {

    private const val RELAY_URL = "https://fb.fanshu.xyz/api"
    // 聊天接口挂在同一个 relay 的 /rest/v1/chat/ 下，与反馈接口风格一致
    private const val CHAT_PATH = "/rest/v1/chat"
    /** 内置协议版本：远程不到 notice_version 时使用 */
    const val LOCAL_NOTICE_VERSION = "1"
    private const val SEND_INTERVAL_DEFAULT = 5

    data class ChatConfig(
        val enabled: Boolean = true,
        val intervalSec: Int = SEND_INTERVAL_DEFAULT,
        val maxLen: Int = 300,
        val noticeVersion: String = LOCAL_NOTICE_VERSION,
        val noticeText: String = "",
        val disabledReason: String = ""
    )

    data class ChatProfile(
        val deviceId: String,
        val username: String,
        val avatarSeed: String
    )

    data class ChatMessage(
        val id: String,
        val username: String,
        val avatarSeed: String,
        val content: String,
        val createdAt: Long,
        /** 消息附带图片：按 content 中 [图片] 占位标记出现顺序一一对应 */
        val images: List<ChatImage> = emptyList(),
        /** 已被发送者撤回：正文与图片不再下发，仅保留发送时间、用户名用于原地展示撤回提示 */
        val recalled: Boolean = false
    )

    data class ChatImage(
        val id: String,
        val width: Int,
        val height: Int
    )

    data class Snapshot(val config: ChatConfig, val messages: List<ChatMessage>)

    /** 服务端禁言状态；untilMs = 0 表示永久，否则为解除时间 */
    data class Ban(val reason: String, val untilMs: Long)

    sealed class SendResult {
        data class Ok(val message: ChatMessage) : SendResult()
        data class RateLimited(val retryAfterSec: Int) : SendResult()
        data class Banned(val reason: String) : SendResult()
        data class Disabled(val reason: String) : SendResult()
        /** 服务端已无本机身份（被清理/换了设备号），需重新建号后重试一次 */
        object NoProfile : SendResult()
        data class Rejected(val code: String) : SendResult()
        data class Failed(val code: Int, val detail: String?) : SendResult()
    }

    sealed class RecallResult {
        data class Ok(val message: ChatMessage) : RecallResult()
        /** 超过 2 分钟撤回时限 */
        object Expired : RecallResult()
        /** 消息不存在或不是自己发出的 */
        object NotFound : RecallResult()
        data class Failed(val code: Int) : RecallResult()
    }

    sealed class UploadResult {
        data class Ok(val image: ChatImage) : UploadResult()
        data class Banned(val reason: String) : UploadResult()
        data class Disabled(val reason: String) : UploadResult()
        object NoProfile : UploadResult()
        data class Rejected(val code: String) : UploadResult()
        data class Failed(val code: Int) : UploadResult()
    }

    @Volatile private var cachedConfig: ChatConfig? = null
    private val configListeners = CopyOnWriteArrayList<() -> Unit>()

    // ── 禁言状态 ──

    @Volatile private var ban: Ban? = null
    /** 本会话是否已向服务端确认过禁言状态；未确认时打开面板会强制查一次 */
    @Volatile private var banChecked = false

    /** 当前生效的禁言；到期自动失效，永久禁言的 untilMs = 0 */
    fun currentBan(): Ban? {
        val b = ban ?: return null
        if (b.untilMs != 0L && b.untilMs <= System.currentTimeMillis()) {
            ban = null
            return null
        }
        return b
    }

    private fun applyBan(next: Ban?) {
        val cur = currentBan()
        if (cur?.reason == next?.reason && cur?.untilMs == next?.untilMs) return
        ban = next
    }

    private fun parseBan(o: JSONObject?): Ban? {
        if (o == null) return null
        val untilRaw = o.optString("until").trim()
        val untilMs = if (untilRaw.isBlank()) 0L else parseTime(untilRaw).takeIf { it > 0L } ?: 0L
        val b = Ban(o.optString("reason"), untilMs)
        return if (b.untilMs == 0L || b.untilMs > System.currentTimeMillis()) b else null
    }

    // ── 远程开关状态 ──

    fun addConfigListener(l: () -> Unit) { configListeners.addIfAbsent(l) }
    fun removeConfigListener(l: () -> Unit) { configListeners.remove(l) }

    /** 未查询过远程配置时视为可用；查询到关闭后即使离线也保持关闭 */
    fun isRemoteEnabled(): Boolean {
        val s = StockliteState.getInstance()
        return !s.chatRemoteChecked || s.chatRemoteEnabled
    }

    /** 标签页实际可见条件：本地开启且远程未关闭 */
    fun isAvailable(): Boolean =
        StockliteState.getInstance().enableChatPanel && isRemoteEnabled()

    fun intervalSec(): Int = cachedConfig?.intervalSec ?: SEND_INTERVAL_DEFAULT
    fun maxLen(): Int = cachedConfig?.maxLen ?: 300
    fun noticeVersion(): String =
        cachedConfig?.noticeVersion?.takeIf { it.isNotBlank() } ?: LOCAL_NOTICE_VERSION
    fun noticeText(): String =
        cachedConfig?.noticeText?.takeIf { it.isNotBlank() } ?: L10n.chatNoticeText
    fun disabledReason(): String = cachedConfig?.disabledReason ?: ""

    // ── 本机身份 ──

    /** 本机聊天设备号：与反馈身份隔离，首次使用时生成并立即落盘 */
    fun deviceId(): String {
        val state = StockliteState.getInstance()
        state.chatDeviceId.takeIf { it.isNotBlank() }?.let { return it }
        synchronized(this) {
            val again = state.chatDeviceId
            if (again.isNotBlank()) return again
            val id = UUID.randomUUID().toString()
            state.mutation { state.chatDeviceId = id }
            return id
        }
    }

    /**
     * 幂等创建/返回服务端身份。用户名与头像由服务端生成，写入后不可修改；
     * 本地缓存只是展示加速，服务端消息里仍以 profile 为准。
     */
    fun ensureProfile(force: Boolean = false): ChatProfile? {
        val state = StockliteState.getInstance()
        val deviceId = deviceId()
        val cached = state.chatUsername.isNotBlank() && state.chatAvatarSeed.isNotBlank()
        // 本会话还没查过禁言状态时也走一次网络，避免重启后对已封禁账号放开输入框
        if (!force && cached && banChecked) {
            return ChatProfile(deviceId, state.chatUsername, state.chatAvatarSeed)
        }
        val base = baseUrl() ?: return null
        val (code, body) = HttpUtil.post(
            "$base$CHAT_PATH/profile", "{}", timeoutMs = 15_000,
            label = "chat-profile", headers = authHeaders(), silent = true
        )
        if (code !in 200..299 || body.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(body)
            val p = obj.optJSONObject("profile") ?: return null
            val username = p.optString("username")
            val seed = p.optString("avatar_seed")
            if (username.isBlank() || seed.isBlank()) return null
            applyBan(parseBan(obj.optJSONObject("ban")))
            banChecked = true
            val profile = ChatProfile(p.optString("device_id", deviceId), username, seed)
            if (state.chatUsername != username || state.chatAvatarSeed != seed) {
                state.mutation {
                    state.chatUsername = username
                    state.chatAvatarSeed = seed
                }
            }
            profile
        } catch (_: Exception) {
            null
        }
    }

    // ── 读取 ──

    /**
     * 拉取固定快照（最近 50 条 + 当前配置）；服务自建后实时读取，无缓存。
     * [fresh] 保留时间戳参数，兼容旧部署的缓存穿透语义。
     */
    fun fetchSnapshot(fresh: Boolean = false): Snapshot? {
        val base = baseUrl() ?: return null
        val url = if (fresh) "$base$CHAT_PATH/list?t=${System.currentTimeMillis()}"
                  else "$base$CHAT_PATH/list"
        val (code, body) = HttpUtil.getWithStatus(
            url, label = "chat-list",
            headers = authHeaders(), silent = true
        )
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            val obj = JSONObject(body)
            val cfg = parseConfig(obj.optJSONObject("config"))
            applyConfig(cfg)
            Snapshot(cfg, parseMessages(obj.optJSONArray("messages")))
        } catch (_: Exception) {
            null
        }
    }

    /** 按时间游标向上翻页；失败返回 null，空列表表示没有更早的消息 */
    fun fetchHistory(beforeCreatedAt: Long): List<ChatMessage>? {
        if (beforeCreatedAt <= 0L) return emptyList()
        val base = baseUrl() ?: return null
        val cursor = URLEncoder.encode(Instant.ofEpochMilli(beforeCreatedAt).toString(), "UTF-8")
        val (code, body) = HttpUtil.getWithStatus(
            "$base$CHAT_PATH/history?before=$cursor", label = "chat-history",
            headers = authHeaders(), silent = true
        )
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            parseMessages(JSONObject(body).optJSONArray("messages"))
        } catch (_: Exception) {
            null
        }
    }

    fun fetchConfig(): ChatConfig? {
        val base = baseUrl() ?: return null
        val (code, body) = HttpUtil.getWithStatus(
            "$base$CHAT_PATH/config", label = "chat-config",
            headers = authHeaders(), silent = true
        )
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            val cfg = parseConfig(JSONObject(body).optJSONObject("config"))
            applyConfig(cfg)
            cfg
        } catch (_: Exception) {
            null
        }
    }

    /** 启动/打开设置时后台刷新远程开关，避免阻塞 EDT */
    fun refreshConfigAsync() {
        ApplicationManager.getApplication().executeOnPooledThread {
            runCatching { fetchConfig() }
        }
    }

    // ── 发送 ──

    fun send(
        content: String,
        clientMsgId: String = UUID.randomUUID().toString(),
        imageIds: List<String> = emptyList()
    ): SendResult {
        val base = baseUrl() ?: return SendResult.Failed(-1, null)
        val json = JSONObject()
            .put("content", content)
            .put("client_msg_id", clientMsgId)
        if (imageIds.isNotEmpty()) {
            json.put("image_ids", JSONArray().also { arr -> imageIds.forEach { arr.put(it) } })
        }
        val payload = json.toString()
        val (code, body) = HttpUtil.post(
            "$base$CHAT_PATH/send", payload, timeoutMs = 15_000,
            label = "chat-send", headers = authHeaders()
        )
        val obj = try {
            if (body.isNullOrBlank()) null else JSONObject(body)
        } catch (_: Exception) {
            null
        }
        return when {
            code in 200..299 -> {
                applyBan(null)
                val msg = obj?.optJSONObject("message")?.let { parseMessage(it) }
                if (msg == null) {
                    SendResult.Failed(code, body)
                } else {
                    markSent()
                    SendResult.Ok(msg)
                }
            }
            code == 429 -> SendResult.RateLimited(
                (obj?.optInt("retry_after", intervalSec()) ?: intervalSec()).coerceIn(0, 3600)
            )
            code == 403 -> when (obj?.optString("error")) {
                "chat_disabled" -> SendResult.Disabled(obj?.optString("reason") ?: "")
                // 只有明确的 banned 才落地禁言；网关/WAF 的 403（HTML 或其它错误）按普通失败处理
                "banned" -> {
                    val banned = parseBan(obj)
                    if (banned != null) {
                        banChecked = true
                        applyBan(banned)
                        SendResult.Banned(banned.reason)
                    } else {
                        SendResult.Failed(code, body)
                    }
                }
                else -> SendResult.Failed(code, body)
            }
            code == 400 && obj?.optString("error") == "no_profile" -> SendResult.NoProfile
            code == 422 -> SendResult.Rejected(obj?.optString("error") ?: "")
            else -> SendResult.Failed(code, body)
        }
    }

    /**
     * 撤回自己发出的消息（服务端限制发送后 2 分钟内）。
     * 成功后返回服务端确认的撤回占位消息，客户端用它原地替换。
     */
    fun recallMessage(id: String): RecallResult {
        val base = baseUrl() ?: return RecallResult.Failed(-1)
        val payload = JSONObject().put("id", id).toString()
        val (code, body) = HttpUtil.post(
            "$base$CHAT_PATH/recall", payload, timeoutMs = 15_000,
            label = "chat-recall", headers = authHeaders()
        )
        val obj = try {
            if (body.isNullOrBlank()) null else JSONObject(body)
        } catch (_: Exception) {
            null
        }
        return when {
            code in 200..299 -> {
                val msg = obj?.optJSONObject("message")?.let { parseMessage(it) }
                if (msg != null) RecallResult.Ok(msg) else RecallResult.Failed(code)
            }
            code == 422 && obj?.optString("error") == "expired" -> RecallResult.Expired
            code == 404 -> RecallResult.NotFound
            else -> RecallResult.Failed(code)
        }
    }

    /**
     * 上传聊天图片（PNG / JPEG，≤512KB），返回服务端图片 id。
     * 上传成功后再随消息发送 image_ids；旧版服务端无此接口，会返回 Failed(404)。
     */
    fun uploadImage(bytes: ByteArray, mime: String, width: Int, height: Int): UploadResult {
        val base = baseUrl() ?: return UploadResult.Failed(-1)
        val payload = JSONObject()
            .put("data", Base64.getEncoder().encodeToString(bytes))
            .put("mime", mime)
            .put("width", width)
            .put("height", height)
            .toString()
        val (code, body) = HttpUtil.post(
            "$base$CHAT_PATH/image", payload, timeoutMs = 20_000,
            label = "chat-image-upload", headers = authHeaders(), silent = true
        )
        if (code !in 200..299) {
            // 上传失败才记录到 API 日志，便于排查格式/大小/限流问题（成功不刷日志）
            runCatching {
                ApiLogger.log("chat-image-upload", "POST", "$base$CHAT_PATH/image", null, null,
                    false, code, 0, body)
            }
        }
        val obj = try {
            if (body.isNullOrBlank()) null else JSONObject(body)
        } catch (_: Exception) {
            null
        }
        return when {
            code in 200..299 -> {
                val img = obj?.optJSONObject("image")
                val id = img?.optString("id").orEmpty()
                if (id.isBlank()) UploadResult.Failed(code)
                else UploadResult.Ok(
                    ChatImage(id, img?.optInt("width", width) ?: width, img?.optInt("height", height) ?: height)
                )
            }
            code == 403 -> when (obj?.optString("error")) {
                "chat_disabled" -> UploadResult.Disabled(obj.optString("reason") ?: "")
                "banned" -> UploadResult.Banned(obj.optString("reason") ?: "")
                else -> UploadResult.Failed(code)
            }
            code == 400 && obj?.optString("error") == "no_profile" -> UploadResult.NoProfile
            code == 422 -> UploadResult.Rejected(obj?.optString("error") ?: "")
            code == 429 -> UploadResult.Rejected("too_many_images")
            else -> UploadResult.Failed(code)
        }
    }

    /** 下载聊天图片原始字节；失败返回 null */
    fun fetchImageBytes(id: String): ByteArray? {
        val base = baseUrl() ?: return null
        return HttpUtil.getBytes(
            "$base$CHAT_PATH/image?id=${URLEncoder.encode(id, "UTF-8")}",
            timeoutMs = 15_000, label = "chat-image", headers = authHeaders(), silent = true
        )
    }

    /** 最近 7 天活跃成员用户名（@ 候选用）；失败返回 null，调用方可退回本地已知用户名 */
    fun fetchUsers(): List<String>? {
        val base = baseUrl() ?: return null
        val (code, body) = HttpUtil.getWithStatus(
            "$base$CHAT_PATH/users", label = "chat-users",
            headers = authHeaders(), silent = true
        )
        if (code != 200 || body.isNullOrBlank()) return null
        return try {
            val arr = JSONObject(body).optJSONArray("users") ?: return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val name = arr.optString(i).trim()
                if (name.isNotEmpty()) out.add(name)
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    /** 本地倒计时剩余秒数；服务端仍会做最终校验，客户端时钟偏移不影响正确性 */
    fun secondsUntilSend(): Int {
        val last = StockliteState.getInstance().chatLastSentAt
        if (last <= 0L) return 0
        val elapsed = ((System.currentTimeMillis() - last) / 1000L).toInt()
        return (intervalSec() - elapsed).coerceAtLeast(0)
    }

    /** 服务端返回 429 时按 retry_after 对齐本地倒计时，避免连点 */
    fun markRateLimited(retryAfterSec: Int) {
        val state = StockliteState.getInstance()
        val remain = retryAfterSec.coerceIn(0, intervalSec())
        val aligned = System.currentTimeMillis() - (intervalSec() - remain) * 1000L
        state.mutation { state.chatLastSentAt = aligned }
    }

    private fun markSent() {
        val state = StockliteState.getInstance()
        state.mutation { state.chatLastSentAt = System.currentTimeMillis() }
    }

    // ── 解析 ──

    private fun baseUrl(): String? {
        val override = System.getProperty("stocklite.chat.baseUrl")?.trim()?.trimEnd('/')
        val base = override?.takeIf { it.isNotBlank() } ?: RELAY_URL
        return base.takeIf { it.isNotBlank() }
    }

    private fun authHeaders() = mapOf("x-device-id" to deviceId())

    private fun parseConfig(o: JSONObject?): ChatConfig {
        if (o == null) return ChatConfig()
        return ChatConfig(
            enabled = o.optBoolean("enabled", true),
            intervalSec = o.optInt("interval_sec", SEND_INTERVAL_DEFAULT).coerceIn(5, 3600),
            maxLen = o.optInt("max_len", 300).coerceIn(1, 500),
            noticeVersion = o.optString("notice_version").ifBlank { LOCAL_NOTICE_VERSION },
            noticeText = o.optString("notice_text"),
            disabledReason = o.optString("disabled_reason")
        )
    }

    private fun parseMessages(arr: JSONArray?): List<ChatMessage> {
        if (arr == null) return emptyList()
        val out = ArrayList<ChatMessage>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(parseMessage(o))
        }
        return out
    }

    private fun parseMessage(o: JSONObject): ChatMessage = ChatMessage(
        id = o.optString("id"),
        username = o.optString("username").ifBlank { L10n.chatFallbackName },
        avatarSeed = o.optString("avatar_seed"),
        content = o.optString("content"),
        createdAt = parseTime(o.optString("created_at")),
        recalled = o.optBoolean("recalled", false),
        images = if (o.optBoolean("recalled", false)) emptyList() else parseImages(o.optJSONArray("images"))
    )

    private fun parseImages(arr: JSONArray?): List<ChatImage> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<ChatImage>(arr.length())
        for (i in 0 until arr.length()) {
            val img = arr.optJSONObject(i) ?: continue
            val id = img.optString("id")
            if (id.isBlank()) continue
            out.add(ChatImage(id, img.optInt("width", 0), img.optInt("height", 0)))
        }
        return out
    }

    private fun parseTime(raw: String): Long = try {
        OffsetDateTime.parse(raw).toInstant().toEpochMilli()
    } catch (_: Exception) {
        0L
    }

    /**
     * 应用远程配置：开关变化立即持久化并通知标签页/设置页；
     * 协议版本或说明变化也通知设置页刷新。网络线程调用，监听派发切回 EDT。
     */
    private fun applyConfig(cfg: ChatConfig) {
        val prev = cachedConfig
        cachedConfig = cfg
        val state = StockliteState.getInstance()
        val enabledChanged = !state.chatRemoteChecked || state.chatRemoteEnabled != cfg.enabled
        if (enabledChanged) {
            state.mutation {
                state.chatRemoteChecked = true
                state.chatRemoteEnabled = cfg.enabled
            }
        }
        val contentChanged = prev == null ||
            prev.enabled != cfg.enabled ||
            prev.intervalSec != cfg.intervalSec ||
            prev.maxLen != cfg.maxLen ||
            prev.noticeVersion != cfg.noticeVersion ||
            prev.noticeText != cfg.noticeText ||
            prev.disabledReason != cfg.disabledReason
        if (enabledChanged || contentChanged) {
            ApplicationManager.getApplication().invokeLater {
                configListeners.forEach { runCatching { it() } }
            }
        }
    }
}
