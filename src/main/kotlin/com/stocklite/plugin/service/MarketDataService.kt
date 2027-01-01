package com.stocklite.plugin.service

import com.github.promeg.pinyinhelper.Pinyin
import com.stocklite.plugin.service.DataSourceHealthService.Scopes
import com.stocklite.plugin.state.*
import com.stocklite.plugin.util.HttpUtil
import com.stocklite.plugin.util.L10n
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

/**
 * 行情 + 搜索服务。
 * 直接移植自 Electron 版 src/main/ipc/quotes.ts + search.ts，保持完全相同的业务逻辑。
 */
object MarketDataService {

    // ══════════════════════════════════════════════════════════════
    // 常量（移植自 src/main/utils/constants.ts）
    // ══════════════════════════════════════════════════════════════

    /** 同花顺情绪指数（THS 自有板块 883404）。只有同花顺行情源，无新浪/东财/Yahoo 对应代码 */
    const val THS_SENTIMENT_SYMBOL = "883404.THS"
    const val THS_SENTIMENT_URL = "https://d.10jqka.com.cn/v6/realhead/48_883404/last.js"

    // ── 同花顺自有指数（{code}.THS）：881 行业 / 883 特色 / 885·886 概念，行情走 10jqka 公开接口 ──
    private const val THS_REFERER = "https://q.10jqka.com.cn/"
    private const val THS_BASE = "https://d.10jqka.com.cn/v6"

    fun isThsSymbol(symbol: String): Boolean =
        symbol.trim().endsWith(".THS", ignoreCase = true)

    /** 从 {code}.THS 提取 6 位数字代码；非 THS 格式返回 null */
    fun thsCodeOf(symbol: String): String? {
        val s = symbol.trim()
        if (!s.endsWith(".THS", ignoreCase = true)) return null
        return s.dropLast(4).takeIf { it.matches(Regex("""\d{6}""")) }
    }

    fun thsSymbolOf(code: String): String = "$code.THS"

    /** 同花顺指数详情页：/zs/detail/code/{code}/ 对行业/概念/特色指数均可用 */
    fun thsDetailUrl(symbol: String): String? =
        thsCodeOf(symbol)?.let { "https://q.10jqka.com.cn/zs/detail/code/$it/" }

    data class GlobalIndexConfig(
        val symbol: String, val code: String,
        val nameEn: String, val nameCn: String,
        val market: String, val timezone: String,
        /** true = 小众扩展指数：设置页"更多指数"tab 管理，默认不显示 */
        val optional: Boolean = false
    )

    val GLOBAL_INDEXES = listOf(
        GlobalIndexConfig("^GSPC",    "SPX",    "S&P 500",         "标普500",    "US", "America/New_York"),
        GlobalIndexConfig("^DJI",     "DJI",    "Dow Jones",       "道琼斯",     "US", "America/New_York"),
        GlobalIndexConfig("^IXIC",    "IXIC",   "NASDAQ",          "纳斯达克",   "US", "America/New_York"),
        GlobalIndexConfig("^NDX",     "NDX",    "NASDAQ 100",      "纳指100",    "US", "America/New_York"),
        GlobalIndexConfig("^VIX",     "VIX",    "CBOE VIX",        "VIX恐慌指数", "US", "America/New_York"),
        GlobalIndexConfig("^FTSE",    "FTSE",   "FTSE 100",        "英国富时100","UK", "Europe/London"),
        GlobalIndexConfig("^GDAXI",   "DAX",    "DAX",             "德国DAX",    "DE", "Europe/Berlin"),
        GlobalIndexConfig("^FCHI",    "CAC40",  "CAC 40",          "法国CAC40",  "FR", "Europe/Paris"),
        GlobalIndexConfig("^BVSP",    "BVSP",   "Bovespa",         "巴西IBOVESPA","BR", "America/Sao_Paulo"),
        GlobalIndexConfig("^N225",    "N225",   "Nikkei 225",      "日经225",    "JP", "Asia/Tokyo"),
        GlobalIndexConfig("^KS11",    "KOSPI",  "KOSPI",           "韩国综合指数","KR", "Asia/Seoul"),
        GlobalIndexConfig("^TWII",    "TWII",   "TAIEX",           "台湾加权指数","TW", "Asia/Taipei"),
        GlobalIndexConfig("^BSESN",   "SENSEX", "SENSEX",          "印度SENSEX", "IN", "Asia/Kolkata"),
        GlobalIndexConfig("^HSI",     "HSI",    "Hang Seng",       "恒生指数",   "HK", "Asia/Hong_Kong"),
        GlobalIndexConfig("^HSTECH",  "HSTECH", "Hang Seng TECH",  "恒生科技指数","HK","Asia/Hong_Kong"),
        GlobalIndexConfig("000001.SS","SSE",    "SSE Composite",   "上证指数",   "CN", "Asia/Shanghai"),
        GlobalIndexConfig("399001.SZ","SZSE",   "SZSE Component",  "深证成指",   "CN", "Asia/Shanghai"),
        GlobalIndexConfig("399006.SZ","CYB",    "ChiNext",         "创业板指",   "CN", "Asia/Shanghai"),
        GlobalIndexConfig("000300.SS","CSI300", "CSI 300",         "沪深300",    "CN", "Asia/Shanghai"),
        GlobalIndexConfig("000688.SS","STAR50", "STAR 50",         "科创50",     "CN", "Asia/Shanghai"),
        // 同花顺自有指数：点位型情绪指标（基日 2022-08-10，基点 1000），编制规则未公开
        GlobalIndexConfig(THS_SENTIMENT_SYMBOL, "THS情绪", "THS Sentiment", "同花顺情绪指数", "CN", "Asia/Shanghai"),
        // ── 以下为"更多指数"扩展条目（optional，默认关闭）。Yahoo 无源的市场勿加：
        // 实测无数据/已下架——意大利FTSE MIB、波兰WIG20、葡萄牙PSI20、菲律宾PSEi、土耳其BIST100、俄罗斯RTSI、墨西哥IPC ──
        GlobalIndexConfig("^STOXX50E","STOXX50","EURO STOXX 50",   "欧洲STOXX50", "EU", "Europe/Paris",     true),
        GlobalIndexConfig("^SSMI",    "SMI",    "Swiss Market",    "瑞士SMI",     "CH", "Europe/Zurich",    true),
        GlobalIndexConfig("^AEX",     "AEX",    "AEX Amsterdam",   "荷兰AEX",     "NL", "Europe/Amsterdam", true),
        GlobalIndexConfig("^OMXSPI",  "OMX",    "OMX Stockholm 30","瑞典OMX",     "SE", "Europe/Stockholm", true),
        GlobalIndexConfig("^IBEX",    "IBEX",   "IBEX 35",         "西班牙IBEX35","ES", "Europe/Madrid",    true),
        GlobalIndexConfig("^GSPTSE",  "TSX",    "S&P/TSX",         "加拿大TSX",   "CA", "America/Toronto",  true),
        GlobalIndexConfig("^MERV",    "MERV",   "MERVAL",          "阿根廷Merval","AR", "America/Argentina/Buenos_Aires", true),
        GlobalIndexConfig("^NSEI",    "NIFTY",  "NIFTY 50",        "印度Nifty50", "IN", "Asia/Kolkata",     true),
        GlobalIndexConfig("^STI",     "STI",    "Straits Times",   "新加坡海峡时报","SG","Asia/Singapore",   true),
        GlobalIndexConfig("^KLSE",    "KLCI",   "KLSE Composite",  "马来西亚KLCI","MY", "Asia/Kuala_Lumpur",true),
        GlobalIndexConfig("^JKSE",    "JCI",    "IDX Composite",   "印尼雅加达综指","ID","Asia/Jakarta",     true),
        GlobalIndexConfig("^SET.BK",  "SET",    "SET Index",       "泰国SET",     "TH", "Asia/Bangkok",     true),
        GlobalIndexConfig("^VNINDEX.VN","VNINDEX","VN Index",      "越南VNIndex", "VN", "Asia/Ho_Chi_Minh", true),
        GlobalIndexConfig("^TASI.SR", "TASI",   "Tadawul TASI",    "沙特TASI",    "SA", "Asia/Riyadh",      true),
        GlobalIndexConfig("^TA125.TA","TA125",  "TA-125",          "以色列TA125", "IL", "Asia/Jerusalem",   true),
        GlobalIndexConfig("^J203.JO", "TOP40",  "JSE Top 40",      "南非Top40",   "ZA", "Africa/Johannesburg", true),
        GlobalIndexConfig("^EGX30.CA","EGX30",  "EGX 30",          "埃及EGX30",   "EG", "Africa/Cairo",     true),
    )
    private val SYMBOL_TO_MARKET = GLOBAL_INDEXES.associate { it.symbol to it.market }

    private val SINA_SYMBOL_MAP = mapOf(
        "^DJI"      to "gb_dji",
        "^IXIC"     to "gb_ixic",
        "^NDX"      to "gb_\$ndx",
        "^GSPC"     to "gb_\$inx",
        "^HSI"      to "rt_hkHSI",
        "^HSTECH"   to "rt_hkHSTECH",
        "000001.SS" to "sh000001",
        "399001.SZ" to "sz399001",
        "399006.SZ" to "sz399006",
        "000300.SS" to "sh000300",
        "000688.SS" to "sh000688",
    )
    private val SINA_GB_TO_SYMBOL = SINA_SYMBOL_MAP.entries
        .filter { it.value.startsWith("gb_") }.associate { (k, v) -> v to k }

    private val YAHOO_SYMBOL_MAP = mapOf("^HSTECH" to "HSTECH.HK")
    private fun resolveYahooSymbol(symbol: String) = YAHOO_SYMBOL_MAP[symbol] ?: symbol

    /**
     * 新浪 b_ 全球指数行情：东财批量失败后的兜底（早于 Yahoo）。
     * 背景：企业网络/出口白名单下 push2 与 Yahoo 可能同时不可达，而 hq.sinajs.cn 通常放行
     * （2026-11 用户反馈，16 个代码逐个实测有数，另 9 个返回空串未收录：
     *   BVSP/STOXX50/OMXSPI/KLSE/JKSE/MERV/TASI/TA125/EGX30，仍走东财/Yahoo）。
     * 数值延迟明显（部分行带陈旧时间戳），取值一律标 isDelayed。
     * 字段布局：f1=现价、f2=涨跌额、f3=涨跌%（与 gb_ 的 f2=涨跌% 不同，勿混用）。
     * 注：原 ^N225 的新浪键 gb_nky 已死（实测返回空串），由 b_NKY 接管；
     *     GLOBAL_FORCE_YAHOO（日经/韩综合"不信任新浪"旧集合）随 gb_nky 一并移除。
     *     2026-11 实测 b_KOSPI/b_NKY 盘中实时且涨跌幅口径正确，两者改为新浪优先（见 SINA_B_PREFERRED）；
     *     其余 b_ 与东财代码并存时仍以东财为主源。
     *     ^TWII→b_TWSE 已移除：该行冻结在 2025-09-26，兜底时会把一年前的点位当今日行情显示；
     *     台湾加权改走台交所官方实时源（见 TWSE_TAIEX_URL），东财为兜底。
     */
    private val SINA_B_MAP = mapOf(
        "^N225" to "b_NKY",       "^KS11" to "b_KOSPI",   "^GDAXI" to "b_DAX",     "^FCHI" to "b_CAC",
        "^FTSE" to "b_FTSE",      "^BSESN" to "b_SENSEX", "^SSMI" to "b_SMI",
        "^AEX"  to "b_AEX",       "^IBEX" to "b_IBEX",    "^GSPTSE" to "b_GSPTSE", "^STI"  to "b_STI",
        "^SET.BK" to "b_SET",     "^VNINDEX.VN" to "b_VNINDEX",
        "^NSEI" to "b_NIFTY",     "^J203.JO" to "b_TOP40",
    )
    private val SINA_B_TO_SYMBOL = SINA_B_MAP.entries.associate { (k, v) -> v to k }

    /**
     * 同时有新浪 b_ 与东财代码、但以新浪优先的指数。
     * 2026-11-12 实测：b_KOSPI/b_NKY 盘中数据时间只滞后数分钟且涨跌幅正确，
     * 而东财批量是共用缓存（见 EM_QUOTE_FRESH_TTL），会明显更滞后。
     * 注意：休市日（如日本 2026-11-23 勤労感謝の日）新浪仍会产出一条带当地"今日"日期的
     * 假行情，覆盖前必须经 sinaPreferredTrusted 与东财交叉校验，不能只依赖行内日期。
     */
    private val SINA_B_PREFERRED = setOf("^KS11", "^N225")

    private val TENCENT_HK_MAP = mapOf("^HSI" to "r_hkHSI", "^HSTECH" to "r_hkHSTECH")

    /**
     * 东财全球指数代码（secid = "100.<代码>"）。背景：query1.finance.yahoo.com 在中国大陆
     * 网络不可达（雅虎系服务被长期阻断，HK 出口实测正常），富时/DAX/CAC40/巴西/日经/韩综合/
     * 台加权/印度等无新浪、腾讯实时源的指数在大陆只能显示空值。改以东财为行情与图表主源
     * （批量一次请求，实测数值与 Yahoo 逐分不差），Yahoo 保留为兜底。
     * 东财确认没有代码、继续走 Yahoo 的指数：^VIX ^IXIC ^MERV ^NSEI ^TASI.SR
     * ^TA125.TA ^J203.JO ^EGX30.CA（2026-11 ulist/suggest 双口径实测；^VIX 改由 CBOE 兜底）。
     * 美股常用指数行情已有新浪实时源，此处仅供图表使用。
     * 注意 ^NDX 必须用 NDX100：东财 100.NDX 是纳斯达克综合指数（25164），100.NDX100 才是纳指100（27989）。
     * 反过来 100.NDX 正好补上 ^IXIC（纳斯达克综合）：腾讯美指分时休市时只回 1 个点，需要东财兜底。
     */
    private val EM_INDEX_CODE = mapOf(
        "^GSPC" to "SPX",      "^DJI" to "DJIA",    "^NDX" to "NDX100", // 图表专用（行情走新浪）
        "^IXIC" to "NDX",      // 纳斯达克综合（图表兜底，行情走新浪 gb_ixic）
        "^FTSE" to "FTSE",     "^GDAXI" to "GDAXI", "^FCHI" to "FCHI", "^BVSP" to "BVSP",
        "^N225" to "N225",     "^KS11" to "KS11",   "^TWII" to "TWII", "^BSESN" to "SENSEX",
        "^SSMI" to "SSMI",     "^AEX" to "AEX",     "^OMXSPI" to "OMXSPI", "^IBEX" to "IBEX",
        "^GSPTSE" to "TSX",    "^STI" to "STI",     "^KLSE" to "KLSE",  "^JKSE" to "JKSE",
        "^SET.BK" to "SET",    "^VNINDEX.VN" to "VNINDEX",
        "^STOXX50E" to "SX5E",   // 东财名称"欧洲斯托克50"，实测 6140.82
    )
    /** 图表数据源分发（ChartDataService 共用）：有东财代码优先东财，否则落 Yahoo */
    fun emIndexChartCode(symbol: String): String? = EM_INDEX_CODE[symbol]

    private val EM_CODE_TO_SYMBOL = EM_INDEX_CODE.entries.associate { (k, v) -> v to k }

    // ══════════════════════════════════════════════════════════════
    // 市场开市判断（移植自 src/main/utils/index.ts）
    // ══════════════════════════════════════════════════════════════

    private fun getSessionMinutes(market: String): Triple<Int, Int, Pair<Int, Int>?> {
        // return (start, end, lunch? or null)
        return when (market) {
            "CN" -> Triple(9*60+30, 15*60, 11*60+30 to 13*60)
            "HK" -> Triple(9*60+30, 16*60, 12*60 to 13*60)
            "JP" -> Triple(9*60,    15*60, 11*60+30 to 12*60+30)
            "KR" -> Triple(9*60,    15*60+30, null)  // 高考日特殊时段见 getSpecialSession
            "US" -> Triple(9*60+30, 16*60, null)
            "UK" -> Triple(8*60,    16*60+30, null)
            "DE" -> Triple(9*60,    17*60+30, null)
            "FR" -> Triple(9*60,    17*60+30, null)
            "TW" -> Triple(9*60,    13*60+30, null)
            "IN" -> Triple(9*60+15, 15*60+30, null)
            "BR" -> Triple(10*60,   17*60, null)
            // ── "更多指数"扩展市场（时段为交易所常规连续交易时段，含午休） ──
            "EU" -> Triple(9*60,    17*60+30, null)  // STOXX50 以欧元区主流时段近似
            "CH" -> Triple(9*60,    17*60+30, null)
            "NL" -> Triple(9*60,    17*60+30, null)
            "SE" -> Triple(9*60,    17*60+30, null)
            "ES" -> Triple(9*60,    17*60+30, null)
            "CA" -> Triple(9*60+30, 16*60, null)
            "AR" -> Triple(11*60,   17*60, null)
            "SG" -> Triple(9*60,    17*60, 12*60 to 13*60)
            "MY" -> Triple(9*60,    17*60, 12*60+30 to 14*60+30)
            "ID" -> Triple(9*60,    16*60, 12*60 to 13*60+30)
            "TH" -> Triple(10*60,   17*60, 12*60+30 to 14*60+30)
            "VN" -> Triple(9*60,    15*60, 11*60+30 to 13*60)
            "SA" -> Triple(10*60,   15*60, null)
            "IL" -> Triple(10*60,   17*60, null)
            "EG" -> Triple(10*60,   14*60+30, null)
            "ZA" -> Triple(9*60,    17*60+30, null)
            else -> Triple(9*60,    16*60, null)
        }
    }

    /**
     * 特殊交易日时段（例行安排，非临时突发），返回 null 表示按常规时段。
     * 韩国高考（수능）日 KRX 推迟一小时开盘、推迟一小时收盘（10:00–16:30 KST）：
     * 高考固定在 11 月第三个周四（2021 年因疫情挪到 12 月 3 日属个别例外，不再追溯）。
     */
    private fun getSpecialSession(market: String, date: LocalDate): Triple<Int, Int, Pair<Int, Int>?>? {
        if (market != "KR" || date.monthValue != 11) return null
        val thirdThursday = date.withDayOfMonth(1)
            .with(TemporalAdjusters.nextOrSame(DayOfWeek.THURSDAY))
            .plusWeeks(2)
        return if (date == thirdThursday) Triple(10 * 60, 16 * 60 + 30, null) else null
    }

    /**
     * 判断市场当前是否开盘：交易日历（星期 + 节假日）→ 交易时段（当天有特殊时段时按特殊时段）→ 行情数据佐证。
     * lastTickMs 为该市场代表指数最近一次"交易所侧行情时间"（东财 f124 / 新浪 gb_ / 腾讯港股时间戳，0=未知）。
     * 时段只描述"计划"，接口时间戳才反映"实际"：
     *  - 计划开盘但行情源今天始终没有新数据、或开盘 30 分钟后数据已停滞超 25 分钟 → 视为延迟开市/停市；
     *  - 计划已收盘但仍有当日新数据持续更新 → 视为临时延后收盘（最多延后 30 分钟，仅采信 10 分钟内的时间戳）。
     */
    fun isMarketOpenByTimezone(market: String, timezone: String, lastTickMs: Long = 0L): Boolean {
        val zone = ZoneId.of(timezone)
        val now = ZonedDateTime.now(zone)
        val dow = now.dayOfWeek.value  // 1=Mon..7=Sun
        // 沙特/以色列/埃及周末为周五+周六（周日开盘），与通行的周六+周日相反
        val weekend = if (market in FRIDAY_WEEKEND_MARKETS) setOf(5, 6) else setOf(6, 7)
        if (dow in weekend) return false
        if (!isTodayTradingDay(market, timezone, System.currentTimeMillis())) return false
        val current = now.hour * 60 + now.minute
        val (start, end, lunch) = getSpecialSession(market, now.toLocalDate()) ?: getSessionMinutes(market)
        val scheduledOpen = current in start..end &&
            (lunch == null || current !in lunch.first..lunch.second)
        if (lastTickMs <= 0) return scheduledOpen

        val tick = Instant.ofEpochMilli(lastTickMs).atZone(zone)
        val tickMinute = tick.hour * 60 + tick.minute
        val ageMs = now.toInstant().toEpochMilli() - lastTickMs
        if (tick.toLocalDate() == now.toLocalDate()) {
            if (scheduledOpen) {
                // 开盘 30 分钟后数据仍停滞 25 分钟以上：行情源最多延时约 15 分钟，可判定实际未在交易
                return !(current >= start + 30 && ageMs > 25 * 60_000L)
            }
            // 已过计划收盘：仍有当日成交时间戳持续更新 → 临时延长交易。
            // 上限 30 分钟：行情源收盘后还会做一次结算刷新（如新浪美股约收盘后 1.5 小时），不能据此判为交易中
            return tickMinute > end && tickMinute <= end + 30 && ageMs <= 10 * 60_000L
        }
        // 计划时段内但今天还没有任何成交：开盘 20 分钟仍未开张视为延迟开市（接口时间戳日界已按交易所时区换算）
        return scheduledOpen && current < start + 20
    }

    /** 各市场用于判断"今天是否为交易日"的代表性 Yahoo 标的（同一市场共用一次请求结果） */
    private val MARKET_CALENDAR_SYMBOL = mapOf(
        "US" to "^GSPC", "UK" to "^FTSE", "DE" to "^GDAXI", "FR" to "^FCHI",
        "JP" to "^N225", "KR" to "^KS11", "TW" to "^TWII", "IN" to "^BSESN",
        "HK" to "^HSI", "CN" to "000001.SS", "BR" to "^BVSP",
        "EU" to "^STOXX50E", "CH" to "^SSMI", "NL" to "^AEX", "SE" to "^OMXSPI", "ES" to "^IBEX",
        "CA" to "^GSPTSE", "AR" to "^MERV", "SG" to "^STI", "MY" to "^KLSE", "ID" to "^JKSE",
        "TH" to "^SET.BK", "VN" to "^VNINDEX.VN", "SA" to "^TASI.SR", "IL" to "^TA125.TA",
        "ZA" to "^J203.JO", "EG" to "^EGX30.CA",
    )

    /** 周末是周五+周六的市场（周日开市） */
    private val FRIDAY_WEEKEND_MARKETS = setOf("SA", "IL", "EG")
    private val marketTradingDayCache = mutableMapOf<String, Pair<Boolean, Long>>()
    private val MARKET_CALENDAR_CACHE_TTL = 30 * 60_000L  // 30 分钟；是否交易日只在日期边界变化
    // 交易日历失败短缓存 + 同市场并发去重：Yahoo 在大陆网络会超时 10 秒，
    // 19 个市场串行重试会把首轮行情拖到几分钟（面板一直空白），且 5 秒定时器会不断叠线程。
    private val marketCalendarFailUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val marketCalendarLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val MARKET_CALENDAR_FAIL_TTL = 3 * 60_000L

    /**
     * 判断某市场"今天"是否为交易日（含节假日）。
     * 用 v8/finance/chart（已在其它地方大量使用、无需鉴权）的 currentTradingPeriod 字段——
     * 该字段始终指向最近一个真实交易时段，若其日期不是"今天"，说明今天休市（周末或节假日）。
     * 请求失败 / 无代表标的时，退回"只看星期"。同一市场内多个标的共用同一份结果，且缓存 30 分钟，
     * 避免每次刷新都发请求。
     */
    fun isTodayTradingDay(market: String, timezone: String, now: Long): Boolean {
        val weekdayFallback = ZonedDateTime.now(ZoneId.of(timezone)).dayOfWeek.value.let { it != 6 && it != 7 }

        val cached = marketTradingDayCache[market]
        if (cached != null && now - cached.second < MARKET_CALENDAR_CACHE_TTL) return cached.first
        if (now < (marketCalendarFailUntil[market] ?: 0L)) return cached?.first ?: weekdayFallback
        // 源已确认不可达时直接按星期判断，不再让每个市场各等一次 10 秒超时
        if (!sourceReachable(SRC_YAHOO, now)) {
            marketCalendarFailUntil[market] = now + MARKET_CALENDAR_FAIL_TTL
            return cached?.first ?: weekdayFallback
        }

        // 同一市场并发去重：慢请求期间后来的线程等结果，不重复发请求
        synchronized(marketCalendarLocks.computeIfAbsent(market) { Any() }) {
            val fetchedAt = System.currentTimeMillis()
            val fresh = marketTradingDayCache[market]
            if (fresh != null && fetchedAt - fresh.second < MARKET_CALENDAR_CACHE_TTL) return fresh.first
            if (fetchedAt < (marketCalendarFailUntil[market] ?: 0L))
                return marketTradingDayCache[market]?.first ?: weekdayFallback

            val symbol = MARKET_CALENDAR_SYMBOL[market] ?: return weekdayFallback
            val enc = URLEncoder.encode(resolveYahooSymbol(symbol), "UTF-8")
            val raw = HttpUtil.get("https://query1.finance.yahoo.com/v8/finance/chart/$enc?interval=1d&range=5d",
                label = "市场交易日历")
            if (raw == null) {
                // 失败必须记短 TTL：不缓存会让每轮刷新为每个市场重新超时，线程越堆越多
                marketCalendarFailUntil[market] = System.currentTimeMillis() + MARKET_CALENDAR_FAIL_TTL
                return marketTradingDayCache[market]?.first ?: weekdayFallback
            }

            val isTradingDay = try {
                val result = JSONObject(raw).getJSONObject("chart").getJSONArray("result").getJSONObject(0)
                val meta = result.getJSONObject("meta")
                val gmtOffset = meta.optLong("gmtoffset", 0)
                val regularStart = meta.optJSONObject("currentTradingPeriod")
                    ?.optJSONObject("regular")?.optLong("start", -1) ?: -1L
                if (regularStart <= 0) weekdayFallback
                else {
                    val periodDate = java.time.Instant.ofEpochSecond(regularStart + gmtOffset)
                        .atZone(ZoneId.of("UTC")).toLocalDate()
                    val today = ZonedDateTime.now(ZoneId.of(timezone)).toLocalDate()
                    periodDate == today
                }
            } catch (_: Exception) { weekdayFallback }

            marketTradingDayCache[market] = isTradingDay to System.currentTimeMillis()
            return isTradingDay
        }
    }

    // ══════════════════════════════════════════════════════════════
    // parseSinaData（移植自 src/main/utils/index.ts）
    // ══════════════════════════════════════════════════════════════

