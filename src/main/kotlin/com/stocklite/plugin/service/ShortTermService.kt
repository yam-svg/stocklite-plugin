package com.stocklite.plugin.service

import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.HttpUtil
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.locks.ReentrantLock

/**
 * 短线题材发现服务：把"当前市场在炒什么"从接口与 AI 两路收集后，收敛成可展开的题材/派系列表。
 *
 * 数据链路（不内置任何题材或派系词表）：
 *   1. 同花顺概念热榜 —— 市场当下关注的概念板块及其"N家涨停"标签（动态排名）
 *   2. 同花顺个股热榜（小时榜 + 日榜）—— 每只热股自带概念标签，用于把题材还原到个股
 *   3. 东财涨停池 —— 连板数 / 封板资金 / 首封时间 / 炸板次数，给题材打分并标注个股强度
 *   4. 名称派系 —— 从热榜股名里按前后缀与字辈自动聚类（东方系 / 阳字辈这类），命中标准为
 *      "同族 ≥3 只且至少 2 只涨停或整体大涨"，不做硬编码派系字典
 *   5. DeepSeek —— 仅在上述闭环候选集上做命名/补充，成员代码必须来自热榜股，防止编造
 *
 * 一致性：题材结构完全由本地确定性聚合产生；AI 结果按"当日 + 候选集内容哈希"缓存 30 分钟，
 * 快照 5 分钟一档，因此同一时段内反复刷新得到的是同一份题材列表。
 */
object ShortTermService {

    // ══════════════════ 数据模型 ══════════════════

    enum class ThemeKind { CONCEPT, FACTION, AI }

    /** 题材下的轻量成员（题材列表阶段只用于统计，展开后才补 K 线与多周期涨幅） */
    data class ThemeMember(
        val code: String,
        val symbol: String,
        val name: String,
        val changePct: Double?,
        val limitUp: Boolean,
        val lianban: Int,
        val industry: String,
        val hotRank: Int?,
        val tags: List<String>
    )

    data class ShortTermTheme(
        val id: String,
        val name: String,
        val kind: ThemeKind,
        val reason: String,
        val members: List<ThemeMember>,
        val ztCount: Int,
        val maxLianban: Int,
        val avgChangePct: Double?,
        val score: Double,
        val thsRank: Int?,
        val thsTag: String?
    )

    /** 展开后的个股行：含 5/10/20/30 日涨幅与相对指数偏离值 */
    data class ShortTermStock(
        val code: String,
        val symbol: String,
        val name: String,
        val price: Double?,
        val changePct: Double?,
        val gain5: Double?,
        val gain10: Double?,
        val gain20: Double?,
        val gain30: Double?,
        val dev10: Double?,
        val dev20: Double?,
        val dev30: Double?,
        val limitUp: Boolean,
        val lianban: Int,
        val sealFund: Double?,
        val firstSeal: String?,
        val openTimes: Int,
        val industry: String,
        val upSpacePct: Double?,
        val hotRank: Int?,
        val tags: List<String>
    )

    data class ShortTermSnapshot(
        val at: Long,
        val tradeDate: String,
        val themes: List<ShortTermTheme>,
        val universeSize: Int,
        val ztCount: Int,
        val maxLianban: Int,
        val sealRate: Double,
        val aiUsed: Boolean,
        val note: String?
    )

    // ══════════════════ 缓存与并发 ══════════════════

    private const val SNAPSHOT_TTL_MS = 5 * 60_000L
    private const val AI_TTL_MS       = 60 * 60_000L
    private const val AI_FAIL_TTL_MS  = 5 * 60_000L
    private const val STOCK_TTL_MS    = 45_000L
    private const val KLINE_TTL_MS    = 10 * 60_000L

    private val shZone get() = ZoneId.of("Asia/Shanghai")
    private val buildLock = ReentrantLock()

    private data class SnapshotCache(val slot: String, val at: Long, val snap: ShortTermSnapshot)
    @Volatile private var snapshotCache: SnapshotCache? = null

    private data class AiTheme(val name: String, val category: String, val members: List<String>, val reason: String)
    private data class AiCache(val hash: String, val at: Long, val themes: List<AiTheme>?, val error: String?)
    @Volatile private var aiCache: AiCache? = null

    private data class ZtInfo(
        val code: String,
        val name: String,
        val lianban: Int,
        val sealFund: Double?,
        val firstSeal: String?,
        val openTimes: Int,
        val industry: String
    )
    private data class ZtPool(val date: String, val byCode: Map<String, ZtInfo>)
    @Volatile private var ztCache: ZtPool? = null
    @Volatile private var ztCacheAt = 0L

