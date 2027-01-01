package com.stocklite.plugin.state

// ── 持久化数据模型（XML 序列化要求：无参构造 + var 属性）──

class StockGroupData {
    var id: String = ""
    var name: String = ""
    var createdAt: Long = 0L
    /** 组内成员顺序（股票 id）。为空表示尚未自定义，按股票全局 sortOrder 展示 */
    var memberOrder: MutableList<String> = ArrayList()
}

class StockData {
    var id: String = ""
    var symbol: String = ""
    var name: String = ""
    /** 自定义显示名称（别名），为空时显示 name；仅影响展示，搜索/行情/AI仍用真实名称 */
    var alias: String = ""
    /** 主分组，兼容旧版数据与旧备份文件；新数据始终等于 groupIds 的第一项 */
    var groupId: String = ""
    /** 所属分组（可多选）。为空时回落到旧字段 groupId */
    var groupIds: MutableList<String> = ArrayList()
    var costPrice: Double = 0.0
    var quantity: Double = 0.0
    var sortOrder: Int = 0
    var createdAt: Long = 0L
    /** 最后一次修改成本价或持仓数量的时间戳（毫秒），用于今日盈亏的计算口径判断 */
    var updatedAt: Long = 0L
    /**
     * 今日首次修改前的持仓数量快照（股数）。
     * 仅在 updatedAt 为今天时有效，用于区分「老仓」和「今日变动部分」：
     * - 老仓 (snapshotQty)：以昨收为基准计算今日盈亏
     * - 新增/减仓 (quantity - snapshotQty)：以当前均价（costPrice）为基准
     * 未修改过（snapshotQty == -1）表示无快照，退化为统一逻辑。
     */
    var snapshotQty: Double = -1.0
    /** 今日首次修改前的成本价快照 */
    var snapshotCostPrice: Double = 0.0

    /** 实际所属分组：兼容只有 groupId 的旧数据 */
    fun memberGroupIds(): List<String> =
        if (groupIds.isEmpty()) listOf(groupId).filter { it.isNotBlank() } else groupIds
}

class FundGroupData {
    var id: String = ""
    var name: String = ""
    var createdAt: Long = 0L
}

class FundData {
    var id: String = ""
    var code: String = ""
    var name: String = ""
    /** 自定义显示名称（别名），为空时显示 name */
    var alias: String = ""
    var groupId: String = ""
    var costNav: Double = 0.0
    var shares: Double = 0.0
    var sortOrder: Int = 0
    var createdAt: Long = 0L
}

class FutureGroupData {
    var id: String = ""
    var name: String = ""
    var createdAt: Long = 0L
}

class FutureData {
    var id: String = ""
    var symbol: String = ""
    var name: String = ""
    /** 自定义显示名称（别名），为空时显示 name */
    var alias: String = ""
    var groupId: String = ""
    var sortOrder: Int = 0
    var createdAt: Long = 0L
}

class CryptoGroupData {
    var id: String = ""
    var name: String = ""
    var createdAt: Long = 0L
}

class CryptoData {
    var id: String = ""
    /** Gate 风格交易对，如 "BTC_USDT"（价格以报价币计价） */
    var symbol: String = ""
    var name: String = ""
    /** 自定义显示名称（别名），为空时显示 name */
    var alias: String = ""
    var groupId: String = ""
    var sortOrder: Int = 0
    var createdAt: Long = 0L
}

// ── 价格提醒（持久化）──
class PriceAlertData {
    var id: String = ""
    var symbol: String = ""   // e.g. "sh600519"
    var name: String = ""
    var targetPrice: Double = 0.0
    var alertType: String = "ABOVE"  // "ABOVE" | "BELOW"
    var enabled: Boolean = true
    var triggered: Boolean = false
    var createdAt: Long = 0L
}

// ── 列宽记忆（持久化）──
class ColumnWidthEntry {
    var key: String = ""    // e.g. "stock.name", "fund.nav"
    var width: Int = 80
}

// ── 行情数据（运行时，不持久化）──

