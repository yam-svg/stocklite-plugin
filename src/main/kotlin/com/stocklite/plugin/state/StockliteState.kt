package com.stocklite.plugin.state

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.util.xmlb.XmlSerializerUtil
import com.stocklite.plugin.util.TradeFeeCalc
import java.util.UUID

@State(
    name = "StockliteState",
    storages = [Storage("stocklite.xml")]
)
class StockliteState : PersistentStateComponent<StockliteState> {

    var stockGroups: MutableList<StockGroupData> = ArrayList()
    var stocks: MutableList<StockData> = ArrayList()
    var tradeRecords: MutableList<TradeRecordData> = ArrayList()
    var fundGroups: MutableList<FundGroupData> = ArrayList()
    var funds: MutableList<FundData> = ArrayList()
    var futureGroups: MutableList<FutureGroupData> = ArrayList()
    var futures: MutableList<FutureData> = ArrayList()
    var cryptoGroups: MutableList<CryptoGroupData> = ArrayList()
    var cryptos: MutableList<CryptoData> = ArrayList()

    // ── 列显示设置（空列表 = 从未配置，按默认列显示；设置页保证至少勾选一列）──
    var stockVisibleColumns: MutableList<String> = ArrayList()
    var fundVisibleColumns: MutableList<String> = ArrayList()

    // ── 列选择升级标记：旧版本列表只存"可选列"，名称/价格/涨跌幅等由代码强制显示；
    //    首次在新版设置页保存后置位，此后列表即为完整的可见列集合 ──
    var columnSelectionV2: Boolean = false

    fun effectiveStockColumns(): Set<String> {
        val configured = stockVisibleColumns.toSet()
        return when {
            configured.isEmpty()  -> DEFAULT_STOCK_COLUMNS
            columnSelectionV2     -> configured
            else                  -> configured + DEFAULT_STOCK_COLUMNS
        }
    }

    fun effectiveFundColumns(): Set<String> {
        val configured = fundVisibleColumns.toSet()
        return when {
            configured.isEmpty()  -> DEFAULT_FUND_COLUMNS
            columnSelectionV2     -> configured
            else                  -> configured + DEFAULT_FUND_COLUMNS
        }
    }

    // ── 列宽记忆 ──
    var columnWidths: MutableList<ColumnWidthEntry> = ArrayList()

    // ── 列顺序记忆（股票表视图顺序，存列 key；空 = 默认顺序）──
    var stockColumnOrder: MutableList<String> = ArrayList()

    // ── 涨跌幅颜色方案（RED_UP / RED_DOWN / BLACK_UP / NONE / CUSTOM）──
    var colorScheme: String = "RED_UP"

    // ── 股票列表偏离值列是否跟随涨跌幅配色（默认关闭，用普通文字色展示）──
    var deviationFollowsColor: Boolean = false

    // ── 自定义配色：一对涨/跌色，浅色与深色主题共用 ──
    var customUpColor: String = CUSTOM_UP_DEFAULT
    var customDownColor: String = CUSTOM_DOWN_DEFAULT

    // ── 隐秘模式（OFF=关闭 / FULL=名称全拼 / ABBR=拼音首字母；开启时涨跌配色抹平，见 StealthName）──
    var stealthMode: String = "OFF"

    // ── 隐秘模式加强：静态界面文字（标签页/表头/按钮）也转拼音，见 StealthName.uiText ──
    var stealthUiText: Boolean = false

    // ── 自定义插件显示名：独立开关，与隐秘模式无关；只改展示，工具窗口 ID/数据/更新不受影响 ──
    var stealthRenameEnabled: Boolean = false
    var stealthDisplayName: String = ""

    // ── 名称列同时显示代码（如 贵州茅台 (sh600519)）──
    var showStockCodeInName: Boolean = false

    // ── 持仓成本显示口径（AVG=移动加权平均，卖出不改成本；DILUTED=摊薄成本，按累计净投入重算，可能为负）──
    var costBasisMode: String = COST_BASIS_AVG

    // ── 交易费用（按市场方案：CN/HK/US；费用实时计入成本价、已实现盈亏与收益率）──
    /** 是否启用交易费用计算；关闭时与旧版本口径完全一致 */
    var tradeFeeEnabled: Boolean = false
    /** 各市场费用方案；缺少的市场回落到 [defaultFeeProfile] 的默认值 */
    var tradeFeeProfiles: MutableList<TradeFeeProfileData> = ArrayList()

    // ── 行内「分时盘口」展开的股票 id（跨重启保留）──
    var expandedBookIds: MutableList<String> = ArrayList()

    // ── 界面语言 ──
    var language: String = "ZH"

    // ── 刷新间隔（秒）──
    var refreshIntervalStock: Int = 5
    var refreshIntervalFund: Int = 30
    var refreshIntervalGlobal: Int = 5
    var refreshIntervalCrypto: Int = 5
    /** 行内分时盘口刷新间隔（秒） */
    var refreshIntervalBook: Int = 3

    // ── 汇率折算（多币种持仓：港股/美股 → 人民币汇总）──
    /** 持仓汇总是否折算为人民币；关闭时按 1:1 相加，保持旧版数值口径 */
    var fxEnabled: Boolean = true
    /** AUTO=实时 | MANUAL=手动 */
    var fxMode: String = "AUTO"
    /** ONSHORE=在岸 USDCNY | OFFSHORE=离岸 USDCNH */
    var fxRateBasis: String = "ONSHORE"
    var fxManualUsdCny: Double = 0.0
    var fxManualHkdCny: Double = 0.0
    /** 上次成功拉取的汇率缓存（断网/重启后沿用，见 FxRateService） */
    var fxRatesJson: String = ""
    var fxRatesUpdatedAt: Long = 0L

    // ── A股大盘概览快照持久化（跨IDE重启保留最后一次成功获取的数据，收盘/重启后不至于变成"--"）──
    var breadthSnapshotJson: String = ""
    var breadthSnapshotTime: Long = 0L

    // ── 研判/预测历史记录（跳空与方向双账本统计，最多130条，见 ForecastService.MAX_RECORDS）──
    var forecastHistory: MutableList<ForecastRecordData> = ArrayList()

    // ── 盘后"市场天气"情绪快照（当日一份，跨重启保留）──
    var sentimentJson: String = ""
    var sentimentDate: String = ""

    // ── 三市成交额历史（"日期"→当日全天成交额/元）：插件每日收盘后自动记录新浪定型值，
    //    东财分钟线取不到时（休市后其接口常断连）由此提供上一交易日全天额做量能环比 ──
    var turnoverHistoryJson: String = ""

