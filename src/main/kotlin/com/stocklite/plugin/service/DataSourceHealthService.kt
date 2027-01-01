package com.stocklite.plugin.service

import com.stocklite.plugin.util.HttpUtil
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 数据源连通性检测（工具窗口标题栏"数据源状态"图标背后的能力层）。
 *
 * 设计要点：
 * - 端点与判定口径与行情层同源：全球指数 7 个源直接复用 [MarketDataService.globalProbeTargets]，
 *   不重复维护 URL，也不会出现"弹窗说可用、面板取不到数"的两套结论。
 * - 探测走 [HttpUtil.probe]（独立短超时 + 异常分类），与行情层 [HttpUtil.get] 的长超时解耦。
 * - 只读不写：不触碰 MarketDataService 的 srcDownUntil / srcProbeTs 等状态，
 *   手工测试失败不会把真实行情拉黑 60 秒。
 * - 全部端点按 URL 去重后并发探测，总耗时≈最慢的一个，而不是 N 个超时串起来。
 */
object DataSourceHealthService {

    /** 探测超时：比行情层的 10 秒短，点按钮的用户等不起 */
    const val PROBE_TIMEOUT_MS = 5_000

    /** 真实成功信号的有效期：超过此时长没有行情流量，只能按探测结果推断"预计生效" */
    private const val USAGE_FRESH_MS = 300_000L

    /** 并发上限：全局去重后约 21 个端点，一次并发跑完，不让用户等第二轮 */
    private const val MAX_PARALLEL = 24

    enum class Market { STOCK, FUND, FUTURE, CRYPTO, GLOBAL, SECTOR }

    /** 源在取数链里的位置，决定"预计生效"的推断顺序 */
    enum class Role { PRIMARY, BACKUP, FALLBACK, ONLY }

    /** 单源健康度：可用 / 可达但无数据 / 不可达 / 尚未探测 */
    enum class Health { PROBING, OK, NO_DATA, DOWN }

    /** 生效标记：真实流量确认 / 按优先级推断 / 不生效 */
    enum class Effective { NONE, ACTUAL, INFERRED }

    /** 判定口径：与行情取数层保持一致，不能自己另立标准 */
    enum class Judge {
        /** 2xx/3xx 即可用 */
        STANDARD,
        /** 2xx/3xx 或 429（限流说明服务可达） */
        ALLOW_429,
        /** 台交所需响应体含 rtcode=0000 才算有数据 */
        TWSE_RTCODE
    }

    /**
     * 一个探测目标。同一 [url] 在多处引用时只发一次请求（去重）。
     * @param dataMarker 响应体必须包含的片段，用于区分"源可达但没数据"（null = 不校验）
     */
    data class ProbeTarget(
        val url: String,
        val referer: String? = null,
        val charset: String = "UTF-8",
        val judge: Judge = Judge.STANDARD,
        val dataMarker: String? = null,
        /** 连接类 API 偶发断连，给多次机会避免把可用源误判不可达 */
        val attempts: Int = 1
    )

    /** 一处取数位置（同一 scope 内只会有一个是当前生效源） */
    object Scopes {
        const val STOCK_CN       = "stock.cn"
        const val STOCK_HK       = "stock.hk"
        const val STOCK_US       = "stock.us"
        const val STOCK_THS      = "stock.ths"
        const val FUND_NAV       = "fund.nav"
        const val FUND_OFFICIAL  = "fund.official"
        const val FUTURE_RT      = "future.rt"
        const val FUTURE_KLINE   = "future.kline"
        const val CRYPTO_SPOT    = "crypto.spot"
        const val GLOBAL_INDEX   = "global.index"
        const val SECTOR_LIST    = "sector.list"
    }

    /** @param id 与 L10n.netSourceName 的 key 对应 */
    data class SourceDef(
        val id: String,
        val market: Market,
        val scope: String,
        val role: Role,
        val target: ProbeTarget
    )

    data class SourceHealth(
        val def: SourceDef,
        val health: Health,
        val httpCode: Int,
        val elapsedMs: Long,
        val errorKind: HttpUtil.ProbeErrorKind,
        val message: String?,
        val effective: Effective
    )

    // ── 生效源记录（真实流量打点） ──────────────────────────────────────
    // 行情层每轮取数成功后记一次，本弹窗据此标"生效中"；只写不读行情逻辑，零侵入。

