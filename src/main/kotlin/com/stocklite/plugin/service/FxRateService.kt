package com.stocklite.plugin.service

import com.intellij.openapi.application.ApplicationManager
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.CurrencyUtil
import com.stocklite.plugin.util.HttpUtil
import com.stocklite.plugin.util.L10n
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** 单一币种兑人民币汇率：cnyPerUnit = 1 单位该币种折合人民币 */
data class FxRate(
    val currency: String,
    val cnyPerUnit: Double,
    /** ONSHORE / OFFSHORE / FALLBACK / MANUAL / CACHE */
    val source: String,
    val updatedAt: Long,
    val stale: Boolean = false
)

/**
 * 汇率服务：持仓折算的唯一取数入口。
 *
 * 取值链：手动模式 → 配置值；实时模式 → 新浪外汇（在岸/离岸可选 + 港元）→ 上次成功缓存 → 手动值兜底。
 * 内存缓存 TTL 60 秒；成功结果按 5 分钟节流持久化到 StockliteState，断网/重启后仍可沿用。
 */
object FxRateService {

    fun interface Listener { fun onRatesChanged() }

    private const val TTL_MS = 60_000L
    private const val ATTEMPT_GAP_MS = 15_000L
    private const val PERSIST_MIN_INTERVAL_MS = 5 * 60_000L
    private const val STALE_AFTER_MS = 10 * 60_000L

    @Volatile private var rates: Map<String, FxRate> = emptyMap()
    @Volatile private var loaded = false
    @Volatile private var lastFetchAt = 0L
    @Volatile private var lastAttemptAt = 0L
    @Volatile private var lastPersistAt = 0L
    private val fetching = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    private fun notifyChanged() {
        listeners.forEach { runCatching { it.onRatesChanged() } }
    }