/** 盘前/盘后会话标识 */
enum class ExtendedSession { PRE_MARKET, POST_MARKET }

/** 盘口单档：价格（元）与挂单量（手） */
data class OrderBookLevel(val price: Double, val lots: Long)

/** 五档盘口：bids/asks 均按一档到五档排列 */
data class OrderBook(
    val bids: List<OrderBookLevel> = emptyList(),
    val asks: List<OrderBookLevel> = emptyList()
)

data class StockQuote(
    val symbol: String,
    val name: String,
    val price: Double,
    val prevClose: Double,
    val change: Double,
    val changePercent: Double,
    val updateTime: Long = System.currentTimeMillis(),
    /** 盘前或盘后价格（仅美股，非交易时段时才有值） */
    val extendedPrice: Double? = null,
    /** 盘前/盘后相对昨收的涨跌幅% */
    val extendedChangePercent: Double? = null,
    /** 当前处于盘前还是盘后 */
    val extendedSession: ExtendedSession? = null,
    /** true 表示价格/涨跌来自 A 股早盘集合竞价撮合（9:15–9:30 窗口内，腾讯源） */
    val isAuction: Boolean = false,
    /** A 股封单手数：涨停时为买一挂单量（正），跌停时为卖一挂单量（负）；未封板为 null */
    val sealLots: Long? = null,
    /** A 股五档盘口；非 A 股或盘口缺失时为 null */
    val book: OrderBook? = null,
    /** A 股当日累计成交量（股） */
    val volumeShares: Long? = null,
    /** A 股当日累计成交额（元） */
    val amountYuan: Double? = null,
    /** 集合竞价累计匹配量（手），腾讯竞价源 f[10]/f[20]；非竞价期为 null */
    val auctionMatchLots: Long? = null,
    /** 集合竞价未匹配量（手，带符号：正=未匹配买，负=未匹配卖），腾讯 f[11..28] 中价格为 0 的档位汇总；非竞价期为 null */
    val auctionUnmatchedLots: Long? = null,
    /** 行情出处时间（毫秒时间戳，交易所侧），0 表示未知 */
    val quoteTime: Long = 0L,
    /** 当日是否已产生有效成交；false 表示停牌/未开盘/竞价未撮合，涨跌幅无意义应显示 "--" */
    val hasTrade: Boolean = true
)

/**
 * A 股单票详情快照（右键「股票详情」）。
 * 数值为 null 表示接口未提供（亏损股 PE、ETF 财务字段等）。
 * 单位约定：成交量/盘后量为手，成交额/市值为元，股本为股。
 */
data class StockDetail(
    val symbol: String,
    val name: String,
    val price: Double? = null,
    val change: Double? = null,
    val changePercent: Double? = null,
    val high: Double? = null,
    val low: Double? = null,
    val open: Double? = null,
    val prevClose: Double? = null,
    val volumeLots: Double? = null,
    val amountYuan: Double? = null,
    val turnoverRate: Double? = null,
    val amplitude: Double? = null,
    val peStatic: Double? = null,
    val peTtm: Double? = null,
    val peDynamic: Double? = null,
    val epsTtm: Double? = null,
    val bps: Double? = null,
    val pb: Double? = null,
    val floatShares: Double? = null,
    val totalShares: Double? = null,
    val floatCapYuan: Double? = null,
    val totalCapYuan: Double? = null,
    val afterHoursVolumeLots: Double? = null,
    val afterHoursAmountYuan: Double? = null,
    val quoteTime: Long? = null,
    val source: String = "",
    /** 场内基金（ETF/LOF）：详情页改为展示净值/份额/IOPV 而非估值指标 */
    val isFund: Boolean = false
)

/** 所属板块（行业/概念），涨跌幅单位 %. */
data class StockBoard(
    val code: String,
    val name: String,
    val changePercent: Double? = null
)