    object SourceUsage {
        private data class Entry(val sourceId: String, val at: Long)
        private val lastUsed = ConcurrentHashMap<String, Entry>()

        fun record(scope: String, sourceId: String) {
            lastUsed[scope] = Entry(sourceId, System.currentTimeMillis())
        }

        fun fresh(scope: String, ttlMs: Long = USAGE_FRESH_MS): String? =
            lastUsed[scope]?.takeIf { System.currentTimeMillis() - it.at < ttlMs }?.sourceId
    }

    // ── 探测目标（非全球部分；全球由 MarketDataService 统一提供） ──────

    private val SINA_A = ProbeTarget(
        "https://hq.sinajs.cn/list=sh000001", "https://finance.sina.com.cn", "GBK",
        dataMarker = "hq_str_sh000001"
    )
    private val TENCENT_A = ProbeTarget(
        "https://qt.gtimg.cn/q=sh000001", "https://gu.qq.com", "GBK",
        dataMarker = "v_sh000001"
    )
    private val TENCENT_HK = ProbeTarget(
        "https://qt.gtimg.cn/q=r_hkHSI", "https://gu.qq.com", "GBK",
        dataMarker = "v_r_hkHSI"
    )
    private val SINA_HK = ProbeTarget(
        "https://hq.sinajs.cn/list=rt_hkHSI", "https://finance.sina.com.cn", "GBK",
        dataMarker = "hq_str_rt_hkHSI"
    )
    private val TENCENT_US = ProbeTarget(
        "https://qt.gtimg.cn/q=usAAPL", "https://gu.qq.com", "GBK",
        dataMarker = "v_usAAPL"
    )
    private val SINA_US = ProbeTarget(
        "https://hq.sinajs.cn/list=gb_aapl", "https://finance.sina.com.cn", "GBK",
        dataMarker = "hq_str_gb_aapl"
    )
    private val THS = ProbeTarget(
        MarketDataService.THS_SENTIMENT_URL, "https://q.10jqka.com.cn/"
    )
    private val TENCENT_FUND = ProbeTarget(
        "https://qt.gtimg.cn/q=jj000001", "https://gu.qq.com", "GBK",
        dataMarker = "v_jj000001"
    )
    private val EM_F10 = ProbeTarget(
        "https://api.fund.eastmoney.com/f10/lsjz?fundCode=000001&pageIndex=1&pageSize=1",
        "https://fundf10.eastmoney.com/jjjz_000001.html",
        dataMarker = "\"LSJZList\""
    )
    private val SINA_FUTURE = ProbeTarget(
        "https://hq.sinajs.cn/list=nf_RB0", "https://finance.sina.com.cn", "GBK",
        dataMarker = "hq_str_nf_RB0"
    )
    private val SINA_FUTURE_KLINE = ProbeTarget(
        "https://stock2.finance.sina.com.cn/futures/api/json.php/" +
            "InnerFuturesNewService.getFewMinLine?symbol=RB0&type=1",
        dataMarker = "["
    )
    private val BITGET = ProbeTarget(
        "https://api.bitget.com/api/v2/spot/market/tickers?symbol=BTCUSDT",
        dataMarker = "\"lastPr\""
    )
    private val GATE = ProbeTarget(
        "https://api.gateio.ws/api/v4/spot/tickers?currency_pair=BTC_USDT",
        dataMarker = "\"last\""
    )
    private val BINANCE = ProbeTarget(
        "https://data-api.binance.vision/api/v3/ticker/24hr?symbol=BTCUSDT",
        dataMarker = "\"lastPrice\""
    )