    private data class BarsCache(val at: Long, val bars: List<ChartDataService.ChartPoint>)
    private val barsCache = ConcurrentHashMap<String, BarsCache>()

    private data class StocksCache(val at: Long, val stocks: List<ShortTermStock>)
    private val stocksCache = ConcurrentHashMap<String, StocksCache>()

    // ══════════════════ 对外 API ══════════════════

    /**
     * 题材快照。5 分钟内同一时段直接复用；force 由用户点刷新触发，只重抓行情、不重跑 AI。
     * @param onProgress 后台线程进度回调（可直接展示给用户的文案）
     * @return null 表示核心数据全部不可用
     */
    fun getSnapshot(force: Boolean = false, onProgress: ((String) -> Unit)? = null): ShortTermSnapshot? {
        val now = System.currentTimeMillis()
        val slot = slotKey(now)
        snapshotCache?.let { if (!force && it.slot == slot && now - it.at < SNAPSHOT_TTL_MS) return it.snap }
        if (!buildLock.tryLock()) return snapshotCache?.snap
        try {
            snapshotCache?.let { if (!force && it.slot == slot && System.currentTimeMillis() - it.at < SNAPSHOT_TTL_MS) return it.snap }
            val snap = buildSnapshot(onProgress) ?: return snapshotCache?.snap
            snapshotCache = SnapshotCache(slot, System.currentTimeMillis(), snap)
            return snap
        } finally {
            buildLock.unlock()
        }
    }

    /** 展开题材：补行情、K 线与多周期涨幅；45 秒内同题材复用 */
    fun getThemeStocks(theme: ShortTermTheme, onProgress: ((String) -> Unit)? = null): List<ShortTermStock> {
        val now = System.currentTimeMillis()
        stocksCache[theme.id]?.let { if (now - it.at < STOCK_TTL_MS) return it.stocks }
        if (theme.members.isEmpty()) return emptyList()

        onProgress?.invoke("📈 正在获取「${theme.name}」成分股行情…")
        val symbols = theme.members.map { it.symbol }
        val quotes = runCatching { MarketDataService.getStockQuotes(symbols) }.getOrDefault(emptyMap())
        val zt = ztPool()?.byCode ?: emptyMap()

        val indexBars = mapOf(
            "SH" to dailyBars("sh000001"),
            "SZ" to dailyBars("sz399001"),
            "BJ" to dailyBars("bj899050").ifEmpty { dailyBars("sz399001") }
        )
        val indexGains = indexBars.mapValues { (_, bars) ->
            intArrayOf(5, 10, 20, 30).associateWith { gain(bars, it) }
        }

        val pool = Executors.newFixedThreadPool(minOf(6, theme.members.size))
        val barsByCode: Map<String, List<ChartDataService.ChartPoint>> = try {
            val tasks = theme.members.map { m ->
                pool.submit(Callable { m.code to dailyBars(m.symbol) })
            }
            tasks.mapNotNull { t ->
                runCatching { t.get() }.getOrNull()
            }.toMap()
        } finally {
            pool.shutdownNow()
        }

        val stocks = theme.members.map { m ->
            val q      = quotes[m.symbol]
            val bars   = barsByCode[m.code] ?: emptyList()
            val market = if (m.symbol.startsWith("bj")) "BJ" else if (m.symbol.startsWith("sz")) "SZ" else "SH"
            val idx    = indexGains[market] ?: emptyMap()
            val g5     = gain(bars, 5)
            val g10    = gain(bars, 10)
            val g20    = gain(bars, 20)
            val g30    = gain(bars, 30)
            val z      = zt[m.code]
            val price  = q?.price?.takeIf { it > 0 }
            val prev   = q?.prevClose?.takeIf { it > 0 }
            ShortTermStock(
                code         = m.code,
                symbol       = m.symbol,
                name         = q?.name?.takeIf { it.isNotBlank() } ?: m.name,
                price        = price,
                changePct    = q?.changePercent ?: m.changePct,
                gain5        = g5,
                gain10       = g10,
                gain20       = g20,
                gain30       = g30,
                dev10        = devOf(g10, idx[10]),
                dev20        = devOf(g20, idx[20]),
                dev30        = devOf(g30, idx[30]),
                limitUp      = z != null,
                lianban      = z?.lianban ?: 0,
                sealFund     = z?.sealFund,
                firstSeal    = z?.firstSeal,
                openTimes    = z?.openTimes ?: 0,
                industry     = z?.industry?.takeIf { it.isNotBlank() } ?: m.industry,
                upSpacePct   = upSpace(price, prev, m.symbol, m.name),
                hotRank      = m.hotRank,
                tags         = m.tags
            )
        }.sortedWith(compareByDescending<ShortTermStock> { it.changePct ?: Double.NEGATIVE_INFINITY }
            .thenBy { it.code })

        stocksCache[theme.id] = StocksCache(System.currentTimeMillis(), stocks)
        return stocks
    }