/**
 * 主力/散户资金博弈（逐笔口径，金额单位：元）。
 * 主力 = 超大单 + 大单，散户 = 中单 + 小单；流入/流出为成交额，四者之和约等于当日成交额。
 * 主源腾讯，东财兜底；两者阈值略有差异，数值相差通常在 1% 内。
 */
data class StockFundFlow(
    val mainIn: Double,
    val mainOut: Double,
    val retailIn: Double,
    val retailOut: Double
) {
    val mainNet: Double get() = mainIn - mainOut
    val retailNet: Double get() = retailIn - retailOut
    val total: Double get() = mainIn + mainOut + retailIn + retailOut
    /** 主力成交占比 0..1，NaN 表示无有效数据 */
    val mainShare: Double get() = if (total <= 0.0) Double.NaN else (mainIn + mainOut) / total
}

/**
 * 资金分时趋势（仅 A 股）：交易日内的分钟级累计主力净流入与股价涨跌幅。
 * 主力净流入取东财逐笔口径（大单 + 超大单），涨跌幅用腾讯分钟价与昨收换算。
 */
data class StockFundFlowTrend(
    /** 交易日 yyyy-MM-dd */
    val date: String,
    val points: List<Point>
) {
    /**
     * @param minute 交易分钟索引：0 = 09:30，120 = 11:30/13:00，240 = 15:00（午休压缩）
     * @param mainNet 累计主力净流入（元）
     * @param pct 股价涨跌幅（%），无昨收或价格缺失时为 NaN
     */
    data class Point(val minute: Int, val mainNet: Double, val pct: Double)
}

data class FundQuote(
    val code: String,
    val name: String,
    val nav: Double,
    val changePercent: Double,
    val date: String
)

/** 场内基金（ETF/LOF）补充信息：净值、份额与实时参考净值；items 服务端缺失时为 null */
data class StockFundInfo(
    val navUnit: Double? = null,   // 单位净值
    val navCum: Double? = null,    // 累计净值
    val shares: Double? = null,    // 基金份额（份）
    val iopv: Double? = null,      // 实时参考净值（IOPV）
    val premiumRate: Double? = null, // 折溢价率 %（负数表示折价）
    val navDate: String = ""       // 净值日期 yyyy-MM-dd
)

data class FutureQuote(
    val symbol: String,
    val name: String,
    val price: Double,
    val prevClose: Double,
    val change: Double,
    val changePercent: Double
)

/**
 * 加密货币行情（运行时，不持久化）。
 * 加密市场 7×24 无休市，涨跌幅口径为滚动 24 小时（非"昨收"概念）。
 */
data class CryptoQuote(
    val symbol: String,
    val price: Double,
    /** 滚动 24h 涨跌幅 % */
    val changePercent: Double,
    val high24h: Double,
    val low24h: Double,
    /** 24h 成交额（报价币，通常 USDT） */
    val quoteVolume: Double
)

data class GlobalIndexQuote(
    val symbol: String,
    val name: String,
    val value: Double,
    val changePercent: Double,
    val isOpen: Boolean,
    val market: String,
    /** 本次取到的数据是否来自延迟源（如 Yahoo 免费接口，约15分钟延迟），而非新浪/腾讯实时源 */
    val isDelayed: Boolean = false
)

/**
 * A股（沪深北三市）大盘概览。各字段独立可空——单项接口失败时该项显示"--"，不影响其它已取到的数据。
 * 数据源均为东方财富 push2 系列免费接口（实测确认，无需登录/鉴权）。
 */