    /**
     * 全部源定义（顺序即弹窗表格行序）。
     * 全球部分每次现取，保证与行情层用的是同一份端点与判定口径。
     */
    private fun defs(): List<SourceDef> {
        val global = MarketDataService.globalProbeTargets()
        val sector = MarketDataService.sectorProbeTargets()
        fun g(id: String, role: Role) = SourceDef(id, Market.GLOBAL, Scopes.GLOBAL_INDEX, role,
            global[id] ?: ProbeTarget(""))
        fun sec(id: String, role: Role) = SourceDef(id, Market.SECTOR, Scopes.SECTOR_LIST, role,
            sector[id] ?: ProbeTarget(""))

        return buildList {
            // 股票：A股新浪主源、腾讯备源；港股/美股腾讯主源、新浪备源；同花顺自有指数单源
            add(SourceDef("sina",    Market.STOCK, Scopes.STOCK_CN,  Role.PRIMARY, SINA_A))
            add(SourceDef("tencent", Market.STOCK, Scopes.STOCK_CN,  Role.BACKUP,  TENCENT_A))
            add(SourceDef("tencent", Market.STOCK, Scopes.STOCK_HK,  Role.PRIMARY, TENCENT_HK))
            add(SourceDef("sina",    Market.STOCK, Scopes.STOCK_HK,  Role.BACKUP,  SINA_HK))
            add(SourceDef("tencent", Market.STOCK, Scopes.STOCK_US,  Role.PRIMARY, TENCENT_US))
            add(SourceDef("sina",    Market.STOCK, Scopes.STOCK_US,  Role.BACKUP,  SINA_US))
            add(SourceDef("ths",     Market.STOCK, Scopes.STOCK_THS, Role.ONLY,    THS))

            // 基金：腾讯 jj 批量给净值，东财 F10 补官方涨跌，两者并行生效
            add(SourceDef("tencent", Market.FUND, Scopes.FUND_NAV,      Role.PRIMARY, TENCENT_FUND))
            add(SourceDef("emF10",   Market.FUND, Scopes.FUND_OFFICIAL, Role.BACKUP,  EM_F10))

            // 期货：新浪实时与 K 线，均为唯一源
            add(SourceDef("sina",      Market.FUTURE, Scopes.FUTURE_RT,    Role.ONLY, SINA_FUTURE))
            add(SourceDef("sinaKline", Market.FUTURE, Scopes.FUTURE_KLINE, Role.ONLY, SINA_FUTURE_KLINE))

            // 加密：Bitget 主源 → Gate.io 备源 → Binance 镜像兜底
            add(SourceDef("bitget",  Market.CRYPTO, Scopes.CRYPTO_SPOT, Role.PRIMARY,  BITGET))
            add(SourceDef("gate",    Market.CRYPTO, Scopes.CRYPTO_SPOT, Role.BACKUP,   GATE))
            add(SourceDef("binance", Market.CRYPTO, Scopes.CRYPTO_SPOT, Role.FALLBACK, BINANCE))

            // 全球：按指数 symbol 映射候选源，Yahoo 仅作最后兜底
            add(g(MarketDataService.SRC_TENCENT, Role.PRIMARY))
            add(g(MarketDataService.SRC_SINA,    Role.PRIMARY))
            add(g(MarketDataService.SRC_EM,      Role.PRIMARY))
            add(g(MarketDataService.SRC_CBOE,    Role.PRIMARY))
            add(g(MarketDataService.SRC_THS,     Role.PRIMARY))
            add(g(MarketDataService.SRC_TWSE,    Role.PRIMARY))
            add(g(MarketDataService.SRC_YAHOO,   Role.FALLBACK))

            // 板块：东财 clist 主源，整段失败冷却 10 分钟后切腾讯板块排行备源
            add(sec("em",      Role.PRIMARY))
            add(sec("tencent", Role.BACKUP))
        }
    }

    /** 全量探测（弹窗打开/点"立即测试"时调用）。必须在后台线程执行。 */
    fun probeAll(): Map<Market, List<SourceHealth>> {
        val all = defs()
        val results = probeConcurrently(all.map { it.target })
        return Market.entries.associateWith { m -> buildHealth(all.filter { it.market == m }, results) }
    }

    /** 单市场探测（供需要按页触发的场景复用） */
    fun probe(market: Market): List<SourceHealth> {
        val list = defs().filter { it.market == market }
        return buildHealth(list, probeConcurrently(list.map { it.target }))
    }

    /**
     * 尚未探测时的占位行：弹窗打开即刻铺出源清单（状态为"检测中"），
     * 不用等 5 秒探测返回才看到内容；"生效中"标记仍按已有真实流量先行显示。
     */
    fun pending(): Map<Market, List<SourceHealth>> {
        val all = defs()
        return Market.entries.associateWith { m ->
            buildHealth(all.filter { it.market == m }, emptyMap())
        }
    }