    // ── 功能开关 ──
    var enablePriceAlerts: Boolean = true
    var enableFundNavAlert: Boolean = true
    var enablePortfolioStatusBar: Boolean = true
    var enableUsMarketPanel: Boolean = false  // 默认关闭，使用频率低
    var enableApiLogPanel: Boolean = false   // 默认关闭，调试用途
    var enableIpoPanel: Boolean = false      // 新股标签页（申购日历+次新股表现），默认关闭
    var enableCryptoPanel: Boolean = false   // 加密货币标签页，默认关闭（依赖网络可直连交易所公开接口）
    var enableSectorPanel: Boolean = false   // A股板块标签页（行业/概念/地域全览），默认关闭
    var enableShortTermPanel: Boolean = false // 短线题材标签页（热榜+AI聚合当前炒作题材），默认关闭
    var enableShortTermAi: Boolean = true     // 短线题材启用 AI 精选（需 DeepSeek Key），默认开启
    var enableFundPanel: Boolean = true      // 基金标签页，默认开启（股票/基金/期货/全球为默认四页）
    var enableFuturePanel: Boolean = true    // 期货标签页，默认开启
    var enableGlobalPanel: Boolean = true    // 全球标签页，默认开启
    var enableSealLots: Boolean = true       // 涨停/跌停时涨跌幅旁显示封单手数，默认开启
    var enableSealShrinkAlert: Boolean = true // 封单快速减少（开板/翘板前兆）通知提醒，默认开启
    var sealAlertHoldingOnly: Boolean = false // 封单提醒仅覆盖持仓股票（数量>0）；关闭时全部自选 A 股均提醒
    var enableUpdateNotify: Boolean = true    // 新版本发布时气泡提醒，默认开启
    var lastNotifiedUpdateVersion: String = "" // 已提醒过的最新版本号：同一版本不再重复弹（跨窗口/重启保留）
    var cryptoDefaultsSeeded: Boolean = false // 首次使用时内置一组常见币种；置位后不再重复播种（用户删除不会复活）
    var futuresDefaultsSeeded: Boolean = false // 首次使用时内置一组常见期货；置位后不再重复播种（用户删除不会复活）
    var stocksDefaultsSeeded: Boolean = false // 首次使用时内置示例股票（含ETF演示项）；同上，删除不复活
    var fundsDefaultsSeeded: Boolean = false // 首次使用时内置示例基金；同上，删除不复活
    var onboardingHintShown: Boolean = false // 新手指引入口气泡：仅新安装首次启动提示一次，老用户升级静默置位
    var hadPersistedConfig: Boolean = false  // loadState 时置位：本机曾持久化过配置=老用户。新安装不走 loadState，据此判定新装（不受播种时序影响）
    var enableChartMA: Boolean = false       // K线图均线（MA5/10/20），默认关闭
    var enableChartVolume: Boolean = true    // K线图底部成交量（红绿柱），默认开启
    var enableChartZeroLine: Boolean = true  // 日内走势图零轴线（昨收基准线），默认开启
    var enableChartIntradayAvg: Boolean = true // 日内/五日走势图均价线（VWAP），默认开启
    var showTradeMarkers: Boolean = true     // K线图标注买卖点（B/S），默认开启
    var enableAiAnalysisBar: Boolean = true  // 各行情面板底部 AI 分析栏，默认开启；关闭后不占用面板空间
    var enableAiDeepAnalysis: Boolean = true // 右键菜单「AI 深度分析」入口，默认开启

    /** 反馈设备标识：匿名 UUID，用户不登录也能凭它查询自己反馈的回复；首次提交时生成 */
    var feedbackDeviceId: String = ""
    /** 已气泡提醒过回复的反馈 id：同一反馈的回复只提醒一次（跨窗口/重启保留） */
    var feedbackReplyNotifiedIds: MutableList<String> = ArrayList()

    // ── 匿名使用统计（仅版本、系统与面板开关；可在设置中关闭）──
    var enableUsageStats: Boolean = true
    /** 统计专用匿名设备号，与反馈/聊天身份隔离；首次上报时生成 */
    var usageStatsDeviceId: String = ""
    /** 是否已完成首次上报：用于区分新安装与老用户升级 */
    var usageStatsFirstPingDone: Boolean = false

    // ── 聊天室（纯文本公共聊天；新安装默认开启，之后遵循用户设置）──
    var enableChatPanel: Boolean = false
    /** 新安装一次性默认开启标记：仅新装置位，此后不再覆盖用户在设置中的选择 */
    var chatAutoEnabledOnce: Boolean = false
    /** 聊天室有新消息时闪烁工具窗口图标提醒（默认关闭，可在设置中开启） */
    var enableChatMessageNotify: Boolean = false
    /** 聊天室独立身份：与反馈设备号隔离，封禁互不影响；首次进入聊天室时生成 */
    var chatDeviceId: String = ""
    /** 服务端生成、写入后不可修改的显示名与头像种子 */
    var chatUsername: String = ""
    var chatAvatarSeed: String = ""
    /** 已同意的协议版本：远程更新 notice_version 后需重新同意才能进入 */
    var chatNoticeAcceptedVersion: String = ""
    /** 远程开关最近一次查询结果：未查询过视为可用，查询到关闭后离线也保持关闭 */
    var chatRemoteChecked: Boolean = false
    var chatRemoteEnabled: Boolean = true
    /** 上次成功发言时间（毫秒）：跨重启显示 5 秒倒计时，服务端仍会最终校验 */
    var chatLastSentAt: Long = 0L

    /** 云端备份设备标识：匿名 UUID，服务端凭它识别本机备份槽；仅本机保存，不随备份迁移 */
    var backupDeviceId: String = ""

    // ── AI 分析 ──
    var deepseekApiKey: String   = ""
    var deepseekModel:  String   = "deepseek-flash"

    // ── AI 功能增强 ──
    /** 将当前时间 + 行情数据发送给 AI，让分析更准确 */
    var aiInjectRealTimeData: Boolean = true
    /** 允许 AI 调用 Tavily 联网搜索最新新闻/公告 */
    var aiEnableWebSearch: Boolean = false
    /** Tavily Search API Key（https://tavily.com 免费注册） */
    var aiTavilyApiKey: String = ""
    /** 联网搜索最大轮次（每轮可调用一次 web_search 工具） */
    var aiWebSearchMaxRounds: Int = 8
    /** 深度推理模式：开启思考模式并将推理强度设为 max */
    var aiEnableDeepReasoning: Boolean = false