    // ══════════════════ 快照构建 ══════════════════

    private fun buildSnapshot(onProgress: ((String) -> Unit)?): ShortTermSnapshot? {
        onProgress?.invoke("🔥 正在拉取市场热榜…")
        val plates = runCatching { fetchPlates() }.getOrDefault(emptyList())
        val hot    = runCatching { fetchHotStocks() }.getOrDefault(emptyList())
        val zt     = ztPool()
        val ztMap  = zt?.byCode ?: emptyMap()

        if (hot.isEmpty() && plates.isEmpty() && ztMap.isEmpty()) return null
        // 数据日优先取指数最后一根日K（盘前即上一交易日），避免把昨天的池标成今天
        val tradeDate = dailyBars("sh000001").lastOrNull()?.time?.takeIf { it > 0 }
            ?.let { java.time.Instant.ofEpochSecond(it).atZone(shZone).toLocalDate().toString() }
            ?: zt?.date
            ?: LocalDate.now(shZone).toString()

        onProgress?.invoke("📊 正在获取 ${hot.size} 只热榜股行情…")
        val quotes = if (hot.isNotEmpty()) {
            runCatching { MarketDataService.getStockQuotes(hot.map { it.symbol }) }.getOrDefault(emptyMap())
        } else emptyMap()

        val themes = mutableListOf<ShortTermTheme>()
        val warnings = mutableListOf<String>()

        // ── 1) 同花顺概念热榜 → 题材（成员 = 热榜股中带同名标签的个股） ──
        if (plates.isEmpty()) warnings += "概念热榜获取失败"
        for (p in plates) {
            val members = hot.filter { p.name in it.tags }
                .map { it.toMember(ztMap, quotes) }
            if (members.size < 2) continue
            themes += buildTheme(
                id = "c:${p.name}", name = p.name, kind = ThemeKind.CONCEPT,
                reason = "同花顺概念热榜第${p.rank}${if (p.tag.isNotBlank()) " · ${p.tag}" else ""}",
                members = members, thsRank = p.rank, thsTag = p.tag
            )
        }

        // ── 2) 热榜股概念标签聚合 → 补充题材（如板块榜未覆盖的细分方向） ──
        val noiseTag = Regex("同花顺|证金|大基金持股|漂亮|MSCI|富时|标普|股通|融资融券|转融通")
        hot.flatMap { it.tags }
            .groupingBy { it }.eachCount()
            .filter { (tag, n) -> n >= 2 && !noiseTag.containsMatchIn(tag) }
            .forEach { (tag, _) ->
                if (themes.any { sameThemeName(it.name, tag) }) return@forEach
                val members = hot.filter { tag in it.tags }.map { it.toMember(ztMap, quotes) }
                themes += buildTheme(
                    id = "c:$tag", name = tag, kind = ThemeKind.CONCEPT,
                    reason = "热榜个股标签聚合", members = members, thsRank = null, thsTag = null
                )
            }

        // ── 3) 名称派系（确定性聚类，不依赖词表） ──
        themes += detectFactions(hot, ztMap, quotes)

        // ── 4) AI 精选：只在上面这个闭环候选集上做命名与补全 ──
        var aiUsed = false
        var note: String? = null
        val state = StockliteState.getInstance()
        val aiWanted = state.enableShortTermAi && state.deepseekApiKey.isNotBlank()
        when {
            !state.enableShortTermAi -> note = "AI 精选已关闭"
            state.deepseekApiKey.isBlank() -> note = "未配置 DeepSeek Key，仅热榜聚合"
        }
        if (aiWanted && hot.isNotEmpty()) {
            onProgress?.invoke("🧠 AI 正在整理短线题材…")
            val hash = contentHash(hot, plates)
            val cached = aiCache
            val aiThemes: List<AiTheme>? = when {
                cached != null && cached.hash == hash && System.currentTimeMillis() - cached.at < AI_TTL_MS -> cached.themes
                cached != null && cached.hash == hash && cached.error != null &&
                    System.currentTimeMillis() - cached.at < AI_FAIL_TTL_MS -> null
                else -> {
                    val (got, err) = runAi(hot, plates, themes)
                    aiCache = AiCache(hash, System.currentTimeMillis(), got, err)
                    if (err != null) warnings += err
                    got
                }
            }
            if (aiThemes != null) {
                aiUsed = true
                mergeAiThemes(aiThemes, themes, hot, ztMap, quotes)
            }
        }

        val sorted = themes.sortedWith(
            compareByDescending<ShortTermTheme> { it.score }.thenBy { it.name })
            .let { dedupeFactions(it) }

        if (sorted.isEmpty()) return null
        val eco = runCatching { MarketDataService.getLimitEcosystem() }.getOrNull()
        return ShortTermSnapshot(
            at            = System.currentTimeMillis(),
            tradeDate     = tradeDate,
            themes        = sorted,
            universeSize  = hot.size,
            ztCount       = eco?.ztCount ?: ztMap.size,
            maxLianban    = eco?.maxLianban ?: (ztMap.values.maxOfOrNull { it.lianban } ?: 0),
            sealRate      = eco?.sealRate ?: Double.NaN,
            aiUsed        = aiUsed,
            note          = (warnings + listOfNotNull(note)).joinToString("；").ifBlank { null }
        )
    }