data class MarketBreadthData(
    val upCount: Int? = null,
    val downCount: Int? = null,
    val flatCount: Int? = null,
    val limitUpCount: Int? = null,
    val limitDownCount: Int? = null,
    /** 涨跌停家数所属交易日（yyyy-MM-dd），盘前/周末为上一交易日；仅用于悬浮口径提示 */
    val limitDataDate: String? = null,
    /** 三市（沪+深+北）成交额合计，单位：元。北交所取不到时为沪深两市合计 */
    val totalTurnover: Double? = null,
    /** 沪市成交额（上证指数成交额字段 = 沪市全市场），单位：元 */
    val shTurnover: Double? = null,
    /** 深市成交额（深证成指成交额字段 = 深市全市场），单位：元 */
    val szTurnover: Double? = null,
    /** 北交所成交额（北证50成交额字段 = 北交所全市场），单位：元 */
    val bjTurnover: Double? = null,
    /** 上一交易日截至同一时刻的三市成交额累计（元），用于增/缩量同期比较 */
    val prevTurnoverSameTime: Double? = null,
    /** 上一交易日日期（yyyy-MM-dd），来自分钟线实际日期，自动跳过周末/节假日 */
    val prevTurnoverDate: String? = null,
    /** 大盘股代理：沪深300涨跌幅% */
    val largeCapPct: Double? = null,
    /** 中盘股代理：中证500涨跌幅% */
    val midCapPct: Double? = null,
    /** 小盘股代理：中证1000涨跌幅% */
    val smallCapPct: Double? = null,
    /** 领涨行业板块 TOP6（已过滤成分股<5只的冷门板块），为空表示接口失败 */
    val topSectors: List<SectorPct> = emptyList(),
    /** 领跌行业板块 TOP6（同上过滤规则） */
    val bottomSectors: List<SectorPct> = emptyList(),
    /** 主力资金净流入（沪深两市合计），单位：元，负数为净流出 */
    val mainNetInflow: Double? = null,
    /** 沪深300股指期货（主力合约）收盘后龙虎榜：中信期货(代客) 与前20名会员合计的多空持仓 */
    val futuresPosition: IndexFuturesPosition? = null
)

/**
 * A股涨跌分布（东财 push2ex `getTopicZDFenBu`）。
 * 接口按 1% 粒度返回 23 个桶：-11…-1、0、1…11，正数第 k 桶为涨幅 (k-1, k]%，负数为跌幅，
 * 0 为平盘，±11 为涨跌停桶。
 * @param date 数据归属交易日 yyyyMMdd（即接口 qdate；盘前/周末为非交易日时自动是上一交易日）
 * @param buckets 桶编号 → 该区间家数
 */
data class MarketDistribution(val date: String, val buckets: Map<Int, Int>) {

    /** 展示用日期 yyyy-MM-dd */
    val dateLabel: String
        get() = if (date.length == 8) "${date.take(4)}-${date.substring(4, 6)}-${date.substring(6)}" else date

    private fun b(key: Int) = buckets[key] ?: 0

    /**
     * 卡片 11 段家数：涨停 / >7% / 7~5% / 5~2% / 2~0% / 平 / 0~2% / 2~5% / 5~7% / >7% / 跌停。
     * 仅把接口返回的相邻 1% 桶相加，不做个股级统计；涨跌停优先取涨跌停池家数
     * （封板口径权威值），未取到时回落到接口的 ±11 桶值。
     */
    fun bands(limitUp: Int? = null, limitDown: Int? = null): List<Int> = listOf(
        limitUp ?: b(11),
        b(8) + b(9) + b(10),
        b(6) + b(7),
        b(3) + b(4) + b(5),
        b(1) + b(2),
        b(0),
        b(-1) + b(-2),
        b(-3) + b(-4) + b(-5),
        b(-6) + b(-7),
        b(-8) + b(-9) + b(-10),
        limitDown ?: b(-11)
    )
}

/** 涨停/跌停个股一行（东财 涨停池 / 跌停池） */
data class LimitStock(
    val code: String,
    val symbol: String,       // sh/sz/bj + 6 位代码
    val name: String,
    val price: Double,        // 元
    val changePct: Double,    // %
    /** 封单资金（元），涨停为买一封单、跌停为卖一封单 */
    val sealFund: Double,
    /** 涨停：连板数；跌停：连续跌停天数 */
    val streak: Int,
    /** 涨停：首次封板时间 HH:mm:ss；跌停无此字段为空串 */
    val firstSeal: String,
    /** 最后封板 / 最后跌停时间 HH:mm:ss */
    val lastSeal: String,
    /** 涨停：炸板次数；跌停：开板次数 */
    val breakCount: Int,
    val sector: String,
    /** 流通市值（元） */
    val floatCap: Double
)