    private fun parseSinaData(text: String): Map<String, Pair<Double, Double>> {
        val result = mutableMapOf<String, Pair<Double, Double>>() // symbol -> (price, changePercent)
        val regex = Regex("""var hq_str_(.*?)="(.*?)"""")
        for (m in regex.findAll(text)) {
            val sinaSymbol = m.groupValues[1]
            val arr = m.groupValues[2].split(",")
            var price = Double.NaN
            var changePct = 0.0
            when {
                sinaSymbol.startsWith("gb_") -> {
                    price     = arr.getOrElse(1) { "" }.toDoubleOrNull() ?: Double.NaN
                    changePct = arr.getOrElse(2) { "" }.toDoubleOrNull() ?: 0.0
                }
                sinaSymbol.startsWith("b_") -> {
                    // 全球指数 b_：f1=现价、f3=涨跌%（f2 是涨跌额，与 gb_ 口径不同）；行尾字段数不固定，取前三即可
                    price     = arr.getOrElse(1) { "" }.toDoubleOrNull() ?: Double.NaN
                    changePct = arr.getOrElse(3) { "" }.toDoubleOrNull() ?: 0.0
                }
                sinaSymbol.startsWith("rt_hk") -> {
                    price = arr.getOrElse(2) { "" }.toDoubleOrNull() ?: Double.NaN
                    val prev = arr.getOrElse(3) { "" }.toDoubleOrNull() ?: 0.0
                    if (price.isFinite() && prev > 0) changePct = (price - prev) / prev * 100
                }
                sinaSymbol.startsWith("sh") || sinaSymbol.startsWith("sz") || sinaSymbol.startsWith("bj") -> {
                    val prev = arr.getOrElse(2) { "" }.toDoubleOrNull() ?: 0.0
                    price = arr.getOrElse(3) { "" }.toDoubleOrNull() ?: Double.NaN
                    if (price.isFinite() && prev > 0) changePct = (price - prev) / prev * 100
                }
            }
            if (price.isFinite() && price > 0) result[sinaSymbol] = price to changePct
        }
        return result
    }

    /**
     * 新浪 b_ 行内嵌的交易日期：仅当日期等于该市场当地"今天"时，才认为这条行情是活的。
     * 用作"新浪优先"的准入条件，避免已冻结的 b_ 行被当成实时值。
     * b_ 行内可能混有旧日期字段（如 b_DAX 带 2025-09-26），取其中最大的 ISO 日期作为该行日期。
     */
    private fun parseSinaBFreshKeys(text: String, now: Long): Set<String> {
        val keys = mutableSetOf<String>()
        val dateRe = Regex("""\d{4}-\d{2}-\d{2}""")
        for (m in Regex("""var hq_str_(b_[^=]+)="([^"]*)"""").findAll(text)) {
            val key = m.groupValues[1]
            val sym = SINA_B_TO_SYMBOL[key] ?: continue
            val timezone = GLOBAL_INDEXES.find { it.symbol == sym }?.timezone ?: continue
            val rowDate = dateRe.findAll(m.groupValues[2]).map { it.value }.maxOrNull() ?: continue
            val today = java.time.Instant.ofEpochMilli(now).atZone(ZoneId.of(timezone))
                .toLocalDate().toString()
            if (rowDate == today) keys += key
        }
        return keys
    }

    /**
     * 新浪 gb_ 行的行情时间（第 4 字段，北京时间），用于按"接口实际更新时间"修正开市状态。
     * 只解析日期时间完整可用的行；格式异常、时间明显超前（时钟偏差）的行直接忽略，交由计划时段判断。
     */
    private fun parseSinaQuoteTimes(text: String, now: Long): Map<String, Long> {
        val result = mutableMapOf<String, Long>()
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        for (m in Regex("""var hq_str_(gb_[^=]+)="([^"]*)"""").findAll(text)) {
            val sym = SINA_GB_TO_SYMBOL[m.groupValues[1]] ?: continue
            val raw = m.groupValues[2].split(",").getOrNull(3)?.trim() ?: continue
            val ts = try {
                java.time.LocalDateTime.parse(raw, fmt).atZone(CN_ZONE).toInstant().toEpochMilli()
            } catch (_: Exception) { continue }
            if (ts in 1..now + 10 * 60_000L) result[sym] = ts
        }
        return result
    }

    // ══════════════════════════════════════════════════════════════
    // A股早盘集合竞价
    // 新浪免费接口在竞价期间现价为 0；腾讯 qt.gtimg.cn 在 9:15–9:25 约 3 秒/笔返回
    // 虚拟撮合价，9:25 定格后即开盘价、9:25–9:30 持续展示竞价结果，故窗口内 A 股切换腾讯源。
    // ══════════════════════════════════════════════════════════════

    private val CN_ZONE = ZoneId.of("Asia/Shanghai")
    private val HK_ZONE = ZoneId.of("Asia/Hong_Kong")

    /**
     * A 股涨跌停价（元，昨收 ± 幅度四舍五入到 0.01）：主板 10%（含 ST 与 *ST，
     * 新规已与主板普通股统一，不再适用 5%）、创业板/科创板 20%、北交所 30%。
     */
    private fun cnLimitPrices(symbol: String, prevClose: Double): Pair<Double, Double>? {
        if (prevClose <= 0) return null
        val ratio = when {
            symbol.startsWith("bj") -> 0.30
            symbol.startsWith("sz30") || symbol.startsWith("sh688") || symbol.startsWith("sh689") -> 0.20
            else -> 0.10
        }
        fun round2(v: Double) = Math.floor(v * 100 + 0.5) / 100
        return round2(prevClose * (1 + ratio)) to round2(prevClose * (1 - ratio))
    }

    /**
     * 封单手数（正=涨停买一封单，负=跌停卖一封单，未封板 null）。
     * bidVol1Lots/askVol1Lots 统一按"手"传入（新浪盘口量为股，需先除以 100）。
     */
    private fun cnSealLots(symbol: String, price: Double, prevClose: Double,
                           bidVol1Lots: Double?, askVol1Lots: Double?): Long? {
        if (price <= 0) return null
        val (limitUp, limitDown) = cnLimitPrices(symbol, prevClose) ?: return null
        val eps = 1e-6
        return when {
            price >= limitUp - eps  -> bidVol1Lots?.let { v -> if (v <= 0) null else (v + 0.5).toLong() }
            price <= limitDown + eps -> askVol1Lots?.let { v -> if (v <= 0) null else -(v + 0.5).toLong() }
            else -> null
        }
    }

    /** 当前是否处于 A 股早盘集合竞价展示窗口（上海时区交易日 9:15–9:30） */
    fun isInAStockAuction(now: Long = System.currentTimeMillis()): Boolean {
        val zdt = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), CN_ZONE)
        if (zdt.dayOfWeek.value == 6 || zdt.dayOfWeek.value == 7) return false
        val minutes = zdt.hour * 60 + zdt.minute
        if (minutes < 9 * 60 + 15 || minutes >= 9 * 60 + 30) return false
        return isTodayTradingDay("CN", "Asia/Shanghai", now)
    }

    /**
     * 竞价行情（腾讯批量，50 只/请求）。
     * 只收录行情时间戳落在当天 9:15 之后的标的：北交所等品种竞价期间时间戳仍冻结在
     * 9:15 前、无竞价数据，不收录，由调用方回退新浪的默认表现。
     */
    private fun getAStockAuctionQuotes(symbols: List<String>, silent: Boolean = false,
                                       now: Long = System.currentTimeMillis()): Map<String, StockQuote> {
        if (symbols.isEmpty()) return emptyMap()
        // 注意不能用 BASIC_ISO_DATE：格式化 ZonedDateTime 会带上 "+0800" 偏移后缀，导致与 14 位行情时间戳前缀比对永远失败
        val today = ZonedDateTime.ofInstant(Instant.ofEpochMilli(now), CN_ZONE)
            .format(DateTimeFormatter.ofPattern("yyyyMMdd"))
        val result = mutableMapOf<String, StockQuote>()
        for (chunk in symbols.chunked(50)) {
            val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=${chunk.joinToString(",")}",
                referer = "https://gu.qq.com", label = "A股集合竞价行情", silent = silent) ?: continue
            // 腾讯 A 股字段（0 基）：1=名称 3=现价 4=昨收 30=时间戳yyyyMMddHHmmss 31=涨跌 32=涨跌幅%
            for (m in Regex("""v_(\w+)="([^"]*)"""").findAll(raw)) {
                val symbol = m.groupValues[1]
                val f      = m.groupValues[2].split("~")
                val ts     = f.getOrElse(30) { "" }
                if (ts.length != 14 || !ts.startsWith(today)) continue
                val hhmmss = ts.substring(8).toIntOrNull() ?: continue
                if (hhmmss < 91500) continue
                val q = parseTencentAStock(symbol, f, isAuction = true) ?: continue
                // 9:25 竞价定格后价格即当日开盘价，按正常行情展示，不再带竞价标记
                result[symbol] = q.copy(isAuction = hhmmss < 92500)
            }
        }
        return result
    }

    /** 竞价窗口内的 A 股竞价快照（分时竞价图、行内盘口）；非窗口返回空，由调用方回退常规源 */
    fun getAStockAuctionSnapshots(symbols: List<String>, silent: Boolean = true): Map<String, StockQuote> =
        getAStockAuctionQuotes(symbols, silent)

    // ══════════════════════════════════════════════════════════════
    // A 股快照解析
    // 新浪字段（0 基）：0 名称 2 昨收 3 现价 8 累计量(股) 9 累计额(元)
    //   10/11 买一量(股)/价 … 18/19 买五量/价，20/21 卖一量/价 … 28/29 卖五量/价，30 日期 31 时间
    // 腾讯字段（0 基）：1 名称 3 现价 4 昨收 6 累计量(手) 30 时间戳
    //   9/10 买一价/量 … 17/18 买五价/量，19/20 卖一价/量 … 27/28 卖五价/量，37 累计额(万元) 47/48 涨跌停价
    // ══════════════════════════════════════════════════════════════

    internal fun parseSinaAStock(symbol: String, fields: List<String>): StockQuote? {
        if (fields.size < 32) return null
        val name      = fields[0].trim().takeIf { it.isNotEmpty() } ?: return null
        val prevClose = fields[2].toDoubleOrNull() ?: return null
        val priceRaw  = fields[3].toDoubleOrNull() ?: return null
        if (prevClose <= 0) return null
        val price     = priceRaw.takeIf { it > 0 } ?: prevClose
        val change    = if (priceRaw > 0) price - prevClose else 0.0
        val changePct = change / prevClose * 100

        fun level(volIdx: Int, priceIdx: Int): OrderBookLevel? {
            val p = fields[priceIdx].toDoubleOrNull() ?: return null
            val lots = fields[volIdx].toDoubleOrNull()?.let { (it / 100 + 0.5).toLong() } ?: return null
            return if (p > 0 && lots > 0) OrderBookLevel(p, lots) else null
        }
        val bids = (0 until 5).mapNotNull { level(10 + it * 2, 11 + it * 2) }
        val asks = (0 until 5).mapNotNull { level(20 + it * 2, 21 + it * 2) }
        val book = if (bids.isEmpty() && asks.isEmpty()) null else OrderBook(bids, asks)
        val seal = cnSealLots(symbol, priceRaw, prevClose,
            bids.firstOrNull()?.lots?.toDouble(), asks.firstOrNull()?.lots?.toDouble())
        val quoteTime = try {
            ZonedDateTime.of(LocalDate.parse(fields[30]), LocalTime.parse(fields[31]), CN_ZONE)
                .toInstant().toEpochMilli()
        } catch (_: Exception) { 0L }

        val volumeShares = fields[8].toDoubleOrNull()?.toLong()
        return StockQuote(symbol, name, price, prevClose, change, changePct,
            sealLots = seal, book = book,
            volumeShares = volumeShares,
            amountYuan = fields[9].toDoubleOrNull(),
            quoteTime = quoteTime,
            // 新浪停牌/未开盘时现价为 0（上面回落为昨收），用原始现价或成交量判定当日是否已有成交
            hasTrade = priceRaw > 0 || (volumeShares ?: 0L) > 0)
    }

    internal fun parseTencentAStock(symbol: String, fields: List<String>,
                                   isAuction: Boolean = false): StockQuote? {
        val name      = fields.getOrElse(1) { symbol }.ifEmpty { symbol }
        val price     = fields.getOrElse(3) { "" }.toDoubleOrNull() ?: return null
        val prevClose = fields.getOrElse(4) { "" }.toDoubleOrNull() ?: return null
        if (price <= 0 || prevClose <= 0) return null
        val change    = fields.getOrElse(31) { "" }.toDoubleOrNull() ?: (price - prevClose)
        val changePct = fields.getOrElse(32) { "" }.toDoubleOrNull() ?: (change / prevClose * 100)

        fun level(priceIdx: Int, volIdx: Int): OrderBookLevel? {
            val p = fields.getOrNull(priceIdx)?.toDoubleOrNull() ?: return null
            val lots = fields.getOrNull(volIdx)?.toDoubleOrNull()?.let { (it + 0.5).toLong() } ?: return null
            return if (p > 0 && lots > 0) OrderBookLevel(p, lots) else null
        }
        val bids = (0 until 5).mapNotNull { level(9 + it * 2, 10 + it * 2) }
        val asks = (0 until 5).mapNotNull { level(19 + it * 2, 20 + it * 2) }
        val book = if (bids.isEmpty() && asks.isEmpty()) null else OrderBook(bids, asks)

        val ts = fields.getOrElse(30) { "" }
        val quoteTime = if (ts.length == 14) {
            try {
                ZonedDateTime.of(
                    LocalDate.of(ts.substring(0, 4).toInt(), ts.substring(4, 6).toInt(), ts.substring(6, 8).toInt()),
                    LocalTime.of(ts.substring(8, 10).toInt(), ts.substring(10, 12).toInt(), ts.substring(12, 14).toInt()),
                    CN_ZONE
                ).toInstant().toEpochMilli()
            } catch (_: Exception) { 0L }
        } else 0L

        // 集合竞价（9:15–9:30 腾讯竞价源）：
        //   - 9:25 前 f[10]/f[20]（买一/卖一量）恒等于累计匹配量（手），f[6] 成交量为 0；
        //   - 9:25 定格后 f[6] 变为开盘成交量（手），盘口恢复真实五档，匹配量改取 f[6]；
        //   - 未匹配量藏在买二~买五 / 卖二~卖五里「价格为 0 但量不为 0」的档位（买侧正、卖侧负），
        //     与 f[50] 委差等值，仅 9:25 前有意义。
        val hhmmss = if (ts.length == 14) ts.substring(8).toIntOrNull() else null
        val inAuction = isAuction && hhmmss != null && hhmmss in 91500..92959
        val frozen = inAuction && hhmmss!! >= 92500
        val auctionMatchLots: Long? = if (!inAuction) null else
            (if (frozen) fields.getOrNull(6) else fields.getOrNull(10))
                ?.toDoubleOrNull()?.takeIf { it > 0 }?.toLong()
        val auctionUnmatchedLots: Long? = if (!inAuction || frozen) null else {
            var unmatched = 0L
            for (i in 1..4) { // 买二~买五：价 11/13/15/17，量 12/14/16/18
                val p = fields.getOrNull(9 + i * 2)?.toDoubleOrNull() ?: 0.0
                val v = fields.getOrNull(10 + i * 2)?.toDoubleOrNull() ?: 0.0
                if (p <= 0 && v > 0) unmatched += v.toLong()
            }
            for (i in 1..4) { // 卖二~卖五：价 21/23/25/27，量 22/24/26/28
                val p = fields.getOrNull(19 + i * 2)?.toDoubleOrNull() ?: 0.0
                val v = fields.getOrNull(20 + i * 2)?.toDoubleOrNull() ?: 0.0
                if (p <= 0 && v > 0) unmatched -= v.toLong()
            }
            // 兜底：部分标的/版本把虚拟未匹配量放在真实价位档（零价档位为空），
            // 竞价期委差 f[50] 与净未匹配量等值，避免「未匹配」恒空
            unmatched.takeIf { it != 0L }
                ?: fields.getOrNull(50)?.toDoubleOrNull()?.toLong()?.takeIf { it != 0L }
        }
        // 竞价期累计量/额：匹配量 × 价，让顶栏「量」不再是 0
        val auctionVolumeShares = auctionMatchLots?.let { it * 100 }
        val auctionAmountYuan = auctionMatchLots?.let { it * 100.0 * price }
        val volumeShares = auctionVolumeShares
            ?: fields.getOrNull(6)?.toDoubleOrNull()?.takeIf { it > 0 }?.let { (it * 100).toLong() }
        val amountYuan = auctionAmountYuan
            ?: fields.getOrNull(37)?.toDoubleOrNull()?.takeIf { it > 0 }?.let { it * 10_000 }

        val limitUp   = fields.getOrNull(47)?.toDoubleOrNull()
        val limitDown = fields.getOrNull(48)?.toDoubleOrNull()
        val seal = when {
            limitUp != null && price >= limitUp -> bids.firstOrNull()?.lots
            limitDown != null && price <= limitDown -> asks.firstOrNull()?.lots?.let { -it }
            else -> null
        }

        return StockQuote(symbol, name, price, prevClose, change, changePct,
            sealLots = seal, book = book,
            volumeShares = volumeShares,
            amountYuan = amountYuan,
            auctionMatchLots = auctionMatchLots,
            auctionUnmatchedLots = auctionUnmatchedLots,
            quoteTime = quoteTime,
            hasTrade = (volumeShares ?: 0L) > 0 || (amountYuan ?: 0.0) > 0)
    }

    /**
     * A 股实时快照批量拉取（分时盘口轮询专用）：新浪优先，整段失败回退腾讯。
     * 返回项含五档盘口、累计成交量/额与行情时间；silent 时不写接口日志。
     */
    fun getAStockSnapshots(symbols: List<String>, silent: Boolean = true): Map<String, StockQuote> {
        val cn = symbols.filter { it.startsWith("sh") || it.startsWith("sz") || it.startsWith("bj") }
        if (cn.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, StockQuote>()
        // 竞价窗口：新浪现价为 0、盘口为空，优先腾讯竞价源（含撮合价/匹配量/虚拟盘口）
        val auction = if (isInAStockAuction()) getAStockAuctionQuotes(cn, silent) else emptyMap()
        result.putAll(auction)
        for (chunk in (cn - auction.keys).chunked(60)) {
            val list = chunk.joinToString(",")
            val raw = HttpUtil.getGbk("https://hq.sinajs.cn/list=$list",
                    "https://finance.sina.com.cn", "A股实时快照", silent)
                ?: HttpUtil.getGbk("http://hq.sinajs.cn/list=$list",
                    "http://finance.sina.com.cn", "A股实时快照", silent)
            if (raw != null) {
                for (m in Regex("""var hq_str_([^=]+)="([^"]+)"""").findAll(raw)) {
                    val symbol = m.groupValues[1].trim()
                    parseSinaAStock(symbol, m.groupValues[2].split(","))?.let { result[symbol] = it }
                }
            } else {
                val tRaw = HttpUtil.getGbk("https://qt.gtimg.cn/q=$list",
                    "https://gu.qq.com", "A股实时快照", silent) ?: continue
                for (m in Regex("""v_(\w+)="([^"]*)"""").findAll(tRaw)) {
                    val symbol = m.groupValues[1]
                    parseTencentAStock(symbol, m.groupValues[2].split("~"))?.let { result[symbol] = it }
                }
            }
        }
        return result
    }

    // ══════════════════════════════════════════════════════════════
    // 股票行情（移植自 registerStockQuoteHandlers，扩展支持港股/美股）
    // ══════════════════════════════════════════════════════════════

    fun getStockQuotes(symbols: List<String>): Map<String, StockQuote> {
        if (symbols.isEmpty()) return emptyMap()
        val result = mutableMapOf<String, StockQuote>()

        // Separate by market
        // 北交所 bj 前缀与沪深同走新浪 A 股协议，字段布局一致
        val aShares  = symbols.filter { it.startsWith("sh") || it.startsWith("sz") || it.startsWith("bj") }
        val hkShares = symbols.filter { it.startsWith("hk") }
        val thsShares = symbols.filter { isThsSymbol(it) }
        val usShares = symbols.filter {
            !it.startsWith("sh") && !it.startsWith("sz") && !it.startsWith("bj") &&
                !it.startsWith("hk") && !isThsSymbol(it)
        }

        // 同花顺自有指数：股票页复用 THS 快照源（按代码取 realhead，各代码独立缓存）
        if (thsShares.isNotEmpty()) {
            val now = System.currentTimeMillis()
            for (sym in thsShares) {
                val code = thsCodeOf(sym) ?: continue
                fetchThsStockQuote(code, now)?.let { q -> result[sym] = q.copy(symbol = sym) }
            }
            if (result.keys.any { isThsSymbol(it) }) markSource(Scopes.STOCK_THS, "ths")
        }

        // A股集合竞价窗口（9:15–9:30）内优先腾讯竞价源，取不到的回退新浪
        val aSharesViaSina = if (aShares.isNotEmpty() && isInAStockAuction()) {
            val auction = getAStockAuctionQuotes(aShares)
            result.putAll(auction)
            aShares - auction.keys
        } else aShares

        // A-shares via Sina（https 优先，部分网络对 http 拦截后再回退）。
        // 新浪整段失败（代理/网关把 hq.sinajs.cn 拦成 403/404）时回退腾讯，避免整页无数据
        if (aSharesViaSina.isNotEmpty()) {
            for (chunk in aSharesViaSina.chunked(60)) {
                val list = chunk.joinToString(",")
                val raw = HttpUtil.getGbk("https://hq.sinajs.cn/list=$list",
                        "https://finance.sina.com.cn", label = "A股行情")
                    ?: HttpUtil.getGbk("http://hq.sinajs.cn/list=$list",
                        "http://finance.sina.com.cn", label = "A股行情")
                // 新浪 200 但整段解析不出数据（网关替换成空页）同样视为失败，继续走腾讯
                val viaSina = mutableMapOf<String, StockQuote>()
                if (raw != null) {
                    val re = Regex("""var hq_str_([^=]+)="([^"]+)"""")
                    for (m in re.findAll(raw)) {
                        val symbol = m.groupValues[1].trim()
                        parseSinaAStock(symbol, m.groupValues[2].split(","))?.let { viaSina[symbol] = it }
                    }
                }
                if (viaSina.isNotEmpty()) {
                    markSource(Scopes.STOCK_CN, "sina")
                    result.putAll(viaSina)
                    continue
                }
                val tRaw = HttpUtil.getGbk("https://qt.gtimg.cn/q=$list",
                    referer = "https://gu.qq.com", label = "A股行情-腾讯") ?: continue
                var hit = false
                for (m in Regex("""v_(\w+)="([^"]*)"""").findAll(tRaw)) {
                    val symbol = m.groupValues[1]
                    parseTencentAStock(symbol, m.groupValues[2].split("~"))?.let {
                        result[symbol] = it
                        hit = true
                    }
                }
                if (hit) markSource(Scopes.STOCK_CN, "tencent")
            }
        }

        // 港股：腾讯 r_hk 单票（含量/额/行情时间），腾讯缺失时用新浪 rt_hk 兜底
        val hkMissing = mutableListOf<String>()
        for (sym in hkShares) {
            val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=r_$sym", referer = "https://gu.qq.com",
                label = "港股行情")
            val q = raw?.let { Regex("""v_[^=]+="([^"]*)"""").find(it) }
                ?.groupValues?.get(1)?.split("~")
                ?.let { parseTencentHkRow(sym, it) }
            if (q != null) result[sym] = q else hkMissing += sym
        }
        if (result.keys.any { it.startsWith("hk") }) markSource(Scopes.STOCK_HK, "tencent")
        if (hkMissing.isNotEmpty()) {
            val raw = HttpUtil.getGbk(
                "https://hq.sinajs.cn/list=${hkMissing.joinToString(",") { "rt_$it" }}",
                "https://finance.sina.com.cn", label = "港股行情-新浪")
            if (raw != null) {
                markSource(Scopes.STOCK_HK, "sina")
                for (m in Regex("""var hq_str_rt_([^=]+)="([^"]*)"""").findAll(raw)) {
                    val sym = m.groupValues[1].trim()
                    parseSinaHkQuote(sym, m.groupValues[2].split(","))?.let { result[sym] = it }
                }
            }
        }

        // 美股：腾讯 qt 批量（30 只/请求，含中文名与当日 OHLCV），缺失的再用新浪 gb_ 兜底。
        // Yahoo 在大陆网络不可达，逐个请求还会把整批拖到超时，已移除。
        if (usShares.isNotEmpty()) {
            val snaps = fetchUsSnapshots(usShares)
            if (snaps.isNotEmpty()) markSource(Scopes.STOCK_US, "tencent")
            for ((sym, s) in snaps) {
                result[sym] = StockQuote(
                    symbol = sym, name = s.name,
                    price = s.price, prevClose = s.prevClose,
                    change = s.change, changePercent = s.changePercent,
                    volumeShares = s.volumeShares.takeIf { it.isFinite() && it > 0 }?.toLong(),
                    amountYuan = s.amount.takeIf { it.isFinite() && it > 0 },
                    quoteTime = s.quoteTime,
                    hasTrade = (s.volumeShares.isFinite() && s.volumeShares > 0) ||
                        (s.amount.isFinite() && s.amount > 0)
                )
            }
            val missing = usShares.filter { it !in result }
            if (missing.isNotEmpty()) {
                val viaSina = fetchUsQuotesViaSina(missing)
                if (viaSina.isNotEmpty()) {
                    result.putAll(viaSina)
                    markSource(Scopes.STOCK_US, "sina")
                }
            }
        }

        // 美股盘前/盘后延伸数据：Yahoo v8 chart 的 meta 从未提供 pre/postMarketPrice 字段
        // （旧读取逻辑永远不生效），改在盘前/盘后窗口用新浪 gb_ 批量补充
        val usSession = currentUsSession()
        if (usShares.isNotEmpty() &&
            (usSession == UsSession.PRE || usSession == UsSession.POST)) {
            for ((sym, pair) in getUsExtendedQuotes(usShares, usSession)) {
                val q = result[sym] ?: continue
                result[sym] = q.copy(
                    extendedPrice = pair.first,
                    extendedChangePercent = pair.second,
                    extendedSession = if (usSession == UsSession.PRE)
                        ExtendedSession.PRE_MARKET else ExtendedSession.POST_MARKET
                )
            }
        }

        return result
    }

    /**
     * 新浪 gb_ 批量取美股盘前/盘后价（symbols 为不带市场前缀的裸代码）。
     * 返回 代码 → (延伸价, 相对最近正式收盘的涨跌幅%)；延伸时间戳非当天（ET）视为陈旧数据丢弃。
     */
    private fun getUsExtendedQuotes(symbols: List<String>, session: UsSession): Map<String, Pair<Double, Double>> {
        val result = mutableMapOf<String, Pair<Double, Double>>()
        if (session != UsSession.PRE && session != UsSession.POST) return result
        val codeToSym = symbols.associateBy { "gb_" + it.lowercase() }
        for (chunk in codeToSym.keys.chunked(30)) {
            val raw = HttpUtil.getGbk("http://hq.sinajs.cn/list=${chunk.joinToString(",")}",
                "http://finance.sina.com.cn", label = "美股延伸时段行情") ?: continue
            for (m in Regex("""var hq_str_gb_([^=]+)="([^"]*)"""").findAll(raw)) {
                val sym = codeToSym["gb_" + m.groupValues[1].lowercase()] ?: continue
                val f   = m.groupValues[2].split(",")
                if (f.size < 27) continue
                val close = f[1].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                val ext   = f[21].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                if (parseSinaUsStamp(f.getOrElse(24) { "" }) != etToday()) continue
                result[sym] = ext to (ext - close) / close * 100
            }
        }
        return result
    }

    // ══════════════════════════════════════════════════════════════
    // 美股快照（腾讯 qt 字段位经实盘响应核对）
    // ══════════════════════════════════════════════════════════════

    /** 美股代码规范化：大写、东财下划线风格转点号（BRK_B → BRK.B） */
    fun normalizeUsSymbol(raw: String): String = raw.trim().uppercase().replace('_', '.')

    /**
     * 美股单票快照。volumeShares 为股，amount 为美元（腾讯美股口径）；
     * tradeDate 为行情所属美东交易日，供图表判断当日 bar 是否已入历史。
     */
    data class UsSnapshot(
        val symbol: String, val name: String,
        val price: Double, val prevClose: Double,
        val open: Double, val high: Double, val low: Double,
        val volumeShares: Double, val amount: Double,
        val change: Double, val changePercent: Double,
        val quoteTime: Long,
        val tradeDate: LocalDate?,
        /** 腾讯内部代码（如 AAPL.OQ / BRK.B.N），复权 K 线接口需要交易所后缀 */
        val tencentCode: String = ""
    )

    /** 腾讯 qt 批量拉取美股快照（点号代码保持原样，如 usBRK.B） */
    fun fetchUsSnapshots(symbols: List<String>): Map<String, UsSnapshot> {
        if (symbols.isEmpty()) return emptyMap()
        val normToOrig = LinkedHashMap<String, String>()
        for (s in symbols) normToOrig.putIfAbsent(normalizeUsSymbol(s), s)
        val result = mutableMapOf<String, UsSnapshot>()
        for (chunk in normToOrig.keys.chunked(30)) {
            val list = chunk.joinToString(",") { "us$it" }
            val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=$list",
                referer = "https://gu.qq.com", label = "美股行情") ?: continue
            for (m in Regex("""v_us([^=]+)="([^"]*)"""").findAll(raw)) {
                val orig = normToOrig[normalizeUsSymbol(m.groupValues[1])] ?: continue
                parseTencentUsRow(orig, m.groupValues[2].split("~"))?.let { result[orig] = it }
            }
        }
        return result
    }

    /** 美股最近交易日 OHLCV（图表补当日 bar 用）；取不到返回 null */
    fun getUsDailySnapshot(symbol: String): UsSnapshot? = fetchUsSnapshots(listOf(symbol))[symbol]

    /**
     * 腾讯美股行解析。字段位：1 名称，3 现价，4 昨收，5 开盘，6 成交量(股)，
     * 30 行情时间(美东)，31 涨跌额，32 涨跌幅%，33 最高，34 最低，37 成交额(美元)。
     */
    internal fun parseTencentUsRow(symbol: String, f: List<String>): UsSnapshot? {
        if (f.size < 40) return null
        fun num(i: Int): Double? = f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val price = num(3)?.takeIf { it > 0 } ?: return null
        val prev  = num(4)?.takeIf { it > 0 } ?: price
        val timeStr = f.getOrElse(30) { "" }.trim()
        val tradeDate = runCatching { LocalDate.parse(timeStr.take(10)) }.getOrNull()
        val quoteTime = runCatching {
            LocalDateTime.parse(timeStr, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                .atZone(NY_ZONE).toInstant().toEpochMilli()
        }.getOrNull() ?: 0L
        return UsSnapshot(
            symbol = symbol,
            name = f.getOrElse(1) { "" }.trim().ifEmpty { symbol },
            price = price, prevClose = prev,
            open = num(5)?.takeIf { it > 0 } ?: Double.NaN,
            high = num(33)?.takeIf { it > 0 } ?: Double.NaN,
            low  = num(34)?.takeIf { it > 0 } ?: Double.NaN,
            volumeShares = num(6) ?: Double.NaN,
            amount = num(37) ?: Double.NaN,
            change = num(31) ?: (price - prev),
            changePercent = num(32) ?: if (prev > 0) (price - prev) / prev * 100 else 0.0,
            quoteTime = quoteTime,
            tradeDate = tradeDate,
            tencentCode = f.getOrElse(2) { "" }.trim()
        )
    }

    /** 新浪 gb_ 兜底（腾讯失败时）：只要求价/昨收/涨跌幅，成交量与成交额缺失留空 */
    private fun fetchUsQuotesViaSina(symbols: List<String>): Map<String, StockQuote> {
        val codeToSym = symbols.associateBy { "gb_" + normalizeUsSymbol(it).lowercase() }
        val result = mutableMapOf<String, StockQuote>()
        for (chunk in codeToSym.keys.chunked(30)) {
            val list = chunk.joinToString(",")
            val raw = HttpUtil.getGbk("https://hq.sinajs.cn/list=$list",
                    "https://finance.sina.com.cn", label = "美股行情-新浪")
                ?: HttpUtil.getGbk("http://hq.sinajs.cn/list=$list",
                    "http://finance.sina.com.cn", label = "美股行情-新浪") ?: continue
            for (m in Regex("""var hq_str_gb_([^=]+)="([^"]*)"""").findAll(raw)) {
                val sym = codeToSym["gb_" + m.groupValues[1].lowercase()] ?: continue
                val f = m.groupValues[2].split(",")
                if (f.size < 27) continue
                val price = f[1].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                val prev  = f[26].toDoubleOrNull()?.takeIf { it > 0 } ?: price
                val change = price - prev
                result[sym] = StockQuote(
                    symbol = sym,
                    name = f[0].trim().ifEmpty { sym },
                    price = price, prevClose = prev,
                    change = change,
                    changePercent = if (prev > 0) change / prev * 100 else 0.0
                )
            }
        }
        return result
    }

    // ══════════════════════════════════════════════════════════════
    // 港股行情解析（单位：成交量股、成交额港元）
    // ══════════════════════════════════════════════════════════════

    /**
     * 腾讯 r_hk 行解析。字段位：1 名称，3 现价，4 昨收，5 开盘，6 成交量(股)，30 行情时间(港股)，
     * 31 涨跌额，32 涨跌幅%，33 最高，34 最低，37 成交额(港元)。
     */
    internal fun parseTencentHkRow(symbol: String, f: List<String>): StockQuote? {
        if (f.size < 38) return null
        fun num(i: Int): Double? = f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val price = num(3)?.takeIf { it > 0 } ?: return null
        val prev  = num(4)?.takeIf { it > 0 } ?: return null
        val change = num(31) ?: (price - prev)
        return StockQuote(
            symbol = symbol,
            name = f.getOrElse(1) { "" }.trim().ifEmpty { symbol },
            price = price, prevClose = prev,
            change = change,
            changePercent = num(32) ?: (change / prev * 100),
            volumeShares = num(6)?.takeIf { it > 0 }?.toLong(),
            amountYuan = num(37)?.takeIf { it > 0 },
            quoteTime = parseHkQuoteTime(f.getOrNull(30)) ?: 0L,
            hasTrade = (num(6) ?: 0.0) > 0 || (num(37) ?: 0.0) > 0
        )
    }

    /**
     * 新浪 rt_hk 行解析（腾讯失败时的兜底）。字段位：2 开盘，3 昨收，4 最高，5 最低，6 现价，
     * 7 涨跌额，8 涨跌幅%，11 成交额(港元)，12 成交量(股)，17 日期，18 时间。
     */
    internal fun parseSinaHkQuote(symbol: String, f: List<String>): StockQuote? {
        if (f.size < 19) return null
        fun num(i: Int): Double? = f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val price = num(6)?.takeIf { it > 0 } ?: return null
        val prev  = num(3)?.takeIf { it > 0 } ?: return null
        val change = num(7) ?: (price - prev)
        val date = f.getOrElse(17) { "" }.trim()
        val time = f.getOrElse(18) { "" }.trim()
        val quoteTime = if (date.isNotEmpty() && time.isNotEmpty())
            parseHkQuoteTime("$date $time") else null
        return StockQuote(
            symbol = symbol,
            name = f.getOrElse(1) { "" }.trim().ifEmpty { symbol },
            price = price, prevClose = prev,
            change = change,
            changePercent = num(8) ?: (change / prev * 100),
            volumeShares = num(12)?.takeIf { it > 0 }?.toLong(),
            amountYuan = num(11)?.takeIf { it > 0 },
            quoteTime = quoteTime ?: 0L,
            hasTrade = (num(12) ?: 0.0) > 0 || (num(11) ?: 0.0) > 0
        )
    }

    /** 港股行情时间：腾讯与新浪均为 "yyyy/MM/dd HH:mm:ss"（交易所本地时间） */
    internal fun parseHkQuoteTime(raw: String?): Long? {
        val ts = raw?.trim().orEmpty()
        if (ts.isEmpty()) return null
        return try {
            LocalDateTime.parse(ts, DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"))
                .atZone(HK_ZONE).toInstant().toEpochMilli()
        } catch (_: Exception) { null }
    }

    // ══════════════════════════════════════════════════════════════
    // A 股单票详情（右键「股票详情」）
    // 主源东财 push2 快照：一次请求覆盖盘口、估值、股本与盘后成交；
    // 东财偶发 TLS 握手重置，腾讯 qt.gtimg.cn 作降级（缺 EPS/BPS，按估值反推）。
    // ══════════════════════════════════════════════════════════════

    /**
     * 场内基金（ETF/LOF）判定，用于详情页字段切换与净值补取。
     * 腾讯快照类型字段（gp-a/etf/lof）是权威来源，这里仅作腾讯不可用时的代码段兜底。
     */
    fun isExchangeFund(symbol: String): Boolean {
        val s = symbol.trim().lowercase()
        val code = s.removePrefix("sh").removePrefix("sz").removePrefix("bj")
        return when {
            s.startsWith("sh") -> listOf("50", "51", "52", "56", "58").any { code.startsWith(it) }
            s.startsWith("sz") -> code.startsWith("15") || code.startsWith("16")
            else -> false
        }
    }

    /** A 股代码 → 东财 secid：沪市 1，深市/北交所 0；港股/美股不走此入口 */
    private fun toEmSecid(symbol: String): String? = when {
        symbol.startsWith("sh") -> "1." + symbol.removePrefix("sh")
        symbol.startsWith("sz") -> "0." + symbol.removePrefix("sz")
        symbol.startsWith("bj") -> "0." + symbol.removePrefix("bj")
        else -> null
    }

    fun getStockDetail(symbol: String): StockDetail? {
        val secid = toEmSecid(symbol)
        if (secid != null) return fetchEmStockDetail(symbol, secid) ?: fetchTencentStockDetail(symbol)
        if (symbol.startsWith("hk", ignoreCase = true))
            return fetchHkStockDetail(symbol) ?: fetchSinaHkStockDetail(symbol)
        return fetchTencentUsDetail(symbol)
    }

    /** 资金博弈/相关板块仅 A 股（东财 secid 体系）提供 */
    fun supportsStockFlow(symbol: String): Boolean = toEmSecid(symbol) != null

    /**
     * 美股详情（腾讯单票）：字段位 39 PE(TTM)、43 振幅%、44 流通市值(亿美元)、
     * 45 总市值(亿美元)、47 EPS(TTM)、56 品种、62 总股本、63 流通股本。
     */
    private fun fetchTencentUsDetail(symbol: String): StockDetail? {
        val sym = normalizeUsSymbol(symbol)
        val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=us$sym",
            referer = "https://gu.qq.com", label = "股票详情-腾讯美股") ?: return null
        val m = Regex("""v_[^=]+="([^"]*)"""").find(raw) ?: return null
        val f = m.groupValues[1].split("~")
        val snap = parseTencentUsRow(symbol, f) ?: return null
        fun num(i: Int): Double? = f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        return StockDetail(
            symbol = symbol,
            name = snap.name,
            price = snap.price,
            change = snap.change,
            changePercent = snap.changePercent,
            high = snap.high.takeIf { it.isFinite() },
            low = snap.low.takeIf { it.isFinite() },
            open = snap.open.takeIf { it.isFinite() },
            prevClose = snap.prevClose,
            // 美股以“手”展示时按 100 股折算，保持详情页单位一致
            volumeLots = snap.volumeShares.takeIf { it.isFinite() && it > 0 }?.div(100.0),
            amountYuan = snap.amount.takeIf { it.isFinite() && it > 0 },
            amplitude = num(43)?.takeIf { it > 0 },
            peTtm = num(39)?.takeIf { it != 0.0 },
            epsTtm = num(47)?.takeIf { it != 0.0 },
            totalShares = num(62)?.takeIf { it > 0 },
            floatShares = num(63)?.takeIf { it > 0 },
            totalCapYuan = num(45)?.takeIf { it > 0 }?.times(100_000_000),
            floatCapYuan = num(44)?.takeIf { it > 0 }?.times(100_000_000),
            quoteTime = snap.quoteTime.takeIf { it > 0 },
            source = "腾讯",
            // 美股 ETF 无净值/溢折价源，仍按个股网格展示（GP-ETF 也走此页）
            isFund = false
        )
    }

    private fun fetchEmStockDetail(symbol: String, secid: String): StockDetail? {
        val fields = "f43,f44,f45,f46,f47,f48,f57,f58,f60,f84,f85,f86,f92,f108," +
            "f116,f117,f162,f163,f164,f167,f168,f169,f170,f171,f260,f261"
        val raw = HttpUtil.get(
            "https://push2.eastmoney.com/api/qt/stock/get?secid=$secid&ut=$EM_UT&fltt=2&invt=2&fields=$fields",
            label = "股票详情"
        ) ?: return null
        val data = try { JSONObject(raw).optJSONObject("data") } catch (_: Exception) { null } ?: return null
        fun num(key: String): Double? = data.optDouble(key, Double.NaN).takeIf { it.isFinite() }
        val quoteTime = num("f86")?.toLong()?.let { if (it < 1_000_000_000_000L) it * 1000 else it }
        return StockDetail(
            symbol = symbol,
            name = data.optString("f58", "").ifBlank { symbol },
            price = num("f43"),
            change = num("f169"),
            changePercent = num("f170"),
            high = num("f44"),
            low = num("f45"),
            open = num("f46"),
            prevClose = num("f60"),
            volumeLots = num("f47"),
            amountYuan = num("f48"),
            turnoverRate = num("f168"),
            amplitude = num("f171"),
            peStatic = num("f163"),
            peTtm = num("f164"),
            peDynamic = num("f162"),
            epsTtm = num("f108"),
            bps = num("f92"),
            pb = num("f167"),
            floatShares = num("f85"),
            totalShares = num("f84"),
            floatCapYuan = num("f117"),
            totalCapYuan = num("f116"),
            afterHoursVolumeLots = num("f260")?.takeIf { it > 0 },
            afterHoursAmountYuan = num("f261")?.takeIf { it > 0 },
            quoteTime = quoteTime,
            source = "东方财富",
            isFund = isExchangeFund(symbol)
        )
    }

    /** 腾讯降级：字段位见 qt.gtimg.cn A 股协议；缺 EPS/BPS，用 现价÷估值 反推 */
    private fun fetchTencentStockDetail(symbol: String): StockDetail? {
        val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=$symbol", referer = "https://gu.qq.com",
            label = "股票详情-腾讯") ?: return null
        val m = Regex("""v_[^=]+="([^"]*)"""").find(raw) ?: return null
        val f = m.groupValues[1].split("~")
        if (f.size < 60) return null
        fun num(i: Int): Double? = f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val price = num(3)
        val peTtm = num(39)
        val pb    = num(46)
        return StockDetail(
            symbol = symbol,
            name = f.getOrElse(1) { "" }.ifBlank { symbol },
            price = price,
            change = num(31),
            changePercent = num(32),
            high = num(33),
            low = num(34),
            open = num(5),
            prevClose = num(4),
            volumeLots = num(36),
            amountYuan = num(37)?.times(10_000),
            turnoverRate = num(38),
            amplitude = num(43),
            peStatic = num(53),
            peTtm = peTtm,
            peDynamic = num(52),
            epsTtm = if (price != null && peTtm != null && peTtm > 0) price / peTtm else null,
            bps = if (price != null && pb != null && pb > 0) price / pb else null,
            pb = pb,
            floatShares = num(72),
            totalShares = num(73),
            floatCapYuan = num(44)?.times(100_000_000),
            totalCapYuan = num(45)?.times(100_000_000),
            afterHoursVolumeLots = num(59)?.takeIf { it > 0 },
            afterHoursAmountYuan = num(58)?.times(10_000)?.takeIf { it > 0 },
            quoteTime = parseTencentQuoteTime(f.getOrNull(30)),
            source = "腾讯",
            // 腾讯 61 位为品种类型：股票 GP-A，场内基金 ETF/LOF
            isFund = f.getOrElse(61) { "" }.trim().uppercase().let { it == "ETF" || it == "LOF" }
        )
    }

    /**
     * 港股详情（腾讯 r_hk 单票）：3 现价/4 昨收/5 今开/6 成交量(股)/30 行情时间/
     * 31 涨跌/32 涨跌幅/33 高/34 低/37 成交额(港元)/39 PE(TTM)/43 振幅%/
     * 44 流通市值(亿港元)/45 总市值(亿港元)/59 换手率%/60 每手股数/69 总股本/70 流通股本。
     * 腾讯未提供 PB/BPS，留空；EPS 由 现价÷PE 反推。
     */
    private fun fetchHkStockDetail(symbol: String): StockDetail? {
        val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=r_$symbol", referer = "https://gu.qq.com",
            label = "股票详情-腾讯港股") ?: return null
        val f = Regex("""v_[^=]+="([^"]*)"""").find(raw)?.groupValues?.get(1)?.split("~")
            ?: return null
        return parseTencentHkDetail(symbol, f)
    }

    internal fun parseTencentHkDetail(symbol: String, f: List<String>): StockDetail? {
        if (f.size < 61) return null
        fun num(i: Int): Double? = f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val price = num(3)?.takeIf { it > 0 } ?: return null
        val prev  = num(4)?.takeIf { it > 0 } ?: return null
        val peTtm = num(39)?.takeIf { it > 0 }
        val lot = num(60)?.takeIf { it > 0 } ?: 100.0
        val shares = num(6)?.takeIf { it > 0 }
        return StockDetail(
            symbol = symbol,
            name = f.getOrElse(1) { "" }.trim().ifBlank { symbol },
            price = price,
            change = num(31) ?: (price - prev),
            changePercent = num(32) ?: ((price - prev) / prev * 100),
            high = num(33),
            low = num(34),
            open = num(5),
            prevClose = prev,
            // 港股按每手股数折算「手」，每手字段缺失时按 100 股兜底
            volumeLots = shares?.div(lot),
            amountYuan = num(37)?.takeIf { it > 0 },
            turnoverRate = num(59)?.takeIf { it >= 0 },
            amplitude = num(43)?.takeIf { it > 0 },
            peTtm = peTtm,
            epsTtm = peTtm?.let { price / it },
            floatShares = num(70)?.takeIf { it > 0 },
            totalShares = num(69)?.takeIf { it > 0 },
            floatCapYuan = num(44)?.takeIf { it > 0 }?.times(100_000_000),
            totalCapYuan = num(45)?.takeIf { it > 0 }?.times(100_000_000),
            quoteTime = parseHkQuoteTime(f.getOrNull(30)),
            source = "腾讯港股",
            isFund = false
        )
    }

    /** 港股详情兜底（新浪 rt_hk）：无市值/股本/每手，成交量按 100 股近似折算为手 */
    private fun fetchSinaHkStockDetail(symbol: String): StockDetail? {
        val raw = HttpUtil.getGbk("https://hq.sinajs.cn/list=rt_$symbol",
            "https://finance.sina.com.cn", label = "股票详情-新浪港股") ?: return null
        val f = Regex("""var hq_str_rt_[^=]+="([^"]*)"""").find(raw)?.groupValues?.get(1)?.split(",")
            ?: return null
        return parseSinaHkDetail(symbol, f)
    }

    internal fun parseSinaHkDetail(symbol: String, f: List<String>): StockDetail? {
        if (f.size < 19) return null
        fun num(i: Int): Double? = f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
        val price = num(6)?.takeIf { it > 0 } ?: return null
        val prev  = num(3)?.takeIf { it > 0 } ?: return null
        val pe = num(13)?.takeIf { it > 0 }
        val date = f.getOrElse(17) { "" }.trim()
        val time = f.getOrElse(18) { "" }.trim()
        val quoteTime = if (date.isNotEmpty() && time.isNotEmpty())
            parseHkQuoteTime("$date $time") else null
        return StockDetail(
            symbol = symbol,
            name = f.getOrElse(1) { "" }.trim().ifBlank { symbol },
            price = price,
            change = num(7) ?: (price - prev),
            changePercent = num(8) ?: ((price - prev) / prev * 100),
            high = num(4),
            low = num(5),
            open = num(2),
            prevClose = prev,
            volumeLots = num(12)?.takeIf { it > 0 }?.div(100.0),
            amountYuan = num(11)?.takeIf { it > 0 },
            peTtm = pe,
            epsTtm = pe?.let { price / it },
            quoteTime = quoteTime,
            source = "新浪港股",
            isFund = false
        )
    }

    private fun parseTencentQuoteTime(ts: String?): Long? {
        if (ts == null || ts.length != 14) return null
        return try {
            java.time.LocalDateTime.parse(ts, DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                .atZone(CN_ZONE).toInstant().toEpochMilli()
        } catch (_: Exception) { null }
    }

    /**
     * 东财板块标签噪声：地域（xx板块）、指数/样本、资金与风格统计。
     * 板块名单本身来自实时接口，这里只按类别排除，不维护内置板块表。
     */
    private val boardNoise = Regex(
        "板块$|指数|HS300|上证|深证|深成|中证|创业|央视|富时|MSCI|GDR|标准普尔|AH股|" +
            "茅指数|宁组合|百元股|热股|重仓|减仓|增仓|新进|证金|融资融券|股通|" +
            "大盘|小盘|微盘|权重|行业龙头|新高|趋势股|周期股|风格|预增|预减|扭亏|连板|涨停|跌停"
    )

    /** 所属行业/概念板块（按东财关联度排序，最多 6 个）；失败或为空返回空列表 */
    fun getStockBoards(symbol: String): List<StockBoard> {
        val secid = toEmSecid(symbol) ?: return emptyList()
        val raw = HttpUtil.get(
            "https://push2.eastmoney.com/api/qt/slist/get?spt=3&fltt=2&invt=2&secid=$secid" +
                "&pn=1&np=1&pz=60&fields=f12,f13,f14,f3&ut=$EM_UT",
            label = "相关板块"
        ) ?: return emptyList()
        val diff = try { JSONObject(raw).optJSONObject("data")?.optJSONArray("diff") }
            catch (_: Exception) { null } ?: return emptyList()
        val boards = ArrayList<StockBoard>(6)
        for (i in 0 until diff.length()) {
            val o = diff.optJSONObject(i) ?: continue
            val name = o.optString("f14", "").trim()
            val code = o.optString("f12", "")
            if (name.isEmpty() || code.isEmpty() || boardNoise.containsMatchIn(name)) continue
            boards += StockBoard(code, name, o.optDouble("f3", Double.NaN).takeIf { it.isFinite() })
            if (boards.size >= 6) break
        }
        return boards
    }

    /**
     * 主力/散户资金博弈（逐笔口径，单位元）。
     * 主源腾讯 hsfundtab（主力 = 超大单+大单，散户 = 中单+小单），与东财 f64..f83 同口径、
     * 数值一致，但走腾讯网页接口，不受东财 push2 在本机被整站拒答的影响；
     * 腾讯取不到时回退东财 ulist（换域名重试）。
     */
    fun getStockFundFlow(symbol: String): StockFundFlow? {
        val secid = toEmSecid(symbol) ?: return null
        fetchTencentStockFundFlow(symbol.lowercase())?.let { return it }
        for ((i, host) in EM_FLOW_HOSTS.withIndex()) {
            fetchStockFundFlow(secid, host)?.let { return it }
            if (i < EM_FLOW_HOSTS.lastIndex) Thread.sleep(400)
        }
        return null
    }

    /**
     * 资金分时趋势（仅 A 股）：分钟级累计主力净流入与股价涨跌幅。
     * 主源腾讯逐笔口径（todayFundTrend，与「资金博弈」同源、同口径，域名长期稳定）；
     * 东财分时 fflow 作降级，两者不可用概率互补。分钟索引统一为 0=09:30、
     * 120=11:30/13:00、240=15:00（午休压缩），与图表 x 轴一致。
     */
    fun getStockFundFlowTrend(symbol: String): StockFundFlowTrend? {
        val s = symbol.lowercase()
        // 港股/美股无逐笔资金分时口径
        if (!(s.startsWith("sh") || s.startsWith("sz") || s.startsWith("bj"))) return null
        val tencent = try { fetchTencentFundFlowTrend(s) } catch (_: Exception) { null }
        return tencent ?: fetchEmFundFlowTrend(s)
    }

    /**
     * 腾讯分时资金流：data.todayFundTrend.minList 每行含 time(yyyyMMddHHmm)、Price、
     * 累计 MainNetInflow。收盘末值等于 todayFundFlow.mainNetIn，可直接校验。
     */
    private fun fetchTencentFundFlowTrend(symbol: String): StockFundFlowTrend? {
        for (base in TENCENT_FLOW_BASES) {
            val raw = HttpUtil.get(
                "$base?code=$symbol&type=todayFundTrend",
                referer = "https://gu.qq.com/",
                label = "资金分时-腾讯"
            ) ?: continue
            val list = try {
                JSONObject(raw).optJSONObject("data")?.optJSONObject("todayFundTrend")
                    ?.optJSONArray("minList")
            } catch (_: Exception) { null } ?: continue
            val net = HashMap<Int, Double>(512)
            val price = HashMap<Int, Double>(512)
            var ymd = ""
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val t = o.optString("time", "")
                if (t.length < 12) continue
                val idx = sessionMinuteIndex(t.substring(8, 10) + ":" + t.substring(10, 12)) ?: continue
                // 停牌/极端值偶发空串或 "-"，跳过该分钟，由前值延续
                val v = o.optString("MainNetInflow", "").toDoubleOrNull()
                    ?.takeIf { it.isFinite() } ?: continue
                if (ymd.isEmpty()) ymd = t.substring(0, 8)
                net[idx] = v
                o.optString("Price", "").toDoubleOrNull()?.takeIf { it > 0.0 }?.let { price[idx] = it }
            }
            if (net.isEmpty() || ymd.length != 8) continue
            val date = "${ymd.substring(0, 4)}-${ymd.substring(4, 6)}-${ymd.substring(6, 8)}"
            // 当日昨收取腾讯快照（约 1KB）；盘前展示的是上一交易日的曲线，改取该日分时自带的 prec
            val today = ZonedDateTime.now(CN_ZONE).format(DateTimeFormatter.ofPattern("yyyyMMdd"))
            val prevClose = (if (ymd == today) fetchTencentPrevClose(symbol) else Double.NaN)
                .takeIf { it.isFinite() && it > 0.0 }
                ?: fetchTencentDayMinutes(symbol, date).second
            return buildTrend(date, net, price, prevClose)
        }
        return null
    }

    /** 腾讯快照昨收（qt.gtimg.cn 字段 4），响应约 1KB，比 day/query 全量分时轻得多 */
    private fun fetchTencentPrevClose(symbol: String): Double {
        val raw = HttpUtil.getGbk(
            "https://qt.gtimg.cn/q=$symbol",
            referer = "https://gu.qq.com",
            label = "资金分时-昨收"
        ) ?: return Double.NaN
        val f = Regex("""v_[^=]+="([^"]*)"""").find(raw)?.groupValues?.getOrNull(1)?.split("~")
            ?: return Double.NaN
        return f.getOrElse(4) { "" }.toDoubleOrNull()?.takeIf { it > 0.0 } ?: Double.NaN
    }

    /** 东财分时资金流降级：klt=1，f52 为累计主力净流入；分钟价用腾讯五日分时 */
    private fun fetchEmFundFlowTrend(symbol: String): StockFundFlowTrend? {
        // 东财整体不可达时（部分网络出口被重置）跳过 3 个域名×10s 的重试，60 秒后再试
        if (System.currentTimeMillis() < emFlowMinuteRetryAt) return null
        val secid = toEmSecid(symbol) ?: return null
        val flow = fetchEmFlowMinute(secid) ?: run {
            emFlowMinuteRetryAt = System.currentTimeMillis() + 60_000
            return null
        }
        emFlowMinuteRetryAt = 0L
        val (priceMap, prec) = fetchTencentDayMinutes(symbol, flow.first)
        return buildTrend(flow.first, flow.second, priceMap, prec)
    }

    /** 按分钟索引补齐缺行（沿用前值）并换算涨跌幅，两个数据源共用 */
    private fun buildTrend(
        date: String,
        net: Map<Int, Double>,
        price: Map<Int, Double>,
        prevClose: Double
    ): StockFundFlowTrend? {
        var lastMinute = -1
        for (m in 0..240) if (net.containsKey(m) || price.containsKey(m)) lastMinute = m
        if (lastMinute < 1) return null
        val base = prevClose.takeIf { it.isFinite() && it > 0.0 }
        val out = ArrayList<StockFundFlowTrend.Point>(lastMinute + 1)
        var lastNet = 0.0
        var lastPrice = Double.NaN
        for (m in 0..lastMinute) {
            net[m]?.let { lastNet = it }
            price[m]?.let { lastPrice = it }
            val pct = if (base != null && lastPrice.isFinite()) (lastPrice / base - 1.0) * 100.0
                      else Double.NaN
            out.add(StockFundFlowTrend.Point(m, lastNet, pct))
        }
        return StockFundFlowTrend(date, out)
    }

    /** 东财分时资金流（klt=1）：f52 为累计主力净流入；返回 (交易日, 分钟索引 → 净额) */
    private fun fetchEmFlowMinute(secid: String): Pair<String, Map<Int, Double>>? {
        for ((i, host) in EM_FLOW_HOSTS.withIndex()) {
            val raw = HttpUtil.get(
                "https://$host/api/qt/stock/fflow/kline/get?lmt=0&klt=1&secid=$secid" +
                    "&fields1=f1,f2,f3,f7&fields2=f51,f52,f53,f54,f55,f56&ut=$EM_UT",
                referer = "https://data.eastmoney.com/",
                label = "资金分时"
            )
            if (raw != null) parseEmFlowMinute(raw)?.let { return it }
            if (i < EM_FLOW_HOSTS.lastIndex) Thread.sleep(400)
        }
        return null
    }

    private fun parseEmFlowMinute(raw: String): Pair<String, Map<Int, Double>>? {
        val klines = try {
            JSONObject(raw).optJSONObject("data")?.optJSONArray("klines")
        } catch (_: Exception) { null } ?: return null
        val map = HashMap<Int, Double>(512)
        var date = ""
        for (i in 0 until klines.length()) {
            val parts = klines.optString(i, "").split(',')
            if (parts.size < 2) continue
            val stamp = parts[0].trim()
            val sp = stamp.indexOf(' ')
            if (sp <= 0) continue
            val idx = sessionMinuteIndex(stamp.substring(sp + 1).trim()) ?: continue
            // 停牌/极端值偶发 "-"，跳过该分钟，由前值延续
            val net = parts[1].toDoubleOrNull()?.takeIf { it.isFinite() } ?: continue
            if (date.isEmpty()) date = stamp.substring(0, sp)
            map[idx] = net
        }
        return if (map.isEmpty()) null else date to map
    }

    /**
     * 腾讯五日分时中取指定交易日（flowDate yyyy-MM-dd）的分钟价。
     * 返回 (分钟索引 → 价格, 当日昨收)；日期对不上时返回空价表，避免涨跌幅跨日错位。
     */
    private fun fetchTencentDayMinutes(symbol: String, flowDate: String): Pair<Map<Int, Double>, Double> {
        val raw = HttpUtil.get(
            "https://web.ifzq.gtimg.cn/appstock/app/day/query?code=$symbol",
            referer = "https://gu.qq.com/",
            label = "资金分时-分钟价"
        ) ?: return emptyMap<Int, Double>() to Double.NaN
        return try {
            val days = JSONObject(raw).optJSONObject("data")?.optJSONObject(symbol)
                ?.optJSONArray("data") ?: return emptyMap<Int, Double>() to Double.NaN
            val ymd = flowDate.replace("-", "")
            for (i in 0 until days.length()) {
                val day = days.optJSONObject(i) ?: continue
                if (day.optString("date", "") != ymd) continue
                val rows = day.optJSONArray("data") ?: continue
                val prec = day.optString("prec", "").toDoubleOrNull() ?: Double.NaN
                val map = HashMap<Int, Double>(512)
                for (j in 0 until rows.length()) {
                    val parts = rows.optString(j, "").trim().split(Regex("\\s+"))
                    val hm = parts.getOrNull(0) ?: continue
                    if (hm.length != 4) continue
                    val idx = sessionMinuteIndex("${hm.take(2)}:${hm.takeLast(2)}") ?: continue
                    val px = parts.getOrNull(1)?.toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                    map[idx] = px
                }
                return map to prec
            }
            emptyMap<Int, Double>() to Double.NaN
        } catch (_: Exception) { emptyMap<Int, Double>() to Double.NaN }
    }

    /** "HH:mm" → 交易分钟索引（09:30–11:30 / 13:00–15:00，午休压缩）；非交易时段返回 null */
    private fun sessionMinuteIndex(hhmm: String): Int? {
        val h = hhmm.substringBefore(':').toIntOrNull() ?: return null
        val m = hhmm.substringAfter(':').toIntOrNull() ?: return null
        val minute = h * 60 + m
        return when {
            minute in 570..690 -> minute - 570
            minute in 780..900 -> 120 + (minute - 780)
            else -> null
        }
    }

    private fun fetchTencentStockFundFlow(symbol: String): StockFundFlow? {
        for (base in TENCENT_FLOW_BASES) {
            val raw = HttpUtil.get(
                "$base?code=$symbol&type=todayFundFlow",
                referer = "https://gu.qq.com/",
                label = "资金博弈-腾讯"
            ) ?: continue
            val o = try {
                JSONObject(raw).optJSONObject("data")?.optJSONObject("todayFundFlow")
            } catch (_: Exception) { null } ?: continue
            // 停牌/退市/无数据时各字段为字符串 "0"，由 total 守卫判无效
            fun amt(key: String): Double =
                o.optDouble(key, 0.0).takeIf { it.isFinite() } ?: 0.0
            val flow = StockFundFlow(
                mainIn = amt("mainIn"),
                mainOut = amt("mainOut"),
                retailIn = amt("retailIn"),
                retailOut = amt("retailOut")
            )
            if (flow.total <= 0.0) continue
            val mainNet = o.optDouble("mainNetIn", Double.NaN).takeIf { it.isFinite() } ?: continue
            if (kotlin.math.abs(flow.mainNet - mainNet) > flow.total * 0.01) continue
            return flow
        }
        return null
    }

    private fun fetchStockFundFlow(secid: String, host: String): StockFundFlow? {
        val raw = HttpUtil.get(
            "https://$host/api/qt/ulist.np/get?fltt=2&invt=2&secids=$secid&ut=$EM_UT" +
                "&fields=f62,f64,f65,f70,f71,f76,f77,f82,f83",
            label = "资金博弈"
        ) ?: return null
        val diff = try { JSONObject(raw).optJSONObject("data")?.optJSONArray("diff") }
            catch (_: Exception) { null } ?: return null
        val o = diff.optJSONObject(0) ?: return null
        // 极端值字段偶尔返回 "-"，按 0 处理（对应净额仍由 f62 校验）
        fun amt(key: String): Double = o.optDouble(key, 0.0).takeIf { it.isFinite() } ?: 0.0
        val flow = StockFundFlow(
            mainIn = amt("f64") + amt("f70"),
            mainOut = amt("f65") + amt("f71"),
            retailIn = amt("f76") + amt("f82"),
            retailOut = amt("f77") + amt("f83")
        )
        if (flow.total <= 0.0) return null
        val emMainNet = o.optDouble("f62", Double.NaN).takeIf { it.isFinite() } ?: return null
        if (kotlin.math.abs(flow.mainNet - emMainNet) > flow.total * 0.01) return null
        return flow
    }

    /**
     * 场内基金（ETF/LOF）净值补充：腾讯快照 78=实时参考净值(IOPV)、77=折溢价率(%)、72=基金份额、81=单位净值；
     * 腾讯不提供累计净值，取东财 F10 官方净值（与基金面板同源，另含净值日期）。
     * 两路都失败时返回 null，由详情页按缺失字段展示占位。
     */
    fun getStockFundInfo(symbol: String): StockFundInfo? {
        val code = symbol.removePrefix("sh").removePrefix("sz").removePrefix("bj")
        var iopv: Double? = null
        var premiumRate: Double? = null
        var shares: Double? = null
        var quoteNav: Double? = null
        val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=$symbol", referer = "https://gu.qq.com",
            label = "基金详情-腾讯")
        if (raw != null) {
            Regex("""v_[^=]+="([^"]*)"""").find(raw)?.groupValues?.getOrNull(1)
                ?.split("~")?.let { f ->
                    fun num(i: Int): Double? =
                        f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
                    fun signed(i: Int): Double? =
                        f.getOrNull(i)?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() }
                    iopv = num(78)
                    premiumRate = signed(77)
                    shares = num(72) ?: num(76)
                    quoteNav = num(81)
                }
        }
        val f10 = try { fetchF10Nav(code) } catch (_: Exception) { null }
        if (f10 == null && iopv == null && premiumRate == null && shares == null && quoteNav == null) return null
        return StockFundInfo(
            navUnit = f10?.nav ?: quoteNav,
            navCum = f10?.cumNav,
            shares = shares,
            iopv = iopv,
            premiumRate = premiumRate,
            navDate = f10?.date ?: ""
        )
    }

    // ══════════════════════════════════════════════════════════════
    // 基金行情（移植自 registerFundQuoteHandlers — 完整多级备用逻辑）
    // ══════════════════════════════════════════════════════════════

    // 面板自身的刷新定时器和 FundNavWatcherService 的后台轮询会各自在独立线程上并发调用
    // getFundQuotes，下方水位线缓存必须使用线程安全集合，否则并发读写可能
    // 抛出 ConcurrentModificationException 导致某轮抓取静默失败。

    /**
     * 官方净值水位线：记录每个基金代码"已确认"的最新官方净值（nav/changePercent/date）。
     * 腾讯、F10 均走 CDN，边缘节点数据不同步时偶发返回滞后快照，
     * 若不加约束会导致净值在新旧数据之间来回跳变。这里跨轮次记忆已知最优结果，
     * 任何一次抓取若日期落后于水位线，则用水位线纠正，只允许官方净值随时间前进、不倒退。
     */
    private val officialQuoteHighWaterMark = java.util.concurrent.ConcurrentHashMap<String, FundQuote>()

    private fun advanceHighWaterMark(code: String, computed: FundQuote): FundQuote {
        // 用 compute 保证"读水位线 → 比较 → 写回"整体原子，避免面板定时器与
        // Watcher 后台轮询同时为同一 code 调用本方法时出现的检查后再写竞态。
        var result = computed
        officialQuoteHighWaterMark.compute(code) { _, prevBest: FundQuote? ->
            if (prevBest != null && !(computed.date.isNotEmpty() && computed.date >= prevBest.date)) {
                // 本次官方日期落后于已知最优（命中滞后 CDN 节点等）——用水位线纠正
                result = computed.copy(nav = prevBest.nav, changePercent = prevBest.changePercent, date = prevBest.date)
                prevBest
            } else {
                result = computed
                computed
            }
        }
        return result
    }

    private fun normFundCode(raw: String) = raw.trim().let { Regex("\\d{6}").find(it)?.value ?: it }

    // 天天基金实时估值接口 fundgz.1234567.com.cn 已整体下线（官方公告"下线指数基金净值估算
    // 功能"，接口对所有代码返回 404 页，东财移动 API 的 GSZ 字段亦为 null），基金面板
    // 因此不再有"今日估算"列。新浪 fund_ 基金接口同样已下线（对所有代码返回空串），
    // 行情改为 腾讯 jj 批量接口 + 东财 F10 官方净值 两级结构。
    fun getFundQuotes(codes: List<String>): Map<String, FundQuote> {
        if (codes.isEmpty()) return emptyMap()
        val unique = codes.map { normFundCode(it) }.distinct().filter { it.isNotEmpty() }
        val results = mutableMapOf<String, FundQuote>()

        // ── 第一步：腾讯批量抓取（名称 + 单位净值 + 涨跌 + 净值日期，一次请求覆盖全部代码） ──
        val tencentQuotes = fetchFundsTencent(unique)
        if (tencentQuotes.isNotEmpty()) markSource(Scopes.FUND_NAV, "tencent")
        tencentQuotes.forEach { (c, q) -> results[c] = q }

        // ── 第二步：F10 增强（东财历史净值 API 是官方涨跌权威来源，逐代码补全） ──
        //   合并原则：日期更新的数据胜出；F10 失败或日期滞后时不覆盖已有净值日期 ──
        for (code in unique) {
            val f10 = fetchF10Nav(code) ?: continue
            markSource(Scopes.FUND_OFFICIAL, "emF10")
            val existing = results[code]
            if (existing == null) {
                results[code] = buildOfficialQuote(code, "基金$code", f10)
            } else if (f10.date.isNotEmpty() && existing.date.isNotEmpty() && f10.date < existing.date) {
                // F10 命中滞后 CDN 节点，返回的报告期比已掌握的还旧：
                // 只是跳过本次增强，不能让它的旧净值和 existing 的新日期拼到一起。
                continue
            } else {
                val prevNav   = f10.prevNav.takeIf { it.isFinite() && it > 0 } ?: 0.0
                val changePct = when {
                    f10.changePercent.isFinite() -> f10.changePercent
                    prevNav > 0                  -> (f10.nav - prevNav) / prevNav * 100
                    else                         -> existing.changePercent
                }
                results[code] = existing.copy(
                    // nav 和 changePercent 取 F10（官方精度），与 Electron 版一致
                    nav                     = if (f10.nav > 0) f10.nav.toBigDecimal().setScale(4, java.math.RoundingMode.HALF_UP).toDouble() else existing.nav,
                    changePercent           = changePct.toBigDecimal().setScale(2, java.math.RoundingMode.HALF_UP).toDouble(),
                    // 取两者中较新的日期：F10 已更新时用 F10 日期，F10 CDN 旧节点返回旧日期时保持腾讯日期不退
                    date                    = maxOf(existing.date, f10.date.ifEmpty { existing.date })
                )
            }
        }

        // ── 官方净值水位线：跨轮次纠正，杜绝面板定时器与后台 Watcher 并发轮询时
        //    谁先返回谁生效导致的净值新旧来回跳变 ──
        for (code in unique) {
            results[code]?.let { results[code] = advanceHighWaterMark(code, it) }
        }

        return results
    }

    // 腾讯 jj 基金接口（GBK 编码，批量），字段以 ~ 分隔：
    // 0=代码 1=名称 5=单位净值 6=累计净值 7=净值日涨跌% 8=净值日期
    private fun fetchFundsTencent(codes: List<String>): Map<String, FundQuote> {
        if (codes.isEmpty()) return emptyMap()
        val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=${codes.joinToString(",") { "jj$it" }}",
            label = "基金行情-腾讯") ?: return emptyMap()
        val result = mutableMapOf<String, FundQuote>()
        val re = Regex("""v_jj(\d{6})="([^"]*)"""")
        for (m in re.findAll(raw)) {
            val code = m.groupValues[1]
            val f = m.groupValues[2].split("~")
            if (f.size < 9) continue
            val name = f[1].trim().takeIf { it.isNotEmpty() } ?: continue
            val nav  = f[5].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
            val pct  = f[7].toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
            result[code] = FundQuote(
                code = code, name = name, nav = nav,
                changePercent = pct.toBigDecimal().setScale(2, java.math.RoundingMode.HALF_UP).toDouble(),
                date = f[8].trim().ifEmpty { today() }
            )
        }
        return result
    }

    /**
     * 基金历史净值：东方财富官方前端已将该接口迁移至 api.fund.eastmoney.com/f10/lsjz（JSON），
     * 旧版 fundf10.eastmoney.com/F10DataApi.aspx?type=lsjz（HTML 表格）已被后端废弃，
     * 现对任意基金代码均返回空响应（HTTP 200，body 仅 "var apidata="），不再更新数据。
     */
    private data class F10Nav(
        val date: String,
        val nav: Double,
        val changePercent: Double,
        val prevNav: Double,
        val cumNav: Double? = null
    )

    private fun fetchF10Nav(code: String): F10Nav? {
        val raw = HttpUtil.get(
            "https://api.fund.eastmoney.com/f10/lsjz?fundCode=$code&pageIndex=1&pageSize=1",
            "https://fundf10.eastmoney.com/jjjz_$code.html", label = "基金历史净值(F10)") ?: return null
        return parseF10LatestNav(raw)
    }

    private fun parseF10LatestNav(json: String): F10Nav? {
        return try {
            val root = JSONObject(json)
            if (root.optInt("ErrCode", 0) != 0) return null
            val list = root.optJSONObject("Data")?.optJSONArray("LSJZList") ?: return null
            if (list.length() == 0) return null
            val first = list.getJSONObject(0)
            val date  = first.optString("FSRQ", "")
            val nav   = first.optString("DWJZ", "").toDoubleOrNull() ?: return null
            if (nav <= 0) return null
            val changePct = first.optString("JZZZL", "").toDoubleOrNull() ?: Double.NaN
            val prevNav = if (changePct.isFinite()) nav / (1 + changePct / 100) else Double.NaN
            val cumNav = first.optString("LJJZ", "").toDoubleOrNull()?.takeIf { it > 0 }
            F10Nav(date, nav, changePct, prevNav, cumNav)
        } catch (_: Exception) { null }
    }

    private fun buildOfficialQuote(code: String, name: String, p: F10Nav): FundQuote {
        val prevNav    = p.prevNav.takeIf { it.isFinite() && it > 0 } ?: 0.0
        val change     = if (prevNav > 0) p.nav - prevNav else 0.0
        val changePct  = if (p.changePercent.isFinite()) p.changePercent
                         else if (prevNav > 0) change / prevNav * 100 else 0.0
        return FundQuote(code = code, name = name,
            nav = p.nav.toBigDecimal().setScale(4, java.math.RoundingMode.HALF_UP).toDouble(),
            changePercent = changePct.toBigDecimal().setScale(2, java.math.RoundingMode.HALF_UP).toDouble(),
            date = p.date.ifEmpty { today() })
    }

    private fun today() = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
        .toLocalDate().toString()

    // ══════════════════════════════════════════════════════════════
    // 期货行情（移植自 registerFutureQuoteHandlers）
    // ══════════════════════════════════════════════════════════════

    private fun normFutureSymbol(raw: String): String {
        val v = raw.trim()
        return if (v.startsWith("nf_", true) || v.startsWith("hf_", true)) {
            val prefix = v.substringBefore("_").lowercase()
            val body   = v.substringAfter("_").uppercase()
            "${prefix}_$body"
        } else "nf_${v.uppercase()}"
    }

    fun getFutureQuotes(symbols: List<String>): Map<String, FutureQuote> {
        if (symbols.isEmpty()) return emptyMap()
        val full = symbols.map { normFutureSymbol(it) }.distinct()
        val raw  = HttpUtil.getGbk("https://hq.sinajs.cn/list=${full.joinToString(",")}",
            "https://finance.sina.com.cn", label = "期货行情") ?: return emptyMap()
        markSource(Scopes.FUTURE_RT, "sina")

        val result = mutableMapOf<String, FutureQuote>()
        val re = Regex("""var hq_str_([^=]+)="([^"]*)"""")
        for (m in re.findAll(raw)) {
            val symbol = normFutureSymbol(m.groupValues[1])
            val f = m.groupValues[2].split(",")
            if (f.size < 4) continue
            parseFutureFields(symbol, f)?.let { result[symbol] = it }
        }
        return result
    }

    private fun parseFutureFields(symbol: String, f: List<String>): FutureQuote? {
        fun first(vararg idxs: Int) = idxs.toList().mapNotNull { f.getOrNull(it)?.toDoubleOrNull()?.takeIf { v -> v > 0 } }.firstOrNull() ?: 0.0
        return try {
            if (symbol.startsWith("nf_")) {
                val firstNum = f[0].toDoubleOrNull()
                val isIndex  = firstNum != null && firstNum > 0
                val name     = if (isIndex) f.getOrElse(47) { "" }.ifEmpty { f.getOrElse(46) { symbol } }
                               else f[0].trim().ifEmpty { symbol }
                val price    = if (isIndex) first(0,3,2,14,13)
                               else first(8,6,3,2,1)
                val preClose = if (isIndex) first(14,15,2,13,3)
                               else first(10,2,7,27,9,3)
                val change   = if (preClose > 0) price - preClose else 0.0
                val pct      = if (preClose > 0) change / preClose * 100 else 0.0
                FutureQuote(symbol, name.trim(), price, preClose, change, pct)
            } else { // hf_
                val name     = f.getOrElse(13) { symbol }
                val price    = f.getOrElse(0) { "0" }.toDoubleOrNull() ?: 0.0
                val preClose = first(7, 2, 8)
                val change   = if (preClose > 0) price - preClose else 0.0
                val pct      = if (preClose > 0) change / preClose * 100 else 0.0
                FutureQuote(symbol, name.trim(), price, preClose, change, pct)
            }
        } catch (_: Exception) { null }
    }

    // ══════════════════════════════════════════════════════════════
    // 全球指数（移植自 registerGlobalIndexQuoteHandlers）
    // ══════════════════════════════════════════════════════════════

    private val globalPrevCloseCache  = mutableMapOf<String, Pair<Double, Long>>()
    private val GLOBAL_CACHE_TTL       = 60_000L

    // Yahoo 兜底行情缓存：走到这层的都是东财/新浪 b_ 没给值的指数（纯 Yahoo 的巴西/STOXX50/沙特/以色列/埃及等
    // + 上述源失败时的后备），本身已确认约15分钟延迟，之前每次面板刷新（默认5秒一次）都逐个单独请求 Yahoo，
    // 等于5秒打8次接口、纯耗流量。60秒内直接复用缓存，不发请求。
    private val yahooQuoteCache = mutableMapOf<String, Triple<Double, Double, Long>>()  // symbol -> (price, pct, time)
    private val YAHOO_QUOTE_FRESH_TTL = 60_000L

    // CBOE 官方延迟行情（约15分钟）：大陆 Yahoo 被阻断后 ^VIX 唯一的可用源。
    // 腾讯 usVIX 是冻结死数据（2026-09 后不再更新），不可用。
    // 用 cdn-api 直连（cdn.cboe.com 会 307 跳转，避免依赖 HttpURLConnection 的跳转行为）
    private const val CBOE_VIX_URL = "https://cdn-api.cboe.com/api/global/delayed_quotes/quotes/_VIX.json"
    private var vixQuoteCache: Pair<Double, Double>? = null   // (price, pct)
    private var vixQuoteCacheAt = 0L
    private val VIX_QUOTE_FRESH_TTL = 60_000L

    /** 全球指数行情结果，附带限流标志供面板自适应退避；offlineSymbols = 因网络不可达被自动隐藏的指数 */
    data class GlobalQuoteResult(
        val quotes: List<GlobalIndexQuote>,
        val rateLimited: Boolean = false,
        val offlineSymbols: List<String> = emptyList()
    )

    /**
     * 设置页可隐藏部分指数后的可见列表：被隐藏的不请求、不展示（省 Yahoo 配额）。
     * 双轨规则：常用指数默认显示、可隐藏；扩展指数（optional）默认隐藏、需显式开启。
     */
    fun visibleGlobalIndexes(): List<GlobalIndexConfig> {
        val state = StockliteState.getInstance()
        return GLOBAL_INDEXES.filter {
            if (it.optional) it.symbol in state.enabledOptionalIndexes
            else it.symbol !in state.hiddenGlobalIndexes
        }
    }

    // ── 东财批量行情（无新浪实时源指数的主源，Yahoo 兜底）─────────────────
    // push2 随机断连是常态（见 A股大盘概览注释）：一次批量 + 递增退避重试；
    // 整体失败后备退 120 秒不再尝试，避免网络异常时拖慢 5 秒一次的轮询（期间由 Yahoo 兜底）。
    /** price/pct + f124 行情时间（毫秒，0=接口未给出） */
    private data class EmQuote(val price: Double, val pct: Double, val tickMs: Long)
    private val emQuoteCache = mutableMapOf<String, EmQuote>()
    private var emQuoteCacheAt  = 0L
    private var emQuoteFailUntil = 0L
    private var emQuoteLastSet   = ""
    // 面板刷新是 5–10 秒级，60 秒缓存会让东财系指数长时间"刷新了但没变"；但请求过密会被 push2
    // 主动断连（实测 10 秒一次会触发，随后进入 EM_QUOTE_FAIL_BACKOFF），20 秒是实测可用的折中。
    private val EM_QUOTE_FRESH_TTL    = 20_000L
    private val EM_QUOTE_FAIL_BACKOFF = 120_000L

    /** codes 为东财代码列表；返回 Yahoo symbol -> EmQuote。失败返回旧缓存（可能为空）。 */
    private fun fetchEmGlobalQuotes(codes: List<String>, now: Long): Map<String, EmQuote> {
        val setKey = codes.joinToString(",")
        if (codes.isEmpty()) return emptyMap()
        if (setKey != emQuoteLastSet) emQuoteCacheAt = 0          // 显示/隐藏的指数集合变了，强制刷新
        if (now - emQuoteCacheAt < EM_QUOTE_FRESH_TTL) return emQuoteCache
        if (now < emQuoteFailUntil) return emQuoteCache
        val url = "https://push2.eastmoney.com/api/qt/ulist.np/get?secids=" +
            codes.joinToString(",") { "100.$it" } + "&fields=f1,f2,f3,f4,f12,f124&ut=$EM_UT"
        var raw: String? = null
        for (attempt in 1..3) {
            raw = HttpUtil.get(url, referer = "https://quote.eastmoney.com/", label = "全球指数-东财批量")
            if (raw != null) break
            try { Thread.sleep((attempt * 300).toLong()) } catch (_: InterruptedException) { return emQuoteCache }
        }
        recordSourceResult(SRC_EM, raw != null)  // 三次重试仍取不到 = 网络层不通（push2 被墙/断网）
        val parsed = try {
            val diff = JSONObject(raw!!.trim()).optJSONObject("data")?.optJSONArray("diff")
                ?: return emQuoteCache.also { emQuoteFailUntil = now + EM_QUOTE_FAIL_BACKOFF }
            val m = mutableMapOf<String, EmQuote>()
            for (i in 0 until diff.length()) {
                val row = diff.getJSONObject(i)
                val sym = EM_CODE_TO_SYMBOL[row.optString("f12")] ?: continue
                // f1=小数位数；f2=最新价(放大10^f1)；f3=涨跌幅(×100)；f4=涨跌额(同口径放大)；停牌/缺数据返回 "-" 解析为 NaN 跳过。
                // 涨跌幅口径必须是"涨跌额/昨收"：f4/(f2-f4)，不能除以现价 f2，否则涨幅会被系统性算小。
                val prec  = row.optInt("f1", 2).coerceIn(1, 4)
                val raw2  = row.optDouble("f2", Double.NaN)
                if (!raw2.isFinite() || raw2 <= 0) continue
                val price = raw2 / Math.pow(10.0, prec.toDouble())
                val chg   = row.optDouble("f4", Double.NaN)
                val pctField = row.optDouble("f3", Double.NaN)
                val pct   = when {
                    pctField.isFinite() -> pctField / 100.0
                    chg.isFinite() && raw2 - chg > 0 -> chg / (raw2 - chg) * 100
                    else -> 0.0
                }
                // f124=行情时间戳（秒；个别市场给毫秒）。未知/0/明显偏差时保留 0，表示该源无法佐证开市状态
                val tickRaw = row.optLong("f124", 0L)
                val tickMs  = when {
                    tickRaw <= 0 -> 0L
                    tickRaw > 1_000_000_000_000L -> tickRaw
                    else -> tickRaw * 1000
                }.takeIf { it in 1..(now + 10 * 60_000L) } ?: 0L
                m[sym] = EmQuote(price, pct, tickMs)
            }
            m
        } catch (_: Exception) { null }
        if (parsed == null || parsed.isEmpty()) { emQuoteFailUntil = now + EM_QUOTE_FAIL_BACKOFF; return emQuoteCache }
        emQuoteCache.clear(); emQuoteCache.putAll(parsed)
        emQuoteCacheAt = now; emQuoteLastSet = setKey
        return emQuoteCache
    }

    // ── 台湾加权：台交所官方实时快照 ──────────────────────────────────
    // mis.twse.com.tw 返回约 5 秒延迟的官方行情（t00.tw = 发行量加权股价指数），大陆可直连。
    // 东财批量对台湾滞后数分钟（2026-11-23 早盘快速跳水时涨跌幅符号都反了），新浪 b_TWSE 行
    // 冻结在 2025-09-26 不可用，因此官方源为台湾的一级来源，失败时落东财，再落 Yahoo。
    // 字段：msgArray[0].z=最新价、y=昨收、d/t=行情日期时间（台北）；休市日返回的仍是最近收盘。
    private const val TWSE_TAIEX_URL = "https://mis.twse.com.tw/stock/api/getStockInfo.jsp?ex_ch=tse_t00.tw"
    private const val TWSE_REFERER = "https://mis.twse.com.tw/stock/index.jsp"
    private data class TwseQuote(val price: Double, val pct: Double, val tickMs: Long)
    private var twseQuoteCache: TwseQuote? = null
    private var twseQuoteCacheAt = 0L
    private val TWSE_QUOTE_FRESH_TTL = 5_000L

    /** 返回 null 表示本次取不到（调用方落东财）；5 秒内的重复调用复用上一份成功结果。 */
    private fun fetchTwseTaiexQuote(now: Long): TwseQuote? {
        if (now - twseQuoteCacheAt < TWSE_QUOTE_FRESH_TTL) return twseQuoteCache
        val raw = HttpUtil.get(TWSE_TAIEX_URL, referer = TWSE_REFERER, label = "全球指数-台交所")
            ?: return null
        val parsed = try {
            val row = JSONObject(raw).optJSONArray("msgArray")?.optJSONObject(0) ?: return null
            val price = row.optString("z").toDoubleOrNull() ?: return null
            val prev  = row.optString("y").toDoubleOrNull() ?: return null
            if (price <= 0 || prev <= 0) return null
            val tickMs = try {
                java.time.LocalDateTime.parse(
                    row.optString("d") + row.optString("t"),
                    DateTimeFormatter.ofPattern("yyyyMMddHH:mm:ss")
                ).atZone(ZoneId.of("Asia/Taipei")).toInstant().toEpochMilli()
            } catch (_: Exception) { 0L }
            TwseQuote(price, (price - prev) / prev * 100,
                tickMs.takeIf { it in 1..(now + 10 * 60_000L) } ?: 0L)
        } catch (_: Exception) { null }
        if (parsed != null) { twseQuoteCache = parsed; twseQuoteCacheAt = now }
        return parsed
    }

    // ── 数据源网络健康度 ──────────────────────────────────────────────
    // 背景：query1.finance.yahoo.com 在大陆网络整站不可达（见 EM_INDEX_CODE 注释），纯 Yahoo 源的指数
    // （VIX/STOXX50/MERV/NIFTY/TASI/TA125/南非/埃及等）会一直显示 0.00 空行，且每轮刷新吃满连接超时拖慢面板。
    // 这里给腾讯/新浪/东财/Yahoo 四个源维护可达性状态：优先采信真实流量的成败（零额外请求，
    // 连续 2 次网络失败才拉黑 60 秒防抖）；没有近期真实信号时做一次轻量单标的探测（复用 5 分钟）。
    // 用途：① 行情层跳过不可达源（Yahoo 循环整层短路）；② 候选源全不可达且持续缺值 → 面板自动隐藏该指数；
    //       ③ 设置页"选择显示指数"逐个标注网络状态。网络环境变化（换出口/挂代理）后源恢复，指数自动回来。
    const val SRC_TENCENT = "tencent"; const val SRC_SINA = "sina"; const val SRC_EM = "em"
    const val SRC_YAHOO = "yahoo"; const val SRC_CBOE = "cboe"; const val SRC_THS = "ths"
    const val SRC_TWSE = "twse"
    private val srcOkTs      = java.util.concurrent.ConcurrentHashMap<String, Long>()   // 最近一次真实成功
    private val srcDownUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()   // 失败拉黑截止
    private val srcProbeTs   = java.util.concurrent.ConcurrentHashMap<String, Long>()   // 最近一次主动探测
    private val srcProbeOk   = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val srcFailStreak = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val SRC_OK_FRESH     = 300_000L  // 真实成功信号 5 分钟内视为可用
    private val SRC_PROBE_TTL    = 300_000L
    private val SRC_DOWN_BACKOFF =  60_000L  // 判不可达后的重试间隔，也是 Yahoo 全阻断期的轮询保护窗口
    private val globalMissingSince = mutableMapOf<String, Long>()  // symbol -> 首次取不到值的时刻（自动隐藏确认窗口）
    private val OFFLINE_HIDE_AFTER = 20_000L
    // 最近一轮行情的结果快照：设置页据此判断"该指数到底有没有数据"，与面板展示口径一致
    private val symbolQuoteTs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val symbolMissTs  = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * 记录某个取数位置的当前生效源，供连通性弹窗标注"当前正在使用的源"。
     * 只写不读、不参与任何取数判断，行情逻辑零影响。
     */
    private fun markSource(scope: String, sourceId: String) =
        DataSourceHealthService.SourceUsage.record(scope, sourceId)

    /** 真实流量回报源成败；连续 2 次网络失败才拉黑，防单点抖动（push2 随机断连是常态） */
    private fun recordSourceResult(src: String, ok: Boolean) {
        val now = System.currentTimeMillis()
        if (ok) {
            srcFailStreak[src] = 0; srcOkTs[src] = now; srcDownUntil.remove(src)
            // 连通性弹窗据此标"生效中"（真实流量确认，比探测推断更可信）
            DataSourceHealthService.SourceUsage.record(DataSourceHealthService.Scopes.GLOBAL_INDEX, src)
        } else if ((srcFailStreak.merge(src, 1) { a, b -> a + b } ?: 1) >= 2) {
            srcDownUntil[src] = now + SRC_DOWN_BACKOFF
        }
    }

    /**
     * 全球指数各源的探测端点与判定口径。连通性弹窗（[DataSourceHealthService]）与本文件的
     * [probeSource] 共用这一份定义，避免两处各维护一套 URL / 阈值导致结论不一致。
     */
    internal fun globalProbeTargets(): Map<String, DataSourceHealthService.ProbeTarget> = mapOf(
        SRC_TENCENT to DataSourceHealthService.ProbeTarget(
            "https://qt.gtimg.cn/q=r_hkHSI", "https://gu.qq.com", "GBK",
            dataMarker = "v_r_hkHSI"),
        SRC_SINA to DataSourceHealthService.ProbeTarget(
            "http://hq.sinajs.cn/list=sh000001", "https://finance.sina.com.cn", "GBK",
            dataMarker = "hq_str_sh000001"),
        // push2 随机断连是常态，探测给两次机会，避免把可用源误判不可达
        SRC_EM to DataSourceHealthService.ProbeTarget(
            "https://push2.eastmoney.com/api/qt/ulist.np/get?secids=100.FTSE&fields=f1,f2,f12&ut=$EM_UT",
            "https://quote.eastmoney.com/", attempts = 2, dataMarker = "\"data\""),
        // 403 是大陆被阻断的典型响应；429 表示可达但限流。判定口径与行情层一致：
        // 只有拿到 HTTP 响应（非 5xx）才算可达，403/4xx 与面板一样判不可达。
        SRC_YAHOO to DataSourceHealthService.ProbeTarget(
            "https://query1.finance.yahoo.com/v8/finance/chart/%5EGSPC?interval=1m&range=1d",
            judge = DataSourceHealthService.Judge.ALLOW_429, dataMarker = "\"chart\""),
        SRC_CBOE to DataSourceHealthService.ProbeTarget(
            CBOE_VIX_URL, judge = DataSourceHealthService.Judge.ALLOW_429, dataMarker = "_VIX"),
        SRC_THS to DataSourceHealthService.ProbeTarget(THS_SENTIMENT_URL, THS_REFERER),
        SRC_TWSE to DataSourceHealthService.ProbeTarget(
            TWSE_TAIEX_URL, TWSE_REFERER, judge = DataSourceHealthService.Judge.TWSE_RTCODE)
    )

    private fun probeSource(src: String): Boolean {
        val target = globalProbeTargets()[src] ?: return true
        // 沿用原 10 秒超时：热路径上的探测宁可慢一点，也不能把可用但响应慢的源误判拉黑
        return DataSourceHealthService.accepts(target, DataSourceHealthService.probeOnce(target, 10_000))
    }

    private val srcProbeLock = Any()

    private fun probeSourceOnce(src: String, now: Long): Boolean {
        // 单飞：行情刷新每 5 秒一轮，多线程同时探测同一源会让 10 秒超时成倍叠加
        synchronized(srcProbeLock) {
            if (now - (srcProbeTs[src] ?: 0L) < SRC_PROBE_TTL) return srcProbeOk[src] ?: true
            val ok = probeSource(src)
            srcProbeTs[src] = now; srcProbeOk[src] = ok; srcFailStreak[src] = 0
            if (ok) {
                // 探测成功必须解除拉黑，否则面板会继续按旧的失败窗口隐藏最多 60 秒，
                // 与设置页"可用"结论冲突
                srcOkTs[src] = now; srcDownUntil.remove(src)
            } else {
                srcDownUntil[src] = now + SRC_DOWN_BACKOFF
            }
            return ok
        }
    }

    /** 源当前是否可达：拉黑期内直接 false；有新鲜真实成功 true；否则查探测缓存、必要时实探 */
    private fun sourceReachable(src: String, now: Long): Boolean {
        if (now < (srcDownUntil[src] ?: 0L)) return false
        if (now - (srcOkTs[src] ?: 0L) < SRC_OK_FRESH) return true
        if (now - (srcProbeTs[src] ?: 0L) < SRC_PROBE_TTL) return srcProbeOk[src] ?: true
        return probeSourceOnce(src, now)
    }

    /** 指数的候选数据源（与取数层优先级一致）：主源在前、Yahoo 兜底在最后 */
    fun indexSourceKeys(symbol: String): List<String> = when {
        isThsSymbol(symbol)                 -> listOf(SRC_THS)
        symbol == "^VIX"                    -> listOf(SRC_CBOE, SRC_YAHOO)
        symbol == "^TWII"                   -> listOf(SRC_TWSE, SRC_EM, SRC_YAHOO)  // 台交所官方实时优先
        TENCENT_HK_MAP.containsKey(symbol)  -> listOf(SRC_TENCENT, SRC_SINA, SRC_YAHOO)
        SINA_SYMBOL_MAP.containsKey(symbol) -> listOf(SRC_SINA, SRC_YAHOO)
        SINA_B_MAP.containsKey(symbol) && symbol in SINA_B_PREFERRED ->
            listOf(SRC_SINA, SRC_EM, SRC_YAHOO)               // 新浪主源，东财兜底
        SINA_B_MAP.containsKey(symbol) && EM_INDEX_CODE.containsKey(symbol) ->
            listOf(SRC_EM, SRC_SINA, SRC_YAHOO)               // 东财主源，新浪 b_ 兜底
        SINA_B_MAP.containsKey(symbol)      -> listOf(SRC_SINA, SRC_YAHOO)
        EM_INDEX_CODE.containsKey(symbol)   -> listOf(SRC_EM, SRC_YAHOO)
        else                                -> listOf(SRC_YAHOO)
    }

    /**
     * 指数网络状态：
     * @param reachable 该指数当前是否有可用数据（源可达且最近一轮行情有值）
     * @param okKey     按取数优先级第一个可达源
     * @param hasData   最近一轮行情是否有值；null = 尚无行情数据可参考
     */
    data class IndexNetInfo(
        val reachable: Boolean,
        val sourceKeys: List<String>,
        val okKey: String?,
        val hasData: Boolean? = null
    )

    /** 最近一轮行情是否取到过该指数的值：true=有值，false=近期取过但为空，null=还没跑过行情 */
    private fun lastQuoteHasData(symbol: String): Boolean? {
        val now = System.currentTimeMillis()
        if (now - (symbolQuoteTs[symbol] ?: 0L) < SRC_OK_FRESH) return true
        if (now - (symbolMissTs[symbol]  ?: 0L) < SRC_OK_FRESH) return false
        return null
    }

    /**
     * 设置页弹窗专用：涉及的源去重后各实探一次（否则 9 个纯 Yahoo 指数会串出 9 次 10 秒超时），
     * 再按各指数候选源映射标注。判定口径与面板一致：源可达 ≠ 该指数有数据，
     * 最近一轮行情明确取不到值的指数直接判不可用（避免"设置里显示可用、面板一直是 0.00"）。
     * 必须在后台线程调用。
     */
    fun probeGlobalIndexNetwork(): Map<String, IndexNetInfo> {
        val now0 = System.currentTimeMillis()
        GLOBAL_INDEXES.flatMap { indexSourceKeys(it.symbol) }.distinct().forEach { probeSourceOnce(it, now0) }
        val now = System.currentTimeMillis()
        return GLOBAL_INDEXES.associate { cfg ->
            val keys = indexSourceKeys(cfg.symbol)
            // 探测成功与最近真实成功都算源可达（弹窗打开时可能刚好有行情刷新）
            val ok = keys.firstOrNull {
                ((srcProbeOk[it] ?: false) && now - (srcProbeTs[it] ?: 0L) < SRC_PROBE_TTL) ||
                    now - (srcOkTs[it] ?: 0L) < SRC_OK_FRESH
            }
            val hasData = lastQuoteHasData(cfg.symbol)
            val reachable = hasData != false && ok != null
            cfg.symbol to IndexNetInfo(reachable, keys, ok, hasData)
        }
    }

    /**
     * @param extraSymbols 额外取数的指数（状态栏轮播项可能已从面板隐藏），
     *   仅参与本次请求与结果，不改变面板可见列表。
     */
    fun getGlobalIndexQuotes(extraSymbols: Set<String> = emptySet()): GlobalQuoteResult {
        val visibleIndexes = visibleGlobalIndexes()
        val fetchIndexes = if (extraSymbols.isEmpty()) visibleIndexes else {
            val present = visibleIndexes.mapTo(HashSet()) { it.symbol }
            val extra = GLOBAL_INDEXES.filter { it.symbol in extraSymbols && it.symbol !in present }
            if (extra.isEmpty()) visibleIndexes else visibleIndexes + extra
        }
        val quoteMap = mutableMapOf<String, Pair<Double, Double>>()
        val delayMap = mutableMapOf<String, Boolean>()  // 本次实际取值来源是否为延迟源
        val tickMap  = mutableMapOf<String, Long>()     // Yahoo symbol -> 交易所侧最近行情时间（接口实证）
        val now = System.currentTimeMillis()
        var yahooRateLimited = false

        // 1. 腾讯港股实时（HK 指数）——实时
        for (sym in listOf("^HSI", "^HSTECH")) {
            val hk = fetchTencentHkQuote(sym)
            recordSourceResult(SRC_TENCENT, hk != null)
            hk?.let { q ->
                if (q.tickMs > 0) tickMap.merge(sym, q.tickMs) { a, b -> maxOf(a, b) }
                SINA_SYMBOL_MAP[sym]?.let { key -> quoteMap[key] = q.price to q.changePct; delayMap[key] = false }
            }
        }

        // 1.5 同花顺自有指数：无新浪/东财/Yahoo 对应代码，独立源；收盘后仍返回当日终值
        for (item in fetchIndexes) {
            if (!isThsSymbol(item.symbol)) continue
            val code = thsCodeOf(item.symbol) ?: continue
            val ths = fetchThsQuote(code, now)?.let { it.price to it.changePercent }
            recordSourceResult(SRC_THS, ths != null)
            ths?.let { quoteMap[item.symbol] = it; delayMap[item.symbol] = false }
        }

        // 1.6 台湾加权：台交所官方实时（约 5 秒延迟，大陆可直连）。东财批量滞后数分钟，
        //     早盘快速波动时涨跌幅符号都会反；成功后东财批量不再覆盖、也不再走新浪 b_。
        val twseFresh = if (fetchIndexes.any { it.symbol == "^TWII" } && sourceReachable(SRC_TWSE, now)) {
            val q = fetchTwseTaiexQuote(now)
            recordSourceResult(SRC_TWSE, q != null)
            q?.let {
                quoteMap["^TWII"] = it.price to it.pct
                delayMap["^TWII"] = false
                if (it.tickMs > 0) tickMap.merge("^TWII", it.tickMs) { a, b -> maxOf(a, b) }
            }
            q != null
        } else false

        // 2. 新浪批量（A 股 / 美股粗行情 / 全球指数 b_ 兜底位）
        // 沪深（sh/sz）、港股新浪兜底（rt_hk）为实时行情；海外指数（gb_/b_）新浪标明"至少延时15分钟"
        // b_ 码与常规批量合并为同一请求，不增加接口调用次数；数值先入表，后面由东财批量覆盖，
        // 但 SINA_B_PREFERRED 中经交叉校验可信的新浪行不再被覆盖（见 2.5）。
        val bSymbols = SINA_B_MAP.filterKeys { s -> fetchIndexes.any { it.symbol == s } }.values
        val sinaSymbols = (SINA_SYMBOL_MAP.values + bSymbols).joinToString(",")
        val sinaRaw = HttpUtil.getGbk("http://hq.sinajs.cn/list=$sinaSymbols", "https://finance.sina.com.cn",
            label = "全球指数-新浪")
        recordSourceResult(SRC_SINA, sinaRaw != null)
        // gb_ 行内嵌交易所侧行情时间（北京时间），与报价同源，用于佐证实际开市状态
        sinaRaw?.let { text ->
            parseSinaQuoteTimes(text, now).forEach { (sym, ts) -> tickMap.merge(sym, ts) { a, b -> maxOf(a, b) } }
        }
        val sinaFreshPreferred = sinaRaw?.let { text ->
            parseSinaData(text).forEach { (k, v) ->
                val key = SINA_B_TO_SYMBOL[k] ?: k
                if (!quoteMap.containsKey(key)) {
                    quoteMap[key] = v
                    delayMap[key] = k.startsWith("gb_") || k.startsWith("b_")
                }
            }
            parseSinaBFreshKeys(text, now).mapNotNull { SINA_B_TO_SYMBOL[it] }
                .filter { it in SINA_B_PREFERRED }.toSet()
        } ?: emptySet()

        // 2.5 东财批量（无新浪实时源指数的行情主源，覆盖第 2 步的新浪 b_ 值；大陆网络下 Yahoo 不可达，全靠这层）
        // 例外：新浪优先指数经 sinaPreferredTrusted 校验可信时不被覆盖——东财批量共用缓存可能更滞后；
        //       校验不通过（休市日新浪假行情）则退回东财的最近收盘。台交所官方值成功时台湾也不被覆盖。
        val emSymbols = fetchIndexes.map { it.symbol }
            .filter { EM_INDEX_CODE.containsKey(it) && SINA_SYMBOL_MAP[it] == null }
        val emBatch = fetchEmGlobalQuotes(emSymbols.mapNotNull { EM_INDEX_CODE[it] }, now)
        for (sym in emSymbols) {
            val q = emBatch[sym]
            if (q != null && q.tickMs > 0) tickMap.merge(sym, q.tickMs) { a, b -> maxOf(a, b) }
            if (q == null) continue
            if (sym == "^TWII" && twseFresh) continue
            val sinaBody = quoteMap[sym]
            if (sym in sinaFreshPreferred && sinaBody != null &&
                sinaPreferredTrusted(sym, sinaBody.first, q)) continue
            quoteMap[sym] = q.price to q.pct
            delayMap[sym] = true
        }

        // 2.6 ^VIX：CBOE 官方延迟源（东财无代码、腾讯 usVIX 已冻结，Yahoo 大陆被阻断）
        if (fetchIndexes.any { it.symbol == "^VIX" }) {
            fetchCboeVixQuote(now)?.let { quoteMap["^VIX"] = it; delayMap["^VIX"] = true }
        }

        // 3. Yahoo 兜底（东财没有代码的指数 + 东财失败时的后备）——免费接口，约15分钟延迟，本身没必要跟着5秒刷新
        for (item in fetchIndexes) {
            if (isThsSymbol(item.symbol)) continue   // THS 自有代码，Yahoo 必然无此标的
            val sinaKey = SINA_SYMBOL_MAP[item.symbol]
            if (sinaKey != null && quoteMap.containsKey(sinaKey)) continue
            if (quoteMap.containsKey(item.symbol)) continue  // 新浪 b_ / 东财批量层已有值

            val cached = yahooQuoteCache[item.symbol]
            if (cached != null && now - cached.third < YAHOO_QUOTE_FRESH_TTL) {
                val body = cached.first to cached.second
                if (sinaKey != null) { quoteMap[sinaKey] = body; delayMap[sinaKey] = true }
                quoteMap[item.symbol] = body
                delayMap[item.symbol] = true
                continue
            }

            // Yahoo 网络层不可达（大陆全阻断等）时整层短路：否则每个纯 Yahoo 指数每轮都要吃满 10 秒连接超时
            if (!sourceReachable(SRC_YAHOO, now)) continue

            val (statusCode, body) = fetchYahooQuoteWithStatus(item.symbol, now)
            when {
                // 429/3xx/4xx/200 但无数据 = 网络通、只是限流或该标的无数据，不算源不可达
                statusCode == 429 -> { yahooRateLimited = true; recordSourceResult(SRC_YAHOO, true) }
                body != null -> {
                    recordSourceResult(SRC_YAHOO, true)
                    yahooQuoteCache[item.symbol] = Triple(body.first, body.second, now)
                    if (sinaKey != null) { quoteMap[sinaKey] = body; delayMap[sinaKey] = true }
                    quoteMap[item.symbol] = body
                    delayMap[item.symbol] = true
                }
                statusCode == -1 || statusCode >= 500 -> recordSourceResult(SRC_YAHOO, false)
                // HTTP 200 但该标的无数据：源可达，保留 0.00 行；
                // 403/404 等其余状态码判不可达（403 是大陆阻断的典型响应），与设置页探测口径一致
                statusCode == 200 -> recordSourceResult(SRC_YAHOO, true)
                else -> recordSourceResult(SRC_YAHOO, false)
            }
        }

        // 每个市场取代表指数中最新的行情时间，作为"实际是否在交易"的接口佐证
        val marketTickMs = tickMap.entries
            .mapNotNull { (sym, ts) -> SYMBOL_TO_MARKET[sym]?.let { it to ts } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, v) -> v.max() }

        val quotes = fetchIndexes.map { item ->
            val sinaKey = SINA_SYMBOL_MAP[item.symbol]
            val (price, pct) = (sinaKey?.let { quoteMap[it] } ?: quoteMap[item.symbol]) ?: (0.0 to 0.0)
            val isDelayed = (sinaKey?.let { delayMap[it] } ?: delayMap[item.symbol]) ?: true
            GlobalIndexQuote(
                symbol = item.symbol, name = "${item.nameCn} (${item.nameEn})",
                value = price, changePercent = pct,
                isOpen = isMarketOpenByTimezone(item.market, item.timezone, marketTickMs[item.market] ?: 0L),
                market = item.market,
                isDelayed = isDelayed
            )
        }

        // 记录本轮每个指数有没有拿到值，供设置页判断"源可达但该指数无数据"的情形
        quotes.forEach { q ->
            if (q.value > 0) { symbolQuoteTs[q.symbol] = now; symbolMissTs.remove(q.symbol) }
            else symbolMissTs[q.symbol] = now
        }

        // 4. 网络不可达自动隐藏：值取不到（0）且候选源全部不可达、持续超过阈值 → 不显示 0.00 空行。
        //    阈值给真实缺值留确认窗口（防源瞬时抖动误隐藏）；源恢复（用户换网络出口/代理）后自动回来。
        //    注意与"限流/数据缺失"区分：那种情况源仍可达（见上方 recordSourceResult），行保留显示。
        val hiddenOffline = mutableListOf<String>()
        val visibleQuotes = quotes.filter { q ->
            when {
                q.value > 0 -> { globalMissingSince.remove(q.symbol); true }
                indexSourceKeys(q.symbol).any { sourceReachable(it, now) } -> { globalMissingSince.remove(q.symbol); true }
                else -> {
                    val since = globalMissingSince.getOrPut(q.symbol) { now }
                    if (now - since < OFFLINE_HIDE_AFTER) true else { hiddenOffline += q.symbol; false }
                }
            }
        }
        return GlobalQuoteResult(visibleQuotes, yahooRateLimited, hiddenOffline)
    }

    /**
     * "新浪优先"指数的可信度校验：休市日（如日本 2026-11-23 勤労感謝の日）交易所数据已停止，
     * 但新浪 b_ 行仍会产出一条带当地"今日"日期的假行情（b_NKY 报 59,319.35/+5.11%，
     * 而日经期货与官方前收都在 56,400 一线），只靠行内日期无法识别。
     * 判定：东财时间戳是当地今天 → 两源都在交易，采信更新的新浪；否则价差 ≤3% 视为口径一致；
     * 其余（东财无今日时间戳且价差明显）→ 判新浪行不可信，改用东财（即最近收盘价）。
     */
    private fun sinaPreferredTrusted(symbol: String, sinaPrice: Double, em: EmQuote): Boolean {
        if (sinaPrice <= 0) return false
        if (em.tickMs > 0) {
            val zone = GLOBAL_INDEXES.firstOrNull { it.symbol == symbol }?.let { ZoneId.of(it.timezone) }
            if (zone != null &&
                Instant.ofEpochMilli(em.tickMs).atZone(zone).toLocalDate() == LocalDate.now(zone))
                return true
        }
        return Math.abs(em.price - sinaPrice) <= sinaPrice * 0.03
    }

    // ── 同花顺自有指数（{code}.THS）─────────────────────────────────────
    // THS 行情接口实测免鉴权（无需 Cookie / Hexin-V），实时快照在 15:00 收盘后仍返回当日终值。
    // realhead 字段：items.10=现价 items.6=昨收 items.199112=涨跌幅% items.264648=涨跌额
    // items.name=名称 items.updateTime=行情时刻；无效代码返回 HTTP 404 空响应。
    private data class ThsQuoteSnapshot(
        val code: String, val name: String,
        val price: Double, val prevClose: Double,
        val change: Double, val changePercent: Double,
        val updateTime: String
    )

    private val thsQuoteCache = java.util.concurrent.ConcurrentHashMap<String, Pair<ThsQuoteSnapshot, Long>>()
    private val thsQuoteMissAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val thsThrottledUntil = java.util.concurrent.atomic.AtomicLong(0L)
    private const val THS_QUOTE_FRESH_TTL = 10_000L
    private const val THS_QUOTE_STALE_TTL = 600_000L
    private const val THS_QUOTE_MISS_TTL  = 300_000L
    private const val THS_THROTTLE_TTL   = 60_000L

    /** 同花顺对高频请求会临时封禁 IP 并返回 403/429，命中后全局限流一段时间 */
    fun isThsThrottled(now: Long = System.currentTimeMillis()): Boolean = now < thsThrottledUntil.get()

    internal fun noteThsThrottled(now: Long = System.currentTimeMillis()) {
        thsThrottledUntil.set(now + THS_THROTTLE_TTL)
    }

    private fun fetchThsQuote(code: String, now: Long,
                              label: String = "同花顺指数-$code"): ThsQuoteSnapshot? {
        val cached = thsQuoteCache[code]
        if (cached != null && now - cached.second < THS_QUOTE_FRESH_TTL) return cached.first
        val stale = cached?.first?.takeIf { now - cached.second < THS_QUOTE_STALE_TTL }
        if (isThsThrottled(now)) return stale
        if (now - (thsQuoteMissAt[code] ?: 0L) < THS_QUOTE_MISS_TTL) return stale
        val (status, raw) = HttpUtil.getWithStatus("$THS_BASE/realhead/48_$code/last.js",
            referer = THS_REFERER, label = label)
        if (status == 403 || status == 429) {
            noteThsThrottled(now)
            return stale
        }
        if (status == 404 || status == 400) {
            // 代码不存在：短期不再重复探测
            thsQuoteMissAt[code] = now
            return stale
        }
        if (status != 200 || raw.isNullOrBlank()) return stale
        val parsed = try {
            val items = JSONObject(thsJsonBody(raw)).optJSONObject("items")
            val price = items?.optString("10")?.toDoubleOrNull() ?: Double.NaN
            val prevRaw = items?.optString("6")?.toDoubleOrNull() ?: Double.NaN
            val pctRaw = items?.optString("199112")?.toDoubleOrNull()
            if (items != null && price.isFinite() && price > 0) {
                val prev = if (prevRaw.isFinite() && prevRaw > 0) prevRaw
                    else if (pctRaw != null && pctRaw.isFinite() && pctRaw > -100.0) price / (1 + pctRaw / 100.0)
                    else price
                val pct = if (pctRaw != null && pctRaw.isFinite()) pctRaw else (price - prev) / prev * 100
                ThsQuoteSnapshot(
                    code = code,
                    name = items.optString("name").trim().ifBlank { code },
                    price = price,
                    prevClose = prev,
                    change = price - prev,
                    changePercent = pct,
                    updateTime = items.optString("updateTime").trim()
                )
            } else null
        } catch (_: Exception) { null }
        if (parsed != null) {
            thsQuoteCache[code] = parsed to now
            thsQuoteMissAt.remove(code)
            return parsed
        }
        return stale
    }

    /** 股票页同花顺指数快照：883404 沿用本地化名称，其余用接口返回名称 */
    private fun fetchThsStockQuote(code: String, now: Long = System.currentTimeMillis()): StockQuote? {
        val q = fetchThsQuote(code, now) ?: return null
        val quoteMs = try {
            if (q.updateTime.length >= 16)
                LocalDateTime.parse(q.updateTime.take(16), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                    .atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli()
            else 0L
        } catch (_: Exception) { 0L }
        return StockQuote(
            symbol = thsSymbolOf(code),
            name = if (code == "883404") L10n.thsSentimentIndex else q.name,
            price = q.price,
            prevClose = q.prevClose,
            change = q.change,
            changePercent = q.changePercent,
            quoteTime = quoteMs
        )
    }

    // ── 同花顺指数名称目录（行业 881 / 概念 885·886 / 内置 883 特色指数）──
    // 同花顺没有公开的全量搜索接口：行业页与概念页可抓静态列表（缓存 24 小时）；
    // 概念页有约 90 个旧概念缺板块代码，命中时再抓一次详情页的 clid 解析并缓存。
    // 所有 88xxxx 均可通过代码直查 realhead 命中（见 searchStocks），目录只负责名称搜索。
    private data class ThsIndexEntry(val code: String, val name: String)
    private data class ThsResolvedConcept(val cid: String, val code: String, val name: String)
    private data class ThsPendingConcept(val cid: String, val name: String, val score: Int, val order: Int)
    private data class ScoredThsIndex(val entry: ThsIndexEntry, val score: Int, val order: Int)
    private class ThsDirectory(
        val entries: List<ThsIndexEntry>,
        val unresolved: List<Pair<String, String>>,   // cid to name
        val expiresAt: Long
    )

    /** 883 特色指数无公开全量列表，内置常用条目 + 代码直查兜底覆盖其余 */
    private val THS_SPECIAL_INDEXES = listOf(
        ThsIndexEntry("883404", "同花顺情绪指数"),
        ThsIndexEntry("883910", "同花顺热股"),
        ThsIndexEntry("883957", "同花顺全A(沪深京)"),
        ThsIndexEntry("883421", "同花顺全A(沪深)"),
        ThsIndexEntry("883408", "近期新高"),
        ThsIndexEntry("883417", "大盘股"),
        ThsIndexEntry("883418", "微盘股"),
        ThsIndexEntry("883900", "昨日涨停表现"),
        ThsIndexEntry("883966", "机构月调研前十"),
        ThsIndexEntry("883969", "融资盘高持仓"),
    )

    private const val THS_DIR_TTL = 24 * 60 * 60 * 1000L
    private const val THS_DIR_RETRY_TTL = 10 * 60 * 1000L
    private const val THS_CONCEPT_MISS_TTL = 60 * 60 * 1000L
    private val thsDirLock = Any()
    @Volatile private var thsDirectoryCache: ThsDirectory? = null
    private val thsResolvedConcepts = java.util.concurrent.ConcurrentHashMap<String, ThsResolvedConcept>()
    private val thsFailedConcepts = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun cleanThsName(raw: String): String =
        raw.replace("&amp;", "&").replace("&nbsp;", " ").trim()

    private fun thsDirectory(): ThsDirectory {
        val now = System.currentTimeMillis()
        thsDirectoryCache?.takeIf { now < it.expiresAt }?.let { return it }
        synchronized(thsDirLock) {
            val now2 = System.currentTimeMillis()
            thsDirectoryCache?.takeIf { now2 < it.expiresAt }?.let { return it }
            val entries = LinkedHashMap<String, String>()
            THS_SPECIAL_INDEXES.forEach { entries.putIfAbsent(it.code, it.name) }
            var complete = true

            // 行业页与概念页并行抓取（各 10 秒超时），拿到后缓存整天
            val hyF = java.util.concurrent.CompletableFuture.supplyAsync {
                HttpUtil.getGbk("https://q.10jqka.com.cn/thshy/", THS_REFERER, "同花顺行业目录")
            }
            val gnF = java.util.concurrent.CompletableFuture.supplyAsync {
                HttpUtil.getGbk("https://q.10jqka.com.cn/gn/", THS_REFERER, "同花顺概念目录")
            }
            val hy = try { hyF.get(13, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { null }
            val gn = try { gnF.get(13, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { null }

            if (hy != null) {
                for (m in Regex("""thshy/detail/code/(\d{6})/"[^>]*>([^<]+)</a>""").findAll(hy)) {
                    val name = cleanThsName(m.groupValues[2])
                    if (name.isNotEmpty()) entries.putIfAbsent(m.groupValues[1], name)
                }
            } else complete = false

            val unresolved = mutableListOf<Pair<String, String>>()
            if (gn != null) {
                val sectionCodes = HashMap<String, String>()
                val secMatch = Regex("""id="gnSection"\s+value='([^']*)'""").find(gn)
                if (secMatch != null) {
                    try {
                        val obj = JSONObject(secMatch.groupValues[1])
                        for (key in obj.keys()) {
                            val o = obj.optJSONObject(key) ?: continue
                            val code = o.optString("platecode").trim()
                            val cid  = o.optString("cid").trim()
                            if (code.matches(Regex("""\d{6}"""))) {
                                val name = cleanThsName(o.optString("platename"))
                                if (name.isNotEmpty()) entries.putIfAbsent(code, name)
                                if (cid.isNotEmpty()) sectionCodes[cid] = code
                            }
                        }
                    } catch (_: Exception) { complete = false }
                } else complete = false

                val seenUnresolved = HashSet<String>()
                for (m in Regex("""gn/detail/code/(\d+)/"[^>]*>([^<]+)</a>""").findAll(gn)) {
                    val cid  = m.groupValues[1]
                    val name = cleanThsName(m.groupValues[2])
                    if (name.isEmpty()) continue
                    val code = sectionCodes[cid]
                    if (code != null) entries.putIfAbsent(code, name)
                    else if (seenUnresolved.add(cid)) unresolved.add(cid to name)
                }
            } else complete = false

            val dir = ThsDirectory(
                entries = entries.map { ThsIndexEntry(it.key, it.value) },
                unresolved = unresolved,
                expiresAt = now2 + if (complete) THS_DIR_TTL else THS_DIR_RETRY_TTL
            )
            thsDirectoryCache = dir
            return dir
        }
    }

    /** 抓概念详情页解析板块代码（<input id="clid" value='885611'>）；网络失败不写负缓存 */
    private fun resolveThsConceptCode(cid: String): String? {
        thsResolvedConcepts[cid]?.let { return it.code }
        val raw = HttpUtil.getGbk("https://q.10jqka.com.cn/gn/detail/code/$cid/",
            THS_REFERER, "同花顺概念详情")
        if (raw == null) return null
        val code = Regex("""id=["']clid["'][^>]*value=['"]?(\d{6})""").find(raw)?.groupValues?.get(1)
            ?: Regex("""<h3>[^<]*<span>(\d{6})</span></h3>""").find(raw)?.groupValues?.get(1)
        if (code == null) {
            thsFailedConcepts[cid] = System.currentTimeMillis()
            return null
        }
        return code
    }

    /** 按名称/拼音首字母/代码匹配同花顺指数目录；缺代码的概念命中时按需解析（每次最多 3 个） */
    private fun searchThsDirectory(keyword: String, limit: Int): List<ThsIndexEntry> {
        // ".ths" 后缀是所有 THS 代码共有的，单独搜 "ths" 时不应把整个目录算作命中
        val kw = keyword.trim()
        if (kw.equals("ths", ignoreCase = true) || kw.equals(".ths", ignoreCase = true)) return emptyList()
        val dir = thsDirectory()
        val now = System.currentTimeMillis()
        val merged = LinkedHashMap<String, String>()
        dir.entries.forEach { merged.putIfAbsent(it.code, it.name) }
        thsResolvedConcepts.values.forEach { merged.putIfAbsent(it.code, it.name) }

        val scored = merged.entries.mapIndexedNotNull { idx, (code, name) ->
            val s = scoreStockMatch(keyword, thsSymbolOf(code), name)
            if (s > 0) ScoredThsIndex(ThsIndexEntry(code, name), s, idx) else null
        }.toMutableList()

        val pending = dir.unresolved.mapIndexedNotNull { idx, (cid, name) ->
            if (thsResolvedConcepts.containsKey(cid)) return@mapIndexedNotNull null
            if (now - (thsFailedConcepts[cid] ?: 0L) < THS_CONCEPT_MISS_TTL) return@mapIndexedNotNull null
            val s = scoreStockMatch(keyword, "", name)
            if (s >= 70) ThsPendingConcept(cid, name, s, idx) else null
        }.sortedWith(compareByDescending<ThsPendingConcept> { it.score }.thenBy { it.order }).take(3)
        for (p in pending) {
            val code = resolveThsConceptCode(p.cid) ?: continue
            thsResolvedConcepts[p.cid] = ThsResolvedConcept(p.cid, code, p.name)
            val full = scoreStockMatch(keyword, thsSymbolOf(code), p.name)
            scored.add(ScoredThsIndex(ThsIndexEntry(code, p.name), maxOf(p.score, full), Int.MAX_VALUE))
        }
        return scored.sortedWith(
            compareByDescending<ScoredThsIndex> { it.score }.thenBy { it.order }
        ).take(limit).map { it.entry }
    }

    private val RE_THS_CODE_QUERY = Regex("""(\d{6})(?:\.ths)?""", RegexOption.IGNORE_CASE)

    /** 关键词为 88xxxx 或 88xxxx.THS 时返回同花顺指数代码 */
    private fun parseThsCodeQuery(keyword: String): String? {
        val code = RE_THS_CODE_QUERY.matchEntire(keyword.trim())?.groupValues?.get(1) ?: return null
        return code.takeIf { it.startsWith("88") }
    }

    /** 同花顺 JSONP 包装：quotebridge_xxx({...}) */
    fun thsJsonBody(raw: String): String = raw.substringAfter('(').substringBeforeLast(')')

    /** CBOE 官方延迟 VIX 行情（约15分钟）：解析失败时复用最近一次缓存，避免 5 秒轮询打同一接口 */
    private fun fetchCboeVixQuote(now: Long): Pair<Double, Double>? {
        if (now - vixQuoteCacheAt < VIX_QUOTE_FRESH_TTL) return vixQuoteCache
        val (code, raw) = HttpUtil.getWithStatus(CBOE_VIX_URL, label = "全球指数-CBOE(VIX)")
        recordSourceResult(SRC_CBOE, code in 200..399 || code == 429)
        val parsed = if (code == 200 && raw != null) {
            try {
                val d = JSONObject(raw).optJSONObject("data")
                val price = d?.optDouble("current_price", Double.NaN) ?: Double.NaN
                val pct   = d?.optDouble("price_change_percent", 0.0) ?: 0.0
                if (price.isFinite() && price > 0) price to pct else null
            } catch (_: Exception) { null }
        } else null
        if (parsed != null) { vixQuoteCache = parsed; vixQuoteCacheAt = now }
        // 旧值最多沿用 10 分钟：再久宁可显示空值/自动隐藏，也不展示冻结数据
        return parsed ?: vixQuoteCache.takeIf { now - vixQuoteCacheAt < 600_000L }
    }

    private data class HkQuote(val price: Double, val changePct: Double, val prevClose: Double, val tickMs: Long)

    private fun fetchTencentHkQuote(symbol: String): HkQuote? {
        val tSym = TENCENT_HK_MAP[symbol] ?: return null
        val raw  = HttpUtil.getGbk("https://qt.gtimg.cn/q=$tSym",
            referer = "https://gu.qq.com", label = "全球指数-腾讯港股") ?: return null
        val m    = Regex("""v_[^=]+="([^"]*)"""").find(raw) ?: return null
        val f    = m.groupValues[1].split("~")
        val price = f.getOrElse(3) { "" }.toDoubleOrNull() ?: return null
        val prev  = f.getOrElse(4) { "" }.toDoubleOrNull() ?: return null
        if (price <= 0 || prev <= 0) return null
        val tPct = f.getOrElse(32) { "" }.toDoubleOrNull()
        val pct  = if (tPct != null && tPct.isFinite()) tPct else (price - prev) / prev * 100
        // 第 31 字段："yyyy/MM/dd HH:mm:ss"（港股本地时间），用于按接口实际更新时间修正开市状态
        val tickMs = try {
            if (f.size > 30 && f[30].length >= 19) {
                java.time.LocalDateTime.parse(f[30].trim(), DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"))
                    .atZone(ZoneId.of("Asia/Hong_Kong")).toInstant().toEpochMilli()
            } else 0L
        } catch (_: Exception) { 0L }
        return HkQuote(price, pct, prev, tickMs)
    }

    /**
     * 带 HTTP 状态码的 Yahoo 行情获取。
     * 返回 Triple(statusCode, priceData?, body是否有效)
     * - statusCode=429 → 限流
     * - priceData != null → 成功解析
     */
    private fun fetchYahooQuoteWithStatus(symbol: String, now: Long): Pair<Int, Pair<Double, Double>?> {
        val enc = URLEncoder.encode(resolveYahooSymbol(symbol), "UTF-8")
        val (code, raw) = HttpUtil.getWithStatus(
            "https://query1.finance.yahoo.com/v8/finance/chart/$enc?interval=1m&range=5d",
            label = "全球指数-Yahoo(${symbol})")
        if (code == 429) return 429 to null
        if (raw == null) return code to null
        val data = parseYahooBody(raw, symbol, now)
        return code to data
    }

    private fun parseYahooBody(raw: String, symbol: String, now: Long): Pair<Double, Double>? {
        return try {
            val json   = JSONObject(raw)
            val result = json.getJSONObject("chart").getJSONArray("result").getJSONObject(0)
            val meta   = result.getJSONObject("meta")
            val closes = result.getJSONObject("indicators").getJSONArray("quote")
                .getJSONObject(0).getJSONArray("close")

            val marketPrice = meta.optDouble("regularMarketPrice", Double.NaN)
            val latestClose = (0 until closes.length()).mapNotNull { closes.optDouble(it).takeIf { v -> v.isFinite() && v > 0 } }.lastOrNull()
            val price = if (marketPrice.isFinite() && marketPrice > 0) marketPrice
                        else latestClose ?: return null

            // 前收：分钟线数据点校验通过才采信，否则依次退回 Yahoo 官方字段
            // （previousClose 是 Yahoo 页面展示涨跌幅所用的口径，比 chartPreviousClose 更准确）
            var prevClose = extractPrevCloseFromIntraday(result, symbol)
            if (!prevClose.isFinite() || prevClose <= 0) prevClose = meta.optDouble("previousClose", Double.NaN)
            if (!prevClose.isFinite() || prevClose <= 0) prevClose = meta.optDouble("chartPreviousClose", Double.NaN)
            if (!prevClose.isFinite() || prevClose <= 0) prevClose = meta.optDouble("regularMarketPreviousClose", Double.NaN)
            if (!prevClose.isFinite() || prevClose <= 0) {
                // 缓存
                val cached = globalPrevCloseCache[symbol]
                if (cached != null && now - cached.second < GLOBAL_CACHE_TTL) prevClose = cached.first
                // 最终兜底：无分钟线、无官方前收的稀疏源（如埃及EGX30）以前收=现价显示，
                // 至少保住价格，比整条行情缺失（0.00）更可用
                else prevClose = latestClose ?: price
            }
            globalPrevCloseCache[symbol] = prevClose to now
            val pct = if (prevClose > 0) (price - prevClose) / prevClose * 100 else 0.0
            price to pct
        } catch (_: Exception) { null }
    }

    /**
     * 移植 extractPreviousCloseFromIntraday，并加一道校验：
     * 只有当"前一交易日最后一个分钟线数据点"确实接近该市场官方收盘时间时才采信，
     * 否则回退到 chartPreviousClose 等官方字段更可靠。
     * 起因：韩国综合指数（^KS11）等标的 Yahoo 分钟线经常在收盘前提前截断
     *（如实际 15:30 收盘，数据却止于 14:59），若直接取"最后一个点"当前收，
     * 会把前收算低/算高，涨跌幅随之出现明显偏差。
     */
    private fun extractPrevCloseFromIntraday(result: JSONObject, symbol: String): Double {
        val gmtOffset = result.getJSONObject("meta").optLong("gmtoffset", 0)
        val timestamps = result.optJSONArray("timestamp") ?: return Double.NaN
        val closes = result.getJSONObject("indicators").getJSONArray("quote")
            .getJSONObject(0).getJSONArray("close")

        val dayMap = linkedMapOf<String, Double>()
        val dayLastMinuteOfDay = mutableMapOf<String, Int>()

        for (i in 0 until minOf(timestamps.length(), closes.length())) {
            val ts    = timestamps.optLong(i, -1).takeIf { it > 0 } ?: continue
            val close = closes.optDouble(i).takeIf { it.isFinite() && it > 0 } ?: continue
            val exchMs = (ts + gmtOffset) * 1000
            val zdt = java.time.Instant.ofEpochMilli(exchMs).atZone(ZoneId.of("UTC"))
            val day = zdt.toLocalDate().toString()
            dayMap[day] = close
            dayLastMinuteOfDay[day] = zdt.hour * 60 + zdt.minute
        }

        val days = dayMap.keys.toList()
        if (days.size < 2) return Double.NaN
        val prevDay   = days[days.size - 2]
        val prevClose = dayMap[prevDay] ?: return Double.NaN

        val market = GLOBAL_INDEXES.find { it.symbol == symbol }?.market ?: return prevClose
        val sessionEnd  = getSessionMinutes(market).second
        val lastMinute  = dayLastMinuteOfDay[prevDay] ?: return Double.NaN
        if (sessionEnd - lastMinute > 15) return Double.NaN
        return prevClose
    }

    // ══════════════════════════════════════════════════════════════
    // A股大盘概览（东方财富 push2 系列免费接口，均实测确认无需登录/鉴权）
    // ══════════════════════════════════════════════════════════════

    private const val EM_UT = "bd1d9ddb04089700cf9c27f6f7426281"

    /** 资金流 ulist 接口的轮询域名：push2 限流时换边缘节点，最后用延迟行情域名兜底 */
    private val EM_FLOW_HOSTS = listOf("push2.eastmoney.com", "88.push2.eastmoney.com", "push2delay.eastmoney.com")
    /** 分时资金流整体失败后的冷却截止时间，避免每次打开详情都空等 30 秒 */
    @Volatile private var emFlowMinuteRetryAt = 0L
    /** 腾讯资金流向网页接口；第二个为 gu.qq.com 同源代理，作轻量重试 */
    private val TENCENT_FLOW_BASES = listOf(
        "https://proxy.finance.qq.com/cgi/cgi-bin/fundflow/hsfundtab",
        "https://gu.qq.com/proxy/cgi/cgi-bin/fundflow/hsfundtab"
    )

    /** 涨跌家数（沪深两市合计）：分别查上证指数(1.000001)、深证综指(0.399106)的成分家数字段后求和 */
    private fun fetchAdvanceDecline(): Triple<Int, Int, Int>? {
        fun fetchOne(secid: String): Triple<Int, Int, Int>? {
            val raw = HttpUtil.get("https://push2.eastmoney.com/api/qt/stock/get?secid=$secid&ut=$EM_UT&fields=f113,f114,f115",
                label = "涨跌家数") ?: return null
            return try {
                val d = JSONObject(raw).getJSONObject("data")
                Triple(d.getInt("f113"), d.getInt("f114"), d.getInt("f115"))
            } catch (_: Exception) { null }
        }
        val sh = fetchOne("1.000001") ?: return null
        val sz = fetchOne("0.399106") ?: return null
        // 北证50（0.899050）代表北交所，原先遗漏会导致涨跌家数比第三方App少约200~300家；取不到不影响沪深数据
        val bj = fetchOne("0.899050") ?: Triple(0, 0, 0)
        return Triple(sh.first + sz.first + bj.first, sh.second + sz.second + bj.second, sh.third + sz.third + bj.third)
    }

    /** 涨停/跌停家数。date 参数必须显式传当日日期（yyyyMMdd），传空接口会返回 rc:102 无数据 */
    private fun fetchLimitCounts(): Pair<Int, Int>? {
        val shZone  = ZoneId.of("Asia/Shanghai")
        val dateFmt = java.time.format.DateTimeFormatter.BASIC_ISO_DATE
        fun fetchTc(url: String): Int? {
            val raw = HttpUtil.get(url, label = "涨停/跌停") ?: return null
            return try { JSONObject(raw).getJSONObject("data").getInt("tc") } catch (_: Exception) { null }
        }
        // push2ex 支持历史日期，收盘后当天仍可查；若今日无数据则回退到最近可用交易日（最多往前找5天）
        for (daysBack in 0..4) {
            val date = ZonedDateTime.now(shZone).toLocalDate().minusDays(daysBack.toLong())
                .format(dateFmt)
            val zt = fetchTc("https://push2ex.eastmoney.com/getTopicZTPool?ut=7eea3edcaed734bea9cbfc24409ed989&dpt=wz.ztzt&Pageindex=0&pagesize=1&sort=fbt:asc&date=$date")
            val dt = fetchTc("https://push2ex.eastmoney.com/getTopicDTPool?ut=7eea3edcaed734bea9cbfc24409ed989&dpt=wz.ztzt&Pageindex=0&pagesize=1&sort=fund:asc&date=$date")
            if (zt != null && dt != null) return zt to dt
        }
        return null
    }

    // ── 涨跌分布（涨跌幅分段家数）+ 涨停/跌停个股明细 ──
    // 注：distributionCache / limitPoolCaches 声明在下方缓存区（TTL 常量之后），保证初始化顺序

    /**
     * A股涨跌分布（东财 push2ex `getTopicZDFenBu`）。接口不接受日期参数，返回最近一个有数据的
     * 交易日（qdate），盘前/周末即上一交易日，因此非交易时段同样可用；家数全部由接口给出。
     */
    fun getMarketDistribution(force: Boolean = false): MarketDistribution? =
        distributionCache.getOrFetch(force) { fetchMarketDistribution() }

    private fun fetchMarketDistribution(): MarketDistribution? {
        val raw = HttpUtil.get(
            "https://push2ex.eastmoney.com/getTopicZDFenBu?ut=7eea3edcaed734bea9cbfc24409ed989&dpt=wz.ztzt",
            referer = "https://quote.eastmoney.com/", label = "涨跌分布"
        ) ?: return null
        return parseMarketDistribution(raw)
    }

    internal fun parseMarketDistribution(raw: String): MarketDistribution? = try {
        val data = JSONObject(raw).optJSONObject("data") ?: return null
        val arr = data.optJSONArray("fenbu") ?: return null
        val date = data.optString("qdate", "").takeIf { it.matches(Regex("""\d{8}""")) } ?: return null
        val buckets = HashMap<Int, Int>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            // 每项形如 {"-11":65}：键即桶编号
            val key = item.keys().asSequence().firstOrNull()?.toIntOrNull() ?: continue
            buckets[key] = item.optInt(key.toString(), 0)
        }
        if (buckets.isEmpty()) null else MarketDistribution(date, buckets)
    } catch (_: Exception) { null }

    /**
     * 涨停/跌停个股明细（东财涨停池 / 跌停池）。
     * @param up true=涨停池，false=跌停池
     * @param date 交易日 yyyyMMdd，取涨跌分布的 qdate，保证分段家数与明细属于同一交易日
     */
    fun getLimitPool(up: Boolean, date: String, force: Boolean = false): LimitPool? =
        limitPoolCaches.computeIfAbsent("${if (up) "ZT" else "DT"}|$date") {
            StaleCache(BREADTH_FRESH_TTL, BREADTH_STALE_TTL)
        }.getOrFetch(force) { fetchLimitPool(up, date) }

    private fun fetchLimitPool(up: Boolean, date: String): LimitPool? {
        val type = if (up) "ZTPool" else "DTPool"
        // 涨停按首次封板时间升序、跌停按封单资金升序，与东财专题页一致
        val sort = if (up) "fbt:asc" else "fund:asc"
        val raw = HttpUtil.get(
            "https://push2ex.eastmoney.com/getTopic$type?ut=7eea3edcaed734bea9cbfc24409ed989" +
                "&dpt=wz.ztzt&Pageindex=0&pagesize=500&sort=$sort&date=$date",
            referer = "https://quote.eastmoney.com/", label = if (up) "涨停池明细" else "跌停池明细"
        ) ?: return null
        return parseLimitPool(raw, up)
    }

    internal fun parseLimitPool(raw: String, up: Boolean): LimitPool? = try {
        val data = JSONObject(raw).optJSONObject("data") ?: return null
        val arr = data.optJSONArray("pool") ?: JSONArray()
        val stocks = (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { parseLimitStock(it, up) }
        }
        LimitPool(count = data.optInt("tc", stocks.size), stocks = stocks)
    } catch (_: Exception) { null }

    private fun parseLimitStock(o: JSONObject, up: Boolean): LimitStock? {
        val code = o.optString("c", "")
        val name = o.optString("n", "")
        if (code.length != 6 || name.isEmpty()) return null
        val symbol = when {
            // 北交所：43/83/87/88 老代码段与 920 新代码段
            code.startsWith("4") || code.startsWith("8") || code.startsWith("92") -> "bj$code"
            o.optInt("m", 0) == 1                          -> "sh$code"
            else                                            -> "sz$code"
        }
        val price = o.optDouble("p", Double.NaN)
        return LimitStock(
            code = code,
            symbol = symbol,
            name = name,
            // 池接口价格单位为 0.001 元
            price = if (price.isFinite()) price / 1000.0 else Double.NaN,
            changePct = o.optDouble("zdp", Double.NaN),
            sealFund = o.optDouble("fund", 0.0).takeIf { it.isFinite() } ?: 0.0,
            streak = if (up) o.optInt("lbc", 1) else o.optInt("days", 1),
            firstSeal = if (up) sealTimeOf(o.optInt("fbt", 0)) else "",
            lastSeal = sealTimeOf(o.optInt("lbt", 0)),
            breakCount = if (up) o.optInt("zbc", 0) else o.optInt("oc", 0),
            sector = o.optString("hybk", ""),
            floatCap = o.optDouble("ltsz", Double.NaN)
        )
    }

    /** 池接口时间字段 92500 → 09:25:00；缺失（0）返回空串 */
    private fun sealTimeOf(hhmmss: Int): String {
        if (hhmmss <= 0) return ""
        val s = hhmmss.toString().padStart(6, '0')
        return "${s.substring(0, 2)}:${s.substring(2, 4)}:${s.substring(4, 6)}"
    }

    /**
     * 三市成交额：新浪上证（sh000001）、深证成指（sz399001）、北证50（bj899050）字段 9（成交额，元）。
     * 三个指数的成交额字段均为所属市场全量口径（已实测：北证50成交额 = 北交所全部个股成交额之和）。
     * 新浪接口盘中实时更新、收盘后直接保持当日收盘值，与已有行情请求复用同一主机，稳定性更高。
     * 东方财富 push2.eastmoney.com 在部分网络环境下存在直连限制，故不再依赖该域名。
     * 沪深任一缺失返回 null（不展示残缺总量）；北交所缺失时降级为两市合计。
     */
    private data class TurnoverByMarket(val sh: Double?, val sz: Double?, val bj: Double?) {
        val total: Double? get() = if (sh != null && sz != null) sh + sz + (bj ?: 0.0) else null
    }

    private fun fetchTurnoverByMarket(): TurnoverByMarket? {
        val raw = HttpUtil.getGbk("http://hq.sinajs.cn/list=sh000001,sz399001,bj899050",
            "https://finance.sina.com.cn", label = "三市成交额") ?: return null
        val amounts = mutableMapOf<String, Double>()
        for (line in raw.lines()) {
            val symbol = Regex("""hq_str_(\w+)=""").find(line)?.groupValues?.get(1) ?: continue
            val fields = Regex(""""([^"]*)"""").find(line)?.groupValues?.get(1)?.split(",") ?: continue
            fields.getOrElse(9) { "" }.toDoubleOrNull()?.takeIf { it > 0 }?.let { amounts[symbol] = it }
        }
        val result = TurnoverByMarket(amounts["sh000001"], amounts["sz399001"], amounts["bj899050"])
        return result.takeIf { it.total != null }
    }

    /**
     * 上一交易日"同期"三市成交额：取上证/深证成指/北证50在东财的分分钟走势（ndays=2 返回最近两个交易日），
     * 上一交易日取返回数据中的较早日期，天然跳过周末与节假日；
     * 盘中截至当前分钟累计，休市/盘前则取整日合计（此时实时成交额本身就是上一交易日收盘值，对比依然成立）。
     * 数据源说明：新浪分钟线的 amount 在深证成指上少计约一半（全天合计仅为真实成交额的一半），
     * 而东财 trends2 的分钟成交额与其日线完全一致，故以其为准。
     * 返回 Pair(同期累计成交额(元), 上一交易日日期)；沪深任一缺失时返回 null（不做对比），
     * 北交所缺失时仅退化为两市对比。
     */
    private fun fetchPrevDaySameTimeTurnover(): Pair<Double, String>? {
        val shZone = ZoneId.of("Asia/Shanghai")
        val now    = ZonedDateTime.now(shZone)
        val today  = now.toLocalDate().toString()

        fun fetchOne(secid: String): Pair<Double, String>? {
            val raw = HttpUtil.get(
                "https://push2his.eastmoney.com/api/qt/stock/trends2/get?secid=$secid&fields1=f1&fields2=f51,f57&ndays=2&iscr=0",
                referer = "https://quote.eastmoney.com/", label = "成交额同期对比-东财分钟走势") ?: return null
            val trends = try { JSONObject(raw).optJSONObject("data")?.optJSONArray("trends") } catch (_: Exception) { null }
            if (trends == null || trends.length() == 0) return null
            // 行格式 "2026-09-21 09:30,成交额(元)"
            val dates = (0 until trends.length())
                .mapNotNull { i -> trends.optString(i, "").takeIf { it.length >= 10 }?.substring(0, 10) }
                .distinct()
            val lastDataDay = dates.maxOrNull() ?: return null
            val prevDay     = dates.filter { it < lastDataDay }.maxOrNull() ?: return null
            // 走势含当日数据 = 今日是交易日，截至当前分钟；否则休市/盘前，取整日
            val cutoff = if (lastDataDay == today) "%02d:%02d".format(now.hour, now.minute) else "23:59"
            var sum = 0.0
            for (i in 0 until trends.length()) {
                val row = trends.optString(i, "")
                if (row.length < 20 || !row.startsWith(prevDay)) continue
                if (row.substring(11, 16) > cutoff) continue
                sum += row.substringAfter(",").toDoubleOrNull() ?: continue
            }
            return if (sum > 0) sum to prevDay else null
        }

        val sh = fetchOne("1.000001") ?: return null      // 上证指数
        val sz = fetchOne("0.399001") ?: return null      // 深证成指
        val bj = fetchOne("0.899050")                     // 北证50（缺失不影响沪深对比）
        val prevDay = sh.second
        val total = sh.first + sz.first + (bj?.takeIf { it.second == prevDay }?.first ?: 0.0)
        return total to prevDay
    }

    // ── 三市成交额本地历史（东财分钟线取不到时的量能环比兜底）──────────────────
    // 休市/盘前/收盘后，新浪三市成交额就是数据所属交易日的"全天定型值"，此时量能环比
    // 退化为"当日全天 vs 上一交易日全天"，是稳定量、无需分钟线。插件每逢该时段成功取到
    // 成交额就按日期记一笔（另在东财成功时顺手补记上一交易日全天额），东财断连时从这份
    // 历史取上一交易日全天额，两端同源同口径。盘中累计口径阶段既不记录也不回退，
    // 杜绝"半天 vs 全天"的误导对比。

    /** 全天口径判据（纯函数便于自测）：数据日早于今天（休市/盘前），或当天已到 15:05 */
    internal fun isFullDayTurnoverRegime(dataDate: String, today: String, hour: Int, minute: Int): Boolean =
        dataDate < today || hour > 15 || (hour == 15 && minute >= 5)

    /** 当前若处于"全天口径"时段，返回数据所属交易日；盘中返回 null */
    private fun fullDayTurnoverDate(): String? {
        val dataDate = barDateCache.getOrFetch { getAshareLastBarDate() } ?: return null
        val now = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
        return if (isFullDayTurnoverRegime(dataDate, now.toLocalDate().toString(), now.hour, now.minute)) dataDate else null
    }

    /**
     * 读取本地成交额历史。旧版本只记了两市口径且无版本标记，"两市全天 vs 三市全天"
     * 会把北交所的量误判为放量，故整体作废从头记录。
     */
    private fun readTurnoverHistory(): java.util.SortedMap<String, Double>? {
        val state = StockliteState.getInstance()
        if (state.turnoverHistoryJson.isBlank()) return null
        val o = JSONObject(state.turnoverHistoryJson)
        if (o.optInt("__v", 1) != 3) return null
        val map = sortedMapOf<String, Double>()
        o.keys().forEach { k ->
            if (!k.startsWith("__")) o.optDouble(k, Double.NaN).takeIf { it > 0 }?.let { map[k] = it }
        }
        return map
    }

    /** 按日期写入三市全天成交额，只保留最近 15 个交易日 */
    private fun recordTurnoverHistory(date: String, turnover: Double) {
        try {
            StockliteState.getInstance().mutation {
                val map = readTurnoverHistory() ?: sortedMapOf()
                map[date] = turnover
                while (map.size > 15) map.remove(map.keys.first())
                val o = JSONObject(map as Map<*, *>)
                o.put("__v", 3)
                StockliteState.getInstance().turnoverHistoryJson = o.toString()
            }
        } catch (_: Exception) { /* 记录失败不影响本次展示 */ }
    }

    /** 收盘后成功取到新浪三市成交额时记录当日全天额（仅全天口径时段，防盘中累计值污染） */
    private fun recordDailyTurnover(turnover: Double) {
        val dataDate = fullDayTurnoverDate() ?: return
        recordTurnoverHistory(dataDate, turnover)
    }

    /** 东财同期对比在全端口径下成功时，顺手补记其返回的上一交易日全天额（bootstrap 历史） */
    private fun seedPrevTurnoverHistory(prevDay: String, prevTotal: Double) {
        val dataDate = fullDayTurnoverDate() ?: return
        if (prevDay != dataDate) recordTurnoverHistory(prevDay, prevTotal)
    }

    /** 东财取不到时的回退：从本地历史取"数据日之前最近一个交易日"的全天成交额 */
    private fun prevTurnoverFromHistory(): Pair<Double, String>? {
        return try {
            val map = readTurnoverHistory() ?: return null
            val dataDate = fullDayTurnoverDate() ?: return null
            val day = map.keys.filter { it < dataDate }.maxOrNull() ?: return null
            // 间隔护栏：长假（春节/国庆连休）前后两个交易日最多隔 10 来天；超过 12 天
            // 只可能是长期没开插件造成的历史空洞，跨多天的对比配"环比"文案会误导，宁可不显示
            if (java.time.temporal.ChronoUnit.DAYS.between(
                    java.time.LocalDate.parse(day), java.time.LocalDate.parse(dataDate)) > 12) return null
            val amt = map[day] ?: return null
            if (amt > 0) amt to day else null
        } catch (_: Exception) {
            null
        }
    }

    /** 大/中/小盘代理：沪深300 / 中证500 / 中证1000 涨跌幅% */
    private fun fetchCapTierPct(): Triple<Double, Double, Double>? {
        val raw = HttpUtil.getGbk("http://hq.sinajs.cn/list=sh000300,sh000905,sh000852",
            "https://finance.sina.com.cn", label = "大/中/小盘涨跌") ?: return null
        val quotes = parseSinaData(raw)
        val large = quotes["sh000300"]?.second
        val mid   = quotes["sh000905"]?.second
        val small = quotes["sh000852"]?.second
        if (large == null || mid == null || small == null) return null
        return Triple(large, mid, small)
    }

    private data class SectorInfo(val name: String, val pct: Double, val constituents: Int)

    /**
     * 领涨/领跌行业板块 TOP6（过滤掉成分股过少的冷门板块，避免单只股票带动的噪声）。
     * 缓存由调用方 sectorCache（StaleCache）统一负责，这里只管一次真实抓取。
     */
    private fun fetchSectorLeaders(): Pair<List<SectorInfo>, List<SectorInfo>>? {
        fun fetchTop(descending: Boolean): List<SectorInfo>? {
            val po = if (descending) 1 else 0
            val url = "https://push2.eastmoney.com/api/qt/clist/get?pn=1&pz=30&po=$po&np=1&fltt=2&invt=2&fid=f3&fs=m:90+t:2&fields=f14,f3,f104,f105"
            // 该接口偶发被限流/断连（HTTP 层面握手失败），重试一次再放弃
            var raw = HttpUtil.get(url, referer = "https://data.eastmoney.com/", label = "领涨/领跌板块")
            if (raw == null) raw = HttpUtil.get(url, referer = "https://data.eastmoney.com/", label = "领涨/领跌板块")
            raw ?: return null
            return try {
                val arr = JSONObject(raw).getJSONObject("data").getJSONArray("diff")
                (0 until arr.length()).asSequence().mapNotNull { i ->
                    val o = arr.getJSONObject(i)
                    val name = o.optString("f14", "")
                    val pct  = o.optDouble("f3", Double.NaN)
                    val cons = o.optInt("f104", 0) + o.optInt("f105", 0)
                    if (name.isEmpty() || !pct.isFinite()) null else SectorInfo(name, pct, cons)
                }.filter { it.constituents >= 5 }.take(6).toList()
            } catch (_: Exception) { null }
        }

        val top    = fetchTop(descending = true)
        val bottom = if (top != null) fetchTop(descending = false) else null
        return if (top != null && bottom != null && top.isNotEmpty() && bottom.isNotEmpty()) top to bottom else null
    }

    // ── A股板块行情（行业/概念/地域全量列表，东财 clist 主源 + 腾讯板块排行备源） ──

    private const val EM_SECTOR_LIST_API = "https://push2.eastmoney.com/api/qt/clist/get"
    private const val TX_SECTOR_LIST_API = "https://proxy.finance.qq.com/cgi/cgi-bin/rank/pt/getRank"
    private const val EM_SECTOR_FIELDS = "f2,f3,f8,f12,f14,f62,f104,f105,f128,f136,f140,f141"
    private const val EM_SECTOR_PAGE_SIZE = 100
    private const val TX_SECTOR_PAGE_SIZE = 200

    private fun emSectorListUrl(fsT: Int, page: Int) =
        "$EM_SECTOR_LIST_API?pn=$page&pz=$EM_SECTOR_PAGE_SIZE&po=1&np=1&fltt=2&invt=2" +
            "&fid=f3&fs=m:90+t:$fsT&fields=$EM_SECTOR_FIELDS"

    private fun txSectorBoardType(fsT: Int): String? = when (fsT) {
        1 -> "dy"
        2 -> "hy2"
        3 -> "gn"
        else -> null
    }

    private fun txSectorListUrl(fsT: Int, offset: Int): String? =
        txSectorBoardType(fsT)?.let {
            "$TX_SECTOR_LIST_API?board_type=$it&sort_type=price&direct=down" +
                "&offset=$offset&count=$TX_SECTOR_PAGE_SIZE"
        }

    /**
     * 板块列表两源的探测端点，供连通性弹窗复用：与真实取数同一 URL / Referer / 数据判定，
     * 以东财行业 (t:2) / 腾讯细分行业 (hy2) 首屏为代表。
     */
    internal fun sectorProbeTargets(): Map<String, DataSourceHealthService.ProbeTarget> = mapOf(
        "em" to DataSourceHealthService.ProbeTarget(
            emSectorListUrl(2, 1), referer = "https://data.eastmoney.com/",
            dataMarker = "\"diff\":[", attempts = 2
        ),
        "tencent" to DataSourceHealthService.ProbeTarget(
            txSectorListUrl(2, 0) ?: "", dataMarker = "\"rank_list\":[", attempts = 2
        )
    )

    /** 板块数据源：东财 BK 代码与详情页，腾讯备源在部分网络下东财 clist 被整段拒答时启用 */
    enum class SectorSource { EM, TX }

    /** A股板块行情条目。fsT 对应东财板块分类：1=地域 2=行业 3=概念 */
    data class AStockSector(
        val code: String,           // 板块代码，东财 BK0475 / 腾讯 pt01801120
        val name: String,
        val price: Double,          // 板块指数点位，缺失为 NaN
        val changePct: Double,      // 涨跌幅%
        val turnoverRate: Double,   // 换手率%
        val mainInflow: Double,     // 主力净流入（元），负数为净流出
        val upCount: Int,           // 板块内上涨家数
        val downCount: Int,         // 板块内下跌家数
        val leaderName: String,     // 领涨股名称
        val leaderCode: String,     // 领涨股代码（东财 f140 / 腾讯 lzg.code 去前缀），用于点击弹走势图
        val leaderMarket: Int,      // 领涨股市场（1=沪 0=深），北交所按代码前缀判断
        val leaderPct: Double,      // 领涨股涨幅%
        val source: SectorSource = SectorSource.EM
    ) {
        /** 板块详情页：东财按 BK 代码拼，腾讯备源用其 mstats 板块列表页 */
        val detailUrl: String
            get() = when (source) {
                SectorSource.EM -> "https://quote.eastmoney.com/bk/90.$code.html"
                SectorSource.TX -> "https://stockapp.finance.qq.com/mstats/#mod=list&id=$code&module=pt"
            }
    }

    // 60秒新鲜度与大盘概览同节奏；该接口偶发限流断连，沿用 StaleCache 的失败兜底窗口
    // 覆盖休市时段（收盘后东财仍返回收盘数据，真正取不到时靠旧值撑住界面）
    private val sectorListTtl = 60_000L to 3 * 24 * 60 * 60_000L
    private val sectorListCaches = mapOf(
        1 to StaleCache<List<AStockSector>>(sectorListTtl.first, sectorListTtl.second),
        2 to StaleCache<List<AStockSector>>(sectorListTtl.first, sectorListTtl.second),
        3 to StaleCache<List<AStockSector>>(sectorListTtl.first, sectorListTtl.second)
    )

    /** 板块列表专用短超时（与连通性探测同 5s）：避免两源全失败时单轮等待超过面板 60s 刷新周期 */
    private const val SECTOR_LIST_TIMEOUT_MS = 5_000
    /** 东财超过该时长仍未返回时补发腾讯并发竞速；东财正常更快，故常规情况不会额外请求腾讯 */
    private const val SECTOR_TX_RACE_DELAY_MS = 1_500L
    /** 东财连续失败的动态退避阶梯，成功清零 */
    private val EM_SECTOR_BACKOFF_MS = longArrayOf(30_000L, 60_000L, 120_000L, 300_000L)
    /** 两源全失败时只保留极短冷却，保证下轮定时/手动刷新能尽快双源重试 */
    private const val EM_SECTOR_ALL_FAIL_RETRY_MS = 3_000L
    @Volatile private var emSectorRetryAt = 0L
    @Volatile private var emSectorFailStreak = 0
    /** 最近一轮取数失败摘要（含两源错误分类），供界面 tooltip 排查 */
    @Volatile private var lastSectorFailureReason: String? = null

    /** 板块取数结果：区分「新数据」「失败沿用缓存」与「彻底无数据」 */
    data class SectorQuoteResult(
        val list: List<AStockSector>?,
        val cached: Boolean = false,
        /** 缓存最后一次成功获取的时间戳（毫秒），仅 cached=true 时有效 */
        val cachedAt: Long = 0L,
        val failureReason: String? = null
    )

    /** 已缓存的板块列表（不论新鲜度，不触发网络）。用于切换分类时立即出旧数据 */
    fun getSectorQuotesCached(fsT: Int): List<AStockSector>? = sectorListCaches[fsT]?.peek()

    /**
     * 板块全量行情（t: 1地域/2行业/3概念）。缓存新鲜时不发请求；失败时兜底期内沿用旧值。
     * @param force 用户手动刷新：忽略新鲜度强制重取
     */
    fun getSectorQuotes(fsT: Int, force: Boolean = false): List<AStockSector>? =
        getSectorQuotesResult(fsT, force).list

    /** 与 [getSectorQuotes] 同源，但额外返回缓存/失败诊断信息供面板区分展示 */
    fun getSectorQuotesResult(fsT: Int, force: Boolean = false): SectorQuoteResult {
        val cache = sectorListCaches[fsT] ?: return SectorQuoteResult(null)
        val old = cache.peek()
        val list = cache.getOrFetch(force) { fetchSectorList(fsT) }
        // StaleCache 失败时返回原引用；成功时 fetch 返回新建列表，用引用相等即可判断是否沿用旧值
        val cached = list != null && old != null && list === old
        return SectorQuoteResult(
            list = list,
            cached = cached,
            cachedAt = if (cached) cache.lastSuccessTime else 0L,
            failureReason = if (cached || list == null) lastSectorFailureReason else null
        )
    }

    /** 东财连续失败次数 → 退避时长（30s → 60s → 120s → 300s 封顶） */
    internal fun sectorEmBackoffMs(failStreak: Int): Long =
        EM_SECTOR_BACKOFF_MS[(failStreak - 1).coerceIn(0, EM_SECTOR_BACKOFF_MS.lastIndex)]

    /**
     * 竞速落败的东财是否算「确认失败」：只有已跑完且没拿到数据才算。
     * 仍在途（只是慢于腾讯）不计入退避计数，避免主源被长期降级。
     */
    internal fun sectorEmConfirmedFailed(emFinished: Boolean, emSucceeded: Boolean): Boolean =
        emFinished && !emSucceeded

    private fun sectorErrorLabel(kind: HttpUtil.ProbeErrorKind): String =
        L10n.sectorErrorKind(if (kind == HttpUtil.ProbeErrorKind.NONE) "OTHER" else kind.name)

    /** 某源胜出：清零失败原因并打点实际生效源 */
    private fun completeSectorFetch(source: String, list: List<AStockSector>, emConfirmedFailed: Boolean): List<AStockSector> {
        val now = System.currentTimeMillis()
        if (source == "em") {
            emSectorRetryAt = 0
            emSectorFailStreak = 0
        } else {
            // 东财明确失败才计入连续失败阶梯；仅是慢于腾讯则短冷却，不误伤退避计数
            emSectorFailStreak = if (emConfirmedFailed) emSectorFailStreak + 1 else 0
            emSectorRetryAt = now + if (emConfirmedFailed)
                sectorEmBackoffMs(emSectorFailStreak) else EM_SECTOR_BACKOFF_MS.first()
        }
        lastSectorFailureReason = null
        markSource(Scopes.SECTOR_LIST, source)
        return list
    }

    /** 两源均无有效结果：记录原因并缩短东财冷却，下轮双源一并重试 */
    private fun failSectorFetch(emReason: String, txReason: String): List<AStockSector>? {
        if (Thread.currentThread().isInterrupted) return null
        emSectorFailStreak++
        emSectorRetryAt = System.currentTimeMillis() + EM_SECTOR_ALL_FAIL_RETRY_MS
        lastSectorFailureReason = L10n.sectorErrorReason(emReason, txReason)
        return null
    }

    /**
     * 板块全量行情取数：东财为主源，腾讯为备源/竞速源。
     * 东财冷却期内直走腾讯；否则并发竞速——东财优先，超过 1.5s 未返回即补发腾讯，
     * 谁先返回有效列表用谁并取消在途另一路；两源全失败时缩短冷却以便下轮恢复。
     */
    private fun fetchSectorList(fsT: Int): List<AStockSector>? {
        if (System.currentTimeMillis() < emSectorRetryAt) {
            val txKind = java.util.concurrent.atomic.AtomicReference(HttpUtil.ProbeErrorKind.NONE)
            val tx = fetchTencentSectorList(fsT, onFail = { txKind.set(it) })
            if (tx != null) return completeSectorFetch("tencent", tx, emConfirmedFailed = false)
            return failSectorFetch(L10n.sectorCoolingDown, sectorErrorLabel(txKind.get()))
        }

        val emOk = java.util.concurrent.atomic.AtomicBoolean(false)
        val emKind = java.util.concurrent.atomic.AtomicReference(HttpUtil.ProbeErrorKind.NONE)
        val txKind = java.util.concurrent.atomic.AtomicReference(HttpUtil.ProbeErrorKind.NONE)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
            Thread(r, "stocklite-sector-race").apply { isDaemon = true }
        }
        val emTask = pool.submit<List<AStockSector>?> {
            fetchEastmoneySectorList(fsT, onFail = { emKind.set(it) }).also { if (it != null) emOk.set(true) }
        }
        val txTask = pool.submit<List<AStockSector>?> {
            try { Thread.sleep(SECTOR_TX_RACE_DELAY_MS) } catch (_: InterruptedException) { return@submit null }
            if (emOk.get()) return@submit null
            fetchTencentSectorList(fsT, onFail = { txKind.set(it) })
        }
        try {
            var emList: List<AStockSector>? = null
            var txList: List<AStockSector>? = null
            while (true) {
                if (emList == null && emTask.isDone) emList = runCatching { emTask.get() }.getOrNull()
                if (txList == null && txTask.isDone) txList = runCatching { txTask.get() }.getOrNull()
                when {
                    emList != null -> {
                        txTask.cancel(true)
                        return completeSectorFetch("em", emList, emConfirmedFailed = false)
                    }
                    txList != null -> {
                        // 先判「东财是否真的失败」再取消：cancel 之后 isDone 恒为 true，
                        // 会把「只是慢于腾讯」误记成失败，导致主源被一路退避降级。
                        val emFailed = sectorEmConfirmedFailed(emTask.isDone, emOk.get())
                        emTask.cancel(true)
                        return completeSectorFetch("tencent", txList, emConfirmedFailed = emFailed)
                    }
                    emTask.isDone && txTask.isDone -> break
                    else -> Thread.sleep(100)
                }
            }
            return failSectorFetch(sectorErrorLabel(emKind.get()), sectorErrorLabel(txKind.get()))
        } catch (e: InterruptedException) {
            // 插件卸载/面板销毁：不当作接口故障，不触发冷却
            Thread.currentThread().interrupt()
            return null
        } finally {
            emTask.cancel(true)
            txTask.cancel(true)
            pool.shutdownNow()
        }
    }

    /**
     * 东财板块列表。实测该接口对直连请求随机断连（HTTP 层握手失败，约七成请求被拒，
     * 数字镜像域名同样如此），且大分页（pz>=500）易触发连坐封禁；因此单页固定 100 条。
     * 首屏页拿到 total 后，其余页并发抓取（3 路），每页失败间隔 0.8 秒重试一次。
     * 中途断连时返回已取到的部分——接口按涨跌幅降序返回，已取部分即板块榜头部。
     */
    private fun fetchEastmoneySectorList(
        fsT: Int,
        onFail: ((HttpUtil.ProbeErrorKind) -> Unit)? = null
    ): List<AStockSector>? {
        val pageSize = EM_SECTOR_PAGE_SIZE

        fun fetchPage(page: Int): JSONObject? {
            val url = emSectorListUrl(fsT, page)
            var raw = HttpUtil.get(url, referer = "https://data.eastmoney.com/",
                label = "板块行情", timeoutMs = SECTOR_LIST_TIMEOUT_MS)
            if (raw == null) {
                if (runCatching { Thread.sleep(500) }.isFailure) return null
                raw = HttpUtil.get(url, referer = "https://data.eastmoney.com/",
                    label = "板块行情", timeoutMs = SECTOR_LIST_TIMEOUT_MS, onFail = onFail)
            }
            return try { raw?.let { JSONObject(it).optJSONObject("data") } } catch (_: Exception) { null }
        }

        val first = fetchPage(1) ?: return null
        val firstDiff = first.optJSONArray("diff") ?: return null
        if (firstDiff.length() == 0) return null
        val total = first.optInt("total", 0)
        val pageCount = ((total + pageSize - 1) / pageSize).coerceIn(1, 12)

        val pages = ArrayList<JSONObject>(pageCount)
        pages.add(first)
        if (pageCount > 1) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(3, pageCount - 1))
            try {
                val futures = (2..pageCount).map { p ->
                    p to pool.submit<JSONObject?> { fetchPage(p) }
                }
                for ((_, f) in futures) {
                    runCatching { f.get(25, java.util.concurrent.TimeUnit.SECONDS) }
                        .getOrNull()?.let { pages.add(it) }
                }
            } finally {
                pool.shutdownNow()
            }
        }

        val result = ArrayList<AStockSector>()
        for (data in pages) {
            val diff = data.optJSONArray("diff") ?: continue
            for (i in 0 until diff.length()) {
                val o = diff.optJSONObject(i) ?: continue
                val code = o.optString("f12", "")
                val name = o.optString("f14", "")
                if (code.isEmpty() || name.isEmpty()) continue
                result.add(AStockSector(
                    code = code, name = name,
                    price = o.optDouble("f2", Double.NaN),
                    changePct = o.optDouble("f3", Double.NaN),
                    turnoverRate = o.optDouble("f8", Double.NaN),
                    mainInflow = o.optDouble("f62", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    upCount = o.optInt("f104", 0),
                    downCount = o.optInt("f105", 0),
                    leaderName = o.optString("f128", ""),
                    leaderCode = o.optString("f140", ""),
                    leaderMarket = o.optInt("f141", 0),
                    leaderPct = o.optDouble("f136", Double.NaN)
                ))
            }
        }
        return result.takeIf { it.isNotEmpty() }
    }

    /**
     * 腾讯板块排行备源（东财 clist 在部分网络被整段拒答时启用）。
     * 分类：dy 地域 / hy2 细分行业 / gn 概念；单页最多 200 条，offset 翻页。
     * 接口默认按点位排序，这里统一按涨跌幅降序缓存，缺页时保留的也是板块榜头部。
     * 字段：zxj 点位、zdf 涨跌幅、hsl 换手率、zljlr 主力净流入(万元)、
     *       zgb "上涨家数/总家数"、lzg 领涨股。
     */
    private fun fetchTencentSectorList(
        fsT: Int,
        onFail: ((HttpUtil.ProbeErrorKind) -> Unit)? = null
    ): List<AStockSector>? {
        val pageSize = TX_SECTOR_PAGE_SIZE
        val result = ArrayList<AStockSector>()
        var total = Int.MAX_VALUE
        var offset = 0
        var failed = 0
        while (result.size < total && offset < 2000) {
            val url = txSectorListUrl(fsT, offset) ?: return null
            var raw = HttpUtil.get(url, label = "板块行情(腾讯)", timeoutMs = SECTOR_LIST_TIMEOUT_MS)
            if (raw == null) {
                if (runCatching { Thread.sleep(200) }.isFailure) break
                raw = HttpUtil.get(url, label = "板块行情(腾讯)",
                    timeoutMs = SECTOR_LIST_TIMEOUT_MS, onFail = onFail)
            }
            val data = try { raw?.let { JSONObject(it).optJSONObject("data") } } catch (_: Exception) { null }
            val arr = data?.optJSONArray("rank_list")
            if (arr == null) {
                // 单页失败跳过继续取后续页，连续两页失败才放弃
                if (++failed >= 2) break
                offset += pageSize
                continue
            }
            failed = 0
            if (arr.length() == 0) break
            if (total == Int.MAX_VALUE) total = data.optInt("total", 0).takeIf { it > 0 } ?: arr.length()
            for (i in 0 until arr.length()) {
                parseTencentSector(arr.optJSONObject(i) ?: continue)?.let { result.add(it) }
            }
            offset += pageSize
        }
        return result
            .sortedWith(compareByDescending { if (it.changePct.isFinite()) it.changePct else Double.NEGATIVE_INFINITY })
            .takeIf { it.isNotEmpty() }
    }

    /** 腾讯板块行 → AStockSector（字段取值见 fetchTencentSectorList 注释） */
    internal fun parseTencentSector(o: JSONObject): AStockSector? {
        val code = o.optString("code", "")
        val name = o.optString("name", "")
        if (code.isEmpty() || name.isEmpty()) return null
        val leader = o.optJSONObject("lzg")
        val leaderRawCode = leader?.optString("code", "") ?: ""
        val (up, down) = o.optString("zgb", "").split("/").let { parts ->
            val upCnt = parts.getOrNull(0)?.toIntOrNull() ?: 0
            val totalCnt = parts.getOrNull(1)?.toIntOrNull() ?: 0
            upCnt to (totalCnt - upCnt).coerceAtLeast(0)
        }
        return AStockSector(
            code = code,
            // 申万二级行业名带 Ⅱ/Ⅲ 后缀，去掉后与东财行业板块的常见叫法一致
            name = name.removeSuffix("Ⅱ").removeSuffix("Ⅲ"),
            price = o.optDouble("zxj", Double.NaN),
            changePct = o.optDouble("zdf", Double.NaN),
            turnoverRate = o.optDouble("hsl", Double.NaN),
            mainInflow = (o.optDouble("zljlr", 0.0) * 10_000).takeIf { it.isFinite() } ?: 0.0,
            upCount = up,
            downCount = down,
            leaderName = leader?.optString("name", "") ?: "",
            leaderCode = leaderRawCode.removePrefix("sh").removePrefix("sz").removePrefix("bj"),
            leaderMarket = if (leaderRawCode.startsWith("sh")) 1 else 0,
            leaderPct = leader?.optDouble("zdf", Double.NaN) ?: Double.NaN,
            source = SectorSource.TX
        )
    }

    // ── 板块成分股（点上涨/下跌家数看明细） ──

    /** 板块成分股一行 */
    data class SectorMember(
        val code: String,          // 6 位代码
        val symbol: String,        // sh/sz/bj 前缀
        val name: String,
        val price: Double,
        val changePct: Double,     // %
        val turnoverRate: Double,  // %
        val mainInflow: Double,    // 元
        val floatCap: Double,      // 元
        val limitUp: Boolean,
        val limitDown: Boolean
    )

    data class SectorMembers(
        val members: List<SectorMember>,
        val limitUpCount: Int,
        val limitDownCount: Int
    )

    private val sectorMemberCaches =
        java.util.concurrent.ConcurrentHashMap<String, StaleCache<SectorMembers>>()

    /** 点击时按需取数，短缓存避免上下家数来回点重复请求 */
    fun getSectorMembers(sec: AStockSector, force: Boolean = false): SectorMembers? =
        sectorMemberCaches.computeIfAbsent(sec.code) { StaleCache(60_000L, 10 * 60_000L) }
            .getOrFetch(force) { fetchSectorMembers(sec) }


    private fun fetchSectorMembers(sec: AStockSector): SectorMembers? = when (sec.source) {
        SectorSource.TX -> fetchTencentSectorMembers(sec)
        SectorSource.EM -> fetchEastmoneySectorMembers(sec)
    }

    /**
     * 腾讯板块成分股：与 mstats 板块详情页同源，plate_code 去掉 pt 前缀，
     * sign = md5(参数串 + 页面内固定 key)。quote_statis 提供板块涨停/跌停家数。
     */
    private fun fetchTencentSectorMembers(sec: AStockSector): SectorMembers? {
        if (!sec.code.startsWith("pt")) return null
        val time = System.currentTimeMillis()
        val params = "exchange=12&plate_code=${sec.code.removePrefix("pt")}&sort_type=1" +
            "&source=zxg&stocks_type=3&time=$time&user_type=4"
        val sign = md5Hex("$params&key=7ad247390dafce0cf9911de0f2083eba")
        val raw = HttpUtil.get(
            "https://bisheng.tenpay.com/fcgi-bin/xg_plate_stocks.fcgi?$params&sign=$sign",
            referer = "https://stockapp.finance.qq.com/", label = "板块成分股(腾讯)"
        ) ?: return null
        return parseTencentSectorMembers(raw)
    }

    internal fun parseTencentSectorMembers(raw: String): SectorMembers? = try {
        val root = JSONObject(raw)
        val arr = root.optJSONObject("stocks")?.optJSONArray("stocks_list")
        if (root.optString("retcode", "0") != "0" || arr == null) {
            null
        } else {
            val members = (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { parseTencentSectorMember(it) }
            }
            val stat = root.optJSONObject("quote_statis")
            val statUp = stat?.optInt("limit_up", -1) ?: -1
            val statDown = stat?.optInt("limit_down", -1) ?: -1
            SectorMembers(
                members = members,
                limitUpCount = if (statUp >= 0) statUp else members.count { it.limitUp },
                limitDownCount = if (statDown >= 0) statDown else members.count { it.limitDown }
            )
        }
    } catch (_: Exception) {
        null
    }

    private fun parseTencentSectorMember(o: JSONObject): SectorMember? {
        val full = o.optString("stock_code", "")   // 600000.SH
        val name = o.optString("stock_name", "")
        val code = full.substringBefore('.')
        if (code.length != 6 || name.isEmpty()) return null
        val symbol = when (full.substringAfter('.', "")) {
            "SH" -> "sh$code"
            "SZ" -> "sz$code"
            "BJ" -> "bj$code"
            else -> return null
        }
        val price = o.optDouble("price", Double.NaN)
        if (!price.isFinite() || price <= 0) return null
        val prevClose = price - o.optDouble("price_change", 0.0)
        val (limitUpPx, limitDownPx) = cnLimitPrices(symbol, prevClose) ?: (Double.NaN to Double.NaN)
        val floatCapYi = o.optDouble("liutong_cap", Double.NaN)
        return SectorMember(
            code = code,
            symbol = symbol,
            name = name,
            price = price,
            changePct = o.optDouble("change_percent", Double.NaN),
            turnoverRate = o.optDouble("turnover_ratio", Double.NaN),
            mainInflow = o.optDouble("main_net_inflow", 0.0).takeIf { it.isFinite() } ?: 0.0,
            floatCap = if (floatCapYi.isFinite()) floatCapYi * 1e8 else Double.NaN,
            limitUp = limitUpPx.isFinite() && price >= limitUpPx - 1e-6,
            limitDown = limitDownPx.isFinite() && price <= limitDownPx + 1e-6
        )
    }

    /** 东财板块成分股（clist 按板块代码过滤，东财可用时生效） */
    private fun fetchEastmoneySectorMembers(sec: AStockSector): SectorMembers? {
        val url = "https://push2.eastmoney.com/api/qt/clist/get?pn=1&pz=1000&po=1&np=1" +
            "&fltt=2&invt=2&fid=f3&fs=b:${sec.code}&fields=f2,f3,f8,f12,f13,f14,f18,f21,f62"
        val raw = HttpUtil.get(url, referer = "https://data.eastmoney.com/", label = "板块成分股(东财)")
            ?: return null
        return try {
            val diff = JSONObject(raw).getJSONObject("data").getJSONArray("diff")
            val members = (0 until diff.length()).mapNotNull { i ->
                diff.optJSONObject(i)?.let { o ->
                    val code = o.optString("f12", "")
                    val name = o.optString("f14", "")
                    val price = o.optDouble("f2", Double.NaN)
                    if (code.length != 6 || name.isEmpty() || !price.isFinite() || price <= 0) {
                        null
                    } else {
                        val symbol = when {
                            code.startsWith("4") || code.startsWith("8") -> "bj$code"
                            o.optInt("f13", 0) == 1 -> "sh$code"
                            else -> "sz$code"
                        }
                        val prevClose = o.optDouble("f18", Double.NaN)
                        val (lu, ld) = cnLimitPrices(symbol, prevClose) ?: (Double.NaN to Double.NaN)
                        SectorMember(
                            code = code,
                            symbol = symbol,
                            name = name,
                            price = price,
                            changePct = o.optDouble("f3", Double.NaN),
                            turnoverRate = o.optDouble("f8", Double.NaN),
                            mainInflow = o.optDouble("f62", 0.0).takeIf { it.isFinite() } ?: 0.0,
                            floatCap = o.optDouble("f21", Double.NaN),
                            limitUp = lu.isFinite() && price >= lu - 1e-6,
                            limitDown = ld.isFinite() && price <= ld + 1e-6
                        )
                    }
                }
            }
            if (members.isEmpty()) null
            else SectorMembers(members, members.count { it.limitUp }, members.count { it.limitDown })
        } catch (_: Exception) {
            null
        }
    }

    private fun md5Hex(s: String): String =
        java.security.MessageDigest.getInstance("MD5")
            .digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** 主力资金净流入（沪深两市合计），单位元，负数为净流出 */
    private fun fetchMainCapitalFlow(): Double? {
        val raw = HttpUtil.get(
            "https://push2.eastmoney.com/api/qt/ulist.np/get?fltt=2&secids=1.000001,0.399001&fields=f62",
            label = "主力资金净流入"
        ) ?: return null
        return try {
            val arr = JSONObject(raw).getJSONObject("data").getJSONArray("diff")
            var sum = 0.0
            for (i in 0 until arr.length()) sum += arr.getJSONObject(i).optDouble("f62", 0.0)
            sum
        } catch (_: Exception) { null }
    }

    /** 四大股指期货品种 */
    private val INDEX_FUTURES_VARIETIES = linkedMapOf(
        "IH" to "上证50", "IF" to "沪深300", "IC" to "中证500", "IM" to "中证1000"
    )

    /** 最近一个已披露龙虎榜数据的交易日（"yyyy-MM-dd"）。当日收盘结算后即为当日，盘中则为上一交易日 */
    private fun fetchLatestFuturesTradeDate(): String? {
        val filter = URLEncoder.encode("(MEMBER_NAME_ABBR=\"本日合计\")(TYPE=\"2\")(TRADE_CODE=\"IF\")", "UTF-8")
        val raw = HttpUtil.get(
            "https://datacenter-web.eastmoney.com/api/data/v1/get?reportName=RPT_FUTU_DAILYPOSITION" +
                "&columns=TRADE_DATE&filter=$filter&sortColumns=TRADE_DATE&sortTypes=-1&pageNumber=1&pageSize=1&source=WEB&client=WEB",
            label = "股指期货交易日"
        ) ?: return null
        return try {
            JSONObject(raw).getJSONObject("result").getJSONArray("data").getJSONObject(0)
                .optString("TRADE_DATE", "").takeIf { it.length >= 10 }?.substring(0, 10)
        } catch (_: Exception) { null }
    }

    private data class FuturesAgg(
        val long: Double, val short: Double, val dLong: Double, val dShort: Double,
        /** 品种代码 -> [多, 空, Δ多, Δ空] */
        val byVariety: Map<String, DoubleArray>
    )

    /**
     * 按会员名聚合指定交易日的持仓：覆盖四大期指（IH/IF/IC/IM）的全部合约月份（如 IF2607+IF2609+IF2612），
     * 与东财/豆包等平台"品种合计"口径一致，而非仅主力合约。持仓/增减字段为 null 的行按 0 计（交易所仅披露进入
     * 对应榜单前20的数据，未上榜部分本就不可得，各平台同此口径）。
     */
    private fun fetchFuturesAgg(memberName: String, type: String, date: String): FuturesAgg? {
        val filter = URLEncoder.encode("(MEMBER_NAME_ABBR=\"$memberName\")(TYPE=\"$type\")(TRADE_DATE='$date')", "UTF-8")
        val raw = HttpUtil.get(
            "https://datacenter-web.eastmoney.com/api/data/v1/get?reportName=RPT_FUTU_DAILYPOSITION" +
                "&columns=TRADE_CODE,LONG_POSITION,SHORT_POSITION,LP_CHANGE,SP_CHANGE" +
                "&filter=$filter&pageNumber=1&pageSize=200&source=WEB&client=WEB",
            label = "股指期货龙虎榜"
        ) ?: return null
        return try {
            val arr = JSONObject(raw).getJSONObject("result").getJSONArray("data")
            val byVariety = mutableMapOf<String, DoubleArray>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val variety = o.optString("TRADE_CODE", "")
                if (variety !in INDEX_FUTURES_VARIETIES) continue
                val acc = byVariety.getOrPut(variety) { DoubleArray(4) }
                acc[0] += o.optDouble("LONG_POSITION", 0.0).takeIf { it.isFinite() } ?: 0.0
                acc[1] += o.optDouble("SHORT_POSITION", 0.0).takeIf { it.isFinite() } ?: 0.0
                acc[2] += o.optDouble("LP_CHANGE", 0.0).takeIf { it.isFinite() } ?: 0.0
                acc[3] += o.optDouble("SP_CHANGE", 0.0).takeIf { it.isFinite() } ?: 0.0
            }
            if (byVariety.isEmpty()) return null
            FuturesAgg(
                long   = byVariety.values.sumOf { it[0] },
                short  = byVariety.values.sumOf { it[1] },
                dLong  = byVariety.values.sumOf { it[2] },
                dShort = byVariety.values.sumOf { it[3] },
                byVariety = byVariety
            )
        } catch (_: Exception) { null }
    }

    private var futuresPositionCache: IndexFuturesPosition? = null
    private var futuresPositionCacheTime = 0L
    private val FUTURES_POSITION_CACHE_TTL = 10 * 60_000L  // 龙虎榜每日结算后才更新一次，10分钟缓存足够

    /**
     * 股指期货收盘后龙虎榜：中信期货(代客) 及前20名会员合计("本日合计"官方汇总行)的多空持仓，
     * 覆盖四大期指全部合约月份。日期取最近一个已披露的交易日，由 tradeDate 如实反映，不做"待收盘"猜测。
     */
    private fun fetchIndexFuturesPosition(): IndexFuturesPosition? {
        val now = System.currentTimeMillis()
        futuresPositionCache?.let {
            if (now - futuresPositionCacheTime < FUTURES_POSITION_CACHE_TTL) return it
        }

        val date = fetchLatestFuturesTradeDate() ?: return futuresPositionCache
        val citic = fetchFuturesAgg("中信期货(代客)", "0", date) ?: return futuresPositionCache
        val total = fetchFuturesAgg("本日合计", "2", date) ?: return futuresPositionCache

        val result = IndexFuturesPosition(
            tradeDate = date.substring(5),
            citicLong = citic.long, citicShort = citic.short,
            citicLongChange = citic.dLong, citicShortChange = citic.dShort,
            mainForceLong = total.long, mainForceShort = total.short,
            mainForceLongChange = total.dLong, mainForceShortChange = total.dShort,
            citicByVariety = INDEX_FUTURES_VARIETIES.mapNotNull { (code, name) ->
                citic.byVariety[code]?.let { v ->
                    VarietyNetChange(code, name, netAddShort = v[3] - v[2])
                }
            },
            mainForceByVariety = INDEX_FUTURES_VARIETIES.mapNotNull { (code, name) ->
                total.byVariety[code]?.let { v ->
                    VarietyNetChange(code, name, netAddShort = v[3] - v[2])
                }
            }
        )
        futuresPositionCache = result
        futuresPositionCacheTime = now
        return result
    }

    /**
     * 子项缓存：
     * - 缓存在 freshTtlMs 内视为"新鲜"，直接返回，**不发起网络请求**——这是修复大盘概览
     *   持续大量耗流量的关键：之前的写法是 cache.update(fetch())，Kotlin 会先无条件求值 fetch()
     *   再决定是否使用缓存，等于缓存形同虚设，每次面板刷新（20秒一次）都会把全部接口打一遍。
     *   现在改成 getOrFetch { fetch() }，缓存新鲜时函数体根本不会执行，才是真正省流量的写法。
     * - 缓存过期后才真正发请求；请求失败时，若仍在 staleTtlMs 兜底期内则继续沿用旧值，
     *   避免接口偶发失败/限流时界面频繁跳"--"；超过兜底期才返回 null。
     */
    private class StaleCache<T>(private val freshTtlMs: Long, private val staleTtlMs: Long) {
        // value/time 跨线程（池化线程写入、EDT 读取 peek）访问，必须保证可见性
        @Volatile private var value: T? = null
        @Volatile private var time = 0L
        /** 最后一次成功获取到新鲜数据的时间戳（毫秒），0 表示从未成功 */
        val lastSuccessTime: Long get() = time
        /** 读取已缓存值（不论新鲜度），永不发起网络请求 */
        fun peek(): T? = value
        fun getOrFetch(force: Boolean = false, fetch: () -> T?): T? {
            val now = System.currentTimeMillis()
            if (!force && value != null && now - time < freshTtlMs) return value
            val fresh = fetch()
            if (fresh != null) { value = fresh; time = now; return fresh }
            return if (value != null && now - time < staleTtlMs) value else null
        }
    }

    // 大盘概览这类宏观统计没必要跟着20秒的面板刷新节奏逐项重新请求，60秒新鲜度足够；
    // 板块龙虎榜（clist/get）接口本身较脆弱、易被限流，新鲜度放宽到120秒进一步降低请求频率。
    private val BREADTH_FRESH_TTL = 60_000L
    // 收盘后 EastMoney 这些实时接口会直接取不到数据，需要让"沿用上次数据"的窗口盖过整个非交易时段
    // （含周末/节假日），直到下一交易日重新取到新鲜数据为止；这里放宽到 3 天。
    private val BREADTH_STALE_TTL = 3 * 24 * 60 * 60_000L
    private val advDecCache   = StaleCache<Triple<Int, Int, Int>>(BREADTH_FRESH_TTL, BREADTH_STALE_TTL)
    private val limitsCache   = StaleCache<Pair<Int, Int>>(BREADTH_FRESH_TTL, BREADTH_STALE_TTL)
    private val turnoverCache = StaleCache<TurnoverByMarket>(BREADTH_FRESH_TTL, BREADTH_STALE_TTL)
    // 同期成交额是随钟点增长的累计值，取不到就宁可不显示对比，沿用窗口只给 10 分钟
    private val prevTurnoverCache = StaleCache<Pair<Double, String>>(BREADTH_FRESH_TTL, 10 * 60_000L)
    // 上证综指最后一根日K的日期（=新浪行情数据所属交易日）：成交额历史记录与回退的基准日
    private val barDateCache = StaleCache<String>(5 * 60_000L, 12 * 60 * 60_000L)
    private val capTierCache  = StaleCache<Triple<Double, Double, Double>>(BREADTH_FRESH_TTL, BREADTH_STALE_TTL)
    private val flowCache     = StaleCache<Double>(BREADTH_FRESH_TTL, BREADTH_STALE_TTL)
    private val sectorCache   = StaleCache<Pair<List<SectorInfo>, List<SectorInfo>>>(2 * 60_000L, 5 * 60_000L)
    // 涨停生态池（连板/炸板）：盘前拿到即 T-1 定型数据；新鲜 2 分钟仅防面板多次刷新重复请求
    private val limitEcoCache = StaleCache<LimitEcosystem?>(2 * 60_000L, BREADTH_STALE_TTL)
    // 涨跌分布段家数与涨跌停池明细：跟随大盘概览节奏刷新；池明细按"方向|交易日"分别缓存
    private val distributionCache = StaleCache<MarketDistribution?>(BREADTH_FRESH_TTL, BREADTH_STALE_TTL)
    private val limitPoolCaches =
        java.util.concurrent.ConcurrentHashMap<String, StaleCache<LimitPool?>>()

    data class BreadthDataTimes(
        val advDec: Long,      // 涨跌家数
        val limits: Long,      // 涨跌停
        val turnover: Long,    // 成交额
        val capTier: Long,     // 大/中/小盘
        val flow: Long,        // 主力资金
        val sector: Long,      // 板块涨跌
        val futures: Long      // 股指期货
    )

    /** 返回各子项数据的最后成功获取时间（0 = 从未成功） */
    fun getBreadthDataTimes() = BreadthDataTimes(
        advDec   = advDecCache.lastSuccessTime,
        limits   = limitsCache.lastSuccessTime,
        turnover = turnoverCache.lastSuccessTime,
        capTier  = capTierCache.lastSuccessTime,
        flow     = flowCache.lastSuccessTime,
        sector   = sectorCache.lastSuccessTime,
        futures  = futuresPositionCacheTime
    )

    /**
     * 获取A股大盘概览。各子项独立请求、独立容错、独立缓存——任意一项失败只影响该项，
     * 缓存新鲜时不发请求，过期后请求失败则沿用最近一次成功值，超时仍失败才显示"--"。
     */
    fun getMarketBreadth(): MarketBreadthData {
        val breadth = advDecCache.getOrFetch { fetchAdvanceDecline() }
        val limits  = limitsCache.getOrFetch { fetchLimitCounts() }
        val turnover = turnoverCache.getOrFetch {
            fetchTurnoverByMarket()?.also { t -> t.total?.let { recordDailyTurnover(it) } }
        }
        val prevTurn = prevTurnoverCache.getOrFetch {
            fetchPrevDaySameTimeTurnover()?.also { (amt, day) -> seedPrevTurnoverHistory(day, amt) }
        } ?: prevTurnoverFromHistory()
        val capTier = capTierCache.getOrFetch { fetchCapTierPct() }
        val sectors = sectorCache.getOrFetch { fetchSectorLeaders() }
        val flow    = flowCache.getOrFetch { fetchMainCapitalFlow() }
        val futuresPosition = fetchIndexFuturesPosition()   // 自带10分钟缓存

        // 内存缓存（StaleCache）在IDE/插件重启后会清空；若重启恰好发生在收盘后，实时接口本身也取不到数据，
        // 会导致完全没有"上一次成功值"可用而直接显示"--"。这里用持久化到磁盘的快照兜底最后一层。
        val persisted = loadPersistedBreadthSnapshot()
        // 涨跌停家数来自东方财富池（盘前/周末取到的是上一交易日的池），数据日期取行情快照的最近交易日；
        // 本次未取到新鲜涨跌停数据时沿用快照里的日期
        val limitDate = if (limits != null)
            barDateCache.getOrFetch { getAshareLastBarDate() }
        else persisted?.limitDataDate
        val result = MarketBreadthData(
            upCount = breadth?.first ?: persisted?.upCount,
            downCount = breadth?.second ?: persisted?.downCount,
            flatCount = breadth?.third ?: persisted?.flatCount,
            limitUpCount = limits?.first ?: persisted?.limitUpCount,
            limitDownCount = limits?.second ?: persisted?.limitDownCount,
            limitDataDate = limitDate,
            totalTurnover = turnover?.total ?: persisted?.totalTurnover,
            // 分市明细只在本次真实取到时给出：总量回退到持久化快照时，分市数据同样陈旧，
            // 展示会与总量对不上账
            shTurnover = turnover?.sh,
            szTurnover = turnover?.sz,
            bjTurnover = turnover?.bj,
            prevTurnoverSameTime = prevTurn?.first,   // 不随快照持久化：累计口径与钟点相关，旧值只会误导
            prevTurnoverDate = prevTurn?.second,
            largeCapPct = capTier?.first ?: persisted?.largeCapPct,
            midCapPct = capTier?.second ?: persisted?.midCapPct,
            smallCapPct = capTier?.third ?: persisted?.smallCapPct,
            topSectors = sectors?.first?.map { SectorPct(it.name, it.pct) } ?: persisted?.topSectors ?: emptyList(),
            bottomSectors = sectors?.second?.map { SectorPct(it.name, it.pct) } ?: persisted?.bottomSectors ?: emptyList(),
            mainNetInflow = flow ?: persisted?.mainNetInflow,
            futuresPosition = futuresPosition
        )
        persistBreadthSnapshot(result)
        return result
    }

    private fun persistBreadthSnapshot(data: MarketBreadthData) {
        try {
            val json = JSONObject().apply {
                put("up", data.upCount ?: JSONObject.NULL)
                put("down", data.downCount ?: JSONObject.NULL)
                put("flat", data.flatCount ?: JSONObject.NULL)
                put("limitUp", data.limitUpCount ?: JSONObject.NULL)
                put("limitDown", data.limitDownCount ?: JSONObject.NULL)
                put("limitDate", data.limitDataDate ?: JSONObject.NULL)
                put("turnover", data.totalTurnover ?: JSONObject.NULL)
                put("large", data.largeCapPct ?: JSONObject.NULL)
                put("mid", data.midCapPct ?: JSONObject.NULL)
                put("small", data.smallCapPct ?: JSONObject.NULL)
                put("flow", data.mainNetInflow ?: JSONObject.NULL)
                put("topSectors", JSONArray().apply {
                    data.topSectors.forEach { put(JSONObject().apply { put("name", it.name); put("pct", it.pct) }) }
                })
                put("bottomSectors", JSONArray().apply {
                    data.bottomSectors.forEach { put(JSONObject().apply { put("name", it.name); put("pct", it.pct) }) }
                })
            }
            val state = StockliteState.getInstance()
            state.breadthSnapshotJson = json.toString()
            state.breadthSnapshotTime = System.currentTimeMillis()
            // 行情快照刷新频繁（秒级），仅置脏交由后台合并落盘；下次刷新会自愈偶发覆盖
            StockliteDataStore.getInstance().markDirty()
        } catch (_: Exception) { /* 持久化失败不影响本次展示 */ }
    }

    private fun loadPersistedBreadthSnapshot(): MarketBreadthData? {
        return try {
            val state = StockliteState.getInstance()
            if (state.breadthSnapshotJson.isBlank()) return null
            if (System.currentTimeMillis() - state.breadthSnapshotTime > BREADTH_STALE_TTL) return null
            val o = JSONObject(state.breadthSnapshotJson)
            fun optInt(k: String) = if (o.isNull(k)) null else o.optInt(k)
            fun optDbl(k: String) = if (o.isNull(k)) null else o.optDouble(k)
            fun optStr(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotBlank() }
            fun sectors(k: String): List<SectorPct> {
                val arr = o.optJSONArray(k) ?: return emptyList()
                return (0 until arr.length()).map { i ->
                    val s = arr.getJSONObject(i)
                    SectorPct(s.getString("name"), s.getDouble("pct"))
                }
            }
            MarketBreadthData(
                upCount = optInt("up"), downCount = optInt("down"), flatCount = optInt("flat"),
                limitUpCount = optInt("limitUp"), limitDownCount = optInt("limitDown"),
                limitDataDate = optStr("limitDate"),
                totalTurnover = optDbl("turnover"),
                largeCapPct = optDbl("large"), midCapPct = optDbl("mid"), smallCapPct = optDbl("small"),
                topSectors = sectors("topSectors"), bottomSectors = sectors("bottomSectors"),
                mainNetInflow = optDbl("flow")
            )
        } catch (_: Exception) { null }
    }

    // ══════════════════════════════════════════════════════════════
    // 预测机制数据源（涨停生态 / 指数bar日期 / USDCNH / 指数快照）
    // ══════════════════════════════════════════════════════════════

    /**
     * 涨停生态明细（涨停/跌停/炸板家数与连板梯队）。
     * 池接口实测历史 date 参数不可靠（恒返回最近一日），语义直接定义为
     * "最近一个有涨停数据的交易日"：盘前当日池未生成自动落到 T-1，周末/节假日 tc=0 继续前移。
     */
    fun getLimitEcosystem(): LimitEcosystem? = limitEcoCache.getOrFetch { fetchLimitEcosystem() }

    private fun fetchLimitEcosystem(): LimitEcosystem? {
        val shZone  = ZoneId.of("Asia/Shanghai")
        val dateFmt = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd")
        // 返回 (tc 总数, pool 明细数组)；接口偶发断连返回 null 由上层按 0 处理
        fun fetchData(url: String, label: String): Pair<Int, JSONArray?> {
            val raw = HttpUtil.get(url, label = label) ?: return 0 to null
            return try {
                val data = JSONObject(raw).optJSONObject("data") ?: return 0 to null
                data.optInt("tc") to data.optJSONArray("pool")
            } catch (_: Exception) { 0 to null }
        }
        for (daysBack in 0..4) {
            val date = ZonedDateTime.now(shZone).toLocalDate().minusDays(daysBack.toLong()).format(dateFmt)
            val (ztTc, ztPool) = fetchData(
                "https://push2ex.eastmoney.com/getTopicZTPool?ut=7eea3edcaed734bea9cbfc24409ed989" +
                "&dpt=wz.ztzt&Pageindex=0&pagesize=320&sort=lbc:desc&date=$date", "涨停池")
            // 今日池未生成（盘前/非交易日）则回退更早日期；连板数与涨跌停家数天然同源同池，取不到生态则整体放弃
            if (ztTc <= 0) continue
            val (zbTc, _) = fetchData(
                "https://push2ex.eastmoney.com/getTopicZBPool?ut=7eea3edcaed734bea9cbfc24409ed989" +
                "&dpt=wz.ztzt&Pageindex=0&pagesize=320&sort=fbt:asc&date=$date", "炸板池")
            val (dtTc, _) = fetchData(
                "https://push2ex.eastmoney.com/getTopicDTPool?ut=7eea3edcaed734bea9cbfc24409ed989" +
                "&dpt=wz.ztzt&Pageindex=0&pagesize=320&sort=fund:asc&date=$date", "跌停池")
            var maxLbc = 0
            ztPool?.let { pool ->
                for (i in 0 until pool.length())
                    maxLbc = maxOf(maxLbc, pool.optJSONObject(i)?.optInt("lbc") ?: 0)
            }
            // 日期标签直接用回溯命中的池自身日期：bar 日期盘中恒为今天，池尚未生成时（实测早盘 10 点前
            // 当日池 tc=0）会把 T-1 池的数据标成今天，造成归属日错位；池日期才是数据的真实归属
            val label = "${date.take(4)}-${date.substring(4, 6)}-${date.substring(6, 8)}"
            return LimitEcosystem(date = label, ztCount = ztTc, dtCount = dtTc, zbCount = zbTc, maxLianban = maxLbc)
        }
        return null
    }

    /** 新浪上证指数的数据日期（f[30]，形如 "2026-10-16"），即行情快照实际归属的交易日 */
    fun getAshareLastBarDate(): String? {
        val raw = HttpUtil.getGbk("https://hq.sinajs.cn/list=sh000001",
            "https://finance.sina.com.cn", label = "指数数据日期") ?: return null
        val f = Regex(""""([^"]*)"""").find(raw)?.groupValues?.get(1)?.split(",") ?: return null
        return f.getOrNull(30)?.takeIf { it.matches(Regex("""\d{4}-\d{2}-\d{2}""")) }
    }

    /**
     * 离岸人民币（USDCNH）当日涨跌%：正=人民币贬值（利空）、负=升值（利好）。
     * 新浪 fx_ 接口 f[10] 直接给涨跌%，缺失时用 f[1] 现价与 f[3] 昨收自算。
     */
    fun getUsdcnhPct(): Double? {
        val raw = HttpUtil.getGbk("https://hq.sinajs.cn/list=fx_susdcnh",
            "https://finance.sina.com.cn", label = "USDCNH") ?: return null
        val f = Regex(""""([^"]*)"""").find(raw)?.groupValues?.get(1)?.split(",") ?: return null
        f.getOrNull(10)?.toDoubleOrNull()?.let { return it }
        val price = f.getOrNull(1)?.toDoubleOrNull() ?: return null
        val prev  = f.getOrNull(3)?.toDoubleOrNull() ?: return null
        return if (prev > 0) (price - prev) / prev * 100 else null
    }

    /**
     * 腾讯指数快照 Triple(现价, 昨收, 今开)。盘前研判结算用：
     * 开盘跳空 =(今开−昨收)/昨收，全天 =(现价−昨收)/昨收。
     * 盘前今开为 0（尚未开盘），调用方据此保持未结算——符合预期，不会拿旧数据凑数。
     */
    fun getTencentIndexSnapshot(symbol: String): Triple<Double, Double, Double>? {
        val raw = HttpUtil.getGbk("https://qt.gtimg.cn/q=$symbol", label = "指数快照") ?: return null
        val f = Regex(""""([^"]*)"""").find(raw)?.groupValues?.get(1)?.split("~") ?: return null
        val price = f.getOrNull(3)?.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
        val prev  = f.getOrNull(4)?.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
        val open  = f.getOrNull(5)?.toDoubleOrNull() ?: 0.0
        return Triple(price, prev, open)
    }

    // ══════════════════════════════════════════════════════════════
    // 股票搜索（移植自 registerStockSearchHandler，扩展支持港股/美股）
    // ══════════════════════════════════════════════════════════════

    // ══════════════════════════════════════════════════════════════
    // 美股板块 ETF 行情
    // ══════════════════════════════════════════════════════════════

    /** 板块 ETF 定义：symbol → 中文名 */
    val US_SECTOR_ETFS = listOf(
        // ── 科技/AI ──
        "XLK"  to "科技",
        "AIQ"  to "AI算力",       // Global X Artificial Intelligence & Technology
        "BOTZ" to "AI/机器人",    // Global X Robotics & Artificial Intelligence
        "ROBO" to "机器人",       // ROBO Global Robotics and Automation Index
        "SOXX" to "半导体",       // iShares Semiconductor
        "SKYY" to "云计算",       // First Trust Cloud Computing
        "DTCR" to "数据中心",     // Global X Data Center & Digital Infrastructure
        "HACK" to "网络安全",     // ETFMG Prime Cyber Security
        // ── 工业/航天/国防 ──
        "XLI"  to "工业",
        "ITA"  to "军工",         // iShares U.S. Aerospace & Defense
        "UFO"  to "商业航天/卫星",// Procure Space ETF
        "DRIV" to "自动驾驶",     // Global X Autonomous & Electric Vehicles
        // ── 能源/新能源 ──
        "XLE"  to "能源",
        "XOP"  to "油气",         // SPDR Oil & Gas Exploration & Production
        "USO"  to "石油",         // United States Oil Fund
        "UNG"  to "天然气",       // United States Natural Gas Fund
        "ICLN" to "新能源",       // iShares Global Clean Energy
        "TAN"  to "光伏",         // Invesco Solar
        "NLR"  to "核电",         // VanEck Uranium+Nuclear Energy
        "GRID" to "电网",         // First Trust NASDAQ Smart Grid Infrastructure
        // ── 金属/材料 ──
        "XLB"  to "材料",
        "GLD"  to "黄金",
        "COPX" to "铜/有色",      // Global X Copper Miners
        "LIT"  to "锂电池",       // Global X Lithium & Battery Tech
        // ── 医疗/生物 ──
        "XLV"  to "医疗",
        "XBI"  to "生物科技",
        // ── 金融/消费 ──
        "XLF"  to "金融",
        "KBE"  to "银行",
        "XLY"  to "消费(可选)",
        "XLP"  to "消费(必需)",
        // ── 其他 ──
        "XLU"  to "公用事业",
        "XLRE" to "房地产",
        "XLC"  to "通信"
    )

    enum class UsSession { PRE, REGULAR, POST, CLOSED }

    /** 根据美东时间判断当前美股交易时段（忽略节假日，仅按时间区间） */
    fun currentUsSession(): UsSession {
        val ny  = ZonedDateTime.now(ZoneId.of("America/New_York"))
        val dow = ny.dayOfWeek.value          // 1=Mon..7=Sun
        if (dow == 6 || dow == 7) return UsSession.CLOSED
        val t = ny.hour * 60 + ny.minute
        return when {
            t in  4 * 60 until  9 * 60 + 30 -> UsSession.PRE
            t in  9 * 60 + 30 until 16 * 60  -> UsSession.REGULAR
            t in 16 * 60 until 20 * 60        -> UsSession.POST
            else                              -> UsSession.CLOSED
        }
    }

    /**
     * 美股板块 ETF 行情：主源新浪 gb_ 批量（单次请求，国内直连），
     * 缺漏的标的再逐个走 Yahoo v8 chart 兜底。
     */
    fun getUsSectorQuotes(): Map<String, SectorQuote> {
        val session = currentUsSession()
        val result  = getUsSectorQuotesViaSina(session).toMutableMap()
        for ((symbol, nameCn) in US_SECTOR_ETFS) {
            if (symbol in result) continue
            try { getUsSectorQuoteViaYahoo(symbol, nameCn, session)?.let { result[symbol] = it } } catch (_: Exception) {}
        }
        return result
    }

    private val NY_ZONE = ZoneId.of("America/New_York")

    /** 今天的纽约时区日期（yyyy-MM-dd） */
    private fun etToday(): String = ZonedDateTime.now(NY_ZONE).toLocalDate().toString()

    /**
     * 新浪美股时段戳（形如 "Oct 16 05:13AM EDT"，EDT/EST 随夏令时切换）→ 纽约时区日期。
     * 解析失败返回 null；跨年场景（1 月初解析到 12 月戳）自动回退年份。
     */
    private fun parseSinaUsStamp(stamp: String): String? {
        val m = Regex("""([A-Z][a-z]{2}) (\d{1,2}) (\d{1,2}):(\d{2})(AM|PM)\s*(?:EDT|EST)""").find(stamp) ?: return null
        val month = listOf("Jan","Feb","Mar","Apr","May","Jun","Jul","Aug","Sep","Oct","Nov","Dec")
            .indexOf(m.groupValues[1]).let { if (it < 0) return null else it + 1 }
        val day  = m.groupValues[2].toIntOrNull()?.takeIf { it in 1..31 } ?: return null
        val min  = m.groupValues[4].toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        val hour = m.groupValues[3].toIntOrNull()?.let { h ->
            when {
                m.groupValues[5] == "AM" && h == 12 -> 0
                m.groupValues[5] == "PM" && h != 12 -> h + 12
                else -> h
            }
        } ?: return null
        if (hour !in 0..23) return null
        val nowNy = ZonedDateTime.now(NY_ZONE)
        var date  = java.time.LocalDate.of(nowNy.year, month, day)
        if (date.isAfter(nowNy.toLocalDate().plusDays(2))) date = date.minusYears(1)
        return date.toString()
    }

    /**
     * 新浪 gb_ 批量解析。字段（0 基）：1=最近正式价（盘中实时/盘外为最近收盘），
     * 21=盘前/盘后最新价，24=延伸时段戳，25=最近正式盘戳，26=最近正式价的昨收。
     * 延伸涨跌幅基线用 f[1]（盘前=昨收、盘后=今收），时间戳非当天的陈旧延伸数据直接丢弃。
     */
    private fun getUsSectorQuotesViaSina(session: UsSession): Map<String, SectorQuote> {
        val result = mutableMapOf<String, SectorQuote>()
        val codes = US_SECTOR_ETFS.map { "gb_" + it.first.lowercase() }
        for (chunk in codes.chunked(30)) {
            val raw = HttpUtil.getGbk("http://hq.sinajs.cn/list=${chunk.joinToString(",")}",
                "http://finance.sina.com.cn", label = "美股板块ETF") ?: continue
            for (m in Regex("""var hq_str_gb_([^=]+)="([^"]*)"""").findAll(raw)) {
                val symbol = m.groupValues[1].uppercase()
                val f      = m.groupValues[2].split(",")
                if (f.size < 27) continue
                val price = f[1].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                val prev  = f[26].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                val nameCn = US_SECTOR_ETFS.firstOrNull { it.first == symbol }?.second ?: symbol
                val lastRegularDate = parseSinaUsStamp(f[25])
                val extDate  = if (f.size > 24) parseSinaUsStamp(f[24]) else null
                val extPrice = f.getOrElse(21) { "" }.toDoubleOrNull()?.takeIf { it > 0 }
                val extPct = if ((session == UsSession.PRE || session == UsSession.POST) &&
                    extPrice != null && extDate == etToday())
                    (extPrice - price) / price * 100 else null
                result[symbol] = SectorQuote(
                    symbol, nameCn, (price - prev) / prev * 100,
                    if (session == UsSession.PRE)  extPct else null,
                    if (session == UsSession.POST) extPct else null,
                    lastRegularDate, extDate
                )
            }
        }
        return result
    }

    /**
     * Yahoo v8 chart 兜底。延伸涨跌幅用 meta.fulldayPrice（含延伸时段最新价）
     * 对比 regularMarketPrice（盘前=昨收、盘后=今收）；休市时无延伸成交，
     * fulldayPrice 与 regularMarketPrice 相同，视为无延伸数据。
     */
    private fun getUsSectorQuoteViaYahoo(symbol: String, nameCn: String, session: UsSession): SectorQuote? {
        val enc = URLEncoder.encode(symbol, "UTF-8")
        val raw = HttpUtil.get(
            "https://query1.finance.yahoo.com/v8/finance/chart/$enc?interval=1m&range=1d&includePrePost=true",
            label = "美股板块ETF(Yahoo兜底)"
        ) ?: return null
        val result0 = JSONObject(raw).optJSONObject("chart")
            ?.optJSONArray("result")?.optJSONObject(0) ?: return null
        val meta = result0.optJSONObject("meta") ?: return null

        val prevClose = meta.optDouble("chartPreviousClose", Double.NaN).let {
            if (it.isFinite() && it > 0) it
            else meta.optDouble("regularMarketPreviousClose", Double.NaN).let { c ->
                if (c.isFinite() && c > 0) c else meta.optDouble("previousClose", Double.NaN)
            }
        }.takeIf { it.isFinite() && it > 0 } ?: return null

        val regularPrice = meta.optDouble("regularMarketPrice", Double.NaN)
            .takeIf { it.isFinite() && it > 0 } ?: prevClose
        val regularPct   = (regularPrice - prevClose) / prevClose * 100

        val extPct = if (session == UsSession.PRE || session == UsSession.POST) {
            val fd = meta.optDouble("fulldayPrice", Double.NaN)
            if (fd.isFinite() && fd > 0 && fd != regularPrice) (fd - regularPrice) / regularPrice * 100 else null
        } else null

        val lastRegularDate = meta.optLong("regularMarketTime", 0).takeIf { it > 0 }
            ?.let { Instant.ofEpochSecond(it).atZone(NY_ZONE).toLocalDate().toString() }

        return SectorQuote(symbol, nameCn, regularPct,
            if (session == UsSession.PRE)  extPct else null,
            if (session == UsSession.POST) extPct else null,
            lastRegularDate, null)
    }

    // ══════════════════════════════════════════════════════════════
    // 财报日期（预约披露时间）
    // ══════════════════════════════════════════════════════════════

    /**
     * 获取 A 股股票的最近财报公告日期。
     * 返回：最近一次历史公告日（格式 "yyyy-MM-dd"），以及下次预约公告日（可能为 null）。
     * 数据来自东方财富 RPT_LICO_FN_CPD，包含历史和预约披露时间。
     * @param pureCode 纯6位代码，如 "600519"（不含 sh/sz 前缀）
     */
    fun getEarningsDate(pureCode: String): Pair<String?, String?> {
        return try {
            val enc = java.net.URLEncoder.encode("(SECURITY_CODE=\"$pureCode\")", "UTF-8")
            val url = "https://datacenter-web.eastmoney.com/api/data/v1/get" +
                "?reportName=RPT_LICO_FN_CPD&columns=SECURITY_CODE,NOTICE_DATE" +
                "&filter=$enc&sortColumns=NOTICE_DATE&sortTypes=-1&pageNumber=1&pageSize=10&source=WEB"
            val raw = HttpUtil.get(url) ?: return null to null
            val items = JSONObject(raw).optJSONObject("result")?.optJSONArray("data")
                ?: return null to null
            val today = java.time.LocalDate.now(ZoneId.of("Asia/Shanghai")).toString()
            var lastDate: String? = null
            var nextDate: String? = null
            for (i in 0 until items.length()) {
                val date = items.getJSONObject(i).optString("NOTICE_DATE", "").take(10)
                if (date.isEmpty()) continue
                if (date >= today && (nextDate == null || date < nextDate)) nextDate = date
                if (date < today  && (lastDate == null || date > lastDate)) lastDate = date
            }
            lastDate to nextDate
        } catch (_: Exception) { null to null }
    }

    /**
     * 批量获取多只 A 股的财报日期，返回 code -> Pair<last, next>。
     * 每只股票单独请求（接口不支持 AND 条件批量过滤）。
     */
    fun getEarningsDates(pureCodes: List<String>): Map<String, Pair<String?, String?>> {
        return pureCodes.associateWith { code -> getEarningsDate(code) }
    }

    // ══════════════════════════════════════════════════════════════
    // 新股日历（东方财富 RPTA_APP_IPOAPPLY，与期货持仓/财报同一 datacenter 通道）
    // 一次返回两类行：申购日历（未上市、申购日在近7天及未来）与新股/次新股表现（上市90天内）
    // ══════════════════════════════════════════════════════════════

    /** 新股信息行（新股面板上方申购表与下方表现表共用） */
    data class IpoInfo(
        val pureCode: String,          // 纯6位代码
        val sinaSymbol: String,        // sh/sz/bj 前缀，可直接走 getStockQuotes / 走势图
        val name: String,
        val applyCode: String,         // 申购代码（多数与代码相同，科创板等可能不同）
        val applyDate: String,         // 申购日 yyyy-MM-dd，空串=未公告
        val listingDate: String?,      // 上市日，null=尚未公告
        val issuePrice: Double?,
        val issuePe: Double?,          // 发行市盈率（已公布用实际，未公布用预测）
        val industryPe: Double?,
        val maxApplyQty: Int?,         // 顶格申购上限（股）
        val raiseFunds: Double?,       // 募资额（亿元）
        val firstDayChangePct: Double?,// 上市首日收盘涨幅 %
        val listed: Boolean,
        val isBeijing: Boolean
    )

    private val ipoListCache = StaleCache<List<IpoInfo>>(10 * 60_000L, 2 * 60 * 60_000L)

    private fun optJsonDouble(o: JSONObject, key: String): Double? {
        if (o.isNull(key)) return null
        val v = o.optDouble(key, Double.NaN)
        return if (v.isNaN()) null else v
    }

    /** SECUCODE 后缀（688287.SH）→ 新浪 symbol；无后缀时按代码首位推断 */
    private fun ipoSinaSymbol(secuCode: String, pure: String): String {
        when (secuCode.substringAfterLast('.', "").uppercase()) {
            "SH" -> return "sh$pure"
            "SZ" -> return "sz$pure"
            "BJ" -> return "bj$pure"
        }
        return when {
            pure.startsWith("6") || pure.startsWith("5") -> "sh$pure"
            pure.startsWith("43") || pure.startsWith("83") ||
                pure.startsWith("87") || pure.startsWith("88") ||
                pure.startsWith("92") -> "bj$pure"
            else -> "sz$pure"
        }
    }

    /** 新股日历；返回 null 表示接口不可用（stale 缓存也过期/无数据），调用方保留旧数据并提示 */
    fun getIpoList(): List<IpoInfo>? = ipoListCache.getOrFetch { fetchIpoList() }

    private fun fetchIpoList(): List<IpoInfo>? {
        return try {
            val enc = URLEncoder.encode("(IS_VALID=\"1\")", "UTF-8")
            val url = "https://datacenter-web.eastmoney.com/api/data/v1/get" +
                "?reportName=RPTA_APP_IPOAPPLY&columns=" +
                "SECUCODE,SECURITY_CODE,SECURITY_NAME_ABBR,APPLY_CODE,APPLY_DATE,LISTING_DATE," +
                "ISSUE_PRICE,PREDICT_ISSUE_PRICE,AFTER_ISSUE_PE,PREDICT_ISSUE_PE,PREDICT_PE," +
                "INDUSTRY_PE,ONLINE_APPLY_UPPER,DEC_SUMFINA,PREDICT_RAISE_FUNDS,LD_CLOSE_CHANGE,IS_BEIJING" +
                "&filter=$enc&sortColumns=APPLY_DATE&sortTypes=-1&pageNumber=1&pageSize=100&source=WEB&client=WEB"
            val raw = HttpUtil.get(url) ?: return null
            val items = JSONObject(raw).optJSONObject("result")?.optJSONArray("data") ?: return null
            val today = java.time.LocalDate.now(ZoneId.of("Asia/Shanghai"))
            val recentFrom = today.minusDays(90).toString()   // 次新股窗口
            val applyFrom  = today.minusDays(7).toString()    // 申购日历回看窗口
            val list = ArrayList<IpoInfo>()
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val pure = o.optString("SECURITY_CODE", "")
                if (pure.length != 6) continue
                val applyDate = o.optString("APPLY_DATE", "").take(10)
                val listing = o.optString("LISTING_DATE", "").take(10).ifEmpty { null }
                val keep = (listing != null && listing >= recentFrom) ||
                           (listing == null && applyDate.isNotEmpty() && applyDate >= applyFrom)
                if (!keep) continue
                val predictPrice = optJsonDouble(o, "PREDICT_ISSUE_PRICE")?.takeIf { it > 0 }
                list.add(IpoInfo(
                    pureCode = pure,
                    sinaSymbol = ipoSinaSymbol(o.optString("SECUCODE", ""), pure),
                    name = o.optString("SECURITY_NAME_ABBR", pure),
                    applyCode = o.optString("APPLY_CODE", pure).ifEmpty { pure },
                    applyDate = applyDate,
                    listingDate = listing,
                    issuePrice = optJsonDouble(o, "ISSUE_PRICE") ?: predictPrice,
                    issuePe = optJsonDouble(o, "AFTER_ISSUE_PE")
                        ?: optJsonDouble(o, "PREDICT_ISSUE_PE")?.takeIf { it > 0 }
                        ?: optJsonDouble(o, "PREDICT_PE")?.takeIf { it > 0 },
                    industryPe = optJsonDouble(o, "INDUSTRY_PE"),
                    maxApplyQty = optJsonDouble(o, "ONLINE_APPLY_UPPER")?.toInt()?.takeIf { it > 0 },
                    raiseFunds = optJsonDouble(o, "DEC_SUMFINA")?.takeIf { it > 0 }
                        ?: optJsonDouble(o, "PREDICT_RAISE_FUNDS")?.takeIf { it > 0 },
                    firstDayChangePct = optJsonDouble(o, "LD_CLOSE_CHANGE"),
                    listed = listing != null,
                    isBeijing = o.optInt("IS_BEIJING", 0) == 1
                ))
            }
            list.sortedBy { it.applyDate }
        } catch (_: Exception) { null }
    }

    /** 判断搜索结果中的名称是否"看起来有问题"（代码/乱码/空），需要用行情接口纠正 */
    private fun isNameBad(name: String, symbol: String): Boolean {
        val n = name.trim()
        if (n.isEmpty() || n == symbol) return true
        // 纯代码格式：sh/sz/bj/hk + 数字
        if (n.matches(Regex("^(sh|sz|bj|hk)\\d{5,6}$"))) return true
        // 纯数字代码
        if (n.matches(Regex("^\\d{5,6}$"))) return true
        // 包含乱码字符（U+FFFD 替换符、控制字符、或全是问号/特殊符号）
        if (n.any { it == '\uFFFD' || it.code < 0x20 }) return true
        // 去除中英文字母后剩余字符极少（大部分是乱码符号）
        val cjk = n.filter { it.code in 0x4E00..0x9FFF || it.code in 0x3040..0x30FF }
        val latin = n.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
        val meaningful = cjk.length + latin.length
        if (meaningful < n.length / 2 && n.length > 2) return true
        return false
    }

    /** 搜索词是否明确指向同花顺情绪指数（883404）：代码、情绪关键词或英文简称 */
    private fun matchesThsSentiment(keyword: String): Boolean {
        val k = normalizeMatchText(keyword)
        if (k.isEmpty()) return false
        return k.contains("883404") || k.contains("情绪") || k.contains("sentiment") || k == "ths"
    }

    /** 港股窝轮/牛熊证等衍生品名称特征（如「腾讯花旗五乙购A」「腾讯法兴七乙熊B」） */
    private val HK_WARRANT_NAME = Regex("""(?:购|沽|牛|熊)[A-Z]?$""")
    /** 港股名称常见后缀：-W / -SW / -R 等，匹配简称时忽略 */
    private val TRAILING_HK_SUFFIX = Regex("""-(?:w|wr|sw|sr|s|r|u|b)$""")
    private val pinyinInitialCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val RE_DIGITS_5 = Regex("""\d{5}""")
    private val RE_DIGITS_6 = Regex("""\d{6}""")

    /** 港股可搜索标的：只保留主板/创业板普通证券（0xxxx），过滤 1/2 开头窝轮、5/6 开头牛熊证与 8 开头人民币柜台 */
    private fun isHkSearchable(code: String, name: String): Boolean {
        if (!code.matches(RE_DIGITS_5) || !code.startsWith("0")) return false
        return !HK_WARRANT_NAME.containsMatchIn(name.trim())
    }

    /** A 股裸 6 位代码补市场前缀（6/5→sh；43/83/87/88/92→bj；其余→sz） */
    private fun aShareSymbolForCode(code: String): String? {
        if (!code.matches(RE_DIGITS_6)) return null
        return when {
            code.startsWith("6") || code.startsWith("5") -> "sh$code"
            code.startsWith("43") || code.startsWith("83") ||
                code.startsWith("87") || code.startsWith("88") ||
                code.startsWith("92") -> "bj$code"
            else -> "sz$code"
        }
    }

    /** 匹配用归一化：全角转半角、统一连字符/括号、转小写、去空白与 * */
    private fun normalizeMatchText(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (c in raw) {
            val ch = when {
                c in 'Ａ'..'Ｚ' || c in 'ａ'..'ｚ' || c in '０'..'９' -> (c.code - 0xFEE0).toChar()
                c == '－' || c == '—' || c == '–' || c == '‐' || c == '‑' -> '-'
                c == '（' -> '('
                c == '）' -> ')'
                else -> c
            }
            if (ch.isWhitespace() || ch == '\u3000' || ch == '*') continue
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    private fun baseMatchText(normalized: String): String = normalized.replace(TRAILING_HK_SUFFIX, "")

    /** 拼音首字母（中韩半导体ETF → ZHBDTETF），供简写搜索/导入匹配 */
    private fun pinyinInitials(rawName: String): String {
        return pinyinInitialCache.getOrPut(rawName) {
            val sb = StringBuilder()
            rawName.forEachIndexed { idx, ch ->
                when {
                    Pinyin.isChinese(ch) -> {
                        val py = if (ch == '行' && (rawName.getOrNull(idx - 1) == '银' || rawName.getOrNull(idx + 1) == '业')) {
                            "HANG"
                        } else Pinyin.toPinyin(ch)
                        if (py.isNotEmpty()) sb.append(py[0].uppercaseChar())
                    }
                    ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' -> sb.append(ch.uppercaseChar())
                }
            }
            if (pinyinInitialCache.size > 20_000) pinyinInitialCache.clear()
            sb.toString()
        }
    }

    private fun longestCommonSubstring(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var best = 0
        var prev = IntArray(b.length + 1)
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else 0
                if (cur[j] > best) best = cur[j]
            }
            val tmp = prev; prev = cur; cur = tmp
            java.util.Arrays.fill(cur, 0)
        }
        return best
    }

    /** 美股 ADR/OTC 特征：名称带 (ADR) 或常见 5 位 OTC 代码（末位 F/Y），排序时降权 */
    private fun isUsOtcOrAdr(symbol: String, normalizedName: String): Boolean {
        val s = symbol.lowercase()
        val isUs = !s.startsWith("sh") && !s.startsWith("sz") && !s.startsWith("bj") &&
            !s.startsWith("hk") && !isThsSymbol(symbol)
        if (!isUs) return false
        if (normalizedName.contains("(adr)") || normalizedName.contains("adr")) return true
        return s.length >= 5 && (s.endsWith("f") || s.endsWith("y"))
    }

    /**
     * 搜索/导入相关性评分：代码精确 > 名称精确/前缀/包含 > 长名称公共子串 > 拼音首字母。
     * 返回 0 表示不相关。
     */
    private fun scoreStockMatch(queryRaw: String, symbol: String, name: String): Int {
        val q = normalizeMatchText(queryRaw)
        if (q.isEmpty()) return 0
        val symNorm = normalizeMatchText(symbol)
        val n = normalizeMatchText(name)
        val base = baseMatchText(n)
        var score = 0

        if (symNorm == q) {
            score = 120
        } else if (q.all { it.isDigit() } && q.length in 1..6) {
            val digits = symNorm.removePrefix("hk").removePrefix("sh").removePrefix("sz").removePrefix("bj")
                .removeSuffix(".ths")
            val hkQ = if (q.length <= 5) "hk" + q.padStart(5, '0') else ""
            if ((hkQ.isNotEmpty() && hkQ == symNorm) || digits == q) score = 115
        } else if (q.length >= 2) {
            val digits = symNorm.removePrefix("hk").removePrefix("sh").removePrefix("sz").removePrefix("bj")
                .removeSuffix(".ths")
            if (symNorm.startsWith(q) || digits == q) score = 80
            else if (q.length >= 3 && symNorm.contains(q)) score = 70
        }

        val names = listOf(n, base).filter { it.isNotEmpty() }.distinct()
        for (x in names) {
            val s = when {
                x == q -> 110
                x.startsWith(q) -> 90
                x.contains(q) -> 75 - minOf(10, x.indexOf(q))
                q.contains(x) && x.length >= 2 -> 70
                else -> 0
            }
            if (s > score) score = s
        }

        if (score < 60) {
            for (x in names) {
                val lcs = longestCommonSubstring(q, x)
                val minLen = minOf(q.length, x.length)
                if (lcs >= 4 && lcs * 100 >= minLen * 35) {
                    val s = 55 + minOf(20, lcs * 2)
                    if (s > score) score = s
                }
            }
        }

        if (q.length >= 2 && q.all { it in 'a'..'z' || it in '0'..'9' } && q.any { it in 'a'..'z' }) {
            val initials = pinyinInitials(name).lowercase()
            if (initials.isNotEmpty()) {
                val s = when {
                    initials == q -> 100
                    initials.startsWith(q) -> 85
                    q.length >= 3 && initials.contains(q) -> 65
                    else -> 0
                }
                if (s > score) score = s
            }
        }

        if (symbol == THS_SENTIMENT_SYMBOL && matchesThsSentiment(queryRaw)) score = maxOf(score, 125)
        if (score > 0 && isUsOtcOrAdr(symbol, n)) score -= 25
        return score.coerceAtLeast(0)
    }

    /**
     * 最终搜索/导入命中评分：普通证券优先于同花顺概念/板块指数。
     * 同花顺目录的指数名称与简称匹配时分数需压到 79 以下，
     * 避免「中韩」被「中韩自贸区」压过「中韩半导体ETF」；精确全名（110）与情绪指数特例不受影响。
     */
    private fun scoreStockSearchResult(queryRaw: String, r: StockSearchResult): Int {
        val s = scoreStockMatch(queryRaw, r.symbol, r.name)
        if (!isThsSymbol(r.symbol) || r.symbol.equals(THS_SENTIMENT_SYMBOL, ignoreCase = true)) return s
        if (s in 1..109) return minOf(s - 10, 79).coerceAtLeast(1)
        return s
    }

    fun searchStocks(keyword: String): List<StockSearchResult> {
        if (keyword.isBlank()) return emptyList()
        val results = mutableListOf<StockSearchResult>()

        // ── 0. 同花顺情绪指数：股票页也能像自选股一样添加（全球页同款指数）──
        if (matchesThsSentiment(keyword)) {
            results.add(StockSearchResult(THS_SENTIMENT_SYMBOL, L10n.thsSentimentIndex))
        }

        // ── 0.5 同花顺自有指数：88xxxx 代码直查 + 名称目录（行业/概念/内置特色指数）──
        try {
            parseThsCodeQuery(keyword)?.let { code ->
                fetchThsQuote(code, System.currentTimeMillis())?.let { q ->
                    val name = if (code == "883404") L10n.thsSentimentIndex
                        else q.name.ifBlank { THS_SPECIAL_INDEXES.firstOrNull { it.code == code }?.name ?: code }
                    results.add(StockSearchResult(thsSymbolOf(code), name))
                }
            }
            val kwForDir = keyword.trim().let { if (it.endsWith(".ths", ignoreCase = true)) it.dropLast(4) else it }
            val textual = kwForDir.any { it.code in 0x4E00..0x9FFF || it in 'a'..'z' || it in 'A'..'Z' }
            if (textual) {
                searchThsDirectory(keyword, limit = 8).forEach { e ->
                    results.add(StockSearchResult(thsSymbolOf(e.code),
                        if (e.code == "883404") L10n.thsSentimentIndex else e.name))
                }
            }
        } catch (_: Exception) {}

        // ── 1. 新浪搜索：A 股 + 港股（GBK 编码，速度最快）──
        try {
            val enc = URLEncoder.encode(keyword, "UTF-8")
            val raw = HttpUtil.getGbk("https://suggest3.sinajs.cn/suggest/key=$enc") ?: ""
            val m = Regex(""""([^"]+)"""").find(raw)
            m?.groupValues?.get(1)?.split(";")?.filter { it.isNotBlank() }?.forEach { item ->
                val parts  = item.split(",")
                val type   = parts.getOrElse(1) { "" }.trim()
                val symbol = parts.getOrElse(3) { "" }.ifEmpty { parts.getOrElse(2) { "" } }.trim()
                val name   = parts.getOrElse(0) { "" }.trim()
                if (symbol.isEmpty() || name.isEmpty()) return@forEach
                // 美股：type 41/103，代码为原生点号形式（brk.b），中文名在第 5 段
                if (type == "41" || type == "103") {
                    val usSym = normalizeUsSymbol(symbol)
                    if (!usSym.matches(Regex("[A-Z][A-Z0-9.\\-]{0,9}"))) return@forEach
                    val usName = parts.getOrElse(4) { "" }.trim().ifEmpty { name }
                    val idx = results.indexOfFirst { it.symbol.equals(usSym, ignoreCase = true) }
                    when {
                        idx < 0 -> results.add(StockSearchResult(usSym, usName))
                        // 103 的名称就是代码本身，后到的 41 条目带中文名时替换
                        isNameBad(results[idx].name, usSym) && !isNameBad(usName, usSym) ->
                            results[idx] = StockSearchResult(usSym, usName)
                    }
                    return@forEach
                }
                when {
                    symbol.startsWith("sh") || symbol.startsWith("sz") || symbol.startsWith("bj") ->
                        results.add(StockSearchResult(symbol, name))
                    symbol.matches(Regex("[Oo][Ff]\\d{6}")) -> {
                        // 新浪场内基金条目（of513310 / of159915），排除场外基金（of01xxxx 等）
                        val code = symbol.substring(2)
                        val sym = when {
                            code.startsWith("5") -> "sh$code"
                            code.startsWith("1") -> "sz$code"
                            else -> null
                        }
                        if (sym != null) results.add(StockSearchResult(sym, name))
                    }
                    symbol.matches(RE_DIGITS_6) -> {
                        aShareSymbolForCode(symbol)?.let { full -> results.add(StockSearchResult(full, name)) }
                    }
                    symbol.matches(RE_DIGITS_5) -> {
                        if (isHkSearchable(symbol, name)) results.add(StockSearchResult("hk$symbol", name))
                    }
                    symbol.matches(Regex("[Hh][Kk]\\d{1,6}")) -> {
                        val code = symbol.takeLast(5).padStart(5, '0')
                        if (isHkSearchable(code, name)) results.add(StockSearchResult("hk$code", name))
                    }
                }
            }
        } catch (_: Exception) {}

        // ── 2. 东方财富搜索：支持中文/英文/代码搜美股，全库覆盖 ──
        // count=20 才会返回完整候选；TypeUS 6/7/8/9 是票据/结构化/权证，不进自选
        val looksLikeChinese = keyword.any { it.code in 0x4E00..0x9FFF }
        val looksLikeUsTicker = keyword.matches(Regex("[A-Za-z][A-Za-z0-9.\\-]{0,8}"))
        if (looksLikeChinese || looksLikeUsTicker || results.isEmpty()) {
            try {
                val enc = URLEncoder.encode(keyword, "UTF-8")
                val raw = HttpUtil.get(
                    "https://searchapi.eastmoney.com/api/suggest/get?input=$enc&type=14&count=20&token=D43BF722C8E33BDC906FB84D85E326E8"
                ) ?: ""
                val data = JSONObject(raw)
                    .optJSONObject("QuotationCodeTable")
                    ?.optJSONArray("Data") ?: JSONArray()
                for (i in 0 until data.length()) {
                    val o = data.optJSONObject(i) ?: continue
                    val classify = o.optString("Classify")
                    when (classify) {
                        "UsStock" -> {
                            if (o.optString("TypeUS") in setOf("6", "7", "8", "9")) continue
                            val sym = normalizeUsSymbol(o.optString("Code", "")).takeIf { it.isNotEmpty() } ?: continue
                            val name = o.optString("Name", sym)
                            if (results.none { it.symbol.equals(sym, ignoreCase = true) }) {
                                results.add(StockSearchResult(sym, name))
                            }
                        }
                        "HK" -> {
                            // 港股兜底候选：过滤窝轮/牛熊证、人民币柜台与债务票据（TypeUS=2）
                            val code = o.optString("Code", "").trim()
                            val name = o.optString("Name", "hk$code")
                            if (o.optString("TypeUS") == "2" || !isHkSearchable(code, name)) continue
                            val sym = "hk$code"
                            if (results.none { it.symbol.equals(sym, ignoreCase = true) }) {
                                results.add(StockSearchResult(sym, name))
                            }
                        }
                        "AStock" -> {
                            val sym = aShareSymbolForCode(o.optString("Code", "").trim()) ?: continue
                            val name = o.optString("Name", sym)
                            if (results.none { it.symbol.equals(sym, ignoreCase = true) }) {
                                results.add(StockSearchResult(sym, name))
                            }
                        }
                        "Fund" -> {
                            // 仅接入场内 ETF/LOF，排除场外基金（OTCFUND）
                            val code = o.optString("Code", "").trim()
                            if (!code.matches(RE_DIGITS_6)) continue
                            val jys = o.optString("JYS", "").uppercase()
                            if (jys == "OTCFUND" || o.optString("MarketType") == "6") continue
                            val sym = when {
                                code.startsWith("5") -> "sh$code"
                                code.startsWith("1") -> "sz$code"
                                else -> continue
                            }
                            val name = o.optString("Name", sym)
                            if (results.none { it.symbol.equals(sym, ignoreCase = true) }) {
                                results.add(StockSearchResult(sym, name))
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // ── 3. 行情名称补全 + 相关性排序：搜索API有时返回代码而非真实名称，补全后再按匹配度排序 ──
        val deduped = mutableListOf<StockSearchResult>()
        val indexBySymbol = HashMap<String, Int>()
        for (r in results) {
            val key = r.symbol.uppercase()
            val existingIdx = indexBySymbol[key]
            if (existingIdx == null) {
                indexBySymbol[key] = deduped.size
                deduped.add(r)
            } else {
                val cur = deduped[existingIdx]
                val curBad = isNameBad(cur.name, cur.symbol)
                val newBad = isNameBad(r.name, r.symbol)
                if ((curBad && !newBad) || (!curBad && !newBad && r.name.trim().length < cur.name.trim().length)) {
                    deduped[existingIdx] = r
                }
            }
        }
        val limited = deduped.take(40).toMutableList()
        val needsNameFix = limited.filter { r -> isNameBad(r.name, r.symbol) }
        if (needsNameFix.isNotEmpty()) {
            val quotes = getStockQuotes(needsNameFix.map { it.symbol })
            val quoteByLower = quotes.entries.associate { it.key.lowercase() to it.value }
            for (i in limited.indices) {
                val r = limited[i]
                if (!isNameBad(r.name, r.symbol)) continue
                val q = quotes[r.symbol] ?: quoteByLower[r.symbol.lowercase()]
                if (q != null && q.name.isNotBlank()) limited[i] = r.copy(name = q.name)
            }
        }
        val asciiQuery = keyword.none { it.code > 0x7F } && keyword.any { it.isLetter() }
        val scored = limited.mapIndexed { idx, r -> Triple(idx, r, scoreStockSearchResult(keyword, r)) }.toMutableList()
        if (asciiQuery) {
            // 英文名搜索（如 Apple → 苹果）：API 首条通常最相关，但中文名本地评分为 0，仅首条可加权置顶
            val first = scored.firstOrNull()
            if (first != null && first.third == 0 &&
                !isUsOtcOrAdr(first.second.symbol, normalizeMatchText(first.second.name))) {
                scored[0] = Triple(first.first, first.second, 96)
            }
        }
        val relevant = scored.filter { it.third > 0 }
        val ranked = if (relevant.isEmpty()) limited else {
            relevant.sortedWith(
                compareByDescending<Triple<Int, StockSearchResult, Int>> { it.third }.thenBy { it.first }
            ).map { it.second }
        }
        return ranked.take(20)
    }

    // ══════════════════════════════════════════════════════════════
    // 批量导入校验（配合 StockTextParser / BatchImportStockDialog）
    // ══════════════════════════════════════════════════════════════

    /**
     * 批量校验导入候选：
     * - 带代码的条目：走 getStockQuotes 批量确认存在性并取规范名称/现价；
     * - 仅名称的条目：小并发（3 线程）逐个 searchStocks，支持全称/简称/拼音首字母/港美股，取相关性最高者；
     *   多个不同代码并列最佳 → AMBIGUOUS 并记录备选；
     * - 已在自选（existingSymbols，忽略大小写）→ EXISTS；文本内解析后仍重复的 symbol → 只保留第一条，其余标 EXISTS；
     * - 最后统一为已确认条目回填现价（默认成本用）。
     * progress 回调在完成计数变化时触发（已完成数, 总数），由调用方转成 UI 进度。
     */
    fun resolveImportCandidates(
        tokens: List<com.stocklite.plugin.util.ParsedStockToken>,
        existingSymbols: Set<String>,
        progress: ((Int, Int) -> Unit)? = null
    ): List<ImportCandidate> {
        if (tokens.isEmpty()) return emptyList()
        val results = arrayOfNulls<ImportCandidate>(tokens.size)
        val existingLower = existingSymbols.mapTo(HashSet()) { it.lowercase() }
        val doneCounter = java.util.concurrent.atomic.AtomicInteger(0)
        fun bump() { progress?.invoke(doneCounter.incrementAndGet(), tokens.size) }

        // ── 1. 带代码条目（非截图）：批量行情确认 ──
        val codeTokens = tokens.withIndex().filter { it.value.code != null && !it.value.fromScreenshot }
        if (codeTokens.isNotEmpty()) {
            val quotes = getStockQuotes(codeTokens.map { it.value.code!! }.distinct())
            val quoteByLower = quotes.entries.associate { it.key.lowercase() to it.value }
            for ((idx, tok) in codeTokens) {
                val sym = tok.code!!
                val q = quotes[sym] ?: quoteByLower[sym.lowercase()]
                results[idx] = when {
                    q == null -> ImportCandidate(tok.raw, "", tok.name ?: sym, ImportStatus.NOT_FOUND)
                    sym.lowercase() in existingLower ->
                        ImportCandidate(tok.raw, sym, q.name, ImportStatus.EXISTS, price = q.price)
                    else -> ImportCandidate(
                        tok.raw, sym, q.name, ImportStatus.OK, price = q.price,
                        nameCorrected = !tok.name.isNullOrBlank() && tok.name.trim() != q.name
                    )
                }
                bump()
            }
        }

        // ── 1.5 截图导入条目：合并代码行情与名称搜索候选，优先 A 股，并用识别出的现价校正 ──
        val screenshotTokens = tokens.withIndex().filter { it.value.fromScreenshot }
        if (screenshotTokens.isNotEmpty()) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
            try {
                val futures = screenshotTokens.map { (_, tok) ->
                    pool.submit<ImportCandidate> {
                        val cand = resolveScreenshotCandidate(tok, existingLower)
                        bump()
                        cand
                    }
                }
                futures.forEachIndexed { i, f ->
                    results[screenshotTokens[i].index] = try { f.get() } catch (_: Exception) {
                        ImportCandidate(screenshotTokens[i].value.raw, "", screenshotTokens[i].value.name ?: "", ImportStatus.NOT_FOUND)
                    }
                }
            } finally { pool.shutdown() }
        }

        // ── 2. 仅名称条目（非截图）：3 并发搜索并做相关性匹配 ──
        val nameTokens = tokens.withIndex().filter {
            !it.value.fromScreenshot && it.value.code == null && !it.value.name.isNullOrBlank()
        }
        if (nameTokens.isNotEmpty()) {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
            try {
                val futures = nameTokens.map { (_, tok) ->
                    pool.submit<ImportCandidate> {
                        val cand = resolveImportByName(tok, existingLower)
                        bump()
                        cand
                    }
                }
                futures.forEachIndexed { i, f ->
                    results[nameTokens[i].index] = try { f.get() } catch (_: Exception) {
                        ImportCandidate(nameTokens[i].value.raw, "", nameTokens[i].value.name ?: "", ImportStatus.NOT_FOUND)
                    }
                }
            } finally { pool.shutdown() }
        }

        // ── 2.5 截图导入：把识别出的持仓数量/成本附加到校验结果上 ──
        for (i in tokens.indices) {
            val tok = tokens[i]
            if (!tok.fromScreenshot) continue
            val c = results[i] ?: continue
            results[i] = c.copy(suggestedQty = tok.quantity, suggestedCost = tok.costPrice, fromScreenshot = true)
        }

        // ── 3. 解析后 symbol 仍重复的条目：保留第一条，其余标 EXISTS ──
        val seenSymbols = mutableSetOf<String>()
        for (i in results.indices) {
            val c = results[i] ?: continue
            if (c.status == ImportStatus.OK || c.status == ImportStatus.AMBIGUOUS) {
                if (!seenSymbols.add(c.symbol.lowercase())) {
                    results[i] = c.copy(status = ImportStatus.EXISTS)
                }
            }
        }

        // ── 4. 已确认但缺现价的条目（名称搜索路径）统一补价 ──
        val needPrice = results.filterNotNull().filter {
            (it.status == ImportStatus.OK || it.status == ImportStatus.AMBIGUOUS) && it.price <= 0
        }
        if (needPrice.isNotEmpty()) {
            val quotes = getStockQuotes(needPrice.map { it.symbol }.distinct())
            val quoteByLower = quotes.entries.associate { it.key.lowercase() to it.value }
            for (i in results.indices) {
                val c = results[i] ?: continue
                val p = (quotes[c.symbol] ?: quoteByLower[c.symbol.lowercase()])?.price
                if (p != null && p > 0) results[i] = c.copy(price = p)
            }
        }

        return results.mapNotNull { it }
    }

    private val A_SHARE_CODE_RE = Regex("""^(sh|sz|bj)\d{6}$""", RegexOption.IGNORE_CASE)
    private const val SCREENSHOT_A_SHARE_BONUS = 35
    private const val SCREENSHOT_NEAR_TOP_MARGIN = 10

    private fun isAShareSymbol(symbol: String): Boolean = A_SHARE_CODE_RE.matches(symbol.trim())

    private data class ScreenshotMatch(val result: StockSearchResult, val score: Int, val order: Int)

    /**
     * 截图导入专用解析：
     * - 候选池来自代码对应行情 + 名称搜索结果；
     * - A 股优先：A 股代码直接信任；名称命中的 A 股候选加权；非 A 股代码不压过名称命中的 A 股；
     * - 最高分附近仍有多个候选时，用截图识别出的现价与接口行情现价比较，选价格最接近者。
     */
    private fun resolveScreenshotCandidate(
        tok: com.stocklite.plugin.util.ParsedStockToken,
        existingSymbolsLower: Set<String>
    ): ImportCandidate {
        val rawName = tok.name?.trim()?.takeIf { it.isNotEmpty() }
        val code = tok.code?.trim()?.takeIf { it.isNotEmpty() }

        val candidates = LinkedHashMap<String, StockSearchResult>()
        fun addCandidate(symbol: String, name: String) {
            if (symbol.isBlank() || isThsSymbol(symbol)) return
            val key = symbol.lowercase()
            val existing = candidates[key]
            if (existing == null) {
                candidates[key] = StockSearchResult(symbol, name)
            } else if (isNameBad(existing.name, existing.symbol) && !isNameBad(name, symbol)) {
                candidates[key] = StockSearchResult(symbol, name)
            }
        }

        if (code != null) {
            val quotes = try { getStockQuotes(listOf(code)) } catch (_: Exception) { emptyMap() }
            val q = quotes[code] ?: quotes.entries.firstOrNull { it.key.equals(code, ignoreCase = true) }?.value
            if (q != null) addCandidate(code, q.name)
        }
        if (rawName != null) {
            val found = try { searchStocks(rawName) } catch (_: Exception) { emptyList() }
            found.forEach { addCandidate(it.symbol, it.name) }
        }
        if (candidates.isEmpty()) {
            return ImportCandidate(tok.raw, "", rawName ?: code ?: "", ImportStatus.NOT_FOUND)
        }

        val matches = ArrayList<ScreenshotMatch>()
        candidates.values.forEachIndexed { idx, r ->
            val isA = isAShareSymbol(r.symbol)
            val nameScore = if (rawName != null) scoreStockSearchResult(rawName, r) else 0
            val codeExact = code != null && r.symbol.equals(code, ignoreCase = true)
            var score = if (nameScore >= 55) nameScore else 0
            if (codeExact) {
                // 截图显示 A 股代码时以代码为准；非 A 股代码与名称命中的 A 股放在同一梯队比较
                score = maxOf(score, if (isA) 160 else 120)
            }
            if (score <= 0) return@forEachIndexed
            if (isA && !codeExact && nameScore > 0) score += SCREENSHOT_A_SHARE_BONUS
            matches.add(ScreenshotMatch(r, score, idx))
        }
        if (matches.isEmpty()) {
            return ImportCandidate(tok.raw, "", rawName ?: code ?: "", ImportStatus.NOT_FOUND)
        }

        val sorted = matches.sortedWith(
            compareByDescending<ScreenshotMatch> { it.score }.thenBy { it.order }
        )
        val topScore = sorted.first().score
        val nearTop = sorted.filter { it.score >= topScore - SCREENSHOT_NEAR_TOP_MARGIN }.take(15)

        var pick: StockSearchResult? = null
        var pickedPrice = 0.0
        var alternates = emptyList<String>()
        var unresolvedTie = false
        val snapshotPrice = tok.currentPrice?.takeIf { it.isFinite() && it > 0 }

        if (nearTop.size == 1) {
            pick = nearTop.first().result
        } else {
            if (snapshotPrice != null) {
                val symbols = nearTop.map { it.result.symbol }.distinct()
                val quotes = try { getStockQuotes(symbols) } catch (_: Exception) { emptyMap() }
                val quoteByLower = quotes.entries.associate { it.key.lowercase() to it.value }
                val withPrice = nearTop.mapNotNull { m ->
                    val q = quoteByLower[m.result.symbol.lowercase()] ?: quotes[m.result.symbol]
                    val p = q?.price?.takeIf { it.isFinite() && it > 0 } ?: return@mapNotNull null
                    val dist = kotlin.math.abs(p - snapshotPrice) / kotlin.math.max(p, snapshotPrice)
                    Triple(m, p, dist)
                }
                if (withPrice.isNotEmpty()) {
                    val minDist = withPrice.minOf { it.third }
                    val winners = withPrice.filter { it.third <= minDist + 1e-9 }
                    val best = winners.first().first.result
                    pick = best
                    pickedPrice = winners.first().second
                    if (winners.size > 1) {
                        unresolvedTie = true
                        alternates = winners.drop(1).map { it.first.result.symbol }
                            .filter { !it.equals(best.symbol, ignoreCase = true) }
                            .distinctBy { it.lowercase() }
                            .take(5)
                    }
                }
            }
            if (pick == null) {
                // 无现价或行情价不可用：回退到基础分；基础分并列最高时保留多候选标记
                val topGroup = sorted.filter { it.score == topScore }
                val best = topGroup.first().result
                pick = best
                if (topGroup.size > 1) {
                    unresolvedTie = true
                    alternates = topGroup.drop(1).map { it.result.symbol }
                        .filter { !it.equals(best.symbol, ignoreCase = true) }
                        .distinctBy { it.lowercase() }
                        .take(5)
                }
            }
        }

        val chosen = pick!!
        val status = when {
            chosen.symbol.lowercase() in existingSymbolsLower -> ImportStatus.EXISTS
            unresolvedTie -> ImportStatus.AMBIGUOUS
            else -> ImportStatus.OK
        }
        return ImportCandidate(tok.raw, chosen.symbol, chosen.name, status, price = pickedPrice, alternates = alternates)
    }

    /** 仅名称条目 → 搜索结果中相关性最高者；多个不同代码并列最佳 → AMBIGUOUS */
    private fun resolveImportByName(
        tok: com.stocklite.plugin.util.ParsedStockToken,
        existingSymbolsLower: Set<String>
    ): ImportCandidate {
        val name = tok.name!!.trim()
        val results = try { searchStocks(name) } catch (_: Exception) { emptyList() }
        if (results.isEmpty()) return ImportCandidate(tok.raw, "", name, ImportStatus.NOT_FOUND)
        val scored = results.mapIndexed { idx, r -> Triple(idx, r, scoreStockSearchResult(name, r)) }
        val strong = scored.filter { it.third >= 55 }
        if (strong.isEmpty()) return ImportCandidate(tok.raw, "", name, ImportStatus.NOT_FOUND)
        val sorted = strong.sortedWith(
            compareByDescending<Triple<Int, StockSearchResult, Int>> { it.third }.thenBy { it.first }
        )
        val pick = sorted.first().second
        val bestScore = sorted.first().third
        val alternates = sorted.drop(1)
            .filter { it.third == bestScore }
            .map { it.second.symbol }
            .filter { !it.equals(pick.symbol, ignoreCase = true) }
            .distinctBy { it.lowercase() }
            .take(5)
        val status = when {
            pick.symbol.lowercase() in existingSymbolsLower -> ImportStatus.EXISTS
            alternates.isNotEmpty() -> ImportStatus.AMBIGUOUS
            else -> ImportStatus.OK
        }
        return ImportCandidate(tok.raw, pick.symbol, pick.name, status, alternates = alternates)
    }

    // ══════════════════════════════════════════════════════════════
    // 基金搜索（移植自 registerFundSearchHandler）
    // ══════════════════════════════════════════════════════════════

    fun searchFunds(keyword: String): List<FundSearchResult> {
        if (keyword.isBlank()) return emptyList()
        val enc = URLEncoder.encode(keyword, "UTF-8")
        val raw = HttpUtil.get(
            "https://fundsuggest.eastmoney.com/FundSearch/api/FundSearchAPI.ashx?m=1&key=$enc") ?: return emptyList()
        return try {
            val data = JSONObject(raw).optJSONArray("Datas") ?: JSONArray()
            (0 until data.length()).mapNotNull { i ->
                val o = data.optJSONObject(i) ?: return@mapNotNull null
                val code = o.optString("CODE").ifEmpty { return@mapNotNull null }
                val name = o.optString("NAME").ifEmpty { return@mapNotNull null }
                FundSearchResult(code, name)
            }.take(15)
        } catch (_: Exception) { emptyList() }
    }

    // ══════════════════════════════════════════════════════════════
    // 期货搜索（移植自 registerFutureSearchHandler + FUTURE_CONTRACTS 本地表）
    // ══════════════════════════════════════════════════════════════

    private val LOCAL_FUTURES = listOf(
        Triple("nf_IF0",  "沪深300股指连续", listOf("IF","CSI300")),
        Triple("nf_IH0",  "上证50股指连续",  listOf("IH","SSE50")),
        Triple("nf_IC0",  "中证500股指连续", listOf("IC","CSI500")),
        Triple("nf_IM0",  "中证1000股指连续",listOf("IM","CSI1000")),
        Triple("nf_RB0",  "螺纹钢连续",      listOf("RB","SHFE")),
        Triple("nf_HC0",  "热轧卷板连续",    listOf("HC")),
        Triple("nf_I0",   "铁矿石连续",      listOf("I","DCE")),
        Triple("nf_JM0",  "焦煤连续",        listOf("JM")),
        Triple("nf_J0",   "焦炭连续",        listOf("J")),
        Triple("nf_M0",   "豆粕连续",        listOf("M")),
        Triple("nf_Y0",   "豆油连续",        listOf("Y")),
        Triple("nf_P0",   "棕榈油连续",      listOf("P")),
        Triple("nf_AU0",  "沪金连续",        listOf("AU","黄金")),
        Triple("nf_AG0",  "沪银连续",        listOf("AG","白银")),
        Triple("nf_CU0",  "沪铜连续",        listOf("CU")),
        Triple("nf_AL0",  "沪铝连续",        listOf("AL")),
        Triple("nf_ZN0",  "沪锌连续",        listOf("ZN")),
        Triple("nf_SC0",  "原油连续",        listOf("SC","INE","原油")),
        Triple("nf_SR0",  "白糖连续",        listOf("SR")),
        Triple("nf_CF0",  "棉花连续",        listOf("CF")),
        Triple("hf_ES",   "标普500期货",     listOf("S&P","ES")),
        Triple("hf_NQ",   "纳斯达克100期货", listOf("NASDAQ","NQ")),
        Triple("hf_YM",   "道琼斯期货",      listOf("Dow","YM")),
        Triple("hf_CL",   "纽约原油期货",    listOf("WTI","CL")),
        Triple("hf_OIL",  "布伦特原油期货",  listOf("Brent")),
        Triple("hf_GC",   "纽约黄金期货",    listOf("Gold","GC","黄金")),
        Triple("hf_SI",   "纽约白银期货",    listOf("Silver","SI")),
        Triple("hf_HG",   "纽约铜期货",      listOf("Copper","HG")),
        Triple("hf_NK225","日经225期货",     listOf("Nikkei")),
        Triple("hf_HSI",  "恒生指数期货",    listOf("HSI","Hang Seng")),
        Triple("hf_CHA50CFD", "富时中国A50期货", listOf("A50","FTSE","富时")),
        Triple("hf_MCA",  "MSCI中国A50指数", listOf("MSCI","A50")),
    )

    fun searchFutures(keyword: String): List<FutureSearchResult> {
        if (keyword.isBlank()) return emptyList()
        val trimmed = keyword.trim().lowercase()
        val remote  = mutableListOf<FutureSearchResult>()

        // 网络搜索（移植自原版，使用 UTF-8 编码）
        try {
            val enc = URLEncoder.encode(trimmed, "UTF-8")
            val raw = HttpUtil.getGbk("https://suggest3.sinajs.cn/suggest/key=$enc")
            if (raw != null) {
                val m = Regex(""""([^"]*)"""").find(raw)
                val payload = m?.groupValues?.get(1) ?: ""
                if (payload.isNotEmpty()) {
                    payload.split(";").filter { it.isNotBlank() }.forEach { row ->
                        val parts = row.split(",")
                        if (parts.size < 5) return@forEach
                        val type = parts[1].trim()
                        // 88/87=国内期货（nf_ 前缀）；86=外盘期货（hf_ 前缀，如富时中国A50期货 cha50cfd、
                        // 纽约黄金 gc），此前 86 被过滤导致所有外盘品种只能靠本地兜底表、A50 完全搜不到
                        if (type != "88" && type != "87" && type != "86") return@forEach
                        val code = (parts[2].ifEmpty { parts[3] }).trim()
                        if (code.isEmpty()) return@forEach
                        val symbol = if (type == "86" && !code.startsWith("hf_", true))
                            normFutureSymbol("hf_$code") else normFutureSymbol(code)
                        if (symbol.isEmpty()) return@forEach
                        val cnName = parts.getOrElse(4) { "" }.trim()
                        val enName = parts.getOrElse(0) { "" }.trim()
                        val name   = cnName.ifEmpty { enName }.ifEmpty { symbol }
                        remote.add(FutureSearchResult(symbol, name))
                    }
                }
            }
        } catch (_: Exception) { /* 网络失败，fallback 到本地 */ }

        // 编码直查：输入形如 IF2609 / AP0 / cha50cfd / nf_AU0 / hf_GC 的合约代码时，直接拿行情接口
        // 验证（联想接口对带 nf_/hf_ 前缀或冷门品种代码常无联想结果），有真实行情数据才作为结果返回。
        // 无前缀时国内/外盘两种前缀都试；无效代码新浪返回空串会被 parseFutureFields 安全跳过。
        val direct = mutableListOf<FutureSearchResult>()
        val kwRaw = keyword.trim()
        if (Regex("^(nf_|hf_)?[A-Za-z][A-Za-z0-9]{0,15}$", RegexOption.IGNORE_CASE).matches(kwRaw)) {
            val candidates = if (kwRaw.contains("_")) listOf(normFutureSymbol(kwRaw))
                             else listOf(normFutureSymbol("nf_$kwRaw"), normFutureSymbol("hf_$kwRaw"))
            try {
                getFutureQuotes(candidates).forEach { (sym, q) ->
                    if (q.price > 0) direct.add(FutureSearchResult(sym, q.name))
                }
            } catch (_: Exception) { /* 直查失败不影响其余通道 */ }
        }

        // 本地表兜底（同原版 FUTURE_CONTRACTS fallback）
        val fallback = LOCAL_FUTURES.filter { (sym, name, aliases) ->
            sym.lowercase().contains(trimmed) ||
            name.lowercase().contains(trimmed) ||
            aliases.any { it.lowercase().contains(trimmed) }
        }.map { (sym, name, _) -> FutureSearchResult(sym, name) }

        // 去重合并：编码精确直查结果优先展示
        val dedup = linkedMapOf<String, FutureSearchResult>()
        (direct + remote + fallback).forEach { if (!dedup.containsKey(it.symbol)) dedup[it.symbol] = it }
        return dedup.values.take(80)
    }

    // ══════════════════════════════════════════════════════════════
    // 加密货币行情（免费公开 REST 接口，无需 key）
    // 主源 Bitget → 备源 Gate.io → 兜底 Binance 公开数据镜像（data-api.binance.vision）。
    // 三源实测在港线网络可直连，但可达性因用户网络环境而异：全部失败时返回 OFFLINE，
    // 由界面明确提示"当前网络无法连接加密行情接口"，不得静默显示空数据。
    // ══════════════════════════════════════════════════════════════

    enum class CryptoNetStatus { CONNECTED, DEGRADED, OFFLINE }

    /**
     * 一轮批量拉取的结果。
     * @param status CONNECTED=全部走主源；DEGRADED=至少一个币降级到备源拉取；OFFLINE=三源全部不可达
     * @param workingSource 最后一次成功响应的源名（OFFLINE 时为 null）
     */
    data class CryptoQuoteBatch(
        val quotes: Map<String, CryptoQuote>,
        val status: CryptoNetStatus,
        val workingSource: String?
    )

    /** 用户输入 → Gate 风格交易对："btc/usdt"/"BTCUSDT"/"btc" → "BTC_USDT" */
    fun normCryptoSymbol(raw: String): String {
        val s = raw.trim().uppercase().replace("/", "_").replace("-", "_")
        if (s.isEmpty()) return ""
        if (s.contains("_")) return s
        val quotes = listOf("USDT", "USDC", "FDUSD", "TUSD", "USD", "BTC", "ETH")
        for (q in quotes) if (s.length > q.length && s.endsWith(q)) return "${s.dropLast(q.length)}_$q"
        return "${s}_USDT"
    }

    private fun cryptoNum(o: JSONObject, key: String): Double =
        o.optString(key).toDoubleOrNull() ?: Double.NaN

    private fun fetchCryptoBitget(pair: String): CryptoQuote? {
        val sym = pair.replace("_", "")
        val raw = HttpUtil.get("https://api.bitget.com/api/v2/spot/market/tickers?symbol=$sym",
            label = "加密/Bitget") ?: return null
        return try {
            val arr = JSONObject(raw).optJSONArray("data") ?: return null
            if (arr.length() == 0) return null
            val o = arr.getJSONObject(0)
            val price = cryptoNum(o, "lastPr"); val open = cryptoNum(o, "open")
            if (!price.isFinite() || price <= 0) return null
            val pct = if (open.isFinite() && open > 0) (price / open - 1) * 100 else 0.0
            CryptoQuote(pair, price, pct, cryptoNum(o, "high24h"), cryptoNum(o, "low24h"),
                cryptoNum(o, "quoteVolume"))
        } catch (_: Exception) { null }
    }

    private fun fetchCryptoGate(pair: String): CryptoQuote? {
        val raw = HttpUtil.get("https://api.gateio.ws/api/v4/spot/tickers?currency_pair=$pair",
            label = "加密/Gate.io") ?: return null
        return try {
            val arr = JSONArray(raw)
            if (arr.length() == 0) return null
            val o = arr.getJSONObject(0)
            val price = cryptoNum(o, "last")
            if (!price.isFinite() || price <= 0) return null
            CryptoQuote(pair, price, cryptoNum(o, "change_percentage"), cryptoNum(o, "high_24h"),
                cryptoNum(o, "low_24h"), cryptoNum(o, "quote_volume"))
        } catch (_: Exception) { null }
    }

    private fun fetchCryptoBinance(pair: String): CryptoQuote? {
        val sym = pair.replace("_", "")
        val raw = HttpUtil.get("https://data-api.binance.vision/api/v3/ticker/24hr?symbol=$sym",
            label = "加密/Binance镜像") ?: return null
        return try {
            val o = JSONObject(raw)
            val price = cryptoNum(o, "lastPrice")
            if (!price.isFinite() || price <= 0) return null
            CryptoQuote(pair, price, cryptoNum(o, "priceChangePercent"), cryptoNum(o, "highPrice"),
                cryptoNum(o, "lowPrice"), cryptoNum(o, "quoteVolume"))
        } catch (_: Exception) { null }
    }

    /** 逐币拉取：主源失败自动降级，单币三源全失败仅该行缺数据；全缺 → OFFLINE */
    fun getCryptoQuotes(symbols: List<String>): CryptoQuoteBatch {
        val quotes = LinkedHashMap<String, CryptoQuote>()
        var usedFallback = false
        var lastWorkingSource: String? = null
        for (raw in symbols) {
            val pair = normCryptoSymbol(raw); if (pair.isEmpty()) continue
            val b = fetchCryptoBitget(pair)
            if (b != null) { quotes[pair] = b; lastWorkingSource = "Bitget"; continue }
            val g = fetchCryptoGate(pair)
            if (g != null) { quotes[pair] = g; usedFallback = true; lastWorkingSource = "Gate.io"; continue }
            val v = fetchCryptoBinance(pair)
            if (v != null) { quotes[pair] = v; usedFallback = true; lastWorkingSource = "Binance镜像" }
        }
        val status = when {
            quotes.isEmpty() -> CryptoNetStatus.OFFLINE
            usedFallback     -> CryptoNetStatus.DEGRADED
            else             -> CryptoNetStatus.CONNECTED
        }
        // 生效源打点：连通性弹窗据此标"当前正在使用的源"（与面板徽章显示同一个源）
        val usedId = when (lastWorkingSource) {
            "Bitget" -> "bitget"; "Gate.io" -> "gate"; "Binance镜像" -> "binance"; else -> null
        }
        if (usedId != null) {
            DataSourceHealthService.SourceUsage.record(DataSourceHealthService.Scopes.CRYPTO_SPOT, usedId)
        }
        return CryptoQuoteBatch(quotes, status, lastWorkingSource)
    }

    /** 空自选时的连通性探测（也用作首次进入面板的即时反馈） */
    fun probeCryptoNetwork(): CryptoQuoteBatch = getCryptoQuotes(listOf("BTC_USDT"))

    // ── 币种搜索：Gate.io 全量交易对表（2200+ 对）本地缓存 24h，避免每次搜索打网络 ──

    private data class CryptoPairInfo(val symbol: String, val base: String, val quote: String, val quoteVolume: Double)

    @Volatile private var cryptoPairCache: List<CryptoPairInfo>? = null
    @Volatile private var cryptoPairCacheAt = 0L
    private val CRYPTO_PAIR_TTL = 24 * 60 * 60_000L

    private fun loadCryptoPairs(): List<CryptoPairInfo>? {
        cryptoPairCache?.let {
            if (System.currentTimeMillis() - cryptoPairCacheAt < CRYPTO_PAIR_TTL) return it
        }
        val raw = HttpUtil.get("https://api.gateio.ws/api/v4/spot/currency_pairs", label = "加密/交易对表")
            ?: return null
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<CryptoPairInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("disable") == "true") continue
                val id = o.optString("id")
                if (!id.contains("_")) continue
                list.add(CryptoPairInfo(id,
                    o.optString("base").uppercase(), o.optString("quote").uppercase(),
                    o.optString("quote_volume").toDoubleOrNull() ?: 0.0))
            }
            if (list.isEmpty()) null
            else { cryptoPairCache = list; cryptoPairCacheAt = System.currentTimeMillis(); list }
        } catch (_: Exception) { null }
    }

    /** 搜索网络全部不可达时的常见币兜底表（仅 USDT 交易对）：代码 → 英文名 */
    private val CRYPTO_FALLBACK = listOf(
        "BTC" to "Bitcoin", "ETH" to "Ethereum", "SOL" to "Solana", "BNB" to "BNB", "XRP" to "XRP",
        "DOGE" to "Dogecoin", "ADA" to "Cardano", "TON" to "Toncoin", "TRX" to "TRON", "AVAX" to "Avalanche",
        "DOT" to "Polkadot", "LINK" to "Chainlink", "MATIC" to "Polygon", "SHIB" to "Shiba Inu",
        "LTC" to "Litecoin", "BCH" to "Bitcoin Cash", "UNI" to "Uniswap", "NEAR" to "NEAR",
        "APT" to "Aptos", "ETC" to "Ethereum Classic", "XLM" to "Stellar", "SUI" to "Sui",
        "PEPE" to "Pepe", "ATOM" to "Cosmos", "FIL" to "Filecoin", "ARB" to "Arbitrum",
        "OP" to "Optimism", "INJ" to "Injective", "AAVE" to "Aave", "DOGS" to "Dogs"
    )

    /**
     * 按币代码/交易对搜索。命中顺序：交易对精确 → 基础币 → 前缀；
     * 同币多交易对时 USDT 计价优先、再按 24h 成交额降序。
     * 交易对表拉不到时退到本地兜底表（返回空列表也可能意味着网络不可达，由调用方提示）。
     */
    fun searchCryptos(keyword: String): List<CryptoSearchResult> {
        val kw = keyword.trim().uppercase().replace("/", "_").replace("-", "_")
        if (kw.isEmpty()) return emptyList()
        val baseKw = kw.substringBefore("_")
        loadCryptoPairs()?.let { pairs ->
            val hits = pairs.filter { it.symbol == kw || it.base == baseKw || it.symbol.startsWith("${baseKw}_") }
            return hits.sortedWith(
                compareByDescending<CryptoPairInfo> { it.symbol == kw }
                    .thenByDescending { it.quote == "USDT" }
                    .thenByDescending { it.quoteVolume }
            ).distinctBy { it.symbol }.take(20)
                .map { CryptoSearchResult(it.symbol, "${it.base}/${it.quote}") }
        }
        return CRYPTO_FALLBACK
            .filter { it.first == baseKw || it.first.startsWith(baseKw) }
            .map { CryptoSearchResult("${it.first}_USDT", "${it.first}/USDT · ${it.second}") }
            .take(20)
    }
}