    // ── 全球指数自定义排序（存储 symbol 顺序） ──
    var globalIndexOrder: MutableList<String> = ArrayList()

    // ── 全球板块隐藏的指数（存储 symbol；空 = 全部显示） ──
    var hiddenGlobalIndexes: MutableList<String> = ArrayList()

    // ── 显式开启的扩展指数（"更多指数"tab；空 = 全部不显示） ──
    var enabledOptionalIndexes: MutableList<String> = ArrayList()

    // ── 全球指数自定义显示名称（symbol -> 别名），为空/缺失时显示默认名称 ──
    var globalIndexAliases: MutableMap<String, String> = HashMap()

    // ── 状态栏轮播项（按列表顺序循环展示；原持仓盈亏常驻显示，互不影响）──
    var statusBarCarouselItems: MutableList<StatusBarCarouselData> = ArrayList()
    /** 状态栏轮播间隔（秒），默认 5 秒，最低 3 秒 */
    var statusBarCarouselIntervalSec: Int = CAROUSEL_INTERVAL_DEFAULT_SEC

    /** 读取轮播间隔并兜底非法历史/导入值 */
    fun effectiveCarouselIntervalSec(): Int = normalizeCarouselIntervalSec(statusBarCarouselIntervalSec)

    // ── 价格提醒 ──
    var priceAlerts: MutableList<PriceAlertData> = ArrayList()

    // ── 新股功能状态 ──
    var ipoAppliedCodes: MutableList<String> = ArrayList()       // 已申购标记（纯6位代码）
    var ipoNotifiedDates: MutableMap<String, String> = HashMap() // 代码 -> 最近提醒日 yyyy-MM-dd，同日不重复弹

    /** 底部 AI 分析栏是否实际展示：需开启开关且已配置 DeepSeek Key；未填 Key 时视同关闭 */
    fun isAiAnalysisBarActive(): Boolean = enableAiAnalysisBar && deepseekApiKey.isNotBlank()

    /**
     * 聊天标签页是否应按「新安装默认打开」自动开启。
     * 以 [hadPersistedConfig] 区分新装与老用户升级：老用户的持久化开关（含手动关闭）一律保留。
     */
    fun shouldEnableChatTabByDefault(): Boolean = !hadPersistedConfig && !chatAutoEnabledOnce

    override fun getState(): StockliteState = this

    override fun loadState(state: StockliteState) {
        XmlSerializerUtil.copyBean(state, this)
        hadPersistedConfig = true
        // 共享文件优先于旧版 stocklite.xml；无共享文件时把当前数据迁移过去
        ensureStorageAttached()
        StockliteDataStore.getInstance().reloadFromShared(this)
    }

    // ── 列宽 CRUD ──

    fun getColumnWidth(key: String): Int? = columnWidths.find { it.key == key }?.width

    /**
     * 拖动列宽会连续触发（每秒数十次），不能每次都做跨进程文件 I/O。
     * 这里只更新内存并把 delta 记入待落盘队列，由 [flushPendingMutations] 在跨进程事务内
     * （syncLocked 合并远端之后、writeLocked 落盘之前）重放——保证本地列宽改动不会被
     * 另一进程的并发写入（行情快照等）通过 syncLocked 覆盖掉。
     */
    @Transient private val pendingColumnWidths = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun setColumnWidth(key: String, width: Int) {
        val existing = columnWidths.find { it.key == key }
        if (existing != null) existing.width = width
        else columnWidths.add(ColumnWidthEntry().also { it.key = key; it.width = width })
        pendingColumnWidths[key] = width
        StockliteDataStore.getInstance().markDirty()
    }

    /** 用户拖动列头后保存视图列序；走事务合并其他窗口的最新内容，避免被并发写入覆盖。 */
    fun saveStockColumnOrder(keys: List<String>) {
        if (stockColumnOrder == keys) return
        mutation { stockColumnOrder = keys.toMutableList() }
    }

    /**
     * 跨进程事务内、syncLocked 合并远端之后调用：把本进程未落盘的 delta 重放到内存，
     * 再由 writeLocked 落盘。列宽拖动等高频写入用此机制，其余离散改动直接走 [mutation]。
     */
    internal fun flushPendingMutations() {
        if (pendingColumnWidths.isEmpty()) return
        val snapshot = HashMap(pendingColumnWidths)
        pendingColumnWidths.clear()
        for ((key, width) in snapshot) {
            val existing = columnWidths.find { it.key == key }
            if (existing != null) existing.width = width
            else columnWidths.add(ColumnWidthEntry().also { it.key = key; it.width = width })
        }
    }

    // ── 价格提醒 CRUD ──

    fun createAlert(symbol: String, name: String, targetPrice: Double, alertType: String): PriceAlertData = mutation {
        val a = PriceAlertData().apply {
            id = UUID.randomUUID().toString()
            this.symbol = symbol
            this.name = name
            this.targetPrice = targetPrice
            this.alertType = alertType
            this.createdAt = System.currentTimeMillis()
        }
        priceAlerts.add(a)
        a
    }

    fun deleteAlert(id: String): Boolean = mutation { priceAlerts.removeIf { it.id == id } }

    fun getAlertsForSymbol(symbol: String) = priceAlerts.filter { it.symbol == symbol }

    // ── 基金行情刷新通知（Watcher 拿到新数据后广播，Panel 立即更新列表）──
    interface FundQuotesRefreshListener { fun onFundQuotesRefreshed(quotes: Map<String, FundQuote>) }
    @Transient private val fundQuotesListeners = mutableListOf<FundQuotesRefreshListener>()
    fun addFundQuotesListener(l: FundQuotesRefreshListener) { fundQuotesListeners.add(l) }
    fun removeFundQuotesListener(l: FundQuotesRefreshListener) { fundQuotesListeners.remove(l) }
    fun notifyFundQuotesRefreshed(quotes: Map<String, FundQuote>) =
        fundQuotesListeners.forEach { it.onFundQuotesRefreshed(quotes) }

    // ── 列设置变更通知 ──
    interface ColumnSettingsListener { fun onColumnSettingsChanged() }
    @Transient private val columnListeners = mutableListOf<ColumnSettingsListener>()
    fun addColumnListener(l: ColumnSettingsListener) { columnListeners.add(l) }
    fun removeColumnListener(l: ColumnSettingsListener) { columnListeners.remove(l) }
    fun notifyColumnSettingsChanged() {
        StockliteDataStore.getInstance().markDirty()
        dispatch { columnListeners.forEach { it.onColumnSettingsChanged() } }
    }

