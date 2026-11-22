package com.stocklite.plugin.service

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.extensions.PluginId
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.HttpUtil
import org.json.JSONObject
import java.util.Timer
import java.util.TimerTask
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 匿名使用统计：IDE 启动后每 5 分钟上报一次在线心跳。
 *
 * 只上报插件版本、操作系统、IDE 类型与构建号、各行情面板的启用布尔值，不采集股票、
 * 持仓、API Key、设备文件路径等任何业务数据。设备号为独立匿名 UUID，设备删除配置
 * 后会重新生成，因此统计口径是「安装实例」而非自然人。
 *
 * 服务端为 feedback-relay 的 /telemetry/ping（Vercel Edge + Supabase service_role），
 * 失败静默，不写接口日志，不阻塞 IDE。设置页可随时关闭。
 */
class UsageStatsService : Disposable {

    private val timer = Timer("StockLite-UsageStats", true)
    private val inFlight = AtomicBoolean(false)
    private val lastPingAt = AtomicLong(0L)

    init {
        timer.schedule(object : TimerTask() {
            override fun run() = requestPing(force = true)
        }, FIRST_DELAY_MS, HEARTBEAT_MS)
    }

    /** 立即上报（设置保存后调用）；非强制模式受最小间隔限制，避免频繁开设置页刷请求 */
    fun requestPing(force: Boolean = false) {
        if (!StockliteState.getInstance().enableUsageStats) return
        if (!force && System.currentTimeMillis() - lastPingAt.get() < MIN_INTERVAL_MS) return
        if (!inFlight.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                sendPing()
            } catch (_: Exception) {
                // 统计失败不影响任何功能，下一轮心跳自动重试
            } finally {
                inFlight.set(false)
            }
        }
    }

    private fun sendPing() {
        val state = StockliteState.getInstance()
        if (!state.enableUsageStats) return
        // 新装首次上报（老用户升级时 hadPersistedConfig 已置位，不计入新增）
        val newInstall = !state.usageStatsFirstPingDone && !state.hadPersistedConfig
        val payload = JSONObject()
            .put("device_id", usageDeviceId())
            .put("version", pluginVersion())
            .put("os", osName())
            .put("ide", ideProduct())
            .put("ide_build", ideBuild())
            .put("language", state.language)
            .put("new_install", newInstall)
            .put("panels", panelSnapshot(state))
        val (code, _) = HttpUtil.post(
            "$RELAY_URL$PING_PATH", payload.toString(),
            timeoutMs = 10_000, label = "usage-ping", silent = true
        )
        if (code in 200..299) {
            lastPingAt.set(System.currentTimeMillis())
            if (!state.usageStatsFirstPingDone) {
                state.mutation { state.usageStatsFirstPingDone = true }
            }
        }
    }

    private fun usageDeviceId(): String {
        val state = StockliteState.getInstance()
        state.usageStatsDeviceId.takeIf { it.isNotBlank() }?.let { return it }
        synchronized(this) {
            state.usageStatsDeviceId.takeIf { it.isNotBlank() }?.let { return it }
            val id = UUID.randomUUID().toString()
            state.mutation { state.usageStatsDeviceId = id }
            return id
        }
    }

    private fun panelSnapshot(state: StockliteState): JSONObject = JSONObject()
        .put("stock", true)
        .put("fund", state.enableFundPanel)
        .put("future", state.enableFuturePanel)
        .put("global", state.enableGlobalPanel)
        .put("crypto", state.enableCryptoPanel)
        .put("sector", state.enableSectorPanel)
        .put("shortTerm", state.enableShortTermPanel)
        .put("ipo", state.enableIpoPanel)
        .put("usMarket", state.enableUsMarketPanel)
        .put("apiLog", state.enableApiLogPanel)
        .put("chat", state.enableChatPanel)

    private fun pluginVersion(): String = runCatching {
        PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID))?.version
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "unknown"

    private fun osName(): String =
        System.getProperty("os.name")?.trim()?.take(24).orEmpty().ifBlank { "unknown" }

    private fun ideBuild(): String = runCatching {
        ApplicationInfo.getInstance().build.asString()
    }.getOrNull()?.take(32).orEmpty()

    /** IDE 产品代码，如 IC / IU / WS / PY / GO */
    private fun ideProduct(): String = runCatching {
        ApplicationInfo.getInstance().build.productCode
    }.getOrNull()?.trim()?.take(16).orEmpty().ifBlank { "unknown" }

    override fun dispose() {
        timer.cancel()
    }

    companion object {
        private const val PLUGIN_ID = "com.stocklite.plugin"
        private const val RELAY_URL = "https://fb.fanshu.xyz/api"
        private const val PING_PATH = "/rest/v1/telemetry/ping"
        private const val FIRST_DELAY_MS = 15_000L
        private const val HEARTBEAT_MS = 5 * 60_000L
        private const val MIN_INTERVAL_MS = 60_000L

        fun getInstance(): UsageStatsService =
            ApplicationManager.getApplication().getService(UsageStatsService::class.java)
    }
}
