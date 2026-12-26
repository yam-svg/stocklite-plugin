package com.stocklite.plugin.service

import com.stocklite.plugin.util.HttpUtil
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.WeekFields
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object ChartDataService {

    /**
     * @param value 收盘价（历史遗留字段名，各处仍按“最新价”语义使用）
     * @param open/high/low 真实开高低价；数据源不提供时为 NaN，前端据此回退为折线/面积图，不伪造K线
     * @param volume 成交量；数据源不提供时为 NaN，前端按 hasVolume 判断是否绘制底部成交量柱
     * @param avg 日内均价（VWAP = 累计成交额 / 累计成交量）；无成交额字段的源用收盘价按量加权近似
     */
    data class ChartPoint(
        val time: Long, val value: Double,
        val open: Double = Double.NaN, val high: Double = Double.NaN, val low: Double = Double.NaN,
        val volume: Double = Double.NaN,
        val avg: Double = Double.NaN,
        /** 五日分时：该分钟所属交易日的昨收，用于当日涨跌幅与昨收虚线 */
        val prec: Double = Double.NaN
    ) {
        val hasOhlc: Boolean get() = open.isFinite() && high.isFinite() && low.isFinite()
        val hasVolume: Boolean get() = volume.isFinite() && volume > 0
        val hasAvg: Boolean get() = avg.isFinite() && avg > 0
    }

    private val STOCK_EXTRA_PERIODS = setOf("m30", "m60", "m120", "quarterly", "yearly")

    /** 五日分时 30s 缓存：切换周期/窗口重绘时避免重复拉取 */
    private val fiveDayCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<ChartPoint>>>()
    private const val FIVE_DAY_CACHE_MS = 30_000L
    private const val AVG_RANGE_TOLERANCE = 0.02

    private val CN_SINA_MAP = mapOf(
        "000001.SS" to "sh000001",
        "399001.SZ" to "sz399001",
        "399006.SZ" to "sz399006",
        "000300.SS" to "sh000300",
        "000688.SS" to "sh000688"
    )

    /**
     * 腾讯美指源补齐的全球指数（symbol → 腾讯 us* 代码）：这批标的东财无指数码、
     * Yahoo 图表在大陆网络不可达，而腾讯行情新鲜完整（bar 字段序已用响应内 qt 快照交叉验证）。
     * 目前仅 ^IXIC——GSPC/DJIA/NDX 图表已有东财主源，usVIX 腾讯条目为冻结死数据不可用。
     */
    private val TC_GLOBAL_KLINE = mapOf("^IXIC" to "usIXIC")

    /**
     * 分时备用源：腾讯 us* 分钟线（大陆可达）。东财 push2 与企业出口白名单/部分宽带
     * 网络整体不通时，Yahoo 同样被墙，用它补上美股三大与纳指100。
     */
    private val TC_GLOBAL_MINUTE = mapOf(
        "^GSPC" to "usINX", "^DJI" to "usDJI", "^NDX" to "usNDX", "^IXIC" to "usIXIC",
    )

    /**
     * 分时备用源：新浪环球指数分钟线（symbol → 新浪代码）。东财 push2 与 Yahoo 同时
     * 不可达时兜底；接口返回北京时间 "HH:mm" 行，覆盖欧/亚/美主要指数。
     * 未收录（新浪无分钟线）：^MERV ^NSEI ^KLSE ^SET.BK ^TASI.SR
     * ^TA125.TA ^J203.JO ^OMXSPI，这些仍走东财/Yahoo。
     */
    private val SINA_GI_MINUTE = mapOf(
        "^FTSE" to "UKX",     "^GDAXI" to "DAX",   "^FCHI" to "CAC",
        "^N225" to "NKY",     "^KS11" to "KOSPI",  "^TWII" to "TWJQ",
        "^BSESN" to "SENSEX", "^BVSP" to "IBOV",   "^GSPTSE" to "GSPTSE",
        "^STOXX50E" to "SX5E", "^SSMI" to "SWI20", "^AEX" to "AEX",
        "^IBEX" to "IBEX",    "^STI" to "STI",     "^JKSE" to "JCI",
        "^EGX30.CA" to "CASE", "^VNINDEX.VN" to "VNI",
    )

    /**
     * 分时备用源：百度股市通美股指数 1 分钟线。东财 push2his 被整段重置时，
     * 新浪 .INX/.DJI 的 5 分钟源固定延迟约 30 分钟（.IXIC/.NDX 才是实时），
     * 道指/标普会停在开盘后半小时处；百度该接口与盘面同步，且大陆可达。
     */
    private val BAIDU_US_INDEX_MINUTE = mapOf(
        "^GSPC" to "SPX", "^DJI" to "DJI", "^IXIC" to "IXIC", "^NDX" to "NDX",
    )

    /** 分时备用源：新浪美股指数分钟线（先 1 分钟、5 分钟兜底，仅取最后一个交易日） */
    private val SINA_US_MINUTE = mapOf(
        "^GSPC" to ".INX", "^DJI" to ".DJI", "^IXIC" to ".IXIC", "^NDX" to ".NDX",
    )

    private val sdfShanghai: ThreadLocal<SimpleDateFormat> = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss").also { it.timeZone = TimeZone.getTimeZone("Asia/Shanghai") }
    }

    // ── Public API ──────────────────────────────────────────────────────

    fun getStockIntraday(symbol: String, silent: Boolean = false): List<ChartPoint> {
        // 同花顺自有指数：股票页加入自选后与全球页共用 THS 分时源
        MarketDataService.thsCodeOf(symbol)?.let { return withApproxAvg(fetchThsIntraday(it)) }
        // 港股：hk07709 → 腾讯港股分时接口（新浪/Yahoo 均不支持港股 ETF 分时）
        if (symbol.startsWith("hk", ignoreCase = true)) {
            val hkCode = symbol.removePrefix("hk").removePrefix("HK")
            val pts = fetchHkIntraday(hkCode)
            if (pts.isNotEmpty()) return withApproxAvg(pts)
            // 腾讯失败时 fallback 到 Yahoo Finance
            return withApproxAvg(fetchYahooIntraday("$hkCode.HK"))
        }
        // 美股：腾讯 us* 分时（当日 "HHMM 价 累计量"，date 为美东交易日）；新浪无个股分时
        if (isStockSymbol(symbol) && stockMarketOf(symbol) == "US")
            return withApproxAvg(fetchTencentUsMinute(symbol))
        val oneMin = fetchSinaKline(symbol, scale = 1, datalen = 600, silent = silent)
        if (oneMin.isNotEmpty()) return withApproxAvg(oneMin)
        return withApproxAvg(fetchSinaKline(symbol, scale = 5, datalen = 288, silent = silent))
    }

    fun getFutureIntraday(symbol: String): List<ChartPoint> {
        val normalized = normalizeFuture(symbol)
        val pts = if (normalized.startsWith("nf_")) {
            // 新浪期货分时不带成交额，withApproxAvg 用收盘价按量加权近似均价
            fetchDomesticFutureMinLine(normalized.removePrefix("nf_"))
        } else {
            fetchGlobalFutureMinLine(normalized.removePrefix("hf_"))
        }
        return withApproxAvg(pts)
    }

    fun getGlobalIntraday(yahooSymbol: String): List<ChartPoint> {
        // 同花顺自有指数：只有同花顺分时源
        MarketDataService.thsCodeOf(yahooSymbol)?.let { return withApproxAvg(fetchThsIntraday(it)) }
        val sinaSymbol = CN_SINA_MAP[yahooSymbol]
        if (sinaSymbol != null) {
            val pts = fetchSinaKline(sinaSymbol, scale = 1, datalen = 600)
            return withApproxAvg(if (pts.isNotEmpty()) pts else fetchSinaKline(sinaSymbol, scale = 5, datalen = 288))
        }
        // 恒生科技：Yahoo 图表接口对 ^HSTECH 直接报 Not Found，HSTECH.HK 全天仅约十几个点，
        // 改走腾讯港股分时源（与港股 ETF 同接口），失败再回退 Yahoo
        if (yahooSymbol == "^HSTECH") {
            val pts = fetchHkIntraday("HSTECH")
            if (pts.isNotEmpty()) return withApproxAvg(pts)
        }
        // 恒生指数：东财无指数码、Yahoo 大陆不可达，腾讯 hkHSI 全程有数（实测 1 分钟粒度）
        if (yahooSymbol == "^HSI") {
            val pts = fetchHkIntraday("HSI")
            if (pts.isNotEmpty()) return withApproxAvg(pts)
        }
        // ^VIX：CBOE 官方分时（东财无代码，Yahoo 大陆不可达，腾讯 usVIX 是冻结死数据）。
        // 该源的 volume 是期权成交张数，与指数均价无关，不参与均价线
        if (yahooSymbol == "^VIX") {
            val pts = fetchCboeVixIntraday()
            if (pts.size >= 2) return pts
        }
        // 美股三大/纳指100：腾讯美指分钟线（大陆可达）。休市仅回 1 个点，<2 视为不可用继续落
        // 东财，避免可达环境反而丢掉全时段曲线；东财也不可用时仍可看到上一交易日或盘中曲线
        TC_GLOBAL_MINUTE[yahooSymbol]?.let { code ->
            val pts = fetchTencentGlobalIndexIntraday(code)
            if (pts.size >= 2) return withApproxAvg(pts)
        }
        // 全球指数东财主源（大陆网络 Yahoo 不可达）；东财无代码或失败仍落备用源
        if (System.currentTimeMillis() >= emIntradayRetryAt) {
            MarketDataService.emIndexChartCode(yahooSymbol)?.let { code ->
                val pts = fetchEmIndexIntraday(code)
                if (pts.isNotEmpty()) {
                    emIntradayRetryAt = 0L
                    return withApproxAvg(pts)
                }
                emIntradayRetryAt = System.currentTimeMillis() + 60_000
            }
        }
        // 美股指数分时兜底：百度股市通 1 分钟线。东财被重置时新浪 .INX/.DJI 只有延迟半小时的
        // 5 分钟源，道指/标普会停在开盘后不久；百度与盘面同步，保持 1 分钟粒度
        BAIDU_US_INDEX_MINUTE[yahooSymbol]?.let { code ->
            val pts = fetchBaiduUsIndexIntraday(code)
            if (pts.size >= 2) return withApproxAvg(pts)
        }
        // 分时兜底：新浪环球指数分钟线（大陆可达，1 分钟粒度，东财/Yahoo 同时不可用时的主用备源）
        SINA_GI_MINUTE[yahooSymbol]?.let { code ->
            val pts = fetchSinaGlobalMinute(code)
            if (pts.isNotEmpty()) return withApproxAvg(pts)
        }
        // 分时兜底：新浪美股指数分钟线（仅取最后一个交易日；休市时仍能看到上一交易日全程）。
        // 优先 1 分钟，接口不支持时退 5 分钟——腾讯美指分时只回 1 个点、东财被网络重置时靠它兜底。
        // 注意 .INX/.DJI 的 type=1 只维护到 2020 年，日期不新于 5 分钟源时弃用，避免画成历史数据
        SINA_US_MINUTE[yahooSymbol]?.let { code ->
            val five = fetchSinaUsIndexMinute(code, type = 5)
            val one = fetchSinaUsIndexMinute(code, type = 1)
                .takeIf { it.isNotEmpty() && (five.isEmpty() || it.last().time >= five.last().time - 86_400) }
            val pts = one ?: five
            if (pts.isNotEmpty()) return withApproxAvg(pts)
        }
        return withApproxAvg(fetchYahooIntraday(yahooSymbol))
    }

    /**
     * 加密日内分时：滚动 24 小时窗口，与行情表 24h 涨跌幅 / 24h 最高最低同口径。
     * 1 分钟线单次最多 1000 根（约 16.7 小时），需按时间分页补齐 24 小时；
     * 分页不可用（源忽略 endTime 等）时退回 5 分钟粒度一次取满整窗口。
     */
    fun getCryptoIntraday(symbol: String): List<ChartPoint> {
        val pair = MarketDataService.normCryptoSymbol(symbol)
        val startSec = System.currentTimeMillis() / 1000 / 60 * 60 - 24 * 3600
        val pts = fetchCryptoIntradayBitget(pair, startSec)
        if (pts.isNotEmpty()) return pts
        return fetchCryptoIntradayGate(pair, startSec)
    }

    private fun fetchCryptoIntradayBitget(pair: String, startSec: Long): List<ChartPoint> {
        val page1 = fetchCryptoCandlesBitget(pair, "1min", 1000)
        if (page1.isEmpty()) return emptyList()
        val merged = if (page1.first().time > startSec) {
            val page2 = fetchCryptoCandlesBitget(pair, "1min", 1000,
                endTimeMs = page1.first().time * 1000 - 1_000)
            (page2 + page1).distinctBy { it.time }.sortedBy { it.time }
        } else page1
        val window = merged.filter { it.time >= startSec }
        if (window.isNotEmpty() && window.first().time <= startSec + 60) return window
        return fetchCryptoCandlesBitget(pair, "5min", 1000)
            .filter { it.time >= startSec }
            .ifEmpty { window }
    }

    private fun fetchCryptoIntradayGate(pair: String, startSec: Long): List<ChartPoint> {
        val toSec = System.currentTimeMillis() / 1000 / 60 * 60
        val page1 = fetchCryptoCandlesGate(pair, "1m", 1000,
            fromSec = toSec - 999 * 60, toSec = toSec)
        if (page1.isEmpty()) return emptyList()
        val merged = if (page1.first().time > startSec) {
            val to2 = page1.first().time - 60
            val page2 = fetchCryptoCandlesGate(pair, "1m", 1000,
                fromSec = to2 - 999 * 60, toSec = to2)
            (page2 + page1).distinctBy { it.time }.sortedBy { it.time }
        } else page1
        val window = merged.filter { it.time >= startSec }
        if (window.isNotEmpty() && window.first().time <= startSec + 60) return window
        return fetchCryptoCandlesGate(pair, "5m", 1000, fromSec = startSec, toSec = toSec)
            .filter { it.time >= startSec }
            .ifEmpty { window }
    }

    /** 该标的的指定日期分时是否可查（目前支持 A 股与加密货币） */
    fun supportsIntradayLookup(symbol: String): Boolean {
        val s = symbol.trim()
        return s.matches(Regex("""^(sh|sz|bj)\d{6}$""", RegexOption.IGNORE_CASE)) || s.contains("_")
    }

    // ── 指定日期分时缓存：录价/改日期/开弹层都会触发查询，短时复用避免重复拉取；
    //    失败后短冷却（期内不发请求），已有成功数据时失败不覆盖、继续沿用旧数据 ──
    private class IntradayEntry(val points: List<ChartPoint>?, val at: Long)
    private val intradayCache = java.util.concurrent.ConcurrentHashMap<String, IntradayEntry>()
    private const val INTRADAY_TTL_TODAY_MS = 60_000L
    private const val INTRADAY_TTL_PAST_MS = 30 * 60_000L
    private const val INTRADAY_FAIL_COOLDOWN_MS = 30_000L

    /**
     * 指定交易日的分钟走势，用于按成交价定位交易时间（首个价格触及时刻）。
     * A 股（沪深北）东财分钟 K 为主：1 分钟线仅保留近几个交易日，超出范围回退 5 分钟线（约一个月）；
     * 东财失败/无数据时用腾讯分钟线兜底（只覆盖最近约 320 分钟，多用于当日）。
     * 加密货币走 Gate.io 1m；其他市场暂无可用的指定日期分时源。
     * 返回 null 表示请求失败（可重试）；空列表表示该日无数据或不支持的市场。
     */
    fun getIntradayForDate(symbol: String, date: LocalDate): List<ChartPoint>? {
        val s = symbol.trim()
        val key = "$s|$date"
        val now = System.currentTimeMillis()
        val today = LocalDate.now(ZoneId.of("Asia/Shanghai"))
        val cached = intradayCache[key]
        if (cached != null) {
            val ttl = when {
                cached.points == null -> INTRADAY_FAIL_COOLDOWN_MS
                date >= today -> INTRADAY_TTL_TODAY_MS
                else -> INTRADAY_TTL_PAST_MS
            }
            if (now - cached.at < ttl) return cached.points
        }
        val points = fetchIntradayForDate(s, date)
        if (points == null && cached?.points != null) {
            intradayCache[key] = IntradayEntry(cached.points, now)
            return cached.points
        }
        intradayCache[key] = IntradayEntry(points, now)
        return points
    }

    private fun fetchIntradayForDate(s: String, date: LocalDate): List<ChartPoint>? = when {
        s.matches(Regex("""^(sh|sz|bj)\d{6}$""", RegexOption.IGNORE_CASE)) -> {
            val secid = (if (s.startsWith("sh", ignoreCase = true)) "1." else "0.") + s.substring(2)
            val fine = fetchEmMinuteKline(secid, date, klt = 1)
            val em = when {
                fine == null -> null
                fine.isNotEmpty() -> fine
                else -> fetchEmMinuteKline(secid, date, klt = 5)
            }
            if (em.isNullOrEmpty())
                fetchTencentMinuteForDay(s, date)?.takeIf { it.isNotEmpty() } ?: em
            else em
        }
        s.contains("_") -> fetchGateMinuteForDay(MarketDataService.normCryptoSymbol(s), date)
        else -> emptyList()
    }

    /**
     * 腾讯分钟线兜底：m1 返回最近约 320 分钟（当日 + 前一交易日尾盘），
     * 东财被限流/断连时仍可定位当日时间。
     * 返回 null 表示请求失败；空列表表示接口可用但该日无数据（超出窗口或非交易日）。
     */
    private fun fetchTencentMinuteForDay(symbol: String, date: LocalDate): List<ChartPoint>? {
        val sym = symbol.trim().lowercase()
        val raw = HttpUtil.get(
            "https://ifzq.gtimg.cn/appstock/app/kline/mkline?param=$sym,m1,,320",
            referer = "https://gu.qq.com/", label = "腾讯1分钟K($sym)"
        ) ?: return null
        return try {
            val node = JSONObject(raw).optJSONObject("data")
                ?.optJSONObject(sym) ?: return emptyList()
            val rows = node.optJSONArray("m1") ?: return emptyList()
            val zone = ZoneId.of("Asia/Shanghai")
            val fmt = DateTimeFormatter.ofPattern("yyyyMMddHHmm")
            val ymd = date.format(DateTimeFormatter.BASIC_ISO_DATE)
            val list = ArrayList<ChartPoint>()
            for (i in 0 until rows.length()) {
                val f = rows.optJSONArray(i) ?: continue
                val t = f.optString(0, "")
                if (t.length != 12 || !t.startsWith(ymd)) continue
                val close = f.optString(2, "").toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                val ts = runCatching {
                    LocalDateTime.parse(t, fmt).atZone(zone).toInstant().epochSecond
                }.getOrNull() ?: continue
                list.add(ChartPoint(
                    time   = ts,
                    value  = close,
                    open   = f.optString(1, "").toDoubleOrNull() ?: Double.NaN,
                    high   = f.optString(3, "").toDoubleOrNull() ?: Double.NaN,
                    low    = f.optString(4, "").toDoubleOrNull() ?: Double.NaN,
                    volume = f.optString(5, "").toDoubleOrNull() ?: Double.NaN
                ))
            }
            list.sortedBy { it.time }
        } catch (_: Exception) {
            null
        }
    }

    /** 东财分钟 K：klt=1/5；返回 null 表示请求或解析失败（可重试），空列表表示该日无数据 */
    private fun fetchEmMinuteKline(secid: String, date: LocalDate, klt: Int): List<ChartPoint>? {
        val ymd = date.format(DateTimeFormatter.BASIC_ISO_DATE)
        val url = "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=$secid" +
            "&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57" +
            "&klt=$klt&fqt=1&beg=$ymd&end=$ymd&lmt=600"
        val raw = emGet(url, "东财${klt}分钟K($secid)") ?: return null
        val zone = ZoneId.of("Asia/Shanghai")
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
        return try {
            val data = JSONObject(raw).optJSONObject("data") ?: return emptyList()
            val klines = data.optJSONArray("klines") ?: return emptyList()
            val list = ArrayList<ChartPoint>(klines.length())
            for (i in 0 until klines.length()) {
                val f = klines.optString(i, "").split(',')
                if (f.size < 6) continue
                val close = f[2].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                val ts = runCatching {
                    LocalDateTime.parse(f[0], fmt).atZone(zone).toInstant().epochSecond
                }.getOrNull() ?: continue
                list.add(ChartPoint(
                    time   = ts,
                    value  = close,
                    open   = f[1].toDoubleOrNull() ?: Double.NaN,
                    high   = f[3].toDoubleOrNull() ?: Double.NaN,
                    low    = f[4].toDoubleOrNull() ?: Double.NaN,
                    volume = f[5].toDoubleOrNull() ?: Double.NaN
                ))
            }
            list.sortedBy { it.time }
        } catch (_: Exception) {
            null
        }
    }

    /** Gate.io 1 分钟线：取上海时区某一天 [0点, 当日或当前时刻]，单次 1000 点，分两页覆盖全天 */
    private fun fetchGateMinuteForDay(pair: String, date: LocalDate): List<ChartPoint> {
        val zone = ZoneId.of("Asia/Shanghai")
        val startSec = date.atStartOfDay(zone).toEpochSecond()
        val dayEnd = date.plusDays(1).atStartOfDay(zone).toEpochSecond() - 60
        val endSec = minOf(dayEnd, System.currentTimeMillis() / 1000 / 60 * 60)
        if (endSec <= startSec) return emptyList()
        val page1 = fetchCryptoCandlesGate(pair, "1m", 1000,
            fromSec = maxOf(startSec, endSec - 999 * 60), toSec = endSec)
        if (page1.isEmpty()) return emptyList()
        val merged = if (page1.first().time > startSec) {
            val to2 = page1.first().time - 60
            val page2 = fetchCryptoCandlesGate(pair, "1m", 1000,
                fromSec = maxOf(startSec, to2 - 999 * 60), toSec = to2)
            (page2 + page1).distinctBy { it.time }.sortedBy { it.time }
        } else page1
        return merged.filter { it.time in startSec..dayEnd }
    }

    /**
     * 历史 K 线（日/周/月，股票另支持 30/60/120 分钟与季/年），供图表面板切换周期使用。
     * @param symbol  A 股 "sh600519"，全球指数 "^GSPC"，期货 "nf_IF0"/"hf_NQ"，基金 "fund_161725"（暂不支持）
     * @param period  "daily" | "weekly" | "monthly" | "m30" | "m60" | "m120" | "quarterly" | "yearly"
     * @param count   数据点数量
     */
    fun getHistoryKLine(symbol: String, period: String, count: Int): List<ChartPoint> {
        // 同花顺自有指数：按年归档日线，周/月/季/年本地重采样
        MarketDataService.thsCodeOf(symbol)?.let { code ->
            return resampleDaily(fetchThsDaily(code, period, count), period, count)
        }
        // 美股：日K 腾讯复权优先（雪球/东财/新浪降级），周/月/季/年本地重采样
        if (isStockSymbol(symbol) && stockMarketOf(symbol) == "US")
            return getUsStockHistoryKLine(symbol, period, count)
        // 股票扩展周期单独分流，避免影响指数/期货/基金/加密的既有路径
        if (period in STOCK_EXTRA_PERIODS) return getStockHistoryKLine(symbol, period, count)
        // 期货（国内/外盘）→ 新浪期货日K接口；周/月无原生接口，本地重采样
        if (symbol.startsWith("nf_", true) || symbol.startsWith("hf_", true)) {
            val normalized = normalizeFuture(symbol)
            val daily = if (normalized.startsWith("nf_"))
                fetchDomesticFutureDailyHistory(normalized.removePrefix("nf_"))
            else
                fetchGlobalFutureDailyHistory(normalized.removePrefix("hf_"))
            return resampleDaily(daily, period, count)
        }
        // 加密交易对（"BTC_USDT" 带下划线）→ Bitget 日K，备源 Gate.io；周/月本地重采样。
        // 注意：加密日K按 UTC 日切，与图表上海时区显示存在固定 8h 偏移，属币种本身属性
        if (symbol.contains("_")) {
            val pair = MarketDataService.normCryptoSymbol(symbol)
            val daily = fetchCryptoCandlesBitget(pair, "1day", 1000)
                .ifEmpty { fetchCryptoCandlesGate(pair, "1d", 1000) }
            return resampleDaily(daily, period, count)
        }
        // 港股：hk07709 → 腾讯 newfqkline 接口，fallback Yahoo Finance
        if (symbol.startsWith("hk", ignoreCase = true)) {
            val hkCode = symbol.removePrefix("hk").removePrefix("HK")
            val pts = fetchHkHistory(hkCode, period, count)
            if (pts.isNotEmpty()) return pts
            val yahooInterval = when (period) { "daily" -> "1d"; "weekly" -> "1wk"; "monthly" -> "1mo"; else -> "1d" }
            val yahooRange    = when (period) { "daily" -> "3mo"; "weekly" -> "1y"; "monthly" -> "5y"; else -> "3mo" }
            return fetchYahooHistory("$hkCode.HK", yahooInterval, yahooRange, count)
        }
        // 基金（纯数字代码，如 "017437"）→ 天天基金净值历史，resample 到日/周/月
        if (symbol.all { it.isDigit() } && symbol.length == 6) {
            val daily = fetchFundNavHistory(symbol)
            if (daily.isNotEmpty()) return resampleDaily(daily, period, count)
            // fallback：部分场内 ETF 有 K 线
            val prefixed = if (symbol.startsWith("6")) "sh$symbol" else "sz$symbol"
            val pts = fetchTencentAShareHistory(prefixed, period, count)
            if (pts.isNotEmpty()) return pts
            val scale = when (period) { "daily" -> 240; "weekly" -> 1200; "monthly" -> 5000; else -> 240 }
            return fetchSinaKlineHistory(prefixed, scale, count)
        }
        // A 股（含北交所 bj）/ 国内指数 → 腾讯 qfq（前复权，避免分红拆分断层），fallback 新浪
        if (symbol.startsWith("sh") || symbol.startsWith("sz") || symbol.startsWith("bj")) {
            val pts = fetchTencentAShareHistory(symbol, period, count)
            if (pts.isNotEmpty()) return pts
            val scale = when (period) { "daily" -> 240; "weekly" -> 1200; "monthly" -> 5000; else -> 240 }
            return fetchSinaKlineHistory(symbol, scale, count)
        }
        // A 股指数（Yahoo symbol → Sina）
        val sinaSymbol = CN_SINA_MAP[symbol]
        if (sinaSymbol != null) {
            val pts = fetchTencentAShareHistory(sinaSymbol, period, count)
            if (pts.isNotEmpty()) return pts
            val scale = when (period) { "daily" -> 240; "weekly" -> 1200; "monthly" -> 5000; else -> 240 }
            return fetchSinaKlineHistory(sinaSymbol, scale, count)
        }
        // 恒生科技：Yahoo HSTECH.HK 历史几乎无数据（5 年日K仅 1 条），
        // 改走腾讯 hkHSTECH（日K可完整回溯 2020-07 指数发布），失败再回退 Yahoo
        if (symbol == "^HSTECH") {
            val pts = fetchHkHistory("HSTECH", period, count)
            if (pts.isNotEmpty()) return pts
        }
        // ^IXIC 纳斯达克综合：东财无指数码、Yahoo 图表大陆不可达 → 腾讯美指 K 线（日/周/月原生），失败落 Yahoo
        TC_GLOBAL_KLINE[symbol]?.let { code ->
            val pts = fetchTencentGlobalIndexHistory(code, period, count)
            if (pts.isNotEmpty()) return pts
        }
        // 全球指数东财 K 线主源（日/周/月原生周期）；东财无代码或失败仍落 Yahoo
        MarketDataService.emIndexChartCode(symbol)?.let { code ->
            val pts = fetchEmIndexHistory(code, period, count)
            if (pts.isNotEmpty()) return pts
        }
        // 全球指数 → Yahoo Finance
        // 不能用 max：历史超长的指数超过 Yahoo 单次约 1000 条限制会静默降频
        // 日K: 5y ≈ 1260条；周K: 10y ≈ 520条；月K: 10y ≈ 120条，均安全
        val yahooRange = when (period) {
            "daily"   -> "5y"
            "weekly"  -> "10y"
            "monthly" -> "10y"
            else      -> "5y"
        }
        val yahooInterval = when (period) {
            "daily"   -> "1d"
            "weekly"  -> "1wk"
            "monthly" -> "1mo"
            else      -> "1d"
        }
        return fetchYahooHistory(symbol, yahooInterval, yahooRange, count)
    }

    // ── 股票扩展周期 / 五日分时 ─────────────────────────────────────────

    /** 是否为股票（A 股/北交所/港股/美股），用于隔离非股票图表的周期控件 */
    fun isStockSymbol(symbol: String): Boolean {
        val s = symbol.trim()
        if (s.isEmpty() || s.startsWith("^") || s.contains("_")) return false
        if (s.startsWith("fund_", ignoreCase = true) || s.equals("__pnl__", ignoreCase = true)) return false
        if (s.matches(Regex("""^(sh|sz|bj)\d{6}$""", RegexOption.IGNORE_CASE))) return true
        if (s.matches(Regex("""^hk\d{4,5}$""", RegexOption.IGNORE_CASE))) return true
        return s.matches(Regex("""^[A-Z][A-Z0-9.-]{0,9}$""", RegexOption.IGNORE_CASE))
    }

    /** 股票所属市场：CN（沪深北）、HK、US */
    fun stockMarketOf(symbol: String): String {
        val s = symbol.trim()
        return when {
            // 同花顺自有指数（883404.THS 等）按 A 股时段与上海时区处理
            s.endsWith(".THS", ignoreCase = true) -> "CN"
            s.startsWith("hk", ignoreCase = true) && s.length > 2 -> "HK"
            s.startsWith("sh", ignoreCase = true) ||
                s.startsWith("sz", ignoreCase = true) ||
                s.startsWith("bj", ignoreCase = true) -> "CN"
            else -> "US"
        }
    }

    /** 交易所所在 IANA 时区（图表时间轴按标的性质换算用）；未知市场返回空串 */
    fun marketZoneOf(market: String): String = when (market) {
        "CN" -> "Asia/Shanghai"
        "HK" -> "Asia/Hong_Kong"
        "US" -> "America/New_York"
        else -> ""
    }

    /** 五日分时：A 股/港股走腾讯 5 日源，美股走新浪 5 分钟线；同花顺指数无五日源 */
    fun stockSupportsFiveDay(symbol: String): Boolean =
        isStockSymbol(symbol) && !symbol.endsWith(".THS", ignoreCase = true)

    /** 分钟 K 本期仅支持 A 股（港股分钟源未稳定验证，美股本期不做，同花顺指数亦不支持） */
    fun stockSupportsMinuteK(symbol: String): Boolean =
        isStockSymbol(symbol) && !symbol.endsWith(".THS", ignoreCase = true) &&
            stockMarketOf(symbol) == "CN"

    /** 季 K / 年 K：A 股/港股/美股均支持（美股由日K重采样） */
    fun stockSupportsQuarterYear(symbol: String): Boolean =
        isStockSymbol(symbol)

    /** 分时是否需要实时刷新：按各市场交易时段，美股仅常规时段（盘前/盘后分时保持静止） */
    fun isIntradayRefreshOpen(market: String): Boolean = when (market) {
        "US" -> MarketDataService.currentUsSession() == MarketDataService.UsSession.REGULAR
        "HK" -> com.stocklite.plugin.util.MarketTimeUtil.isHkMarketOpen()
        else -> com.stocklite.plugin.util.MarketTimeUtil.isStockMarketOpen()
    }

    /**
     * 五日分时：最近 5 个交易日的分钟曲线拼接。
     * A 股/港股主源腾讯 day/query（一次拿到 5 日、每日 prec 与累计量额），A 股失败时用新浪 5 分钟线兜底；
     * 美股腾讯无 5 日接口，改用新浪 5 分钟线（type=5，约 13 个交易日跨度）。
     */
    fun getStockFiveDayIntraday(symbol: String): List<ChartPoint> {
        if (!stockSupportsFiveDay(symbol)) return emptyList()
        val now = System.currentTimeMillis()
        fiveDayCache[symbol]?.let { (at, pts) ->
            if (now - at <= FIVE_DAY_CACHE_MS) return pts
        }
        val market = stockMarketOf(symbol)
        val pts = if (market == "US") fetchSinaUsFiveDay(symbol)
                  else fetchTencentFiveDay(symbol, market).ifEmpty {
                      if (market == "CN") fetchSinaFiveDay(symbol) else emptyList()
                  }
        if (pts.isNotEmpty()) fiveDayCache[symbol] = now to pts
        return pts
    }

    private fun getStockHistoryKLine(symbol: String, period: String, count: Int): List<ChartPoint> {
        if (!isStockSymbol(symbol)) return emptyList()
        return when (stockMarketOf(symbol)) {
            "CN" -> when (period) {
                // 新浪分钟量是股，统一成 A 股 K 线常用的“手”，与腾讯日/周/月/季/年口径一致
                "m30"  -> fetchSinaKlineHistory(symbol, 30, 1000).toLots()
                "m60"  -> fetchSinaKlineHistory(symbol, 60, 800).toLots()
                "m120" -> fetchSinaKlineHistory(symbol, 120, 400).toLots()
                "quarterly" -> fetchTencentAShareHistory(symbol, "quarterly", count).ifEmpty {
                    resampleDaily(fetchSinaKlineHistory(symbol, 240, 2000), "quarterly", count)
                }
                "yearly" -> fetchTencentAShareHistory(symbol, "yearly", count).ifEmpty {
                    resampleDaily(fetchSinaKlineHistory(symbol, 240, 2000), "yearly", count)
                }
                else -> emptyList()
            }
            "HK" -> {
                val code = symbol.removePrefix("hk").removePrefix("HK")
                when (period) {
                    "quarterly", "yearly" -> {
                        val native = fetchHkHistory(code, period, count)
                        if (native.isNotEmpty()) native
                        else if (period == "quarterly") {
                            fetchYahooHistory("$code.HK", "3mo", "10y", count).takeLast(count)
                        } else {
                            resampleDaily(
                                fetchYahooHistory("$code.HK", "1mo", "10y", 300),
                                "yearly", count
                            )
                        }
                    }
                    else -> emptyList()
                }
            }
            else -> emptyList()
        }
    }

    /**
     * 腾讯五日分时。data 数组按“新→旧”返回；每日 rows 为 "HHMM price 累计量 累计额"。
     * A 股需过滤 15:00–15:30 盘后行并裁掉午休；港股按 09:30–12:00 / 13:00–16:00。
     */
    private fun fetchTencentFiveDay(symbol: String, market: String): List<ChartPoint> {
        val raw = HttpUtil.get(
            "https://web.ifzq.gtimg.cn/appstock/app/day/query?code=$symbol",
            referer = "https://gu.qq.com",
            label = "五日分时"
        ) ?: return emptyList()
        return try {
            val days = JSONObject(raw).optJSONObject("data")
                ?.optJSONObject(symbol)?.optJSONArray("data") ?: return emptyList()
            val zone = if (market == "HK") ZoneId.of("Asia/Hong_Kong") else ZoneId.of("Asia/Shanghai")
            val out = mutableListOf<ChartPoint>()
            var prevClose = Double.NaN
            for (i in days.length() - 1 downTo 0) {
                val day = days.optJSONObject(i) ?: continue
                val dateStr = day.optString("date", "")
                val date = runCatching {
                    LocalDate.parse(dateStr, DateTimeFormatter.BASIC_ISO_DATE)
                }.getOrNull() ?: continue
                val dayPrec = day.optString("prec", "").toDoubleOrNull()
                    ?.takeIf { it > 0 } ?: prevClose
                val rows = day.optJSONArray("data") ?: continue
                val dayPoints = mutableListOf<ChartPoint>()
                var prevCumVol = 0.0
                for (j in 0 until rows.length()) {
                    val parts = rows.optString(j, "").trim().split(Regex("\\s+"))
                    if (parts.size < 2) continue
                    val hm = parts[0]
                    if (hm.length != 4) continue
                    val hh = hm.take(2).toIntOrNull() ?: continue
                    val mm = hm.takeLast(2).toIntOrNull() ?: continue
                    val minute = hh * 60 + mm
                    val inSession = if (market == "HK") {
                        (minute in 570..720) || (minute in 780..960)
                    } else {
                        (minute in 570..690) || (minute in 780..900)
                    }
                    if (!inSession) continue
                    val price = parts[1].toDoubleOrNull() ?: continue
                    if (price <= 0) continue
                    val cumVol = parts.getOrNull(2)?.toDoubleOrNull() ?: Double.NaN
                    val cumAmount = parts.getOrNull(3)?.toDoubleOrNull() ?: Double.NaN
                    val vol = if (cumVol.isFinite()) {
                        (cumVol - prevCumVol).coerceAtLeast(0.0)
                    } else Double.NaN
                    if (cumVol.isFinite()) prevCumVol = cumVol
                    // A 股累计量单位是“手”（×100 股），港股是股，均价需按实际股数换算
                    val avg = if (cumVol.isFinite() && cumVol > 0 && cumAmount.isFinite()) {
                        cumAmount / (if (market == "CN") cumVol * 100.0 else cumVol)
                    } else Double.NaN
                    val ts = LocalDateTime.of(date, LocalTime.of(hh, mm))
                        .atZone(zone).toInstant().epochSecond
                    dayPoints.add(ChartPoint(ts, price, volume = vol, avg = avg, prec = dayPrec))
                }
                if (dayPoints.isNotEmpty()) {
                    // 均价按日独立累计；自选里的指数同样会给出非元/股口径的成交额
                    out.addAll(withApproxAvg(dayPoints))
                    prevClose = dayPoints.last().value
                }
            }
            out.sortedBy { it.time }
        } catch (_: Exception) { emptyList() }
    }

    /** 新浪 A 股分钟量由股换算为手，避免与腾讯日/周/月/季/年 K 线量口径相差 100 倍 */
    private fun List<ChartPoint>.toLots(): List<ChartPoint> = map { p ->
        if (p.volume.isFinite()) p.copy(volume = p.volume / 100.0) else p
    }

    /** 五日分时兜底：新浪 5 分钟线取最近 6 日，前一日最后收盘作为首日昨收（仅 A 股） */
    private fun fetchSinaFiveDay(symbol: String): List<ChartPoint> {
        val bars = fetchSinaKlineHistory(symbol, 5, 800)
        if (bars.isEmpty()) return emptyList()
        val zone = ZoneId.of("Asia/Shanghai")
        val byDay = bars.groupBy { Instant.ofEpochSecond(it.time).atZone(zone).toLocalDate() }
        val days = byDay.keys.sorted().takeLast(6)
        if (days.size < 2) return emptyList()
        val out = mutableListOf<ChartPoint>()
        for (i in 1 until days.size) {
            val dayBars = byDay[days[i]] ?: continue
            val prec = byDay[days[i - 1]]?.lastOrNull()?.value ?: Double.NaN
            for (p in dayBars) {
                // 新浪 volume 为股，统一成 A 股常用的“手”，与腾讯五日源口径一致
                out.add(p.copy(
                    volume = if (p.volume.isFinite()) p.volume / 100.0 else Double.NaN,
                    prec = prec
                ))
            }
        }
        return out.sortedBy { it.time }
    }

    // ── 美股分时（腾讯 usMinute）与日K（腾讯前复权优先，雪球/东财/新浪降级）──

    private val US_EASTERN = ZoneId.of("America/New_York")
    private val EM_TOKEN = "D43BF722C8E33BDC906FB84D85E326E8"

    /** 雪球匿名令牌（首页 Set-Cookie），半小时复用；API 报错时强制刷新 */
    private const val XQ_COOKIE_TTL_MS = 30 * 60_000L
    @Volatile private var xqCookie: String = ""
    @Volatile private var xqCookieAt = 0L
    private val xqCookieLock = Any()

    private fun xueqiuCookie(force: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!force && xqCookie.isNotEmpty() && now - xqCookieAt < XQ_COOKIE_TTL_MS) return xqCookie
        synchronized(xqCookieLock) {
            if (!force && xqCookie.isNotEmpty() &&
                System.currentTimeMillis() - xqCookieAt < XQ_COOKIE_TTL_MS) return xqCookie
            val pairs = HttpUtil.fetchSetCookies("https://xueqiu.com/")
                .map { it.substringBefore(';').trim() }
                .filter { it.contains('=') && !it.startsWith("xq_is_login") && !it.startsWith("remember") }
            if (pairs.isNotEmpty()) {
                xqCookie = pairs.joinToString("; ")
                xqCookieAt = System.currentTimeMillis()
            }
            return xqCookie
        }
    }

    /**
     * 雪球美股日K：type=before 前复权，反向拆股的杠杆/做空 ETF（如 SOXS）不出现价格断层。
     * 匿名令牌来自首页 Set-Cookie；令牌失效（400016 或空 items）时刷新令牌重试一次。
     */
    private fun fetchXueqiuUsDailyKline(ticker: String): List<ChartPoint> {
        for (attempt in 0..1) {
            val cookie = xueqiuCookie(force = attempt > 0)
            if (cookie.isEmpty()) return emptyList()
            val url = "https://stock.xueqiu.com/v5/stock/chart/kline.json" +
                "?symbol=${URLEncoder.encode(ticker, "UTF-8")}" +
                "&begin=${System.currentTimeMillis()}&period=day&type=before&count=-5000&indicator=kline"
            val (code, body) = HttpUtil.getWithStatus(
                url, referer = "https://xueqiu.com/S/$ticker",
                headers = mapOf("Cookie" to cookie), label = "美股日K-雪球", silent = true
            )
            if (code != 200 || body == null) continue
            val pts = parseXueqiuUsKline(body)
            if (pts.isNotEmpty()) return dropAdjustedSpikes(pts)
        }
        return emptyList()
    }

    /** 雪球日K解析（与网络解耦，便于单测）：timestamp 为纽约零点的毫秒时间戳 */
    internal fun parseXueqiuUsKline(raw: String): List<ChartPoint> {
        val data = try { JSONObject(raw).optJSONObject("data") } catch (_: Exception) { null }
            ?: return emptyList()
        val cols = data.optJSONArray("column") ?: return emptyList()
        val items = data.optJSONArray("item") ?: return emptyList()
        val idx = HashMap<String, Int>(cols.length())
        for (i in 0 until cols.length()) idx[cols.optString(i)] = i
        val iTs = idx["timestamp"] ?: -1
        val iClose = idx["close"] ?: -1
        if (iTs < 0 || iClose < 0) return emptyList()
        val iOpen = idx["open"] ?: -1
        val iHigh = idx["high"] ?: -1
        val iLow = idx["low"] ?: -1
        val iVol = idx["volume"] ?: -1
        val sh = ZoneId.of("Asia/Shanghai")
        val out = ArrayList<ChartPoint>(items.length())
        for (i in 0 until items.length()) {
            val row = items.optJSONArray(i) ?: continue
            val ms = row.optDouble(iTs, Double.NaN)
            if (!ms.isFinite() || ms <= 0) continue
            val close = row.optDouble(iClose, Double.NaN)
            if (!(close > 0)) continue
            fun num(at: Int) =
                if (at >= 0) row.optDouble(at, Double.NaN).takeIf { it.isFinite() && it > 0 } ?: Double.NaN
                else Double.NaN
            val date = Instant.ofEpochMilli(ms.toLong()).atZone(US_EASTERN).toLocalDate()
            out.add(ChartPoint(
                date.atStartOfDay(sh).toEpochSecond(), close,
                num(iOpen), num(iHigh), num(iLow), num(iVol)
            ))
        }
        return out.sortedBy { it.time }
    }

    /** 前复权偶有拆股因子错配的单根尖刺（与前一日 3 倍以上跳变、次日又回落），剔除以免拉爆坐标 */
    internal fun dropAdjustedSpikes(points: List<ChartPoint>): List<ChartPoint> {
        if (points.size < 3) return points
        val drop = BooleanArray(points.size)
        for (i in 1 until points.size - 1) {
            val prev = points[i - 1].value
            val cur = points[i].value
            val next = points[i + 1].value
            if (prev <= 0 || next <= 0 || cur <= 0) continue
            val deviated = cur / prev > 3.0 || cur / prev < 1.0 / 3.0
            val reverted = kotlin.math.abs(next / prev - 1.0) < 0.5
            if (deviated && reverted) drop[i] = true
        }
        return points.filterIndexed { i, _ -> !drop[i] }
    }

    /**
     * 腾讯美股分时：data.us<代码>.data 下 date=yyyyMMdd（美东交易日），
     * data 数组为 "HHMM 价 累计量(股)"，按纽约时间还原时间戳并差分出每分钟成交量。
     */
    private fun fetchTencentUsMinute(symbol: String): List<ChartPoint> {
        val ticker = MarketDataService.normalizeUsSymbol(symbol)
        val raw = HttpUtil.get("https://web.ifzq.gtimg.cn/appstock/app/usMinute/query?code=us$ticker",
            referer = "https://gu.qq.com", label = "美股分时") ?: return emptyList()
        return try {
            val box = JSONObject(raw).optJSONObject("data")
                ?.optJSONObject("us$ticker") ?: return emptyList()
            val payload = box.optJSONObject("data") ?: return emptyList()
            val rows = payload.optJSONArray("data") ?: return emptyList()
            val list = ArrayList<String>(rows.length())
            for (i in 0 until rows.length()) list.add(rows.optString(i, ""))
            parseTencentUsMinuteRows(payload.optString("date", ""), list)
        } catch (_: Exception) { emptyList() }
    }

    /** 分时行解析（与网络解耦，便于单测）：date=yyyyMMdd，rows 为 "HHMM 价 累计量(股)" */
    internal fun parseTencentUsMinuteRows(dateStr: String, rows: List<String>): List<ChartPoint> {
        val date = runCatching {
            LocalDate.parse(dateStr, DateTimeFormatter.BASIC_ISO_DATE)
        }.getOrNull() ?: return emptyList()
        var prevCum = 0.0
        val out = ArrayList<ChartPoint>(rows.size)
        for (row in rows) {
            val parts = row.trim().split(Regex("\\s+"))
            if (parts.size < 3) continue
            val hm = parts[0]
            if (hm.length != 4) continue
            val hh = hm.take(2).toIntOrNull() ?: continue
            val mm = hm.takeLast(2).toIntOrNull() ?: continue
            val price = parts[1].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
            val cum = parts[2].toDoubleOrNull() ?: continue
            val vol = (cum - prevCum).coerceAtLeast(0.0)
            prevCum = cum
            val ts = LocalDateTime.of(date, LocalTime.of(hh, mm))
                .atZone(US_EASTERN).toInstant().epochSecond
            out.add(ChartPoint(ts, price, volume = vol))
        }
        return out
    }

    private data class UsDailyEntry(val at: Long, val points: List<ChartPoint>, val complete: Boolean)

    private val usDailyCache = java.util.concurrent.ConcurrentHashMap<String, UsDailyEntry>()
    private const val US_DAILY_TTL_MS = 5 * 60_000L
    private val emUsSecidCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 东财整体连不通时的冷却截止时间（毫秒），期间直接走新浪，避免每次图表都白等超时 */
    @Volatile private var emUsKlineRetryAt = 0L

    private fun getUsStockHistoryKLine(symbol: String, period: String, count: Int): List<ChartPoint> {
        val ticker = MarketDataService.normalizeUsSymbol(symbol)
        val needed = when (period) {
            "daily" -> count
            "weekly" -> count * 5 + 10
            "monthly" -> count * 22 + 10
            "quarterly" -> count * 66 + 10
            "yearly" -> count * 250 + 10
            else -> return emptyList()
        }.coerceIn(1, 12_000)
        val daily = fetchUsDailyKlineCached(ticker, needed)
        return when (period) {
            "daily" -> daily.takeLast(count)
            else -> resampleDaily(daily, period, count)
        }
    }

    private fun fetchUsDailyKlineCached(ticker: String, needed: Int): List<ChartPoint> {
        val now = System.currentTimeMillis()
        usDailyCache[ticker]?.let { e ->
            if (now - e.at <= US_DAILY_TTL_MS && (e.complete || e.points.size >= needed)) return e.points
        }
        val snap = try { MarketDataService.getUsDailySnapshot(ticker) } catch (_: Exception) { null }
        val base = fetchTencentUsAdjustedDailyKline(snap?.tencentCode.orEmpty(), needed)
            .ifEmpty { fetchXueqiuUsDailyKline(ticker) }
            .ifEmpty { fetchEmUsDailyKline(ticker) }
            .ifEmpty { fetchSinaUsDailyKline(ticker) }
        // 取到的条数少于目标说明历史已到头，后续更大 count 无需重复拉取
        val complete = base.size < needed
        val pts = stitchUsTodayBar(base, ticker, snap)
        usDailyCache[ticker] = UsDailyEntry(now, pts, complete)
        return pts
    }

    /**
     * 腾讯美股日K（qfqday，前复权）：接口单次最多 1000 根，按结束日期向前翻页，
     * 代码需带交易所后缀（AAPL.OQ / BRK.B.N，来自行情快照 f[2]）。
     */
    private fun fetchTencentUsAdjustedDailyKline(tencentCode: String, maxRows: Int): List<ChartPoint> {
        val code = tencentCode.trim()
        if (code.isEmpty() || maxRows <= 0) return emptyList()
        val sh = ZoneId.of("Asia/Shanghai")
        val pages = ArrayList<List<ChartPoint>>()
        var endDate = ""
        var guard = 0
        var fetched = 0
        while (fetched < maxRows && guard++ < 12) {
            val param = if (endDate.isEmpty()) "us$code,day,,,1000,qfq"
                        else "us$code,day,1970-01-01,$endDate,1000,qfq"
            val raw = HttpUtil.get(
                "https://web.ifzq.gtimg.cn/appstock/app/usfqkline/get?param=$param",
                referer = "https://gu.qq.com", label = "美股日K-腾讯复权", silent = true
            ) ?: break
            val page = parseTencentUsQfqKline(raw, "us$code")
            if (page.isEmpty()) break
            pages.add(page)
            fetched += page.size
            if (page.size < 1000) break
            val earliest = Instant.ofEpochSecond(page.first().time).atZone(sh).toLocalDate()
            val next = earliest.minusDays(1).toString()
            if (next == endDate) break
            endDate = next
        }
        if (pages.isEmpty()) return emptyList()
        return pages.asReversed().flatMap { it }.distinctBy { it.time }.sortedBy { it.time }
    }

    /** 腾讯美股复权日K解析（与网络解耦，便于单测）：行序 date,open,close,high,low,volume */
    internal fun parseTencentUsQfqKline(raw: String, key: String): List<ChartPoint> {
        val arr = try {
            JSONObject(raw).optJSONObject("data")?.optJSONObject(key)?.optJSONArray("qfqday")
        } catch (_: Exception) { null } ?: return emptyList()
        val sh = ZoneId.of("Asia/Shanghai")
        val out = ArrayList<ChartPoint>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            val date = runCatching { LocalDate.parse(row.optString(0, "")) }.getOrNull() ?: continue
            val close = row.optString(2, "").toDoubleOrNull()?.takeIf { it > 0 } ?: continue
            fun num(at: Int) = row.optString(at, "").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: Double.NaN
            out.add(ChartPoint(
                date.atStartOfDay(sh).toEpochSecond(), close,
                num(1), num(3), num(4), num(5)
            ))
        }
        return out.sortedBy { it.time }
    }

    /**
     * 历史源收盘后才更新当日 bar，盘中尾根停留在上一交易日。
     * 用腾讯快照的 tradeDate 与历史尾根比较：同日覆盖、更新则追加、更旧忽略。
     */
    private fun stitchUsTodayBar(
        daily: List<ChartPoint>,
        ticker: String,
        snapshot: MarketDataService.UsSnapshot? = null
    ): List<ChartPoint> {
        val snap = snapshot
            ?: try { MarketDataService.getUsDailySnapshot(ticker) } catch (_: Exception) { null }
            ?: return daily
        val tradeDate = snap.tradeDate ?: return daily
        if (!snap.open.isFinite() || !snap.high.isFinite() || !snap.low.isFinite() || snap.price <= 0)
            return daily
        val sh = ZoneId.of("Asia/Shanghai")
        val bar = ChartPoint(
            tradeDate.atStartOfDay(sh).toEpochSecond(), snap.price,
            snap.open, snap.high, snap.low,
            snap.volumeShares.takeIf { it.isFinite() && it > 0 } ?: Double.NaN
        )
        if (daily.isEmpty()) return listOf(bar)
        val lastDate = Instant.ofEpochSecond(daily.last().time).atZone(sh).toLocalDate()
        return when {
            tradeDate == lastDate -> daily.dropLast(1) + bar
            tradeDate.isAfter(lastDate) -> daily + bar
            else -> daily
        }
    }

    /** 东财美股日K（fqt=1 前复权，字段序 date,open,close,high,low,volume）；不可达时进入 60 秒冷却 */
    private fun fetchEmUsDailyKline(ticker: String): List<ChartPoint> {
        if (System.currentTimeMillis() < emUsKlineRetryAt) return emptyList()
        val candidates = buildList {
            emUsSecidCache[ticker]?.let { add(it) }
            if (isEmpty()) resolveUsSecid(ticker)?.let { add(it) }
            for (mkt in listOf("105", "106", "107")) {
                val secid = "$mkt.${ticker.replace('.', '_')}"
                if (secid !in this) add(secid)
            }
        }
        for (secid in candidates) {
            val pts = fetchEmUsDailyKlineBySecid(secid)
            if (pts.isNotEmpty()) {
                emUsSecidCache[ticker] = secid
                return pts
            }
        }
        emUsKlineRetryAt = System.currentTimeMillis() + 60_000
        return emptyList()
    }

    private fun fetchEmUsDailyKlineBySecid(secid: String): List<ChartPoint> {
        val raw = HttpUtil.get(
            "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=$secid&klt=101&fqt=1" +
                "&lmt=10000&end=20500101&fields1=f1,f2,f3,f4,f5,f6" +
                "&fields2=f51,f52,f53,f54,f55,f56&ut=$EM_UT",
            label = "美股日K-东财", silent = true
        ) ?: return emptyList()
        val klines = try {
            JSONObject(raw).optJSONObject("data")?.optJSONArray("klines") ?: return emptyList()
        } catch (_: Exception) { return emptyList() }
        val sh = ZoneId.of("Asia/Shanghai")
        val out = ArrayList<ChartPoint>(klines.length())
        for (i in 0 until klines.length()) {
            val row = klines.optString(i, "").split(",")
            if (row.size < 6) continue
            val date = runCatching { LocalDate.parse(row[0]) }.getOrNull() ?: continue
            val close = row[2].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
            out.add(ChartPoint(
                date.atStartOfDay(sh).toEpochSecond(), close,
                row[1].toDoubleOrNull() ?: Double.NaN,
                row[3].toDoubleOrNull() ?: Double.NaN,
                row[4].toDoubleOrNull() ?: Double.NaN,
                row[5].toDoubleOrNull() ?: Double.NaN
            ))
        }
        return out
    }

    /** 东财搜索补全美股 secid（点号代码按东财下划线风格查询，如 BRK.B → brk_b） */
    private fun resolveUsSecid(ticker: String): String? {
        val enc = URLEncoder.encode(ticker.replace('.', '_'), "UTF-8")
        val raw = HttpUtil.get(
            "https://searchapi.eastmoney.com/api/suggest/get?input=$enc&type=14&count=20&token=$EM_TOKEN",
            label = "美股secid", silent = true
        ) ?: return null
        return try {
            val data = JSONObject(raw).optJSONObject("QuotationCodeTable")?.optJSONArray("Data")
                ?: return null
            for (i in 0 until data.length()) {
                val o = data.optJSONObject(i) ?: continue
                if (o.optString("Classify") != "UsStock") continue
                val code = o.optString("Code", "")
                if (MarketDataService.normalizeUsSymbol(code) != ticker) continue
                val mkt = o.optString("MktNum", "")
                if (mkt.isNotEmpty() && code.isNotEmpty()) return "$mkt.$code"
            }
            null
        } catch (_: Exception) { null }
    }

    /** 新浪美股日K（未复权，自上市起全量；字段 d/o/h/l/c/v） */
    private fun fetchSinaUsDailyKline(ticker: String): List<ChartPoint> {
        val enc = URLEncoder.encode(ticker, "UTF-8")
        val raw = HttpUtil.get(
            "https://stock.finance.sina.com.cn/usstock/api/json_v2.php/US_MinKService.getDailyK" +
                "?symbol=$enc&___qn=3",
            referer = "https://finance.sina.com.cn", label = "美股日K-新浪", silent = true
        ) ?: return emptyList()
        val sh = ZoneId.of("Asia/Shanghai")
        return try {
            val arr = JSONArray(raw)
            val out = ArrayList<ChartPoint>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val date = runCatching { LocalDate.parse(o.optString("d", "")) }.getOrNull() ?: continue
                val close = o.optString("c", "").toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                out.add(ChartPoint(
                    date.atStartOfDay(sh).toEpochSecond(), close,
                    o.optString("o", "").toDoubleOrNull() ?: Double.NaN,
                    o.optString("h", "").toDoubleOrNull() ?: Double.NaN,
                    o.optString("l", "").toDoubleOrNull() ?: Double.NaN,
                    o.optString("v", "").toDoubleOrNull()?.takeIf { it > 0 } ?: Double.NaN
                ))
            }
            out.sortedBy { it.time }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * 美股五日分时：新浪 5 分钟线（个股同样可用，type=5），取最近 5 个交易日。
     * d 为美东时间；VWAP 用当日累计成交额/累计成交量计算。
     */
    private fun fetchSinaUsFiveDay(symbol: String): List<ChartPoint> {
        val enc = URLEncoder.encode(MarketDataService.normalizeUsSymbol(symbol), "UTF-8")
        val raw = HttpUtil.get(
            "https://stock.finance.sina.com.cn/usstock/api/json_v2.php/US_MinKService.getMinK" +
                "?symbol=$enc&type=5&___qn=3",
            referer = "https://finance.sina.com.cn", label = "美股五日分时", silent = true
        ) ?: return emptyList()
        return parseSinaUsFiveDay(raw)
    }

    /** 五日分时解析（与网络解耦，便于单测）：按美东交易日分组，取最近 5 日并补每日昨收 */
    internal fun parseSinaUsFiveDay(raw: String): List<ChartPoint> {
        val arr = try { JSONArray(raw) } catch (_: Exception) { return emptyList() }
        val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        data class Row(val date: LocalDate, val point: ChartPoint, val amount: Double)
        val rows = ArrayList<Row>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val ldt = runCatching { LocalDateTime.parse(o.optString("d", ""), fmt) }.getOrNull()
                ?: continue
            val close = o.optString("c", "").toDoubleOrNull()?.takeIf { it > 0 } ?: continue
            val minute = ldt.hour * 60 + ldt.minute
            if (minute < 570 || minute > 960) continue
            val vol = o.optString("v", "").toDoubleOrNull()?.takeIf { it > 0 } ?: Double.NaN
            val amt = o.optString("a", "").toDoubleOrNull()?.takeIf { it > 0 } ?: Double.NaN
            rows.add(Row(
                ldt.toLocalDate(),
                ChartPoint(ldt.atZone(US_EASTERN).toInstant().epochSecond, close, volume = vol),
                amt
            ))
        }
        if (rows.isEmpty()) return emptyList()
        rows.sortBy { it.point.time }
        val byDay = rows.groupBy { it.date }.toSortedMap()
        val days = byDay.keys.toList().takeLast(6)
        if (days.size < 2) return emptyList()
        val out = mutableListOf<ChartPoint>()
        for (i in 1 until days.size) {
            val dayRows = byDay[days[i]] ?: continue
            val prec = byDay[days[i - 1]]?.lastOrNull()?.point?.value ?: Double.NaN
            var cumVol = 0.0
            var cumAmt = 0.0
            for (r in dayRows) {
                if (r.point.volume.isFinite()) cumVol += r.point.volume
                if (r.amount.isFinite()) cumAmt += r.amount
                val avg = if (cumVol > 0 && cumAmt > 0) cumAmt / cumVol else Double.NaN
                out.add(r.point.copy(prec = prec, avg = avg))
            }
        }
        return out
    }

    // ── A 股分时“当前分钟”实时刷新（腾讯分笔，仅 A 股）──────────────────
    // 全天仍是新浪 1 分钟 K（整日一屏、干净），只把正在形成的那根分钟线
    // 每 3 秒用分笔快照更新价格/最高/最低/成交量/均价。
    // 分笔固定 70 条/页且无批量参数，首次二分定位尾页，之后只补尾页附近。

    private const val TICK_PAGE_SIZE = 70
    private const val TICK_MAX_PAGE = 71
    private const val TICK_FETCH_THREADS = 5
    private const val TICK_KEEP_ROWS = 420

    /** 分笔成交（vol 已由腾讯的“手”换算为股，amount 为元） */
    private data class TickRow(
        val idx: Int, val time: Long, val price: Double,
        val vol: Double,
        val amount: Double
    )

    /** 一只股票当天的分笔尾页缓存；盘中只补尾页，跨日重新定位 */
    private class TickTail(
        val day: String,
        var page: Int,
        val rows: java.util.TreeMap<Int, TickRow>
    )

    private val tickTails = java.util.concurrent.ConcurrentHashMap<String, TickTail>()
    private val tickLock = Any()

    /** 分笔源仅验证过 A 股（沪深北），港股/美股分时保持 1 分钟整图 */
    fun stockSupportsLiveIntraday(symbol: String): Boolean =
        isStockSymbol(symbol) && stockMarketOf(symbol) == "CN"

    /**
     * 正在形成的那根分钟线：分笔聚合出收盘价/最高/最低/成交量，
     * 均价按 base（1 分钟 K，带截至上一根的累计 VWAP）顺推。
     * @return null 表示无分笔或基准不是今天（盘前/周末/节假日），图表保持不动
     */
    fun getStockLiveIntradayPoint(symbol: String, base: List<ChartPoint>): ChartPoint? {
        if (!stockSupportsLiveIntraday(symbol) || base.isEmpty()) return null
        val zone = ZoneId.of("Asia/Shanghai")
        val now = LocalDateTime.now(zone)
        val today = now.toLocalDate()
        // 基准日必须是今天：盘前/周末/节假日图表是上一交易日，不能被“实时”覆盖
        if (Instant.ofEpochSecond(base.last().time).atZone(zone).toLocalDate() != today) return null
        val labelMin = barLabelMinute(now.toLocalTime().toSecondOfDay()) ?: return null
        val rows = synchronized(tickLock) { loadTickTail(symbol, today) } ?: return null
        val barTime = today.atTime(labelMin / 60, labelMin % 60).atZone(zone).toEpochSecond()

        var open = Double.NaN
        var price = Double.NaN
        var high = Double.NEGATIVE_INFINITY
        var low = Double.POSITIVE_INFINITY
        var vol = 0.0
        var amount = 0.0
        var ticks = 0
        for (r in rows) {
            val secOfDay = Instant.ofEpochSecond(r.time).atZone(zone).toLocalTime().toSecondOfDay()
            if (barLabelMinute(secOfDay) != labelMin) continue
            if (ticks == 0) open = r.price
            price = r.price
            if (r.price > high) high = r.price
            if (r.price < low) low = r.price
            vol += r.vol
            if (r.amount.isFinite() && r.amount > 0) amount += r.amount
            ticks++
        }
        if (ticks == 0 || !price.isFinite()) return null

        // 上一根为止的累计量额：新浪每分钟都带累计 VWAP，最后一根有效均价 × 累计量即累计额
        var cumVol = 0.0
        var lastAvg = Double.NaN
        for (p in base) {
            if (p.time >= barTime) break
            if (p.volume.isFinite() && p.volume > 0) cumVol += p.volume
            if (p.avg.isFinite() && p.avg > 0) lastAvg = p.avg
        }
        val cumAmount = if (lastAvg.isFinite()) lastAvg * cumVol else Double.NaN
        val totalVol = cumVol + vol
        val totalAmount = if (cumAmount.isFinite()) cumAmount + amount else Double.NaN
        val avg = if (totalVol > 0 && totalAmount > 0) totalAmount / totalVol else Double.NaN
        return ChartPoint(barTime, price, open, high, low, vol, avg)
    }

    /** 分笔时刻归入的 1 分钟 K 线标签（新浪为收盘时刻：09:31、11:30、13:01、15:00） */
    private fun barLabelMinute(secOfDay: Int): Int? {
        if (secOfDay < 9 * 3600 + 30 * 60 || secOfDay > 15 * 3600) return null
        var m = (secOfDay + 59) / 60
        m = maxOf(m, 9 * 60 + 31)
        if (m in (11 * 60 + 31)..(13 * 60)) m = 11 * 60 + 30
        if (secOfDay >= 13 * 3600) m = maxOf(m, 13 * 60 + 1)
        return m.coerceAtMost(15 * 60)
    }

    /** 尾页已定位时只补最后三页；返回按时间递增的分笔 */
    private fun loadTickTail(symbol: String, date: LocalDate): List<TickRow>? {
        val dayKey = date.format(DateTimeFormatter.BASIC_ISO_DATE)
        val cached = tickTails[symbol]
        val tail = if (cached != null && cached.day == dayKey) cached else {
            val lastPage = discoverTickTailPage(symbol, dayKey) ?: return null
            TickTail(dayKey, lastPage, java.util.TreeMap()).also { tickTails[symbol] = it }
        }
        val p = tail.page
        fetchTickPages(symbol, maxOf(0, p - 1), minOf(p + 1, TICK_MAX_PAGE), dayKey)
            .forEach { tail.rows[it.idx] = it }
        tail.rows.values.lastOrNull()?.let {
            val page = minOf(it.idx / TICK_PAGE_SIZE, TICK_MAX_PAGE)
            if (page > tail.page) tail.page = page
        }
        while (tail.rows.size > TICK_KEEP_ROWS) tail.rows.pollFirstEntry()
        val cutoff = System.currentTimeMillis() / 1000 + 120
        return tail.rows.values.filter { it.time <= cutoff }.ifEmpty { null }
    }

    /**
     * 二分定位最后一个非空分笔页（页号连续）。尾页数只能按时刻粗估，
     * 逐页探测在低换手股票上会空跑几十页，二分 ~7 次即可，且每天只做一次。
     */
    private fun discoverTickTailPage(symbol: String, date: String): Int? {
        val first = fetchTickPage(symbol, 0, date) ?: return null
        if (first.isEmpty()) return null
        var lo = 0
        var hi = estimateTickLastPage().coerceIn(0, TICK_MAX_PAGE)
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            val rows = fetchTickPage(symbol, mid, date) ?: return null
            if (rows.isEmpty()) hi = mid - 1 else lo = mid
        }
        return lo
    }

    /** 按当前时刻估算需要的页数，避免收盘后还去探测一堆空页 */
    private fun estimateTickLastPage(): Int {
        val zone = ZoneId.of("Asia/Shanghai")
        val now  = LocalDateTime.now(zone)
        val d    = now.toLocalDate()
        val open    = d.atTime(9, 25)
        val amEnd   = d.atTime(11, 30)
        val pmStart = d.atTime(13, 0)
        val close   = d.atTime(15, 0)
        val secs = when {
            now < open    -> 0L
            now < amEnd   -> Duration.between(open, now).seconds
            now < pmStart -> Duration.between(open, amEnd).seconds
            now < close   -> Duration.between(open, amEnd).seconds +
                             Duration.between(pmStart, now).seconds
            else          -> Duration.between(open, amEnd).seconds +
                             Duration.between(pmStart, close).seconds
        }
        return (secs / 3 / TICK_PAGE_SIZE + 2).toInt().coerceIn(2, TICK_MAX_PAGE)
    }

    private fun fetchTickPages(symbol: String, fromPage: Int, toPage: Int,
                               date: String): List<TickRow> {
        if (toPage < fromPage) return emptyList()
        val pages = (fromPage..toPage).toList()
        val pool = Executors.newFixedThreadPool(minOf(TICK_FETCH_THREADS, pages.size))
        return try {
            val futures = pages.map { p -> pool.submit<List<TickRow>?> { fetchTickPage(symbol, p, date) } }
            val rows = LinkedHashMap<Int, TickRow>()
            futures.forEach { f ->
                runCatching { f.get(25, TimeUnit.SECONDS) }.getOrNull()?.forEach { rows[it.idx] = it }
            }
            rows.values.sortedBy { it.idx }
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * 腾讯分笔单页："序号/HH:mm:ss/价/涨跌/量(手)/额(元)/方向|..."，翻页无批量参数。
     * @return null 表示网络失败（调用方据此快速回退）；空列表表示页面无数据/解析为空
     */
    private fun fetchTickPage(symbol: String, page: Int, date: String): List<TickRow>? {
        val url = "https://stock.gtimg.cn/data/index.php?appn=detail&action=data&c=$symbol&p=$page"
        for (attempt in 0..1) {
            val raw = HttpUtil.get(url, referer = "https://gu.qq.com", silent = true)
            if (raw != null) {
                val body = Regex("""\[\d+,"(.*)"\]""", RegexOption.DOT_MATCHES_ALL)
                    .find(raw)?.groupValues?.get(1) ?: return emptyList()
                if (body.isBlank()) return emptyList()
                return parseTickRows(body, date)
            }
            if (attempt == 0) runCatching { Thread.sleep(150) }
        }
        return null
    }

    /** @param date 行情快照所在交易日 yyyyMMdd（分笔行本身不含日期） */
    private fun parseTickRows(body: String, date: String): List<TickRow> {
        val zone = ZoneId.of("Asia/Shanghai")
        val day = runCatching { LocalDate.parse(date, DateTimeFormatter.BASIC_ISO_DATE) }
            .getOrNull() ?: return emptyList()
        val out = ArrayList<TickRow>(TICK_PAGE_SIZE)
        for (row in body.split('|')) {
            val f = row.split('/')
            if (f.size < 6) continue
            val idx = f[0].toIntOrNull() ?: continue
            val hms = f[1]
            if (hms.length != 8 || hms[2] != ':' || hms[5] != ':') continue
            val price = f[2].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
            val hh = hms.substring(0, 2).toIntOrNull() ?: continue
            val mm = hms.substring(3, 5).toIntOrNull() ?: continue
            val ss = hms.substring(6, 8).toIntOrNull() ?: continue
            val secOfDay = hh * 3600 + mm * 60 + ss
            // 剔除 09:25 集合竞价与 15:01 之后的盘后固定价格交易
            val amClose = 11 * 3600 + 30 * 60
            val pmClose = 15 * 3600
            if (secOfDay < 9 * 3600 + 30 * 60 || secOfDay > pmClose + 60) continue
            // 午休与尾盘集合竞价的成交打印会晚几秒（11:30:02 / 15:00:02），归并到收盘时刻，
            // 否则曲线会停在收盘前最后一笔连续竞价上，缺少当日最终价
            val effSec = when {
                secOfDay > amClose && secOfDay < 13 * 3600 -> amClose
                secOfDay > pmClose                          -> pmClose
                else                                        -> secOfDay
            }
            val volLots = f[4].toDoubleOrNull() ?: 0.0
            val amount  = f[5].toDoubleOrNull() ?: Double.NaN
            val ts = LocalDateTime.of(day, LocalTime.ofSecondOfDay(effSec.toLong()))
                .atZone(zone).toInstant().epochSecond
            out.add(TickRow(idx, ts, price, volLots * 100.0, amount))
        }
        return out
    }

    // ── Sina A-share intraday KLine ─────────────────────────────────────

    private fun fetchSinaKline(symbol: String, scale: Int, datalen: Int,
                               silent: Boolean = false): List<ChartPoint> {
        val url = "https://quotes.sina.cn/cn/api/json_v2.php/" +
            "CN_MarketDataService.getKLineData?symbol=$symbol&scale=$scale&ma=no&datalen=$datalen"
        val raw = HttpUtil.get(url, silent = silent) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            // 取返回序列里的最后一个交易日：盘中即今天，周末/盘前/节假日是上一交易日
            val latestDay = (0 until arr.length())
                .mapNotNull { arr.getJSONObject(it).optString("day", "").take(10).takeIf { d -> d.length == 10 } }
                .maxOrNull() ?: return emptyList()
            val list = mutableListOf<ChartPoint>()
            var cumAmount = 0.0
            var cumVol = 0.0
            for (i in 0 until arr.length()) {
                val obj   = arr.getJSONObject(i)
                val dayStr = obj.optString("day", "")
                if (!dayStr.startsWith(latestDay)) continue
                val close  = obj.optString("close", "").toDoubleOrNull() ?: continue
                val t = runCatching { sdfShanghai.get().parse(dayStr)!!.time / 1000L }.getOrNull() ?: continue
                val open = obj.optString("open", "").toDoubleOrNull() ?: Double.NaN
                val high = obj.optString("high", "").toDoubleOrNull() ?: Double.NaN
                val low  = obj.optString("low", "").toDoubleOrNull() ?: Double.NaN
                val vol  = obj.optString("volume", "").toDoubleOrNull() ?: Double.NaN
                val amount = obj.optString("amount", "").toDoubleOrNull() ?: Double.NaN
                // 新浪分钟K自带每分钟成交额，累计相除即精确均价（VWAP）
                if (amount.isFinite() && vol.isFinite() && vol > 0) {
                    cumAmount += amount
                    cumVol += vol
                }
                val avg = if (cumVol > 0) cumAmount / cumVol else Double.NaN
                list.add(ChartPoint(t, close, open, high, low, vol, avg))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    /** 历史 K 线：不过滤今日，取全部；追加实时今日 bar（日内场中也能显示当日K线） */
    private fun fetchSinaKlineHistory(symbol: String, scale: Int, datalen: Int): List<ChartPoint> {
        val url = "https://quotes.sina.cn/cn/api/json_v2.php/" +
            "CN_MarketDataService.getKLineData?symbol=$symbol&scale=$scale&ma=no&datalen=$datalen"
        val raw = HttpUtil.get(url) ?: return emptyList()
        val list = try {
            val arr = JSONArray(raw)
            val result = mutableListOf<ChartPoint>()
            for (i in 0 until arr.length()) {
                val obj    = arr.getJSONObject(i)
                val dayStr = obj.optString("day", "")
                val close  = obj.optString("close", "").toDoubleOrNull() ?: continue
                // 历史 K 线只有日期部分 "2026-06-09"，补 00:00:00
                val dateStr = if (dayStr.length == 10) "$dayStr 00:00:00" else dayStr
                val t = runCatching { sdfShanghai.get().parse(dateStr)!!.time / 1000L }.getOrNull() ?: continue
                val open = obj.optString("open", "").toDoubleOrNull() ?: Double.NaN
                val high = obj.optString("high", "").toDoubleOrNull() ?: Double.NaN
                val low  = obj.optString("low", "").toDoubleOrNull() ?: Double.NaN
                val vol  = obj.optString("volume", "").toDoubleOrNull() ?: Double.NaN
                result.add(ChartPoint(t, close, open, high, low, vol))
            }
            result
        } catch (_: Exception) { return emptyList() }

        // 仅日K（scale=240）追加今日实时 bar；周/月K无需（收盘前数据无意义）
        if (scale != 240) return list
        val todayBar = fetchSinaTodayBar(symbol) ?: return list
        val todayStr = todayKey()
        val todayTs  = runCatching {
            sdfShanghai.get().parse("$todayStr 00:00:00")!!.time / 1000L
        }.getOrNull() ?: return list
        // 若末尾已有今日数据则替换，否则追加
        if (list.isNotEmpty() && list.last().time == todayTs) {
            return list.dropLast(1) + todayBar.copy(time = todayTs)
        }
        return list + todayBar.copy(time = todayTs)
    }

    /** 通过新浪实时行情接口获取今日 open/high/low/close/volume */
    private fun fetchSinaTodayBar(symbol: String): ChartPoint? {
        val raw = HttpUtil.getGbk(
            "http://hq.sinajs.cn/list=$symbol", "http://finance.sina.com.cn", label = "日K今日bar"
        ) ?: return null
        return try {
            val m = Regex("""hq_str_[^=]+="([^"]+)"""").find(raw) ?: return null
            val f = m.groupValues[1].split(",")
            // 新浪 A 股字段：0=名称,1=今开,2=昨收,3=现价,4=最高,5=最低,...,8=今日累计成交量(股)
            val open  = f.getOrElse(1) { "" }.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
            val close = f.getOrElse(3) { "" }.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
            val high  = f.getOrElse(4) { "" }.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
            val low   = f.getOrElse(5) { "" }.toDoubleOrNull()?.takeIf { it > 0 } ?: return null
            val vol   = f.getOrElse(8) { "" }.toDoubleOrNull()?.takeIf { it > 0 } ?: Double.NaN
            ChartPoint(0L, close, open, high, low, vol)
        } catch (_: Exception) { null }
    }

    // ── Domestic futures intraday (nf_) ────────────────────────────────

    private fun fetchDomesticFutureMinLine(contract: String): List<ChartPoint> {
        val url = "https://stock2.finance.sina.com.cn/futures/api/json.php/" +
            "InnerFuturesNewService.getFewMinLine?symbol=$contract&type=1"
        val raw = HttpUtil.get(url) ?: return emptyList()
        // 生效源打点：连通性弹窗据此标"当前正在使用的源"
        DataSourceHealthService.SourceUsage.record(DataSourceHealthService.Scopes.FUTURE_KLINE, "sinaKline")
        return try {
            val arr = JSONArray(raw)
            val today = todayKey()
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until arr.length()) {
                val obj    = arr.getJSONObject(i)
                val dayStr = obj.optString("d", "")
                val price  = obj.optDouble("c", Double.NaN)
                if (!dayStr.startsWith(today) || !price.isFinite() || price <= 0) continue
                val t = runCatching { sdfShanghai.get().parse(dayStr)!!.time / 1000L }.getOrNull() ?: continue
                val open = obj.optDouble("o", Double.NaN)
                val high = obj.optDouble("h", Double.NaN)
                val low  = obj.optDouble("l", Double.NaN)
                val vol  = obj.optDouble("v", Double.NaN)
                list.add(ChartPoint(t, price, open, high, low, vol))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    /** 国内期货日K线（供周期切换的日/周/月使用；周/月由 resampleDaily 本地聚合） */
    private fun fetchDomesticFutureDailyHistory(contract: String): List<ChartPoint> {
        val url = "https://stock2.finance.sina.com.cn/futures/api/json.php/" +
            "InnerFuturesNewService.getDailyKLine?symbol=$contract&datalen=2000"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until arr.length()) {
                val obj    = arr.getJSONObject(i)
                val dayStr = obj.optString("d", "")
                val close  = obj.optDouble("c", Double.NaN)
                if (dayStr.isEmpty() || !close.isFinite() || close <= 0) continue
                val dateStr = if (dayStr.length == 10) "$dayStr 00:00:00" else dayStr
                val t = runCatching { sdfShanghai.get().parse(dateStr)!!.time / 1000L }.getOrNull() ?: continue
                val open = obj.optDouble("o", Double.NaN)
                val high = obj.optDouble("h", Double.NaN)
                val low  = obj.optDouble("l", Double.NaN)
                val vol  = obj.optDouble("v", Double.NaN)
                list.add(ChartPoint(t, close, open, high, low, vol))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    // ── Global futures intraday (hf_) ──────────────────────────────────

    private fun fetchGlobalFutureMinLine(contract: String): List<ChartPoint> {
        val url = "https://stock2.finance.sina.com.cn/futures/api/json.php/" +
            "GlobalFuturesService.getGlobalFuturesMinLine?symbol=$contract"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            val root = JSONObject(raw)
            val rows = root.optJSONArray("minLine_1d") ?: return emptyList()
            var currentDate = ""
            val allRows = mutableListOf<Pair<String, Double>>()
            for (i in 0 until rows.length()) {
                val row    = rows.optJSONArray(i) ?: continue
                val values = (0 until row.length()).map { row.optString(it, "") }
                val (dateKey, price) = parseGlobalFutureRow(values, currentDate)
                if (dateKey.isNotEmpty()) currentDate = dateKey.split(" ")[0].ifEmpty { currentDate }
                if (dateKey.isNotEmpty() && price.isFinite() && price > 0) allRows.add(dateKey to price)
            }
            if (allRows.isEmpty()) return emptyList()
            val latestDateKey = allRows.last().first.split(" ")[0]
            val list = mutableListOf<ChartPoint>()
            for ((dateTime, price) in allRows) {
                if (!dateTime.startsWith(latestDateKey)) continue
                val t = runCatching { sdfShanghai.get().parse(dateTime)!!.time / 1000L }.getOrNull() ?: continue
                list.add(ChartPoint(t, price))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    /**
     * 外盘期货日K线（供周期切换的日/周/月使用；周/月由 resampleDaily 本地聚合）。
     * 注：新浪该接口不提供成交量/持仓量（恒为 0），仅日期+OHLC 可用。
     */
    private fun fetchGlobalFutureDailyHistory(contract: String): List<ChartPoint> {
        val url = "https://stock2.finance.sina.com.cn/futures/api/json.php/" +
            "GlobalFuturesService.getGlobalFuturesDailyKLine?symbol=$contract&datalen=2000"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until arr.length()) {
                val obj     = arr.getJSONObject(i)
                val dateStr = obj.optString("date", "")
                val close   = obj.optString("close", "").toDoubleOrNull() ?: continue
                if (dateStr.isEmpty() || close <= 0) continue
                val t = runCatching { sdfShanghai.get().parse("$dateStr 00:00:00")!!.time / 1000L }.getOrNull() ?: continue
                val open = obj.optString("open", "").toDoubleOrNull() ?: Double.NaN
                val high = obj.optString("high", "").toDoubleOrNull() ?: Double.NaN
                val low  = obj.optString("low", "").toDoubleOrNull() ?: Double.NaN
                list.add(ChartPoint(t, close, open, high, low))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    /** 期货日K → 周/月本地重采样（新浪期货接口无原生周/月K线） */
    // ── 加密 K 线（Bitget / Gate.io 公开接口）─────────────────────────

    /** Bitget candles 行格式：[ts(ms), open, high, low, close, baseVol, quoteVol, …]，返回升序 */
    private fun fetchCryptoCandlesBitget(pair: String, granularity: String, limit: Int,
                                         endTimeMs: Long? = null): List<ChartPoint> {
        val sym = pair.replace("_", "")
        val end = endTimeMs?.let { "&endTime=$it" } ?: ""
        val raw = HttpUtil.get(
            "https://api.bitget.com/api/v2/spot/market/candles?symbol=$sym&granularity=$granularity&limit=$limit$end",
            label = "加密K线/Bitget") ?: return emptyList()
        return try {
            val arr = JSONObject(raw).optJSONArray("data") ?: return emptyList()
            val list = ArrayList<ChartPoint>(arr.length())
            for (i in 0 until arr.length()) {
                val r = arr.getJSONArray(i)
                val t = r.optString(0).toLongOrNull() ?: continue
                val c = r.optString(4).toDoubleOrNull() ?: continue
                if (c <= 0) continue
                list.add(ChartPoint(t / 1000, c,
                    r.optString(1).toDoubleOrNull() ?: Double.NaN,
                    r.optString(2).toDoubleOrNull() ?: Double.NaN,
                    r.optString(3).toDoubleOrNull() ?: Double.NaN,
                    r.optString(5).toDoubleOrNull() ?: Double.NaN))
            }
            list.sortedBy { it.time }
        } catch (_: Exception) { emptyList() }
    }

    /** Gate.io candlesticks 行格式：[ts(s), quoteVol, close, high, low, open, baseVol, finished]，返回升序 */
    private fun fetchCryptoCandlesGate(pair: String, interval: String, limit: Int,
                                       fromSec: Long? = null, toSec: Long? = null): List<ChartPoint> {
        val range = buildString {
            if (fromSec != null) append("&from=$fromSec")
            if (toSec != null) append("&to=$toSec")
        }
        val raw = HttpUtil.get(
            "https://api.gateio.ws/api/v4/spot/candlesticks?currency_pair=$pair&interval=$interval&limit=$limit$range",
            label = "加密K线/Gate.io") ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<ChartPoint>(arr.length())
            for (i in 0 until arr.length()) {
                val r = arr.getJSONArray(i)
                val t = r.optString(0).toLongOrNull() ?: continue
                val c = r.optString(2).toDoubleOrNull() ?: continue
                if (c <= 0) continue
                list.add(ChartPoint(t, c,
                    r.optString(5).toDoubleOrNull() ?: Double.NaN,
                    r.optString(3).toDoubleOrNull() ?: Double.NaN,
                    r.optString(4).toDoubleOrNull() ?: Double.NaN,
                    r.optString(6).toDoubleOrNull() ?: Double.NaN))
            }
            list.sortedBy { it.time }
        } catch (_: Exception) { emptyList() }
    }

    private fun resampleDaily(daily: List<ChartPoint>, period: String, count: Int): List<ChartPoint> {
        if (period !in setOf("weekly", "monthly", "quarterly", "yearly")) return daily.takeLast(count)
        val zone = ZoneId.of("Asia/Shanghai")
        val buckets = linkedMapOf<String, MutableList<ChartPoint>>()
        for (p in daily) {
            val date = Instant.ofEpochSecond(p.time).atZone(zone).toLocalDate()
            val key = when (period) {
                "weekly" -> {
                    val wf = WeekFields.ISO
                    "${date.get(wf.weekBasedYear())}-W${date.get(wf.weekOfWeekBasedYear())}"
                }
                "monthly" -> "${date.year}-${date.monthValue}"
                "quarterly" -> "${date.year}-Q${(date.monthValue - 1) / 3 + 1}"
                else -> "${date.year}"
            }
            buckets.getOrPut(key) { mutableListOf() }.add(p)
        }
        return buckets.values.map { bucket ->
            // 周期内成交量求和（过滤 NaN/负值）
            val sumVol = bucket.mapNotNull { it.volume.takeIf { v -> v.isFinite() && v > 0 } }.sum()
            ChartPoint(
                time  = bucket.last().time,
                value = bucket.last().value,
                open  = bucket.first().open,
                high  = bucket.mapNotNull { it.high.takeIf(Double::isFinite) }.maxOrNull() ?: Double.NaN,
                low   = bucket.mapNotNull { it.low.takeIf(Double::isFinite) }.minOrNull() ?: Double.NaN,
                volume = if (sumVol > 0) sumVol else Double.NaN
            )
        }.takeLast(count)
    }

    private fun parseGlobalFutureRow(values: List<String>, currentDate: String): Pair<String, Double> {
        if (values.size >= 10) {
            val date     = values[0].ifEmpty { currentDate }
            val time     = values[4]
            val price    = values[5].toDoubleOrNull() ?: return "" to Double.NaN
            val dateTime = values[9].ifEmpty { "$date $time" }
            return dateTime to price
        } else if (values.size >= 6) {
            val price    = values[1].toDoubleOrNull() ?: return "" to Double.NaN
            val dateTime = values[5].ifEmpty { "$currentDate ${values[0]}" }
            return dateTime to price
        }
        return "" to Double.NaN
    }

    // ── Yahoo Finance intraday ──────────────────────────────────────────

    private fun fetchYahooIntraday(symbol: String): List<ChartPoint> {
        val enc = URLEncoder.encode(symbol, "UTF-8")
        val url = "https://query1.finance.yahoo.com/v8/finance/chart/$enc?interval=5m&range=1d"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            val result = JSONObject(raw).optJSONObject("chart")
                ?.optJSONArray("result")?.optJSONObject(0) ?: return emptyList()
            val timestamps = result.optJSONArray("timestamp") ?: return emptyList()
            val quote = result.optJSONObject("indicators")?.optJSONArray("quote")?.optJSONObject(0) ?: return emptyList()
            val closes = quote.optJSONArray("close") ?: return emptyList()
            val opens  = quote.optJSONArray("open")
            val highs  = quote.optJSONArray("high")
            val lows   = quote.optJSONArray("low")
            val vols   = quote.optJSONArray("volume")
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until timestamps.length()) {
                val t = timestamps.optLong(i, -1L)
                if (closes.isNull(i)) continue
                val c = closes.optDouble(i, Double.NaN)
                if (t <= 0 || !c.isFinite()) continue
                val o = if (opens != null && !opens.isNull(i)) opens.optDouble(i, Double.NaN) else Double.NaN
                val h = if (highs != null && !highs.isNull(i)) highs.optDouble(i, Double.NaN) else Double.NaN
                val l = if (lows  != null && !lows.isNull(i))  lows.optDouble(i, Double.NaN)  else Double.NaN
                val v = if (vols  != null && !vols.isNull(i))  vols.optDouble(i, Double.NaN)  else Double.NaN
                list.add(ChartPoint(t, c, o, h, l, v))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    // ── Yahoo Finance history (daily/weekly/monthly) ────────────────────

    private fun fetchYahooHistory(symbol: String, interval: String, range: String, maxCount: Int): List<ChartPoint> {
        val yahooSym = when (symbol) {
            "^HSTECH" -> "HSTECH.HK"
            else -> symbol
        }
        val enc = URLEncoder.encode(yahooSym, "UTF-8")
        val url = "https://query1.finance.yahoo.com/v8/finance/chart/$enc?interval=$interval&range=$range"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            val result = JSONObject(raw).optJSONObject("chart")
                ?.optJSONArray("result")?.optJSONObject(0) ?: return emptyList()
            val timestamps = result.optJSONArray("timestamp") ?: return emptyList()
            val quote = result.optJSONObject("indicators")?.optJSONArray("quote")?.optJSONObject(0) ?: return emptyList()
            val closes = quote.optJSONArray("close") ?: return emptyList()
            val opens  = quote.optJSONArray("open")
            val highs  = quote.optJSONArray("high")
            val lows   = quote.optJSONArray("low")
            val vols   = quote.optJSONArray("volume")
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until timestamps.length()) {
                val t = timestamps.optLong(i, -1L)
                if (closes.isNull(i)) continue
                val c = closes.optDouble(i, Double.NaN)
                if (t <= 0 || !c.isFinite()) continue
                val o = if (opens != null && !opens.isNull(i)) opens.optDouble(i, Double.NaN) else Double.NaN
                val h = if (highs != null && !highs.isNull(i)) highs.optDouble(i, Double.NaN) else Double.NaN
                val l = if (lows  != null && !lows.isNull(i))  lows.optDouble(i, Double.NaN)  else Double.NaN
                val v = if (vols  != null && !vols.isNull(i))  vols.optDouble(i, Double.NaN)  else Double.NaN
                list.add(ChartPoint(t, c, o, h, l, v))
            }
            list.takeLast(maxCount)
        } catch (_: Exception) { emptyList() }
    }

    // ── 全球指数分时 & K 线（东财 push2his 接口）────────────────────────────
    // Yahoo 域名在大陆网络不可达（雅虎系服务被长期阻断），大陆用户点全球指数图表全空，
    // 改以东财为主源（数值与 Yahoo 逐分不差，实测见 MarketDataService.EM_INDEX_CODE 注释），Yahoo 兜底。

    private val EM_UT = "bd1d9ddb04089700cf9c27f6f7426281"   // 与 MarketDataService 保持一致

    /**
     * 东财被整段封锁时单次拉取需 7~10s（3 次重试 + IPv6 兜底），失败后 60s 内直接跳过，
     * 免得每次切图都先等一轮超时；成功后立即清除。
     */
    @Volatile private var emIntradayRetryAt = 0L

    /** push2 随机断连是常态，递增退避重试 */
    private fun emGet(url: String, label: String, attempts: Int = 3): String? {
        for (i in 1..attempts) {
            HttpUtil.get(url, referer = "https://quote.eastmoney.com/", label = label)?.let { return it }
            if (i < attempts) try { Thread.sleep((i * 300).toLong()) } catch (_: InterruptedException) { return null }
        }
        return null
    }

    /**
     * CBOE VIX 官方分时（美东时间）。首条是开盘前的全 0 占位，需按价格 > 0 过滤；
     * 返回 epoch 秒，与东财分时口径一致。
     */
    private fun fetchCboeVixIntraday(): List<ChartPoint> {
        val raw = HttpUtil.get(
            "https://cdn-api.cboe.com/api/global/delayed_quotes/charts/intraday/_VIX.json",
            label = "全球指数分时-CBOE(VIX)") ?: return emptyList()
        return try {
            val arr = JSONObject(raw).optJSONArray("data") ?: return emptyList()
            val nyZone = ZoneId.of("America/New_York")
            val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until arr.length()) {
                val row   = arr.optJSONObject(i) ?: continue
                val dt    = row.optString("datetime")
                val price = row.optJSONObject("price") ?: continue
                val close = price.optDouble("close", Double.NaN)
                if (dt.length < 19 || !close.isFinite() || close <= 0) continue
                val ts = java.time.LocalDateTime.parse(dt.substring(0, 19), fmt)
                    .atZone(nyZone).toInstant().epochSecond
                list.add(ChartPoint(
                    ts, close,
                    price.optDouble("open", Double.NaN).takeIf { it > 0 } ?: Double.NaN,
                    price.optDouble("high", Double.NaN).takeIf { it > 0 } ?: Double.NaN,
                    price.optDouble("low",  Double.NaN).takeIf { it > 0 } ?: Double.NaN
                ))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    /** 分钟分时：trends2 按北京时间返回 "时间,价,量,额,均价"；f58 均价缺失时用累计额/量兜底 */
    private fun fetchEmIndexIntraday(code: String): List<ChartPoint> {
        fun requestTrends(fields: String): JSONArray? {
            val url = "https://push2his.eastmoney.com/api/qt/stock/trends2/get?secid=100.$code" +
                      "&fields1=f1&fields2=$fields&ndays=1&iscr=0&ut=$EM_UT"
            val raw = emGet(url, "全球指数分时-东财($code)") ?: return null
            return runCatching {
                JSONObject(raw).optJSONObject("data")?.optJSONArray("trends")
            }.getOrNull()?.takeIf { it.length() > 0 }
        }
        // f56 量 / f57 额 / f58 均价：个别外盘代码不支持扩展字段时回退旧字段组合，保证分时图不空
        val trends = requestTrends("f51,f53,f56,f57,f58")
            ?: requestTrends("f51,f53")
            ?: return emptyList()
        return try {
            val shZone = ZoneId.of("Asia/Shanghai")
            val list = mutableListOf<ChartPoint>()
            var cumAmount = 0.0
            var cumVol = 0.0
            for (i in 0 until trends.length()) {
                val f = trends.optString(i, "").split(",")
                if (f.size < 2 || f[0].length < 16) continue
                val price = f[1].toDoubleOrNull() ?: continue
                if (price <= 0) continue
                val vol    = f.getOrNull(2)?.toDoubleOrNull() ?: Double.NaN
                val amount = f.getOrNull(3)?.toDoubleOrNull() ?: Double.NaN
                val emAvg  = f.getOrNull(4)?.toDoubleOrNull() ?: Double.NaN
                if (vol.isFinite() && vol > 0 && amount.isFinite()) {
                    cumVol += vol
                    cumAmount += amount
                }
                val avg = when {
                    emAvg.isFinite() && emAvg > 0 -> emAvg
                    cumVol > 0 -> cumAmount / cumVol
                    else -> Double.NaN
                }
                val ts = java.time.LocalDateTime.parse(f[0],
                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                    .atZone(shZone).toInstant().epochSecond
                list.add(ChartPoint(ts, price, avg = avg))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    /**
     * 新浪环球指数分钟线：返回北京时间 "HH:mm" 行，格式
     * ["HH:mm","price","avg","vol",(首行)"date","prevClose"]。欧美盘北京时间会跨零点，
     * 时刻回退即视为进入次日；同一分钟多条 tick 保留最后一条（图表要求时间严格递增）。
     */
    private fun fetchSinaGlobalMinute(code: String): List<ChartPoint> {
        val url = "https://gi.finance.sina.com.cn/hq/min?symbol=$code"
        val raw = HttpUtil.get(url, referer = "https://finance.sina.com.cn/",
            label = "全球指数分时-新浪($code)") ?: return emptyList()
        return try {
            val arr = JSONObject(raw).optJSONObject("result")?.optJSONArray("data")
                ?: return emptyList()
            val first = arr.optJSONArray(0) ?: return emptyList()
            val shZone = ZoneId.of("Asia/Shanghai")
            val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            var date = first.optString(4, "").takeIf { it.matches(Regex("""\d{4}-\d{2}-\d{2}""")) }
                ?: java.time.LocalDate.now(shZone).toString()
            var prevMinute = -1
            val byMinute = LinkedHashMap<Long, ChartPoint>()
            for (i in 0 until arr.length()) {
                val row = arr.optJSONArray(i) ?: continue
                val hm = row.optString(0, "")
                if (hm.length != 5 || hm[2] != ':') continue
                val hh = hm.take(2).toIntOrNull() ?: continue
                val mm = hm.takeLast(2).toIntOrNull() ?: continue
                val price = row.optString(1, "").toDoubleOrNull() ?: continue
                if (price <= 0) continue
                val minuteOfDay = hh * 60 + mm
                if (prevMinute >= 0 && minuteOfDay < prevMinute) {
                    date = java.time.LocalDate.parse(date).plusDays(1).toString()
                }
                prevMinute = minuteOfDay
                val ts = java.time.LocalDateTime.parse("$date $hm", fmt)
                    .atZone(shZone).toInstant().epochSecond
                byMinute[ts] = ChartPoint(ts, price)
            }
            byMinute.values.toList()
        } catch (_: Exception) { emptyList() }
    }

    /**
     * 百度股市通美股指数 1 分钟线：marketData 每项一个交易日，p 为
     * "时间戳,MM-DD HH:mm,价,涨跌额,涨跌幅,分钟量,额,累计量,累计额;" 序列（时间戳即盘中时刻的 epoch 秒）。
     * 首行 09:30 是零成交的昨收占位，留着会把开盘跳空画成一段假走势，去掉。
     */
    private fun fetchBaiduUsIndexIntraday(code: String): List<ChartPoint> {
        val url = "https://finance.pae.baidu.com/vapi/v1/getquotation?srcid=5353&pointType=string" +
                  "&group=quotation_index_minute&query=$code&code=$code&market_type=us&newFormat=1"
        val raw = HttpUtil.get(url, referer = "https://gushitong.baidu.com/",
            label = "全球指数分时-百度($code)") ?: return emptyList()
        return try {
            val days = JSONObject(raw).optJSONObject("Result")
                ?.optJSONObject("newMarketData")?.optJSONArray("marketData")
                ?: return emptyList()
            var latest: JSONObject? = null
            for (i in 0 until days.length()) {
                val day = days.optJSONObject(i) ?: continue
                if (latest == null || day.optString("date") > latest.optString("date")) latest = day
            }
            val list = mutableListOf<ChartPoint>()
            for (line in latest?.optString("p").orEmpty().split(';')) {
                val f = line.split(',')
                if (f.size < 6) continue
                val ts    = f[0].toLongOrNull() ?: continue
                val price = f[2].toDoubleOrNull() ?: continue
                if (price <= 0) continue
                val vol = f[5].toDoubleOrNull()?.takeIf { it > 0 } ?: Double.NaN
                list.add(ChartPoint(ts, price, volume = vol))
            }
            list.dropWhile { !it.hasVolume }.ifEmpty { list }
        } catch (_: Exception) { emptyList() }
    }

    /**
     * 新浪美股指数分钟线：type=1 一分钟，type=5 五分钟。只取最后一个交易日
     * （接口返回多日历史，日内图不能混入多日）。行字段 d=美东时间、c=收盘、
     * v=当日真实成交量，参与均价近似。
     * 注意 .INX/.DJI 的 type=1 停更在 2020、type=5 延迟约 30 分钟，道指/标普实际走百度备用源。
     */
    private fun fetchSinaUsIndexMinute(code: String, type: Int): List<ChartPoint> {
        val url = "https://stock.finance.sina.com.cn/usstock/api/json_v2.php/" +
                  "US_MinKService.getMinK?symbol=$code&type=$type"
        val raw = HttpUtil.get(url, referer = "https://finance.sina.com.cn/",
            label = "全球指数分时-新浪美股($code)") ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            if (arr.length() == 0) return emptyList()
            var lastDate = ""
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i)?.optString("d", "") ?: continue
                if (d.length >= 10 && d.substring(0, 10) > lastDate) lastDate = d.substring(0, 10)
            }
            if (lastDate.isEmpty()) return emptyList()
            val nyZone = ZoneId.of("America/New_York")
            val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val d = obj.optString("d", "")
                if (d.length < 19 || !d.startsWith(lastDate)) continue
                val close = obj.optString("c", "").toDoubleOrNull() ?: continue
                if (close <= 0) continue
                val ts = java.time.LocalDateTime.parse(d.substring(0, 19), fmt)
                    .atZone(nyZone).toInstant().epochSecond
                list.add(ChartPoint(ts, close,
                    volume = obj.optString("v", "").toDoubleOrNull()?.takeIf { it > 0 } ?: Double.NaN))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    /** 日(101)/周(102)/月(103)K，东财原生周期。行格式 "日期,开,收,高,低,量" */
    private fun fetchEmIndexHistory(code: String, period: String, count: Int): List<ChartPoint> {        val klt = when (period) { "weekly" -> "102"; "monthly" -> "103"; else -> "101" }
        val url = "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=100.$code" +
                  "&klt=$klt&fqt=0&end=20500101&lmt=$count&fields1=f1,f2,f3&fields2=f51,f52,f53,f54,f55,f56&ut=$EM_UT"
        val raw = emGet(url, "全球指数K线-东财($code)") ?: return emptyList()
        return try {
            val bars = JSONObject(raw).optJSONObject("data")?.optJSONArray("klines") ?: return emptyList()
            val shZone = ZoneId.of("Asia/Shanghai")
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until bars.length()) {
                val f = bars.optString(i, "").split(",")
                if (f.size < 3 || f[0].length < 10) continue
                val close = f[2].toDoubleOrNull() ?: continue
                if (close <= 0) continue
                val ts = java.time.LocalDate.parse(f[0]).atStartOfDay(shZone).toInstant().epochSecond
                list.add(ChartPoint(ts, close,
                    f.getOrElse(1) { "" }.toDoubleOrNull() ?: Double.NaN,
                    f.getOrElse(3) { "" }.toDoubleOrNull() ?: Double.NaN,
                    f.getOrElse(4) { "" }.toDoubleOrNull() ?: Double.NaN,
                    // 全球指数周/月K成交量返回 0，转 NaN 与原 Yahoo 口径一致（不渲染量柱）
                    f.getOrElse(5) { "" }.toDoubleOrNull()?.takeIf { it > 0 } ?: Double.NaN))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    // ── 港股分时 & K 线（腾讯接口）─────────────────────────────────────────

    /**
     * 港股日内分时，用腾讯 proxy.finance.qq.com 接口。
     * 返回格式：每条 "HHMM cumPrice cumVol cumAmount"（累计量），需差分算每分钟价格。
     * 实际价格取每分钟末的实时价（累计量差分仅用于成交量，价格直接用该分钟最新价）。
     */
    private fun fetchHkIntraday(code: String): List<ChartPoint> {
        val url = "https://proxy.finance.qq.com/ifzqgtimg/appstock/app/minute/query" +
                  "?code=hk$code&_var=min_data"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            // 格式：min_data={...}
            val json  = raw.substringAfter("=").trim()
            val wrapper = JSONObject(json).getJSONObject("data")
                .getJSONObject("hk$code").getJSONObject("data")
            val arr   = wrapper.getJSONArray("data")
            val hkZone = ZoneId.of("Asia/Hong_Kong")
            // 开盘前接口返回的是上一交易日曲线：日期以接口字段为准，避免把昨日的分钟线标成今天
            val tradeDate = wrapper.optString("date", "").takeIf { it.length == 8 }
                ?.let { runCatching { LocalDate.parse(it, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull() }
                ?: LocalDate.now(hkZone)
            val list   = mutableListOf<ChartPoint>()
            var prevCumVol = 0.0
            for (i in 0 until arr.length()) {
                val parts = arr.getString(i).split(" ")
                if (parts.size < 2) continue
                val timeStr   = parts[0]           // "HHMM"
                val price     = parts[1].toDoubleOrNull() ?: continue
                val cumVol    = parts.getOrNull(2)?.toDoubleOrNull() ?: 0.0
                val cumAmount = parts.getOrNull(3)?.toDoubleOrNull() ?: Double.NaN
                val vol       = (cumVol - prevCumVol).coerceAtLeast(0.0)
                prevCumVol    = cumVol
                if (price <= 0) continue
                // 该接口给出累计成交量/成交额，直接相除即精确均价
                val avg = if (cumAmount.isFinite() && cumVol > 0) cumAmount / cumVol else Double.NaN
                val hh = timeStr.take(2).toIntOrNull() ?: continue
                val mm = timeStr.takeLast(2).toIntOrNull() ?: continue
                val ts = LocalDateTime.of(tradeDate, LocalTime.of(hh, mm))
                    .atZone(hkZone).toInstant().epochSecond
                list.add(ChartPoint(ts, price, volume = vol, avg = avg))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    /**
     * A 股历史 K 线（日/周/月），腾讯 qfq 前复权接口，分页拉取全量历史。
     * 字段顺序：[date, open, close, high, low, volume, {}, change%, amount, ...]
     */
    private fun fetchTencentAShareHistory(symbol: String, period: String, @Suppress("UNUSED_PARAMETER") count: Int): List<ChartPoint> {
        val periodParam = when (period) {
            "weekly"    -> "week"
            "monthly"   -> "month"
            "quarterly" -> "season"
            "yearly"    -> "year"
            else        -> "day"
        }
        val shZone  = ZoneId.of("Asia/Shanghai")
        val PAGE    = 300
        val all     = mutableListOf<ChartPoint>()
        var endDate = ""   // 空字符串表示拉到最新

        while (true) {
            val varName = "kline_${periodParam}qfq"
            val url = "https://proxy.finance.qq.com/ifzqgtimg/appstock/app/newfqkline/get" +
                      "?param=$symbol,$periodParam,,$endDate,$PAGE,qfq&_var=$varName"
            val raw  = HttpUtil.get(url) ?: break
            val page = try {
                val json = raw.substringAfter("=").trim()
                val symObj = JSONObject(json).getJSONObject("data").getJSONObject(symbol)
                // 优先前复权（qfqday/qfqweek/qfqmonth），不支持时 fallback 非复权（day/week/month）
                val bars = symObj.optJSONArray("qfq$periodParam")
                    ?.takeIf { it.length() > 0 }
                    ?: symObj.optJSONArray(periodParam)
                    ?: break
                val list = mutableListOf<ChartPoint>()
                for (i in 0 until bars.length()) {
                    val bar  = bars.getJSONArray(i)
                    val date = bar.optString(0, "")
                    if (date.isEmpty()) continue
                    val open  = bar.optString(1, "").toDoubleOrNull() ?: Double.NaN
                    val close = bar.optString(2, "").toDoubleOrNull() ?: continue
                    val high  = bar.optString(3, "").toDoubleOrNull() ?: Double.NaN
                    val low   = bar.optString(4, "").toDoubleOrNull() ?: Double.NaN
                    val vol   = bar.optString(5, "").toDoubleOrNull() ?: Double.NaN
                    val ts    = java.time.LocalDate.parse(date)
                        .atStartOfDay(shZone).toInstant().epochSecond
                    list.add(ChartPoint(ts, close, open, high, low, vol))
                }
                list
            } catch (_: Exception) { break }

            if (page.isEmpty()) break
            // 插到列表头部（向前翻页）
            all.addAll(0, page)
            // 已到上市首日（返回条数不足一页），结束
            if (page.size < PAGE) break
            // 下一页 endDate = 本页最早日期的前一天
            val earliest = java.time.Instant.ofEpochSecond(page.first().time)
                .atZone(shZone).toLocalDate().minusDays(1).toString()
            endDate = earliest
        }
        return all
    }

    /**
     * 港股历史 K 线（日/周/月），用腾讯 newfqkline 接口（个股与指数通用，如 07709 / HSTECH）。
     * 字段顺序：[date, open, close, high, low, volume, {}, change, amount, ...]
     * （open/close 顺序已用实时行情 qt.gtimg.cn 交叉验证，勿再调换）
     */
    private fun fetchHkHistory(code: String, period: String, count: Int): List<ChartPoint> {
        val periodParam = when (period) {
            "weekly"    -> "week"
            "monthly"   -> "month"
            "quarterly" -> "season"
            "yearly"    -> "year"
            else        -> "day"
        }
        val url = "https://proxy.finance.qq.com/ifzqgtimg/appstock/app/newfqkline/get" +
                  "?param=hk$code,$periodParam,,,$count,qfq&_var=kline_${periodParam}qfq"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            val json  = raw.substringAfter("=").trim()
            val bars  = JSONObject(json).getJSONObject("data")
                .getJSONObject("hk$code").getJSONArray(periodParam)
            val shZone = ZoneId.of("Asia/Hong_Kong")
            val list   = mutableListOf<ChartPoint>()
            for (i in 0 until bars.length()) {
                val bar  = bars.getJSONArray(i)
                val date = bar.optString(0, "")
                if (date.isEmpty()) continue
                val open   = bar.optString(1, "").toDoubleOrNull() ?: Double.NaN
                val close  = bar.optString(2, "").toDoubleOrNull() ?: continue
                val high   = bar.optString(3, "").toDoubleOrNull() ?: Double.NaN
                val low    = bar.optString(4, "").toDoubleOrNull() ?: Double.NaN
                val vol    = bar.optString(5, "").toDoubleOrNull() ?: Double.NaN
                val ts     = java.time.LocalDate.parse(date)
                    .atStartOfDay(shZone).toInstant().epochSecond
                list.add(ChartPoint(ts, close, open, high, low, vol))
            }
            list.takeLast(count)
        } catch (_: Exception) { emptyList() }
    }

    /**
     * 腾讯美指历史 K 线（usIXIC 等），同 fetchHkHistory 接口，但美股指数数组无 qfq 前缀
     * （实测响应为 data.usIXIC.day；保留 qfq 优先仅作防御）。
     * 字段顺序：[date, open, close, high, low, volume, {}, change, amount, ...]，
     * open/close 顺序已用响应内 qt 实时快照交叉验证。
     */
    private fun fetchTencentGlobalIndexHistory(code: String, period: String, count: Int): List<ChartPoint> {
        val periodParam = when (period) {
            "weekly"  -> "week"
            "monthly" -> "month"
            else      -> "day"
        }
        val url = "https://proxy.finance.qq.com/ifzqgtimg/appstock/app/newfqkline/get" +
                  "?param=$code,$periodParam,,,$count,qfq&_var=kline_${periodParam}qfq"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            val json   = raw.substringAfter("=").trim()
            val symObj = JSONObject(json).getJSONObject("data").getJSONObject(code)
            val bars   = symObj.optJSONArray("qfq$periodParam")?.takeIf { it.length() > 0 }
                ?: symObj.optJSONArray(periodParam)
                ?: return emptyList()
            // 与 fetchEmIndexHistory 同口径：日K按上海日切取 ts，仅作排序/定位键
            val shZone = ZoneId.of("Asia/Shanghai")
            val list   = mutableListOf<ChartPoint>()
            for (i in 0 until bars.length()) {
                val bar  = bars.getJSONArray(i)
                val date = bar.optString(0, "")
                if (date.isEmpty()) continue
                val close = bar.optString(2, "").toDoubleOrNull() ?: continue
                val ts    = java.time.LocalDate.parse(date)
                    .atStartOfDay(shZone).toInstant().epochSecond
                list.add(ChartPoint(ts, close,
                    bar.optString(1, "").toDoubleOrNull() ?: Double.NaN,
                    bar.optString(3, "").toDoubleOrNull() ?: Double.NaN,
                    bar.optString(4, "").toDoubleOrNull() ?: Double.NaN,
                    bar.optString(5, "").toDoubleOrNull() ?: Double.NaN))
            }
            list.takeLast(count)
        } catch (_: Exception) { emptyList() }
    }

    /**
     * 腾讯美指日内分时：与 fetchHkIntraday 同接口同格式（"HHMM price cumVol ..."），
     * 行内时刻为美东盘面本地时间，日切与 ts 换算按 America/New_York。
     */
    private fun fetchTencentGlobalIndexIntraday(code: String): List<ChartPoint> {
        val url = "https://proxy.finance.qq.com/ifzqgtimg/appstock/app/minute/query" +
                  "?code=$code&_var=min_data"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            val json = raw.substringAfter("=").trim()
            val arr  = JSONObject(json).getJSONObject("data").getJSONObject(code)
                .getJSONObject("data").getJSONArray("data")
            val usZone = ZoneId.of("America/New_York")
            val today  = java.time.LocalDate.now(usZone)
            val list   = mutableListOf<ChartPoint>()
            var prevCumVol = 0.0
            for (i in 0 until arr.length()) {
                val parts = arr.getString(i).split(" ")
                if (parts.size < 2) continue
                val price  = parts[1].toDoubleOrNull() ?: continue
                if (price <= 0) continue
                val cumVol = parts.getOrNull(2)?.toDoubleOrNull() ?: 0.0
                val cumAmount = parts.getOrNull(3)?.toDoubleOrNull() ?: Double.NaN
                val vol    = (cumVol - prevCumVol).coerceAtLeast(0.0)
                prevCumVol = cumVol
                val avg = if (cumAmount.isFinite() && cumVol > 0) cumAmount / cumVol else Double.NaN
                val hh = parts[0].take(2).toIntOrNull() ?: continue
                val mm = parts[0].takeLast(2).toIntOrNull() ?: continue
                val ts = java.time.LocalDateTime.of(today, java.time.LocalTime.of(hh, mm))
                    .atZone(usZone).toInstant().epochSecond
                list.add(ChartPoint(ts, price, volume = vol, avg = avg))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    // ── 同花顺自有指数（{code}.THS）────────────────────────────────────
    // THS 自有板块指数，接口免鉴权；JSONP 包装由 MarketDataService.thsJsonBody 拆掉。
    // 分时 data 行："HHMM,指数价,累计成交额,成分股均价,累计成交量"。
    // 第 4 列是成分股算术均价（约 12 元），与指数点位不同量纲，不能直接当均价线；
    // 均价线交给 withApproxAvg 用指数价按成交量增量加权重算。

    private const val THS_BASE = "https://d.10jqka.com.cn/v6"
    private const val THS_REFERER = "https://q.10jqka.com.cn/"

    private fun fetchThsIntraday(code: String): List<ChartPoint> {
        if (MarketDataService.isThsThrottled()) return emptyList()
        val (status, raw) = HttpUtil.getWithStatus("$THS_BASE/time/48_$code/last.js",
            referer = THS_REFERER, label = "同花顺指数-分时($code)")
        if (status == 403 || status == 429) {
            MarketDataService.noteThsThrottled()
            return emptyList()
        }
        if (status != 200 || raw.isNullOrBlank()) return emptyList()
        return try {
            val obj = JSONObject(MarketDataService.thsJsonBody(raw)).optJSONObject("48_$code")
                ?: return emptyList()
            val zone = ZoneId.of("Asia/Shanghai")
            // 用响应自带日期而非本地今天：盘前/休市时接口回落的是上一交易日
            val day = obj.optJSONArray("dates")?.optString(0).orEmpty()
            val date = if (day.length == 8) java.time.LocalDate.parse(day, java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
                       else java.time.LocalDate.now(zone)
            val list = mutableListOf<ChartPoint>()
            var prevVol = 0.0
            for (row in obj.optString("data").split(';')) {
                val f = row.split(',')
                if (f.size < 5 || f[0].length != 4) continue
                val price = f[1].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
                val cumVol = f[4].toDoubleOrNull() ?: 0.0
                val vol = (cumVol - prevVol).coerceAtLeast(0.0)
                prevVol = cumVol
                val hh = f[0].take(2).toIntOrNull() ?: continue
                val mm = f[0].takeLast(2).toIntOrNull() ?: continue
                val ts = java.time.LocalDateTime.of(date, java.time.LocalTime.of(hh, mm))
                    .atZone(zone).toInstant().epochSecond
                list.add(ChartPoint(time = ts, value = price, volume = vol))
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    // 日线按年归档：先读 last.js 元数据（start=最早日期、year=各年交易日数、data=最近约 140 日），
    // 再按周期/数量从近年向前回溯。历史年份文件缓存后不重复请求；当年文件短缓存以反映当日新数据。
    // last.js 自带的近 140 日作为兜底：年份文件被限流或个别失败时仍能画出近期 K 线。
    private data class ThsLineMeta(
        val startYear: Int,
        val yearCounts: Map<Int, Int>,
        val recentRows: List<ChartPoint> = emptyList()
    )
    private data class ThsYearRows(val rows: List<ChartPoint>, val at: Long)
    private val thsLineMetaCache = java.util.concurrent.ConcurrentHashMap<String, Pair<ThsLineMeta, Long>>()
    private val thsYearRowsCache = java.util.concurrent.ConcurrentHashMap<String, ThsYearRows>()
    private const val THS_LINE_META_TTL = 24 * 60 * 60 * 1000L
    private const val THS_YEAR_CURRENT_TTL = 60_000L
    private const val THS_MAX_YEARS_PER_LOAD = 12

    private fun parseThsDailyRows(data: String, zone: ZoneId): List<ChartPoint> {
        val list = mutableListOf<ChartPoint>()
        for (row in data.split(';')) {
            val f = row.split(',')
            if (f.size < 6 || f[0].length != 8) continue
            val close = f[4].toDoubleOrNull()?.takeIf { it > 0 } ?: continue
            val ts = try {
                java.time.LocalDate.parse(f[0], java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
                    .atStartOfDay(zone).toInstant().epochSecond
            } catch (_: Exception) { continue }
            list.add(ChartPoint(
                time = ts, value = close,
                open = f[1].toDoubleOrNull() ?: Double.NaN,
                high = f[2].toDoubleOrNull() ?: Double.NaN,
                low  = f[3].toDoubleOrNull() ?: Double.NaN,
                volume = f[5].toDoubleOrNull() ?: Double.NaN
            ))
        }
        return list
    }

    private fun fetchThsLineMeta(code: String, now: Long): ThsLineMeta? {
        val cached = thsLineMetaCache[code]
        if (cached != null && now - cached.second < THS_LINE_META_TTL) return cached.first
        if (MarketDataService.isThsThrottled(now)) return cached?.first
        val (status, raw) = HttpUtil.getWithStatus("$THS_BASE/line/48_$code/01/last.js",
            referer = THS_REFERER, label = "同花顺指数-日线元数据($code)")
        if (status == 403 || status == 429) {
            MarketDataService.noteThsThrottled(now)
            return cached?.first
        }
        if (status != 200 || raw.isNullOrBlank()) return cached?.first
        val meta = try {
            val obj = JSONObject(MarketDataService.thsJsonBody(raw))
            val startYear = obj.optString("start").take(4).toIntOrNull()
            if (startYear == null || startYear !in 1990..2100) null else {
                val yearCounts = HashMap<Int, Int>()
                obj.optJSONObject("year")?.let { years ->
                    for (k in years.keys()) {
                        val y = k.toIntOrNull() ?: continue
                        yearCounts[y] = years.optInt(k, 0)
                    }
                }
                val zone = ZoneId.of("Asia/Shanghai")
                ThsLineMeta(startYear, yearCounts, parseThsDailyRows(obj.optString("data"), zone))
            }
        } catch (_: Exception) { null }
        if (meta != null) {
            thsLineMetaCache[code] = meta to now
            return meta
        }
        return cached?.first
    }

    /** 按周期与数量估算所需日线根数，避免为少量数据拉取全部年份文件 */
    private fun thsDailyRowsNeeded(period: String, count: Int): Int {
        val factor = when (period) {
            "weekly" -> 5
            "monthly" -> 22
            "quarterly" -> 65
            "yearly" -> 250
            else -> 1
        }
        return (count.coerceAtLeast(1) * factor).coerceAtMost(12_000)
    }

    private fun fetchThsDaily(code: String, period: String, count: Int): List<ChartPoint> {
        val now = System.currentTimeMillis()
        val zone = ZoneId.of("Asia/Shanghai")
        val thisYear = java.time.LocalDate.now(zone).year
        val needRows = thsDailyRowsNeeded(period, count)
        val meta = fetchThsLineMeta(code, now)

        val yearsToFetch = mutableListOf<Int>()
        if (meta != null) {
            val counts = meta.yearCounts
            var sum = 0
            var y = thisYear
            while (y >= meta.startYear && yearsToFetch.size < THS_MAX_YEARS_PER_LOAD) {
                val n = if (counts.isEmpty()) 240 else (counts[y] ?: 0)
                if (n > 0) {
                    yearsToFetch.add(y)
                    sum += n
                    if (sum >= needRows) break
                }
                y--
            }
        } else {
            // 元数据失败时退回最近 3 年，避免无界请求
            for (y in thisYear downTo maxOf(1990, thisYear - 2)) yearsToFetch.add(y)
        }

        val merged = ArrayList<ChartPoint>()
        var failures = 0
        for (year in yearsToFetch) {
            val cacheKey = "$code:$year"
            val cached = thsYearRowsCache[cacheKey]
            if (cached != null && (year < thisYear || now - cached.at < THS_YEAR_CURRENT_TTL)) {
                merged.addAll(cached.rows)
                continue
            }
            if (MarketDataService.isThsThrottled(now)) {
                if (cached != null) merged.addAll(cached.rows)
                continue
            }
            val (status, raw) = HttpUtil.getWithStatus("$THS_BASE/line/48_$code/01/$year.js",
                referer = THS_REFERER, label = "同花顺指数-日线($code/$year)")
            if (status == 403 || status == 429) {
                MarketDataService.noteThsThrottled(now)
                if (cached != null) merged.addAll(cached.rows)
                continue
            }
            if (status != 200 || raw.isNullOrBlank()) {
                failures++
                if (cached != null) merged.addAll(cached.rows)
                if (failures >= 2) break
                continue
            }
            failures = 0
            val rows = try {
                parseThsDailyRows(JSONObject(MarketDataService.thsJsonBody(raw)).optString("data"), zone)
            } catch (_: Exception) { emptyList() }
            if (rows.isNotEmpty()) {
                if (thsYearRowsCache.size > 4000) thsYearRowsCache.clear()
                thsYearRowsCache[cacheKey] = ThsYearRows(rows, now)
                merged.addAll(rows)
            } else if (cached != null) merged.addAll(cached.rows)
        }
        if (meta != null) merged.addAll(meta.recentRows)
        return merged.distinctBy { it.time }.sortedBy { it.time }
    }

    // ── Fund NAV history（天天基金 pingzhongdata）─────────────────────────

    private fun fetchFundNavHistory(code: String): List<ChartPoint> {
        val url = "https://fund.eastmoney.com/pingzhongdata/$code.js"
        val raw = HttpUtil.get(url) ?: return emptyList()
        return try {
            // 提取 Data_netWorthTrend = [{"x":ms,"y":nav,...},...]
            val m = Regex("""Data_netWorthTrend\s*=\s*(\[.*?]);""", RegexOption.DOT_MATCHES_ALL)
                .find(raw) ?: return emptyList()
            val arr = JSONArray(m.groupValues[1])
            val list = mutableListOf<ChartPoint>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val ms  = obj.optLong("x", -1L).takeIf { it > 0 } ?: continue
                val nav = obj.optDouble("y", Double.NaN).takeIf { it.isFinite() && it > 0 } ?: continue
                list.add(ChartPoint(ms / 1000L, nav))   // ms → seconds
            }
            list
        } catch (_: Exception) { emptyList() }
    }

    // ── Utilities ────────────────────────────────────────────────────────

    /**
     * 无成交额字段的源（新浪期货分时、Yahoo 兜底）：用分钟收盘价按成交量加权近似均价。
     * 已带精确均价的点保持不变，但仍计入累计量，保证后续点的权重完整。
     * 源均价越出当日价格区间时整段作废改用近似：指数的"成交额/成交量"不是元/股
     * （新浪 A 股指数≈十几、腾讯恒指/恒生科技恒为 10000），直接画会把主图压扁。
     */
    private fun withApproxAvg(points: List<ChartPoint>): List<ChartPoint> {
        val base = if (hasImplausibleAvg(points)) {
            points.map { if (it.hasAvg) it.copy(avg = Double.NaN) else it }
        } else points
        var cumPv = 0.0
        var cumV = 0.0
        return base.map { p ->
            if (p.hasVolume) {
                cumPv += p.value * p.volume
                cumV += p.volume
            }
            if (p.hasAvg || cumV <= 0) p else p.copy(avg = cumPv / cumV)
        }
    }

    /** 真实成交均价必落在当日成交价区间内；容差吸收仅有收盘价的源漏掉的分钟内极值 */
    private fun hasImplausibleAvg(points: List<ChartPoint>): Boolean {
        var lo = Double.POSITIVE_INFINITY
        var hi = Double.NEGATIVE_INFINITY
        for (p in points) {
            lo = minOf(lo, if (p.low.isFinite() && p.low > 0) p.low else p.value)
            hi = maxOf(hi, if (p.high.isFinite() && p.high > 0) p.high else p.value)
        }
        if (!lo.isFinite() || !hi.isFinite()) return false
        val min = lo * (1 - AVG_RANGE_TOLERANCE)
        val max = hi * (1 + AVG_RANGE_TOLERANCE)
        return points.any { it.hasAvg && (it.avg < min || it.avg > max) }
    }

    private fun normalizeFuture(raw: String): String {
        val v = raw.trim()
        if (v.startsWith("nf_") || v.startsWith("hf_")) {
            val parts = v.split("_", limit = 2)
            return "${parts[0].lowercase()}_${(parts.getOrElse(1) { "" }).uppercase()}"
        }
        return "nf_${v.uppercase()}"
    }

    private fun todayKey(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd")
        sdf.timeZone = TimeZone.getTimeZone("Asia/Shanghai")
        return sdf.format(java.util.Date())
    }
}