    // ── 隐秘模式变更通知（表格/图表/状态栏随之重绘） ──
    interface StealthListener { fun onStealthChanged() }
    @Transient private val stealthListeners = mutableListOf<StealthListener>()
    fun addStealthListener(l: StealthListener) { stealthListeners.add(l) }
    fun removeStealthListener(l: StealthListener) { stealthListeners.remove(l) }
    fun notifyStealthChanged() {
        StockliteDataStore.getInstance().markDirty()
        dispatch { stealthListeners.forEach { it.onStealthChanged() } }
    }

    // ── 语言变更通知 ──
    interface LanguageListener { fun onLanguageChanged() }
    @Transient private val languageListeners = mutableListOf<LanguageListener>()
    fun addLanguageListener(l: LanguageListener) { languageListeners.add(l) }
    fun removeLanguageListener(l: LanguageListener) { languageListeners.remove(l) }
    fun notifyLanguageChanged() {
        StockliteDataStore.getInstance().markDirty()
        dispatch { languageListeners.forEach { it.onLanguageChanged() } }
    }

    // ── 刷新间隔变更通知 ──
    interface RefreshIntervalListener { fun onRefreshIntervalChanged() }
    @Transient private val refreshIntervalListeners = mutableListOf<RefreshIntervalListener>()
    fun addRefreshIntervalListener(l: RefreshIntervalListener) { refreshIntervalListeners.add(l) }
    fun removeRefreshIntervalListener(l: RefreshIntervalListener) { refreshIntervalListeners.remove(l) }
    fun notifyRefreshIntervalChanged() {
        StockliteDataStore.getInstance().markDirty()
        dispatch { refreshIntervalListeners.forEach { it.onRefreshIntervalChanged() } }
    }

    // ── 功能开关变更通知（美股板块 Tab 显隐） ──
    interface FeatureToggleListener { fun onFeatureToggleChanged() }
    @Transient private val featureToggleListeners = mutableListOf<FeatureToggleListener>()
    fun addFeatureToggleListener(l: FeatureToggleListener) { featureToggleListeners.add(l) }
    fun removeFeatureToggleListener(l: FeatureToggleListener) { featureToggleListeners.remove(l) }
    fun notifyFeatureToggleChanged() {
        StockliteDataStore.getInstance().markDirty()
        dispatch { featureToggleListeners.forEach { it.onFeatureToggleChanged() } }
    }

    // ── 状态栏轮播项变更通知（右键勾选/设置页调整后立即刷新状态栏） ──
    interface CarouselListener { fun onCarouselChanged() }
    @Transient private val carouselListeners = mutableListOf<CarouselListener>()
    fun addCarouselListener(l: CarouselListener) { carouselListeners.add(l) }
    fun removeCarouselListener(l: CarouselListener) { carouselListeners.remove(l) }
    fun notifyCarouselChanged() {
        StockliteDataStore.getInstance().markDirty()
        dispatch { carouselListeners.forEach { it.onCarouselChanged() } }
    }

    // ── 数据变更通知（股票/基金/期货增删改，用于跨 IDE 窗口同步） ──
    interface DataChangeListener { fun onDataChanged() }
    @Transient private val dataChangeListeners = mutableListOf<DataChangeListener>()
    fun addDataChangeListener(l: DataChangeListener) { dataChangeListeners.add(l) }
    fun removeDataChangeListener(l: DataChangeListener) { dataChangeListeners.remove(l) }
    fun notifyDataChanged() = dispatch { dataChangeListeners.forEach { it.onDataChanged() } }

    // ── 跨进程持久化事务（见 StockliteDataStore）──

    /** 事务嵌套深度：只有最外层负责加锁、同步其他进程与落盘 */
    @Transient private val mutationDepth = ThreadLocal.withInitial { 0 }
    // 每线程独立收集：后台行情线程的写入与 EDT 上的操作可能同时处于事务中
    @Transient private val pendingNotifications = ThreadLocal<MutableList<() -> Unit>?>()
    @Volatile @Transient private var storageAttached = false

    /**
     * 所有改动持久化数据的入口都必须经过这里：文件锁内先合并其他窗口的最新内容，
     * 再执行修改并立即写回，最后统一广播 UI 通知。
     */
    fun <T> mutation(block: () -> T): T {
        if (mutationDepth.get() > 0) return block()
        mutationDepth.set(1)
        var remoteApplied = false
        try {
            val (result, remote) = StockliteDataStore.getInstance().transaction(this, block)
            remoteApplied = remote
            return result
        } finally {
            mutationDepth.set(0)
            drainPendingNotifications()
            if (remoteApplied) onEdt { notifyAllChanged() }
        }
    }

    /** 供后台轮询 / 窗口重新激活时拉取其他进程的更新；无变化时不写盘。 */
    fun syncExternalChanges() { mutation { } }

    /** 事务执行期间到达的通知延迟到落盘后再派发，避免 UI 刷新占用跨进程文件锁。 */
    private fun dispatch(notification: () -> Unit) {
        if (mutationDepth.get() > 0) {
            val list = pendingNotifications.get()
                ?: ArrayList<() -> Unit>().also { pendingNotifications.set(it) }
            list.add(notification)
        } else {
            notification()
        }
    }

    private fun drainPendingNotifications() {
        val pending = pendingNotifications.get() ?: return
        pendingNotifications.set(null)
        onEdt { pending.forEach { runCatching { it() } } }
    }