/** 涨停/跌停池：count 为接口 tc（家数权威值），stocks 为明细 */
data class LimitPool(val count: Int, val stocks: List<LimitStock>)

/**
 * 股指期货会员持仓龙虎榜快照（中金所官方数据，东方财富镜像）。
 * 统计口径：四大期指（IH/IF/IC/IM）全部合约月份合计，与东财"品种合计"口径一致，非仅主力合约。
 * @param tradeDate 数据对应的交易日"MM-dd"，非当日说明当日尚未收盘结算、仍是上一交易日数据
 * @param citicLong/citicShort 中信期货(代客) 持多单/空单量（手）
 * @param citicLongChange/citicShortChange 中信较上一交易日的多单/空单增减（手）
 * @param mainForceLong/mainForceShort 前20名会员（"本日合计"，即龙虎榜官方汇总口径）持多单/空单量（手）
 * @param mainForceLongChange/mainForceShortChange 前20名会员合计较上一交易日的多单/空单增减（手）
 * @param citicByVariety 中信各品种净加空明细
 */
data class IndexFuturesPosition(
    val tradeDate: String,
    val citicLong: Double,
    val citicShort: Double,
    val citicLongChange: Double,
    val citicShortChange: Double,
    val mainForceLong: Double,
    val mainForceShort: Double,
    val mainForceLongChange: Double = Double.NaN,
    val mainForceShortChange: Double = Double.NaN,
    val citicByVariety: List<VarietyNetChange> = emptyList(),
    val mainForceByVariety: List<VarietyNetChange> = emptyList()
)

/**
 * 单个期指品种的净加空手数。
 * @param netAddShort Δ空单-Δ多单：正=净加空（看空倾向增强），负=净加多/减空
 */
data class VarietyNetChange(val code: String, val name: String, val netAddShort: Double)

/**
 * 涨停生态明细（东财 push2ex 涨停池/炸板池/跌停池）。
 * 池接口以"最近一个有数据的交易日"为准（历史 date 参数不可靠），盘前取到的即 T-1 数据。
 * @param ztCount 收盘仍封板的涨停家数
 * @param dtCount 跌停家数
 * @param zbCount 炸板家数（盘中曾触涨停后被打开，收盘未回封）
 * @param maxLianban 最高连板高度（情绪周期"梯队"指标）
 */
data class LimitEcosystem(
    val date: String,
    val ztCount: Int,
    val dtCount: Int,
    val zbCount: Int,
    val maxLianban: Int
) {
    /** 封板率 = 仍封板 / (仍封板+炸板)，NaN 表示无触板数据 */
    val sealRate: Double
        get() = if (ztCount + zbCount == 0) Double.NaN else ztCount.toDouble() / (ztCount + zbCount)
}

/**
 * 盘后"市场天气"情绪快照（描述当日收盘后的情绪温度，不是方向预测）。
 * @param score -100..100，正=亢奋、负=冰点
 */
data class SentimentSnapshot(
    val date: String,
    val score: Double,
    val factors: List<ForecastFactor>
)

/**
 * 盘前研判（交易日 8:40–9:25 生成，信息集=隔夜外盘+T-1 全部定型数据，无未来数据）。
 * 与全天方向不同，"隐含跳空"预测的是当日开盘价，隔夜信息对它的预测力有实证支持。
 * @param gapPct 外盘隐含跳空%（A50 隔夜 + 纳指隔夜回归合成）
 * @param score 全天倾向 -100..100（低置信，外盘对全天方向的公开实证 r≈0.16）
 */
data class PreOpenForecast(
    val date: String,
    val generatedAt: String,
    val gapPct: Double,
    val score: Double,
    val factors: List<ForecastFactor>,
    val finalized: Boolean = false          // true=9:15 后终版（已并入韩日早盘因子）
)