    private fun buildTheme(
        id: String, name: String, kind: ThemeKind, reason: String,
        members: List<ThemeMember>, thsRank: Int?, thsTag: String?
    ): ShortTermTheme {
        val ztCount = members.count { it.limitUp }
        val maxLianban = members.maxOfOrNull { it.lianban } ?: 0
        val avg = members.mapNotNull { it.changePct }.takeIf { it.isNotEmpty() }?.average()
        val plateBonus = if (thsRank != null) (21 - thsRank.coerceIn(1, 20)) * 2.0 else 0.0
        val score = ztCount * 10 + maxLianban * 6 + members.size * 1.2 +
            (avg ?: 0.0) * 1.5 + plateBonus
        return ShortTermTheme(
            id = id, name = name, kind = kind, reason = reason, members = members,
            ztCount = ztCount, maxLianban = maxLianban, avgChangePct = avg,
            score = Math.round(score * 10) / 10.0, thsRank = thsRank, thsTag = thsTag
        )
    }

    private fun mergeAiThemes(
        aiThemes: List<AiTheme>, themes: MutableList<ShortTermTheme>,
        hot: List<HotStock>, ztMap: Map<String, ZtInfo>, quotes: Map<String, com.stocklite.plugin.state.StockQuote>
    ) {
        val byCode = hot.associateBy { it.code }
        for (t in aiThemes.take(12)) {
            val members = t.members.distinct().mapNotNull { byCode[it] }.map { it.toMember(ztMap, quotes) }
            if (members.size < 2) continue
            val kind = when (t.category) {
                "派系", "名称派系" -> ThemeKind.FACTION
                "概念", "题材", "板块" -> ThemeKind.CONCEPT
                else -> ThemeKind.AI
            }
            val codes = members.map { it.code }
            val existing = themes.firstOrNull { sameThemeOrOverlap(it.name, t.name, it.members.map { m -> m.code }, codes) }
            if (existing != null) {
                // 同名题材：取并集，保留原板块热度，理由改用 AI 的
                val merged = (existing.members + members).distinctBy { it.code }
                val idx = themes.indexOf(existing)
                themes[idx] = buildTheme(
                    existing.id, existing.name, existing.kind,
                    t.reason.ifBlank { existing.reason }, merged, existing.thsRank, existing.thsTag)
            } else {
                themes += buildTheme(
                    id = "a:${t.name}", name = t.name, kind = kind,
                    reason = t.reason.ifBlank { "AI 补充" }, members = members,
                    thsRank = null, thsTag = null)
            }
        }
    }

    /** 派系之间高度重叠（>60% 成员相同）时只保留得分高的，避免"北/北方/方"同时刷屏 */
    private fun dedupeFactions(sorted: List<ShortTermTheme>): List<ShortTermTheme> {
        val out = mutableListOf<ShortTermTheme>()
        for (t in sorted) {
            if (t.kind == ThemeKind.FACTION) {
                val overlap = out.any { o ->
                    o.kind == ThemeKind.FACTION && jaccard(o.members.map { it.code }, t.members.map { it.code }) > 0.6
                }
                if (overlap) continue
            }
            out += t
        }
        return out
    }