    /** 首次访问时恢复持久化缓存；实时模式下的旧缓存标记为 stale。 */
    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val st = StockliteState.getInstance()
        if (st.fxRatesJson.isBlank()) return
        runCatching {
            val obj = JSONObject(st.fxRatesJson)
            val now = System.currentTimeMillis()
            val parsed = mutableMapOf<String, FxRate>()
            for (key in obj.keys()) {
                val o = obj.optJSONObject(key) ?: continue
                val v = o.optDouble("rate", 0.0)
                if (v <= 0) continue
                val at = o.optLong("at", st.fxRatesUpdatedAt)
                parsed[key] = FxRate(
                    currency = key,
                    cnyPerUnit = v,
                    source = o.optString("source", "CACHE"),
                    updatedAt = at,
                    stale = now - at > STALE_AFTER_MS
                )
            }
            if (parsed.isNotEmpty()) rates = parsed
        }
    }

    /**
     * 换算率；CNY 恒为 1。
     * 关闭折算时按 1:1 处理以保持旧版数值口径；实时模式下查不到时回退手动配置值。
     */
    fun rateOf(currency: String): Double? {
        if (currency == CurrencyUtil.CNY) return 1.0
        val st = StockliteState.getInstance()
        if (!st.fxEnabled) return 1.0
        ensureLoaded()
        if (st.fxMode == "MANUAL") return manualRate(currency)
        val cached = rates[currency]?.cnyPerUnit
        if (cached != null) return cached
        val manual = manualRate(currency)
        if (manual == null) requestRefreshAsync()
        return manual
    }

    fun rateInfoOf(currency: String): FxRate? {
        if (currency == CurrencyUtil.CNY) return FxRate(currency, 1.0, "ONSHORE", System.currentTimeMillis())
        val st = StockliteState.getInstance()
        if (!st.fxEnabled) return null
        ensureLoaded()
        if (st.fxMode == "MANUAL") {
            val v = manualRate(currency) ?: return null
            return FxRate(currency, v, "MANUAL", System.currentTimeMillis())
        }
        return rates[currency]
    }

    private fun manualRate(currency: String): Double? {
        val st = StockliteState.getInstance()
        val v = when (currency) {
            CurrencyUtil.USD -> st.fxManualUsdCny
            CurrencyUtil.HKD -> st.fxManualHkdCny
            else -> 0.0
        }
        return v.takeIf { it > 0 }
    }

    /** 汇总行尾注，如 "USD 7.1234 · HKD 0.8503"；无可用汇率时返回空串。 */
    fun summaryText(): String {
        val st = StockliteState.getInstance()
        if (!st.fxEnabled) return ""
        val parts = listOf(CurrencyUtil.USD, CurrencyUtil.HKD).mapNotNull { c ->
            rateOf(c)?.let { "$c ${trimRate(it)}" }
        }
        return parts.joinToString(" · ")
    }

    /** 设置页状态文本：币种、汇率、来源、更新时间。 */
    fun statusText(): String {
        val st = StockliteState.getInstance()
        if (!st.fxEnabled) return L10n.fxStatusDisabled
        if (st.fxMode == "MANUAL") {
            val usd = manualRate(CurrencyUtil.USD)
            val hkd = manualRate(CurrencyUtil.HKD)
            if (usd == null && hkd == null) return L10n.fxStatusNoManual
            return buildList {
                usd?.let { add("USD/CNY $it") }
                hkd?.let { add("HKD/CNY $it") }
            }.joinToString(" · ") + "（${L10n.fxSourceManual}）"
        }
        ensureLoaded()
        val items = listOf(CurrencyUtil.USD, CurrencyUtil.HKD).map { c ->
            val info = rates[c]
            if (info == null) "${c}/CNY --（${L10n.fxStatusMissing}）"
            else "${c}/CNY ${trimRate(info.cnyPerUnit)}（${sourceText(info.source)}，${timeText(info.updatedAt)}${if (info.stale) "，" + L10n.fxSourceCache else ""}）"
        }
        return items.joinToString(" · ")
    }

    fun sourceText(source: String): String = when (source) {
        "MANUAL"   -> L10n.fxSourceManual
        "OFFSHORE" -> L10n.fxSourceOffshore
        "FALLBACK" -> L10n.fxSourceFallback
        "CACHE"    -> L10n.fxSourceCache
        "HKD"      -> L10n.fxSourceHkd
        else       -> L10n.fxSourceOnshore
    }

    private fun trimRate(v: Double): String =
        String.format(Locale.ROOT, "%.4f", v).trimEnd('0').trimEnd('.')

    private fun timeText(ms: Long): String =
        if (ms <= 0) "--" else SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

    /** 汇率新鲜可用（60 秒内拉取过） */
    fun isFresh(): Boolean = System.currentTimeMillis() - lastFetchAt < TTL_MS && rates.isNotEmpty()

    /** 后台按需刷新：用于面板首次渲染时缺汇率，避免等待轮询。 */
    fun requestRefreshAsync(force: Boolean = false) {
        val st = StockliteState.getInstance()
        if (!st.fxEnabled || st.fxMode == "MANUAL") return
        if (isFresh() && !force) return
        val now = System.currentTimeMillis()
        if (!force && now - lastAttemptAt < ATTEMPT_GAP_MS) return
        lastAttemptAt = now
        runCatching {
            ApplicationManager.getApplication().executeOnPooledThread {
                runCatching { refreshNow() }
            }
        }
    }

    /** 同步拉取一次；成功返回 true。失败保留旧缓存。 */
    fun refreshNow(): Boolean {
        val st = StockliteState.getInstance()
        if (!st.fxEnabled) return false
        if (st.fxMode == "MANUAL") {
            notifyChanged()
            return true
        }
        if (!fetching.compareAndSet(false, true)) return false
        return try {
            val offshore = st.fxRateBasis == "OFFSHORE"
            val usdCode = if (offshore) "fx_susdcnh" else "fx_susdcny"
            val raw = HttpUtil.getGbk(
                "https://hq.sinajs.cn/list=$usdCode,fx_shkdcny",
                referer = "https://finance.sina.com.cn", label = "汇率"
            )
            val parsed = raw?.let { parseRates(it) } ?: emptyMap()
            var usd = parsed[usdCode]
            var usdSource = if (offshore) "OFFSHORE" else "ONSHORE"
            if (usd == null) {
                // 主口径取不到时换另一口径兜底（在岸 ↔ 离岸）
                val alt = if (offshore) "fx_susdcny" else "fx_susdcnh"
                val rawAlt = HttpUtil.getGbk(
                    "https://hq.sinajs.cn/list=$alt",
                    referer = "https://finance.sina.com.cn", label = "汇率备源"
                )
                usd = rawAlt?.let { parseRates(it)[alt] }
                if (usd != null) usdSource = "FALLBACK"
            }
            val hkd = parsed["fx_shkdcny"]
            if (usd == null && hkd == null) return false

            val now = System.currentTimeMillis()
            val merged = rates.toMutableMap()
            usd?.let { merged[CurrencyUtil.USD] = FxRate(CurrencyUtil.USD, it, usdSource, now) }
            hkd?.let { merged[CurrencyUtil.HKD] = FxRate(CurrencyUtil.HKD, it, "HKD", now) }
            rates = merged
            lastFetchAt = now
            persist(merged, now)
            notifyChanged()
            true
        } catch (_: Exception) {
            false
        } finally {
            fetching.set(false)
        }
    }

    /** 设置页改动后调用：手动模式立即生效，实时模式清缓存并触发拉取。 */
    fun onSettingsChanged() {
        loaded = true
        lastPersistAt = 0
        val st = StockliteState.getInstance()
        if (!st.fxEnabled) {
            notifyChanged()
            return
        }
        if (st.fxMode == "MANUAL") {
            // 清掉实时缓存，避免手动值与旧实时值混用
            rates = emptyMap()
            lastFetchAt = 0
            notifyChanged()
        } else {
            lastFetchAt = 0
            notifyChanged()
            requestRefreshAsync(force = true)
        }
    }

    private fun parseRates(raw: String): Map<String, Double> {
        val out = mutableMapOf<String, Double>()
        for (m in Regex("""var hq_str_(fx_[a-z]+)="([^"]*)"""").findAll(raw)) {
            val f = m.groupValues[2].split(",")
            // f[1]=最新价 f[3]=昨收；只取最新价
            val v = f.getOrNull(1)?.toDoubleOrNull() ?: continue
            if (v > 0) out[m.groupValues[1]] = v
        }
        return out
    }

    private fun persist(current: Map<String, FxRate>, now: Long) {
        if (now - lastPersistAt < PERSIST_MIN_INTERVAL_MS) return
        lastPersistAt = now
        runCatching {
            val json = JSONObject().apply {
                current.forEach { (code, r) ->
                    put(code, JSONObject()
                        .put("rate", r.cnyPerUnit)
                        .put("source", r.source)
                        .put("at", r.updatedAt))
                }
            }.toString()
            val st = StockliteState.getInstance()
            st.mutation {
                st.fxRatesJson = json
                st.fxRatesUpdatedAt = now
            }
        }
    }
}