/**
 * @param score 该因子对综合得分的实际贡献（已乘权重），正=偏多/偏亢奋；NaN 表示数据缺失被跳过
 * @param detail 因子取值的人话描述，如 "富时中国A50期货 +1.07%"
 */
data class ForecastFactor(val name: String, val detail: String, val score: Double)

/**
 * 单次研判快照（持久化），用于统计命中率。
 * kind："PRE"=盘前研判（当日开盘/收盘双结算）；""=旧版盘后预测（历史数据，仅结算收盘方向）
 */
class ForecastRecordData {
    var date: String = ""                   // 研判对应日期 "2026-08-24"
    var score: Double = 0.0                 // 全天倾向得分
    var direction: String = ""              // BULL / BEAR / NEUTRAL
    var generatedAt: String = ""            // 生成时刻 "09:12"
    var actualPct: Double = Double.NaN      // 次日沪深300实际涨跌幅%（结算后填入）
    var settled: Boolean = false            // 是否已结算
    var correct: Boolean = false            // 全天方向是否正确（settled=true 时有效）
    var kind: String = ""                   // "PRE" / ""（旧版）
    var gapPct: Double = Double.NaN         // 盘前隐含跳空%（预测值）
    var openPct: Double = Double.NaN        // 当日实际开盘跳空%（结算后填入）
    var openHit: Boolean = false            // 跳空方向是否命中（高开/平开/低开三态一致）
    var factorsJson: String = ""            // 因子明细 JSON，供悬浮提示回溯当日依据
    var finalized: Boolean = false          // 是否 9:15 后终版（含韩日早盘因子）；旧记录默认 false
}

data class SectorPct(val name: String, val pct: Double)

/** 基金单只持股明细（来自东方财富季报数据） */
data class FundHoldingItem(
    val rank:       Int,
    val stockCode:  String,
    val stockName:  String,
    val navPercent: Double,   // 占净值比例 (%)
    val holdShares: String,   // 持仓股数，原始格式字符串（如 "1,234.56"，单位万股）
    val holdValue:  String,   // 持仓市值，原始格式字符串（如 "56,789.00"，单位万元）
    val change:     String    // 较上期变化（"增加"/"减少"/"新进"/"退出"/"不变" 或空）
)

data class FundHoldingsResult(
    val reportDate:  String,                  // 报告期，如 "2024-03-31"
    val reportLabel: String,                  // 如 "2024年第1季度"
    val items:       List<FundHoldingItem>,
    val totalCount:  Int,                     // 实际持仓股数（含未展示部分）
    val error:       String? = null
)

/** 美股板块 ETF 行情（运行时，不持久化） */
data class SectorQuote(
    val symbol: String,
    val nameCn: String,
    val regularPct: Double,
    val prePct: Double? = null,
    val postPct: Double? = null,
    /** 最近一次正式盘行情对应的纽约时区日期（yyyy-MM-dd），用于休市日检测 */
    val lastRegularDate: String? = null,
    /** 盘前/盘后延伸行情对应的纽约时区日期（yyyy-MM-dd），用于陈旧数据剔除 */
    val extDate: String? = null
)

/** 股票交易记录（持久化） */
class TradeRecordData {
    var id: String = ""
    var stockId: String = ""       // FK → StockData.id
    var symbol: String = ""        // 冗余，方便显示
    var stockName: String = ""     // 冗余，方便显示
    var tradeType: String = "BUY"  // "BUY" | "SELL" | "ADJUST"
    /** 原币价格：成本、盈亏、K线标注等所有计算均以此为准 */
    var price: Double = 0.0
    var quantity: Double = 0.0
    var note: String = ""
    var tradeAt: Long = 0L         // 交易日期（用户填写，精确到天）
    var createdAt: Long = 0L       // 记录创建时间
    /** 录入币种（"CNY"/"USD"/"HKD"）；空 = 原币，兼容旧数据与自动生成的记录 */
    var currency: String = ""
    /** 用户实际录入的价格（按 [currency] 计价）；0 = 未记录，回退 [price] */
    var inputPrice: Double = 0.0
    /** 录入时汇率快照：1 原币 = fxRate 人民币；0 = 原币录入或旧数据 */
    var fxRate: Double = 0.0
}