    /**
     * 探测一个目标（含重试），供 [MarketDataService.probeSource] 复用同一套判定。
     * @param timeoutMs 行情热路径沿用 10 秒（与原来的超时一致，避免慢源被误判拉黑）；
     *   弹窗手工测试用更短的 [PROBE_TIMEOUT_MS]。
     */
    internal fun probeOnce(t: ProbeTarget, timeoutMs: Int = PROBE_TIMEOUT_MS): HttpUtil.ProbeResult {
        var total = 0L
        var last = HttpUtil.probe(t.url, t.referer, t.charset, timeoutMs, "源探测-${t.url}")
        total += last.elapsedMs
        var attempt = 1
        while (!accepts(t, last) && attempt < t.attempts) {
            last = HttpUtil.probe(t.url, t.referer, t.charset, timeoutMs, "源探测-${t.url}")
            total += last.elapsedMs
            attempt++
        }
        return if (total == last.elapsedMs) last else last.copy(elapsedMs = total)
    }

    /** 单次探测是否算"源可达"：口径见 [Judge] */
    internal fun accepts(t: ProbeTarget, r: HttpUtil.ProbeResult): Boolean = when (t.judge) {
        Judge.STANDARD    -> r.code in 200..399
        Judge.ALLOW_429   -> r.code in 200..399 || r.code == 429
        Judge.TWSE_RTCODE -> r.code == 200 && r.body?.contains("\"rtcode\":\"0000\"") == true
    }

    // ── 内部实现 ──────────────────────────────────────────────────────

    private fun probeConcurrently(targets: List<ProbeTarget>): Map<String, HttpUtil.ProbeResult> {
        val unique = targets.filter { it.url.isNotEmpty() }.distinctBy { it.url }
        if (unique.isEmpty()) return emptyMap()
        val pool = Executors.newFixedThreadPool(minOf(unique.size, MAX_PARALLEL)) { r ->
            Thread(r, "stocklite-datasource-probe").apply { isDaemon = true }
        }
        return try {
            val futures = unique.associate { t -> t.url to pool.submit<HttpUtil.ProbeResult> { probeOnce(t) } }
            // 兜底等待上限：单次探测 5 秒、最多重试 2 次，留一倍余量；超时按"不可达"处理，绝不挂住 UI
            val waitMs = (PROBE_TIMEOUT_MS * 4).toLong()
            futures.mapValues { (_, f) ->
                try {
                    f.get(waitMs, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    HttpUtil.ProbeResult(-1, null, HttpUtil.ProbeErrorKind.TIMEOUT, null, 0L)
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun buildHealth(
        list: List<SourceDef>,
        results: Map<String, HttpUtil.ProbeResult>
    ): List<SourceHealth> {
        val base = list.map { def ->
            val r = results[def.target.url]
            SourceHealth(
                def = def,
                health = healthOf(def.target, r),
                httpCode = r?.code ?: -1,
                elapsedMs = r?.elapsedMs ?: 0L,
                errorKind = r?.errorKind ?: HttpUtil.ProbeErrorKind.OTHER,
                message = r?.message,
                effective = Effective.NONE
            )
        }
        val marked = base.toMutableList()
        // 同一 scope 内：有新鲜真实流量信号就标"生效中"，否则把第一个可用源标"预计生效"
        base.indices.groupBy { base[it].def.scope }.forEach { (scope, idxs) ->
            val actualId = SourceUsage.fresh(scope)
            val actual = if (actualId != null) idxs.filter { base[it].def.id == actualId } else emptyList()
            if (actual.isNotEmpty()) {
                actual.forEach { i -> marked[i] = marked[i].copy(effective = Effective.ACTUAL) }
            } else {
                idxs.filter { base[it].health == Health.OK }
                    .minByOrNull { roleOrder(base[it].def.role) }
                    ?.let { i -> marked[i] = marked[i].copy(effective = Effective.INFERRED) }
            }
        }
        return marked
    }

    private fun healthOf(t: ProbeTarget, r: HttpUtil.ProbeResult?): Health {
        if (r == null) return Health.PROBING
        if (accepts(t, r)) {
            val marker = t.dataMarker ?: return Health.OK
            return if (r.body?.contains(marker) == true) Health.OK else Health.NO_DATA
        }
        // 拿到 2xx 但内容不符合口径（如台交所缺 rtcode）= 可达但无数据，不是网络不可达
        return if (r.code in 200..399) Health.NO_DATA else Health.DOWN
    }

    private fun roleOrder(role: Role): Int = when (role) {
        Role.PRIMARY  -> 0
        Role.ONLY     -> 0
        Role.BACKUP   -> 1
        Role.FALLBACK -> 2
    }
}