    // ══════════════════ 名称派系识别 ══════════════════

    /**
     * 从热榜股名自动聚类派系：前 2 字 / 后 2 字 / 高频单字（字辈）。
     * 只过滤"通用行业词"（股份/科技/…），不内置任何派系名单，是否成派由行情强度决定。
     */
    private fun detectFactions(
        hot: List<HotStock>, ztMap: Map<String, ZtInfo>, quotes: Map<String, com.stocklite.plugin.state.StockQuote>
    ): List<ShortTermTheme> {
        val generic = setOf(
            "股份", "科技", "集团", "控股", "国际", "智能", "电子", "电气", "能源", "材料", "新材",
            "生物", "医药", "环保", "传媒", "文化", "证券", "银行", "保险", "电力", "钢铁", "有色",
            "化工", "汽车", "机械", "食品", "地产", "建设", "发展", "实业", "投资", "资本", "光电",
            "通信", "网络", "软件", "数据", "数字", "信息", "微电", "电池", "光伏", "储能", "航空",
            "航天", "船舶", "重工", "轻工", "家居", "家电", "纺织", "服装", "酒业", "药业", "医疗",
            "健康", "教育", "旅游", "酒店", "交通", "物流", "港口", "高速", "水务", "燃气", "矿业",
            "黄金", "铜业", "铝业", "玻璃", "水泥", "建材", "装饰", "工程", "设计", "咨询", "服务",
            "贸易", "商业", "百货", "超市", "精密", "装备", "新能", "股份", "控股", "国机", "中船"
        )
        val genericChars = setOf('股', '份', '科', '技', '集', '团', '控', '国', '际', '智', '能', '电',
            '子', '气', '能', '源', '材', '料', '新', '生', '物', '医', '药', '环', '保', '传', '媒',
            '文', '化', '证', '券', '银', '行', '保', '险', '力', '钢', '铁', '有', '色', '化', '工',
            '汽', '车', '机', '械', '食', '品', '地', '产', '建', '设', '发', '展', '实', '业', '投',
            '资', '本', '光', '通', '信', '网', '络', '软', '件', '数', '据', '字', '息', '微', '池',
            '航', '天', '船', '重', '轻', '居', '家', '用', '纺', '织', '服', '装', '酒', '疗', '健',
            '康', '教', '育', '旅', '游', '店', '交', '物', '流', '港', '口', '高', '速', '水', '务',
            '燃', '热', '矿', '金', '黄', '铜', '铝', '玻', '璃', '泥', '装', '饰', '工', '程', '计',
            '咨', '询', '服', '贸', '商', '百', '货', '超', '市', '精', '密', '备', '控', '制')

        fun norm(name: String) = name.replace(" ", "").replace("*", "").replace("ST", "")
        val list = hot.filter { it.name.length >= 2 && !it.name.contains("ST") }
        if (list.size < 3) return emptyList()

        val groups = LinkedHashMap<String, MutableList<HotStock>>()
        fun add(key: String, h: HotStock) {
            if (h.code in (groups[key]?.map { it.code } ?: emptyList())) return
            groups.getOrPut(key) { mutableListOf() }.add(h)
        }
        for (h in list) {
            val n = norm(h.name)
            if (n.length >= 2) {
                val p = n.take(2)
                val s = n.takeLast(2)
                if (p !in generic) add("P|$p", h)
                if (s !in generic) add("S|$s", h)
            }
            for (ch in n.toSet().filter { it in '\u4e00'..'\u9fff' }) {
                if (ch !in genericChars) add("C|$ch", h)
            }
        }

        val out = mutableListOf<ShortTermTheme>()
        for ((key, members) in groups) {
            if (members.size !in 3..40) continue
            val ztCount = members.count { it.code in ztMap }
            val avg = members.mapNotNull {
                quotes[it.symbol]?.changePercent ?: it.changePct
            }.takeIf { it.isNotEmpty() }?.average() ?: 0.0
            val kind = key.substringBefore('|')
            // 判派标准：同族至少 2 只涨停，或整体大涨（单字字辈撞车概率高，阈值更严）
            val minAvg = if (kind == "C") 8.0 else 5.0
            if (ztCount < 2 && avg < minAvg) continue
            val token = key.substringAfter('|')
            val name = when (kind) {
                "P" -> "${token}系"
                "S" -> "${token}系"
                else -> "${token}字辈"
            }
            out += buildTheme(
                id = "f:$name", name = name, kind = ThemeKind.FACTION,
                reason = "名称共性「$token」：同族 ${members.size} 只，涨停 $ztCount 只",
                members = members.map { it.toMember(ztMap, quotes) },
                thsRank = null, thsTag = null
            )
        }
        return out.sortedByDescending { it.score }.take(6)
    }