/**
 * 交易费用方案（按市场）。费率统一以百分比存储（0.025 表示万 2.5），
 * 金额（最低佣金）以该市场交易币种计。费用不写入交易记录，按当前方案实时计算。
 */
class TradeFeeProfileData {
    var market: String = "CN"              // "CN" | "HK" | "US"
    /** 佣金费率（%，买卖双向） */
    var commissionPercent: Double = 0.0
    /** 最低佣金（该市场币种；0 = 不设下限） */
    var minCommission: Double = 0.0
    /** 印花税率（%）；收取方向为法定规则，由市场决定（A股/美股仅卖出，港股双向） */
    var stampDutyPercent: Double = 0.0
    /** 过户费率（%，双向） */
    var transferPercent: Double = 0.0
    /** 规费率（%，双向；A股=经手费+证管费，港股≈交易费+征费+结算费） */
    var regulatoryPercent: Double = 0.0
}

/**
 * 交易录入（UI → 状态层）。
 * [inputPrice]/[inputCurrency] 为用户实际填写；[nativePrice] 为按录入时汇率折算的原币价，
 * 交易记录、成本与盈亏计算一律使用原币价。
 */
data class TradeInput(
    val tradeType: String,
    val inputPrice: Double,
    val inputCurrency: String,
    val nativePrice: Double,
    val fxRate: Double,
    val quantity: Double,
    val tradeAt: Long,
    val note: String
)

data class StockSearchResult(val symbol: String, val name: String)
data class FundSearchResult(val code: String, val name: String)
data class FutureSearchResult(val symbol: String, val name: String)
data class CryptoSearchResult(val symbol: String, val name: String)

/** 批量导入条目的校验状态 */
enum class ImportStatus {
    OK,         // 代码/名称有效，可添加
    NOT_FOUND,  // 未找到对应股票
    EXISTS,     // 已在自选列表中
    AMBIGUOUS   // 名称命中多只股票，默认取第一条
}

/** 批量导入：一条文本经网络校验后的结果 */
data class ImportCandidate(
    val raw: String,
    val symbol: String,              // 完整代码（NOT_FOUND 时为空）
    val name: String,                // 行情接口返回的规范名称（未找到时为解析出的名称或代码）
    val status: ImportStatus,
    val price: Double = 0.0,         // 现价，用于默认成本回填
    val alternates: List<String> = emptyList(),  // AMBIGUOUS 时的其他候选代码
    val nameCorrected: Boolean = false,          // 解析出的名称与行情规范名不一致，已按行情修正
    val suggestedQty: Double? = null,            // 截图识别出的持仓数量（仅截图导入）
    val suggestedCost: Double? = null,           // 截图识别出的持仓成本（仅截图导入）
    val fromScreenshot: Boolean = false          // 来源是否为截图识别
)

/**
 * 状态栏轮播项（持久化）：用户从股票/期货/全球指数右键加入状态栏轮播的条目。
 * 列表顺序即轮播顺序；symbol 为对应面板中的稳定标识（全球指数无自选条目）。
 */
class StatusBarCarouselData {
    var kind: String = KIND_STOCK
    var symbol: String = ""
    var createdAt: Long = 0L

    companion object {
        const val KIND_STOCK = "STOCK"
        const val KIND_FUTURE = "FUTURE"
        const val KIND_GLOBAL = "GLOBAL"
    }
}

// ── 系统分组常量 ──

object SystemGroups {
    const val ALL_STOCK_ID = "__all_stocks__"
    const val HOLDING_STOCK_ID = "__holding_stocks__"

    const val ALL_FUND_ID = "__all_funds__"
    const val HOLDING_FUND_ID = "__holding_funds__"

    const val ALL_FUTURE_ID = "__all_futures__"

    const val ALL_CRYPTO_ID = "__all_cryptos__"
}