    /** 后台行情线程也会发起写入，UI 回调必须切回 EDT。 */
    private fun onEdt(block: () -> Unit) {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) block() else app.invokeLater { block() }
    }

    private fun ensureStorageAttached() {
        if (storageAttached) return
        synchronized(this) {
            if (storageAttached) return
            storageAttached = true
            StockliteDataStore.getInstance().attach(this)
        }
    }

    /** 其他进程改动了状态后，把全部变更类型广播给已注册的面板。 */
    internal fun notifyAllChanged() {
        notifyColumnSettingsChanged()
        notifyLanguageChanged()
        notifyRefreshIntervalChanged()
        notifyFeatureToggleChanged()
        notifyStealthChanged()
        notifyCarouselChanged()
        notifyDataChanged()
    }

    // ── 状态栏轮播项 CRUD ──

    fun isInStatusBarCarousel(kind: String, symbol: String): Boolean =
        statusBarCarouselItems.any { it.kind == kind && it.symbol == symbol }

    /** 勾选/取消某个标的的状态栏轮播；已在列表中时保持原顺序不重复添加 */
    fun setStatusBarCarousel(kind: String, symbol: String, enabled: Boolean) = mutation {
        val exists = isInStatusBarCarousel(kind, symbol)
        val changed = when {
            enabled && !exists -> {
                statusBarCarouselItems.add(StatusBarCarouselData().apply {
                    this.kind = kind
                    this.symbol = symbol
                    createdAt = System.currentTimeMillis()
                })
                true
            }
            !enabled && exists -> statusBarCarouselItems.removeAll { it.kind == kind && it.symbol == symbol }
            else -> false
        }
        if (changed) notifyCarouselChanged()
    }

    // ── 股票分组 CRUD ──

    fun createStockGroup(name: String): StockGroupData = mutation {
        val g = StockGroupData().apply {
            id = UUID.randomUUID().toString()
            this.name = name
            createdAt = System.currentTimeMillis()
        }
        stockGroups.add(g)
        notifyDataChanged()
        g
    }

    fun updateStockGroup(id: String, name: String) = mutation {
        stockGroups.find { it.id == id }?.name = name
        notifyDataChanged()
    }

    fun deleteStockGroup(id: String) = mutation {
        stockGroups.removeIf { it.id == id }
        val fallback = stockGroups.firstOrNull()?.id
        stocks.forEach { s ->
            if (s.groupIds.isNotEmpty()) {
                s.groupIds.removeAll { it == id }
                if (s.groupIds.isEmpty() && fallback != null) s.groupIds.add(fallback)
                s.groupId = s.groupIds.firstOrNull() ?: ""
            } else if (s.groupId == id) {
                s.groupId = fallback ?: ""
            }
        }
        notifyDataChanged()
    }

    // ── 股票 CRUD ──

    fun createStock(symbol: String, name: String, groupIds: List<String>, costPrice: Double, quantity: Double): StockData = mutation {
        // 同一代码不允许重复添加，直接返回已有项，避免重复行与重复初始建仓记录
        stocks.find { it.symbol.equals(symbol, ignoreCase = true) }?.let { return@mutation it }
        val gids = normalizeGroupIds(groupIds)
        val now = System.currentTimeMillis()
        val s = StockData().apply {
            id = UUID.randomUUID().toString()
            this.symbol = symbol
            this.name = name
            this.groupId = gids.firstOrNull() ?: ""
            this.groupIds = gids.toMutableList()
            this.costPrice = costPrice
            this.quantity = quantity
            // 删除会留下 sortOrder 空洞，用 max+1 保证新增项始终排在末尾
            sortOrder = (stocks.maxOfOrNull { it.sortOrder } ?: -1) + 1
            createdAt = now
            updatedAt = now
            snapshotQty = 0.0
            snapshotCostPrice = 0.0
        }
        stocks.add(s)
        gids.forEach { gid ->
            stockGroups.find { it.id == gid }?.memberOrder?.let { if (s.id !in it) it.add(s.id) }
        }
        // 自动生成初始买入记录
        if (quantity > 0) {
            addTradeRecord(s.id, symbol, name, "BUY", costPrice, quantity, now, "初始建仓")
        }
        notifyDataChanged()
        s
    }

    fun updateStock(id: String, costPrice: Double, quantity: Double, groupIds: List<String>) = mutation {
        val now = System.currentTimeMillis()
        val shZone = java.time.ZoneId.of("Asia/Shanghai")
        val today = java.time.LocalDate.now(shZone)
        val s = stocks.find { it.id == id }
        if (s != null) {
            val gids = normalizeGroupIds(groupIds)
            val prevUpdatedDate = if (s.updatedAt > 0)
                java.time.Instant.ofEpochMilli(s.updatedAt).atZone(shZone).toLocalDate()
            else null
            if (prevUpdatedDate != today) {
                s.snapshotQty = s.quantity
                s.snapshotCostPrice = s.costPrice
            }
            val oldQty = s.quantity
            val oldCost = s.costPrice
            s.costPrice = costPrice
            s.quantity = quantity
            applyGroupMembership(s, gids)
            s.updatedAt = now

            // 自动生成交易记录
            val deltaQty = quantity - oldQty
            when {
                deltaQty > 1e-8  -> addTradeRecord(id, s.symbol, s.name, "BUY",  costPrice,  deltaQty, now, "加仓")
                // SELL 自动记录价格填 0（实际卖出价未知，需用户手动补充）
                deltaQty < -1e-8 -> addTradeRecord(id, s.symbol, s.name, "SELL", 0.0, -deltaQty, now, "减仓（编辑持仓自动生成，价格待填）")
                kotlin.math.abs(costPrice - oldCost) > 1e-8 ->
                    addTradeRecord(id, s.symbol, s.name, "ADJUST", costPrice, quantity, now, "成本调整")
            }
        }
        notifyDataChanged()
    }

    /** 更新所属分组：主分组取首项，并同步组内顺序（移出清理 id、新加入追加到末尾） */
    private fun applyGroupMembership(s: StockData, gids: List<String>) {
        val oldGroups = s.memberGroupIds().toSet()
        s.groupId = gids.firstOrNull() ?: ""
        s.groupIds = gids.toMutableList()
        (oldGroups - gids.toSet()).forEach { gid ->
            stockGroups.find { it.id == gid }?.memberOrder?.remove(s.id)
        }
        (gids - oldGroups).forEach { gid ->
            stockGroups.find { it.id == gid }?.memberOrder?.let { if (s.id !in it) it.add(s.id) }
        }
    }

    /**
     * 仅调整分组归属（列表分组列 / 右键菜单使用），不触碰成本价、持仓与自动交易记录。
     * 批量更新合并为一次事务落盘，多选改分组时避免逐条写共享文件。
     */
    fun setStocksGroups(updates: Map<String, List<String>>) = mutation {
        updates.forEach { (id, rawGids) ->
            stocks.find { it.id == id }?.let { applyGroupMembership(it, normalizeGroupIds(rawGids)) }
        }
        notifyDataChanged()
    }

    fun deleteStocks(ids: Collection<String>) = mutation {
        if (ids.isEmpty()) return@mutation
        val idSet = ids.toHashSet()
        if (stocks.removeIf { it.id in idSet }) {
            stockGroups.forEach { g -> g.memberOrder.removeAll { it in idSet } }
            val aliveSymbols = stocks.mapTo(HashSet()) { it.symbol }
            val carouselPruned = statusBarCarouselItems.removeAll {
                it.kind == StatusBarCarouselData.KIND_STOCK && it.symbol !in aliveSymbols
            }
            notifyDataChanged()
            if (carouselPruned) notifyCarouselChanged()
        }
    }

    fun setStockAlias(id: String, alias: String) = mutation {
        stocks.find { it.id == id }?.alias = alias
        notifyDataChanged()
    }

    fun getStocksForGroup(groupId: String): List<StockData> = when (groupId) {
        SystemGroups.ALL_STOCK_ID -> stocks.sortedBy { it.sortOrder }
        SystemGroups.HOLDING_STOCK_ID -> stocks.filter { it.quantity > 0 }.sortedBy { it.sortOrder }
        else -> {
            val group = stockGroups.find { it.id == groupId }
            val members = stocks.filter { groupId in it.memberGroupIds() }
            if (group == null || group.memberOrder.isEmpty()) {
                members.sortedBy { it.sortOrder }
            } else {
                // 组内独立排序：未记录次序的成员（旧数据/新加入）按全局 sortOrder 追加到末尾
                val orderIndex = group.memberOrder.withIndex().associate { (i, id) -> id to i }
                members.sortedWith(compareBy({ orderIndex[it.id] ?: Int.MAX_VALUE }, { it.sortOrder }))
            }
        }
    }

    private fun normalizeGroupIds(ids: Collection<String>): List<String> =
        ids.filter { it.isNotBlank() }.distinct()

    /** 组内独立排序：把一只股票在分组内上/下移 delta 位，返回新位置（越界返回 null） */
    fun moveStockWithinGroup(groupId: String, stockId: String, delta: Int): Int? = mutation {
        val ordered = getStocksForGroup(groupId).map { it.id }.toMutableList()
        val from = ordered.indexOf(stockId)
        val to = from + delta
        if (from < 0 || to !in ordered.indices) return@mutation null
        ordered.add(to, ordered.removeAt(from))
        writeGroupOrder(groupId, ordered)
        to
    }

    /** 组内独立排序：把 fromId 拖到 toId 所在位置，返回新位置（失败返回 null） */
    fun moveStockWithinGroupTo(groupId: String, fromId: String, toId: String): Int? = mutation {
        val ordered = getStocksForGroup(groupId).map { it.id }.toMutableList()
        val from = ordered.indexOf(fromId)
        val to = ordered.indexOf(toId)
        if (from < 0 || to < 0) return@mutation null
        ordered.add(to, ordered.removeAt(from))
        writeGroupOrder(groupId, ordered)
        to
    }

    private fun writeGroupOrder(groupId: String, orderedIds: List<String>) {
        stockGroups.find { it.id == groupId }?.apply {
            memberOrder.clear()
            memberOrder.addAll(orderedIds)
        }
        notifyDataChanged()
    }

    // ── 基金分组 CRUD ──

    fun createFundGroup(name: String): FundGroupData = mutation {
        val g = FundGroupData().apply {
            id = UUID.randomUUID().toString()
            this.name = name
            createdAt = System.currentTimeMillis()
        }
        fundGroups.add(g)
        notifyDataChanged()
        g
    }

    fun updateFundGroup(id: String, name: String) = mutation {
        fundGroups.find { it.id == id }?.name = name
        notifyDataChanged()
    }

    fun deleteFundGroup(id: String) = mutation {
        fundGroups.removeIf { it.id == id }
        fundGroups.firstOrNull()?.id?.let { fallback ->
            funds.filter { it.groupId == id }.forEach { it.groupId = fallback }
        }
        notifyDataChanged()
    }

    // ── 基金 CRUD ──

    fun createFund(code: String, name: String, groupId: String, costNav: Double, shares: Double): FundData = mutation {
        val f = FundData().apply {
            id = UUID.randomUUID().toString()
            this.code = code
            this.name = name
            this.groupId = groupId
            this.costNav = costNav
            this.shares = shares
            sortOrder = (funds.maxOfOrNull { it.sortOrder } ?: -1) + 1
            createdAt = System.currentTimeMillis()
        }
        funds.add(f)
        notifyDataChanged()
        f
    }

    fun updateFund(id: String, costNav: Double, shares: Double, groupId: String) = mutation {
        funds.find { it.id == id }?.apply {
            this.costNav = costNav
            this.shares = shares
            this.groupId = groupId
        }
        notifyDataChanged()
    }

    fun deleteFund(id: String) = mutation {
        funds.removeIf { it.id == id }
        notifyDataChanged()
    }

    fun setFundAlias(id: String, alias: String) = mutation {
        funds.find { it.id == id }?.alias = alias
        notifyDataChanged()
    }

    /** 只改分组归属，不走 updateFund，避免误触成本/份额 */
    fun setFundGroup(id: String, groupId: String) = mutation {
        funds.find { it.id == id }?.groupId = groupId
        notifyDataChanged()
    }

    fun getFundsForGroup(groupId: String): List<FundData> = when (groupId) {
        SystemGroups.ALL_FUND_ID -> funds.sortedBy { it.sortOrder }
        SystemGroups.HOLDING_FUND_ID -> funds.filter { it.shares > 0 }.sortedBy { it.sortOrder }
        else -> funds.filter { it.groupId == groupId }.sortedBy { it.sortOrder }
    }

    // ── 期货分组 CRUD ──

    fun createFutureGroup(name: String): FutureGroupData = mutation {
        val g = FutureGroupData().apply {
            id = UUID.randomUUID().toString()
            this.name = name
            createdAt = System.currentTimeMillis()
        }
        futureGroups.add(g)
        notifyDataChanged()
        g
    }

    fun updateFutureGroup(id: String, name: String) = mutation {
        futureGroups.find { it.id == id }?.name = name
        notifyDataChanged()
    }

    fun deleteFutureGroup(id: String) = mutation {
        futureGroups.removeIf { it.id == id }
        futureGroups.firstOrNull()?.id?.let { fallback ->
            futures.filter { it.groupId == id }.forEach { it.groupId = fallback }
        }
        notifyDataChanged()
    }

    // ── 期货 CRUD ──

    fun createFuture(symbol: String, name: String, groupId: String): FutureData = mutation {
        val f = FutureData().apply {
            id = UUID.randomUUID().toString()
            this.symbol = symbol
            this.name = name
            this.groupId = groupId
            sortOrder = (futures.maxOfOrNull { it.sortOrder } ?: -1) + 1
            createdAt = System.currentTimeMillis()
        }
        futures.add(f)
        notifyDataChanged()
        f
    }

    fun deleteFuture(id: String) = mutation {
        val removed = futures.find { it.id == id } ?: return@mutation
        futures.removeIf { it.id == id }
        val stillExists = futures.any { it.symbol == removed.symbol }
        val carouselPruned = !stillExists && statusBarCarouselItems.removeAll {
            it.kind == StatusBarCarouselData.KIND_FUTURE && it.symbol == removed.symbol
        }
        notifyDataChanged()
        if (carouselPruned) notifyCarouselChanged()
    }

    fun setFutureAlias(id: String, alias: String) = mutation {
        futures.find { it.id == id }?.alias = alias
        notifyDataChanged()
    }

    fun setFutureGroup(id: String, groupId: String) = mutation {
        futures.find { it.id == id }?.groupId = groupId
        notifyDataChanged()
    }

    fun getFuturesForGroup(groupId: String): List<FutureData> = when (groupId) {
        SystemGroups.ALL_FUTURE_ID -> futures.sortedBy { it.sortOrder }
        else -> futures.filter { it.groupId == groupId }.sortedBy { it.sortOrder }
    }

    // ── 加密分组 CRUD ──

    fun createCryptoGroup(name: String): CryptoGroupData = mutation {
        val g = CryptoGroupData().apply {
            id = UUID.randomUUID().toString()
            this.name = name
            createdAt = System.currentTimeMillis()
        }
        cryptoGroups.add(g)
        notifyDataChanged()
        g
    }

    fun updateCryptoGroup(id: String, name: String) = mutation {
        cryptoGroups.find { it.id == id }?.name = name
        notifyDataChanged()
    }

    fun deleteCryptoGroup(id: String) = mutation {
        cryptoGroups.removeIf { it.id == id }
        cryptoGroups.firstOrNull()?.id?.let { fallback ->
            cryptos.filter { it.groupId == id }.forEach { it.groupId = fallback }
        }
        notifyDataChanged()
    }

    // ── 加密 CRUD ──

    fun createCrypto(symbol: String, name: String, groupId: String): CryptoData = mutation {
        val c = CryptoData().apply {
            id = UUID.randomUUID().toString()
            this.symbol = symbol
            this.name = name
            this.groupId = groupId
            sortOrder = (cryptos.maxOfOrNull { it.sortOrder } ?: -1) + 1
            createdAt = System.currentTimeMillis()
        }
        cryptos.add(c)
        notifyDataChanged()
        c
    }

    fun deleteCrypto(id: String) = mutation {
        cryptos.removeIf { it.id == id }
        notifyDataChanged()
    }

    fun setCryptoAlias(id: String, alias: String) = mutation {
        cryptos.find { it.id == id }?.alias = alias
        notifyDataChanged()
    }

    fun getCryptosForGroup(groupId: String): List<CryptoData> = when (groupId) {
        SystemGroups.ALL_CRYPTO_ID -> cryptos.sortedBy { it.sortOrder }
        else -> cryptos.filter { it.groupId == groupId }.sortedBy { it.sortOrder }
    }

    // ── 交易记录 CRUD ──

    /**
     * 添加交易记录并同步更新持仓数量和成本价。
     * - BUY：加仓，重算加权均价，数量增加
     * - SELL：减仓，成本价不变，数量减少（不低于0）
     * - ADJUST：仅调整成本价，数量不变
     * 持仓计算一律使用 [TradeInput.nativePrice]（原币价）。
     */
    fun addTradeRecordAndSync(
        stockId: String, symbol: String, stockName: String, input: TradeInput
    ): TradeRecordData = mutation {
        val price = input.nativePrice
        val quantity = input.quantity
        val tradeType = input.tradeType
        val record = addTradeRecord(
            stockId, symbol, stockName, tradeType, price, quantity, input.tradeAt, input.note,
            input.inputCurrency, input.inputPrice, input.fxRate
        )
        val now = System.currentTimeMillis()
        val shZone = java.time.ZoneId.of("Asia/Shanghai")
        val today = java.time.LocalDate.now(shZone)
        stocks.find { it.id == stockId }?.apply {
            // 更新快照（今日首次操作时记录操作前状态）
            val prevUpdatedDate = if (updatedAt > 0)
                java.time.Instant.ofEpochMilli(updatedAt).atZone(shZone).toLocalDate() else null
            if (prevUpdatedDate != today) {
                snapshotQty = this.quantity
                snapshotCostPrice = this.costPrice
            }
            when (tradeType) {
                "BUY" -> {
                    val buyFee    = TradeFeeCalc.feeFor("BUY", price, quantity, symbol).total
                    val totalCost  = this.costPrice * this.quantity + price * quantity + buyFee
                    val newQty     = this.quantity + quantity
                    this.quantity  = newQty
                    val rawAvg     = if (newQty > 0) totalCost / newQty else price
                    // 与 Fmt.price() 保持相同精度：自动检测 2/3/4 位小数
                    this.costPrice = roundToMatchPrice(rawAvg)
                }
                "SELL" -> {
                    if (quantity > this.quantity + 1e-8) {
                        // 超卖：抛出异常让调用方展示错误提示
                        throw IllegalArgumentException("卖出数量(${quantity})超过当前持仓(${this.quantity})")
                    }
                    this.quantity = (this.quantity - quantity).coerceAtLeast(0.0)
                }
                "ADJUST" -> {
                    this.costPrice = price
                }
            }
            this.updatedAt = now
        }
        notifyDataChanged()
        record
    }

    fun addTradeRecord(
        stockId: String, symbol: String, stockName: String,
        tradeType: String, price: Double, quantity: Double,
        tradeAt: Long, note: String = "",
        inputCurrency: String = "", inputPrice: Double = 0.0, fxRate: Double = 0.0
    ): TradeRecordData = mutation {
        val now = System.currentTimeMillis()
        val r = TradeRecordData().apply {
            id = UUID.randomUUID().toString()
            this.stockId = stockId
            this.symbol = symbol
            this.stockName = stockName
            this.tradeType = tradeType
            this.price = price
            this.quantity = quantity
            this.note = note
            this.tradeAt = tradeAt
            this.createdAt = now
            this.currency = inputCurrency
            this.inputPrice = inputPrice
            this.fxRate = fxRate
        }
        tradeRecords.add(r)
        r
    }

    /**
     * 编辑交易记录（录入价、币种、数量、日期、备注），并从全部剩余记录重算持仓。
     * 原币价 [TradeInput.nativePrice] 由录入对话框按汇率折算后传入。
     */
    fun updateTradeRecord(id: String, input: TradeInput): TradeRecordData? = mutation {
        val r = tradeRecords.find { it.id == id } ?: return@mutation null
        r.tradeType  = input.tradeType
        r.price      = input.nativePrice
        r.currency   = input.inputCurrency
        r.inputPrice = input.inputPrice
        r.fxRate     = input.fxRate
        r.quantity   = input.quantity
        r.tradeAt    = input.tradeAt
        r.note       = input.note
        recalcStockFromRecords(r.stockId)
        notifyDataChanged()
        r
    }

    /**
     * 删除交易记录并从全部剩余记录重算持仓（数量 + 加权均价）。
     * 删除后按 tradeAt 升序重放所有 BUY/SELL/ADJUST 记录，
     * 确保 StockData 与历史记录始终一致。
     */
    fun deleteTradeRecord(id: String) = mutation {
        val rec = tradeRecords.find { it.id == id } ?: return@mutation
        tradeRecords.removeIf { it.id == id }
        recalcStockFromRecords(rec.stockId)
        notifyDataChanged()
    }

    /** 从该股票的所有交易记录重新推算持仓数量和成本价。 */
    private fun recalcStockFromRecords(stockId: String, touchUpdatedAt: Boolean = true) {
        val stock = stocks.find { it.id == stockId } ?: return
        val sorted = tradeRecords
            .filter { it.stockId == stockId }
            .sortedBy { it.tradeAt }
        var qty  = 0.0
        var cost = 0.0
        for (r in sorted) {
            when (r.tradeType) {
                "BUY" -> {
                    val buyFee = TradeFeeCalc.feeFor("BUY", r.price, r.quantity, r.symbol).total
                    val newQty = qty + r.quantity
                    cost = if (newQty > 0) (cost * qty + r.price * r.quantity + buyFee) / newQty else r.price
                    qty  = newQty
                }
                "SELL"   -> qty  = (qty - r.quantity).coerceAtLeast(0.0)
                "ADJUST" -> cost = r.price
            }
        }
        stock.quantity  = qty
        stock.costPrice = if (qty > 0) roundToMatchPrice(cost) else 0.0
        if (touchUpdatedAt) stock.updatedAt = System.currentTimeMillis()
    }

    /**
     * 费率设置变化后，按新方案重算全部有交易记录的持仓（不改 updatedAt，
     * 避免干扰今日盈亏的 snapshot 口径）。
     */
    fun recalcAllFromTradeRecords() = mutation {
        val stockIds = tradeRecords.mapTo(LinkedHashSet()) { it.stockId }
        stockIds.forEach { recalcStockFromRecords(it, touchUpdatedAt = false) }
        notifyDataChanged()
    }

    fun getTradeRecordsForStock(stockId: String): List<TradeRecordData> =
        tradeRecords.filter { it.stockId == stockId }.sortedByDescending { it.tradeAt }

    /** 指定市场的费用方案；未配置时返回该市场的默认方案 */
    fun feeProfileOf(market: String): TradeFeeProfileData =
        tradeFeeProfiles.find { it.market == market } ?: defaultFeeProfile(market)

    companion object {
        const val CUSTOM_UP_DEFAULT   = "#E53935"
        const val CUSTOM_DOWN_DEFAULT = "#2E9D4F"

        /** 状态栏轮播间隔范围（秒）：默认 5 秒，最低 3 秒 */
        const val CAROUSEL_INTERVAL_MIN_SEC     = 3
        const val CAROUSEL_INTERVAL_DEFAULT_SEC = 5
        const val CAROUSEL_INTERVAL_MAX_SEC     = 60

        fun normalizeCarouselIntervalSec(value: Int): Int =
            value.coerceIn(CAROUSEL_INTERVAL_MIN_SEC, CAROUSEL_INTERVAL_MAX_SEC)

        /** 成本显示口径：移动加权平均 / 摊薄成本 */
        const val COST_BASIS_AVG     = "AVG"
        const val COST_BASIS_DILUTED = "DILUTED"

        /** 费用市场（与 ChartDataService.stockMarketOf 一致）与印花税收取方向 */
        const val FEE_MARKET_CN = "CN"
        const val FEE_MARKET_HK = "HK"
        const val FEE_MARKET_US = "US"

        /** 各市场默认费用方案（贴合主流券商交割单口径；税类方向为法定，不开放配置） */
        fun defaultFeeProfile(market: String): TradeFeeProfileData = when (market) {
            FEE_MARKET_HK -> TradeFeeProfileData().apply {
                this.market = FEE_MARKET_HK
                commissionPercent = 0.03       // 万 3
                minCommission     = 3.0        // 3 港元
                stampDutyPercent  = 0.1        // 0.1%，买卖双向
                transferPercent   = 0.0
                regulatoryPercent = 0.0127     // 交易费+交易征费+会财局征费+股份交收费，双向
            }
            FEE_MARKET_US -> TradeFeeProfileData().apply {
                this.market = FEE_MARKET_US
                commissionPercent = 0.0        // 主流美股券商零佣金
                minCommission     = 0.0
                stampDutyPercent  = 0.00206    // SEC Section 31，仅卖出（FY2026 费率）
                transferPercent   = 0.0
                regulatoryPercent = 0.0
            }
            else -> TradeFeeProfileData().apply {
                this.market = FEE_MARKET_CN
                commissionPercent = 0.02       // 万 2（2026 行业平均净佣金约万 1.7）
                minCommission     = 5.0        // 5 元
                stampDutyPercent  = 0.05       // 万 5，仅卖出
                transferPercent   = 0.001      // 万 0.1，双向
                regulatoryPercent = 0.00541    // 经手费+证管费，万 0.541
            }
        }

        /** 股票默认可见列（未配置过列设置时；分组列需在设置中手动开启） */
        val DEFAULT_STOCK_COLUMNS = setOf("name", "price", "changePercent")

        /** 基金默认可见列（未配置过列设置时） */
        val DEFAULT_FUND_COLUMNS  = setOf("name", "nav", "changePercent", "navDate")

        /**
         * 将均价 round 到与价格显示一致的精度（与 Fmt.price() 相同规则）：
         * - 差值 < 5e-4 时认为 2 位精度足够 → round 到 2 位
         * - 差值 < 5e-5 时认为 3 位精度足够 → round 到 3 位
         * - 否则 round 到 4 位（ETF / 基金 / 低价股）
         */
        fun roundToMatchPrice(v: Double): Double {
            val r2 = Math.round(v * 100) / 100.0
            val r3 = Math.round(v * 1000) / 1000.0
            return when {
                Math.abs(v - r2) < 5e-4 -> r2
                Math.abs(v - r3) < 5e-5 -> r3
                else -> Math.round(v * 10000) / 10000.0
            }
        }

        fun getInstance(): StockliteState =
            ApplicationManager.getApplication().getService(StockliteState::class.java).also {
                // 平台在没有 xml 的新装环境下不会回调 loadState，首次访问时兜底接入共享存储
                it.ensureStorageAttached()
            }
    }
}