    // ══════════════════ AI 精选 ══════════════════

    /**
     * AI 缓存键只取"成员集合 + 板块名"，不含名次：热榜名次盘中抖动不应触发 AI 重跑，
     * 否则同一时段内的题材命名会反复变化。
     */
    private fun contentHash(hot: List<HotStock>, plates: List<Plate>): String {
        val s = hot.map { it.code }.sorted().joinToString(",") +
            "|" + plates.map { it.name }.sorted().joinToString(",")
        return Integer.toHexString(s.hashCode()) + "-" + s.length
    }

    private fun runAi(
        hot: List<HotStock>, plates: List<Plate>, local: List<ShortTermTheme>
    ): Pair<List<AiTheme>?, String?> {
        val apiKey = StockliteState.getInstance().deepseekApiKey
        if (apiKey.isBlank()) return null to null
        val sys = """
            你是A股短线题材整理助手。输入是当日同花顺热榜概念板块与热榜个股（含概念标签、涨停/连板、行业）。
            请从热榜中归纳当前市场正在炒作的短线题材，重点捕捉：
            1) 概念/行业题材（如 CPO、短剧游戏、存储芯片）
            2) 名称派系（同族字辈，如 东方系、阳字辈、龙字辈）——只有输入里确实存在同族个股时才归纳
            3) 事件/消息驱动方向（根据标签与行业推断）
            输出严格 JSON，不要 Markdown：
            {"themes":[{"name":"题材名","category":"概念|派系|事件","members":["6位代码"],"reason":"一句话炒作逻辑"}]}
            规则：
            - members 只能从输入个股代码中选，禁止编造；每个题材 2~30 只
            - 最多 12 个题材，按热度从高到低；不要与输入中已给出的题材重复堆砌
            - 同一只股可以属于多个题材；reason 不超过 30 字
        """.trimIndent()
        val sb = StringBuilder()
        sb.append("【概念热榜】\n")
        plates.forEach { p -> sb.append("${p.rank}. ${p.name} 涨跌${fmt(p.changePct)}  ${p.tag}\n") }
        sb.append("\n【热榜个股】code 名称 涨幅 连板 行业 概念标签 热度名次\n")
        hot.forEach { h ->
            val zt = ztCache?.byCode?.get(h.code)
            sb.append("${h.code} ${h.name} ${fmt(h.changePct)} ${if (zt != null) "${zt.lianban}板" else "-"} ")
                .append("${zt?.industry ?: ""} ${h.tags.take(4).joinToString("/")} #${h.hotRank}\n")
        }
        if (local.isNotEmpty()) {
            sb.append("\n【本地聚合已识别】\n")
            local.take(20).forEach { t ->
                sb.append("${t.name}(${t.ztCount}涨停/${t.members.size}只) ")
            }
        }
        val resp = AiAnalysisService.quickAnalyze(sys, sb.toString(), apiKey, maxTokens = 1800)
            ?: return null to "AI 题材精选失败（网络或额度问题），已用热榜聚合结果"
        val start = resp.indexOf('{')
        val end = resp.lastIndexOf('}')
        if (start < 0 || end <= start) return null to "AI 返回格式异常，已用热榜聚合结果"
        return try {
            val arr = JSONObject(resp.substring(start, end + 1)).optJSONArray("themes")
                ?: return null to "AI 返回缺少 themes"
            val list = mutableListOf<AiTheme>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name").trim()
                val codes = o.optJSONArray("members") ?: continue
                val members = (0 until codes.length()).mapNotNull {
                    codes.optString(it).trim().takeIf { c -> c.matches(Regex("""\d{6}""")) }
                }
                if (name.isEmpty() || members.size < 2) continue
                list += AiTheme(name, o.optString("category", "概念"), members,
                    o.optString("reason").trim().take(60))
            }
            list.take(12) to null
        } catch (_: Exception) {
            null to "AI 返回解析失败，已用热榜聚合结果"
        }
    }

    // ══════════════════ 接口抓取 ══════════════════

    private data class Plate(val name: String, val rank: Int, val changePct: Double, val tag: String)

    private fun fetchPlates(): List<Plate> {
        val raw = HttpUtil.get(
            "https://dq.10jqka.com.cn/fuyao/hot_list_data/out/hot_list/v1/plate?type=concept",
            label = "短线题材-概念热榜") ?: return emptyList()
        val arr = JSONObject(raw).optJSONObject("data")?.optJSONArray("plate_list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val name = o.optString("name").trim()
            if (name.isEmpty()) null else Plate(
                name = name,
                rank = o.optInt("order", i + 1),
                changePct = o.optDouble("rise_and_fall", 0.0),
                tag = o.optString("tag").trim()
            )
        }
    }

    private data class HotStock(
        val code: String, val symbol: String, val name: String,
        val hotRank: Int, val changePct: Double?, val tags: List<String>
    )

    private fun fetchHotStocks(): List<HotStock> {
        val hour = fetchHotList("hour")
        val day  = fetchHotList("day")
        val byCode = LinkedHashMap<String, HotStock>()
        hour.forEach { h -> byCode[h.code] = h }
        day.forEach { h ->
            val old = byCode[h.code]
            byCode[h.code] = if (old == null) h.copy(hotRank = 100 + h.hotRank) else old.copy(
                changePct = old.changePct ?: h.changePct,
                tags = (old.tags + h.tags).distinct()
            )
        }
        return byCode.values.sortedBy { it.hotRank }
    }

    private fun fetchHotList(type: String): List<HotStock> {
        val raw = HttpUtil.get(
            "https://dq.10jqka.com.cn/fuyao/hot_list_data/out/hot_list/v1/stock" +
                "?stock_type=a&type=$type&list_type=normal",
            label = "短线题材-个股热榜") ?: return emptyList()
        val arr = JSONObject(raw).optJSONObject("data")?.optJSONArray("stock_list") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val code = o.optString("code").trim()
            val name = o.optString("name").trim()
            if (!code.matches(Regex("""\d{6}""")) || name.isEmpty()) return@mapNotNull null
            val tagObj = o.optJSONObject("tag")
            val tagArr = tagObj?.optJSONArray("concept_tag")
            val tags = (0 until (tagArr?.length() ?: 0)).mapNotNull { tagArr?.optString(it)?.trim() }
                .filter { it.isNotEmpty() }
            val pct = o.opt("rise_and_fall")?.takeIf { it != JSONObject.NULL }
                ?.toString()?.toDoubleOrNull()
            HotStock(code, symbolOf(code), name, o.optInt("order", i + 1), pct, tags)
        }
    }

    /** 涨停池（含逐股连板/封单/首封），东财支持历史日期，盘前自动回退到最近有数据的一天 */
    private fun ztPool(): ZtPool? {
        val now = System.currentTimeMillis()
        ztCache?.let { if (now - ztCacheAt < 5 * 60_000L) return it }
        val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")
        for (back in 0..4) {
            val date = LocalDate.now(shZone).minusDays(back.toLong()).format(fmt)
            val raw = HttpUtil.get(
                "https://push2ex.eastmoney.com/getTopicZTPool?ut=7eea3edcaed734bea9cbfc24409ed989" +
                    "&dpt=wz.ztzt&Pageindex=0&pagesize=320&sort=lbc:desc&date=$date",
                label = "短线题材-涨停池") ?: continue
            val data = try { JSONObject(raw).optJSONObject("data") } catch (_: Exception) { null } ?: continue
            if (data.optInt("tc") <= 0) continue
            val pool = data.optJSONArray("pool") ?: continue
            val map = LinkedHashMap<String, ZtInfo>()
            for (i in 0 until pool.length()) {
                val o = pool.optJSONObject(i) ?: continue
                val code = o.optString("c").trim()
                if (!code.matches(Regex("""\d{6}"""))) continue
                map[code] = ZtInfo(
                    code = code,
                    name = o.optString("n"),
                    lianban = o.optInt("lbc", 1),
                    sealFund = o.optDouble("fund", Double.NaN).takeIf { it.isFinite() },
                    firstSeal = o.optInt("fbt", -1).takeIf { it >= 0 }?.let { formatSealTime(it) },
                    openTimes = o.optInt("zbc", 0),
                    industry = o.optString("hybk").trim()
                )
            }
            if (map.isEmpty()) continue
            // 盘前请求"今天"时接口会回上一交易日的数据，真实日期以响应 qdate 为准
            val real = data.optInt("qdate", 0).toString().takeIf { it.length == 8 && it != "0" } ?: date
            val label = "${real.take(4)}-${real.substring(4, 6)}-${real.substring(6, 8)}"
            return ZtPool(label, map).also { ztCache = it; ztCacheAt = now }
        }
        return ztCache
    }

    // ══════════════════ 计算与工具 ══════════════════

    private fun HotStock.toMember(
        ztMap: Map<String, ZtInfo>,
        quotes: Map<String, com.stocklite.plugin.state.StockQuote>
    ): ThemeMember {
        val z = ztMap[code]
        return ThemeMember(
            code = code, symbol = symbol, name = quotes[symbol]?.name ?: name,
            changePct = quotes[symbol]?.changePercent ?: changePct,
            limitUp = z != null, lianban = z?.lianban ?: 0,
            industry = z?.industry ?: "", hotRank = hotRank, tags = tags
        )
    }

    private fun symbolOf(code: String): String = when {
        code.startsWith("6") -> "sh$code"
        code.startsWith("4") || code.startsWith("8") || code.startsWith("9") -> "bj$code"
        else -> "sz$code"
    }

    /** 同花顺 fbt 形如 92500 → 09:25 */
    private fun formatSealTime(v: Int): String {
        val h = v / 10000
        val m = (v % 10000) / 100
        return "%02d:%02d".format(h, m)
    }

    private fun gain(bars: List<ChartDataService.ChartPoint>, n: Int): Double? {
        if (bars.size <= n) return null
        val last = bars.last().value
        val base = bars[bars.size - 1 - n].value
        return if (last > 0 && base > 0) (last / base - 1) * 100 else null
    }

    private fun devOf(gain: Double?, indexGain: Double?): Double? =
        if (gain != null && indexGain != null) gain - indexGain else null

    /**
     * 距涨停空间：涨停价/现价-1。按板块区分幅度（北交所30%、双创20%、ST主板5%、其余10%），
     * 已封板返回 0。
     */
    private fun upSpace(price: Double?, prev: Double?, symbol: String, name: String): Double? {
        if (price == null || prev == null) return null
        val lp = when {
            symbol.startsWith("bj") -> 30.0
            symbol.startsWith("sh688") || symbol.startsWith("sh689") || symbol.startsWith("sz30") -> 20.0
            name.contains("ST") -> 5.0
            else -> 10.0
        }
        val limit = Math.round(prev * (1 + lp / 100) * 100) / 100.0
        return ((limit / price - 1) * 100).coerceAtLeast(0.0)
    }

    private fun dailyBars(symbol: String): List<ChartDataService.ChartPoint> {
        val cached = barsCache[symbol]
        if (cached != null && System.currentTimeMillis() - cached.at < KLINE_TTL_MS) return cached.bars
        val bars = runCatching { ChartDataService.getHistoryKLine(symbol, "daily", 61) }
            .getOrDefault(emptyList())
        if (bars.isNotEmpty()) barsCache[symbol] = BarsCache(System.currentTimeMillis(), bars)
        return bars
    }

    private fun slotKey(now: Long): String {
        val date = LocalDate.now(shZone).toString()
        return "$date-${now / SNAPSHOT_TTL_MS}"
    }

    private fun normTheme(s: String): String =
        s.replace(" ", "").removeSuffix("概念").removeSuffix("板块").removeSuffix("题材").lowercase()

    /** 严格同名（仅归一去后缀）：存储芯片 不能被并进 芯片概念 */
    private fun sameThemeName(a: String, b: String): Boolean = normTheme(a) == normTheme(b)

    /** 名称包含 + 成员重合度过半才视为同一题材（CPO / 共封装光学(CPO) 这类同义写法） */
    private fun sameThemeOrOverlap(a: String, b: String, codesA: List<String>, codesB: List<String>): Boolean {
        if (sameThemeName(a, b)) return true
        val na = normTheme(a); val nb = normTheme(b)
        if (na.length < 2 || nb.length < 2) return false
        val contained = na.contains(nb) || nb.contains(na)
        return contained && jaccard(codesA, codesB) > 0.5
    }

    private fun jaccard(a: List<String>, b: List<String>): Double {
        val sa = a.toSet(); val sb = b.toSet()
        val inter = sa.intersect(sb).size
        val union = sa.union(sb).size
        return if (union == 0) 0.0 else inter.toDouble() / union
    }

    private fun fmt(v: Double?): String =
        if (v == null) "--" else String.format(java.util.Locale.ROOT, "%+.2f%%", v)
}
