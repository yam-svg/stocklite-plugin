package com.stocklite.plugin.util
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.StatusBarCarouselData

object L10n {
    fun isEn(): Boolean = try {
        StockliteState.getInstance().language == "EN"
    } catch (_: Exception) { false }

    private fun s(zh: String, en: String) = if (isEn()) en else zh

    /** 当前是否 macOS：仅用于展示平台相关快捷键文案 */
    private fun isMac(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("mac")

    val tabUsMarket     get() = s("美股板块", "US Sectors")
    val tabApiLog       get() = s("日志", "Logs")
    val tabStock       get() = s("股票", "Stocks")
    val tabFund        get() = s("基金", "Funds")
    val tabFuture      get() = s("期货", "Futures")
    val tabGlobal      get() = s("全球", "Global")
    // ── A股板块标签页 ──
    val tabSector         get() = s("板块", "Sectors")
    val sectorCatIndustry get() = s("行业板块", "Industries")
    val sectorCatConcept  get() = s("概念板块", "Concepts")
    val sectorCatRegion   get() = s("地域板块", "Regions")
    val colMainFlow  get() = s("主力净流入", "Main Inflow")
    val colTurnover  get() = s("换手率", "Turnover")
    val colUpCount   get() = s("上涨家数", "Advancers")
    val colDownCount get() = s("下跌家数", "Decliners")
    val colLeader    get() = s("领涨股", "Top Gainer")
    val colLeaderPct get() = s("领涨涨幅", "Gainer%")
    val sectorFilterHint get() = s("名称筛选", "Filter")
    val sectorSummary get() = s("共 {0} 个板块，上涨 {1} 下跌 {2}", "{0} boards, {1} up / {2} down")
    val sectorLoadFailed get() = s("板块数据加载失败，稍后自动重试", "Sector data failed, retrying automatically")
    val sectorEmpty get() = s("暂无板块数据", "No sector data")
    val sectorLoading  get() = s("板块数据加载中…", "Loading sectors…")
    val sectorNoMatch  get() = s("无匹配板块", "No matching sectors")
    val sectorRefreshing get() = s("更新中…", "refreshing…")
    val sectorFallbackSource get() = s("腾讯备源", "Tencent fallback")
    /** 缓存兜底与失败诊断（状态栏 / 空态 tooltip） */
    fun sectorCachedRetrying(hhmm: String) =
        s("展示缓存 $hhmm · 重试中", "Showing cache $hhmm · retrying")
    val sectorCachedTip get() = s("本轮两源均未返回新数据，当前展示上次成功获取的缓存；点击刷新可立即重试",
        "Both sources failed this round; showing the last cached data. Click Refresh to retry now")
    val sectorProxyHint get() = s("可配置 IDE HTTP 代理后重试", "Try configuring an IDE HTTP proxy")
    val sectorFailureTip get() = s("若持续失败，请检查网络或在 Settings → Appearance & Behavior → System Settings → HTTP Proxy 配置代理；详情见「日志」标签页",
        "If this persists, check your network or configure an IDE HTTP proxy (Settings → Appearance & Behavior → System Settings → HTTP Proxy); see the Logs tab for details")
    val sectorCoolingDown get() = s("冷却中", "cooling down")
    fun sectorErrorReason(em: String, tx: String) =
        s("东财：$em；腾讯：$tx", "EM: $em; Tencent: $tx")
    fun sectorErrorKind(kind: String) = when (kind) {
        "DNS"     -> s("域名解析失败", "DNS failure")
        "TIMEOUT" -> s("超时", "timeout")
        "SSL"     -> s("SSL 握手失败", "SSL failure")
        "REFUSED" -> s("连接被拒", "connection refused")
        "IO"      -> s("网络中断", "I/O error")
        else      -> s("请求失败", "request failed")
    }
    // 板块成分股明细（点击上涨/下跌家数展开）
    val sectorMemberLoading get() = s("成分股加载中…", "Loading constituents…")
    val sectorMemberFailed get() = s("成分股获取失败", "Failed to load constituents")
    val sectorMemberEmpty get() = s("暂无符合条件的个股", "No matching stocks")
    val sectorMemberCloseTip get() = s("收起成分股明细", "Collapse constituents")
    val limitUpShort get() = s("涨停", "Limit up")
    val limitDownShort get() = s("跌停", "Limit down")
    fun sectorMemberScope(up: Boolean, n: Int) =
        if (up) s("上涨 $n 家", "$n advancing") else s("下跌 $n 家", "$n declining")
    fun sectorMemberLimits(up: Int, down: Int) = s("涨停 $up / 跌停 $down", "limit up $up / down $down")
    // ── 短线题材标签页 ──
    val tabShortTerm get() = s("短线题材", "Hot Themes")
    val shortTermFilterHint get() = s("筛选题材、逻辑或成分股", "Filter themes, logic or constituents")
    val shortTermExpandHint get() = s("点击题材展开成分股", "Click a theme to expand stocks")
    val shortTermLoading get() = s("正在收集市场题材…", "Collecting market themes…")
    val shortTermLoadFailed get() = s("题材数据获取失败，保留上次结果", "Theme data failed, keeping last result")
    val shortTermEmpty get() = s("暂无可用的题材数据", "No themes available")
    val shortTermNoMatch get() = s("无匹配题材", "No matching themes")
    val shortTermStocksHint get() = s("点击上方题材查看成分股", "Click a theme above to see its stocks")
    val shortTermStocksLoading get() = s("成分股数据加载中…", "Loading constituents…")
    val shortTermStocksEmpty get() = s("该题材暂无热榜成分股", "No hot-list constituents for this theme")
    val shortTermCatConcept get() = s("概念", "Concept")
    val shortTermCatFaction get() = s("派系", "Faction")
    val shortTermCatAi      get() = s("AI补充", "AI")
    val shortTermAiOn       get() = s("AI 已精选", "AI curated")
    val shortTermCopyMembers get() = s("复制成分股列表", "Copy constituents")
    val shortTermDataTip get() = s(
        "数据源：同花顺热榜 + 东财涨停池。成分股为热榜与涨停池中关联的短线资金关注股，非全量概念成分；偏离值 = 区间涨幅 − 同期指数涨幅（沪市对上证指数、深市对深证成指、北交所对北证50）；上方空间 = 现价距涨停价的百分比；同一时段内题材结构固定（5 分钟快照，AI 结果缓存 1 小时）",
        "Sources: THS hot lists + EastMoney limit-up pool. Constituents are hot-list/limit-up stocks linked to the theme (not the full index membership). Deviation = period return − index return (SSE/SZSE/BSE); Headroom = distance to limit-up price. The theme set is stable within a time window (5-min snapshot, AI cached for 1 hour)")
    fun shortTermSummary(themes: Int, zt: Int, maxLb: Int) =
        s("$themes 个题材 · 涨停 $zt 家 · 最高 $maxLb 板",
          "$themes themes · $zt limit-ups · max $maxLb-board streak")
    fun shortTermPrevDay(date: String) = s("盘前，数据日 $date", "pre-market, data date $date")
    fun shortTermLianbanValue(n: Int) = s("${n}板", "${n}L")
    fun shortTermStockLimitUp(lb: Int) =
        if (lb > 1) s("已涨停（${lb}连板）", "Limit-up (${lb}-day streak)") else s("已涨停", "Limit-up")
    fun shortTermSealFund(text: String) = s("封板资金 $text", "Seal fund $text")
    fun shortTermFirstSeal(time: String) = s("首封 $time", "first sealed $time")
    fun shortTermOpenTimes(n: Int) = s("炸板 $n 次", "board opened $n time(s)")
    fun shortTermHotRank(n: Int) = s("同花顺热榜 #$n", "THS hot rank #$n")
    fun shortTermDevExtra(text: String) = s("区间偏离：$text", "Period deviation: $text")
    val colTheme        get() = s("题材",    "Theme")
    val colCategory     get() = s("类别",    "Type")
    val colHeat         get() = s("热度",    "Heat")
    val colZtCount      get() = s("涨停数",  "Limit-ups")
    val colMaxLianban   get() = s("最高板",  "Max Streak")
    val colAvgChange    get() = s("均涨幅",  "Avg Chg")
    val colMemberCount  get() = s("成分数",  "Members")
    val colReason       get() = s("逻辑",    "Logic")
    val colGain5        get() = s("5日",     "5D")
    val colGain10       get() = s("10日",    "10D")
    val colGain20       get() = s("20日",    "20D")
    val colGain30       get() = s("30日",    "30D")
    val colDev5        get() = s("偏离5日",  "Dev 5D")
    val colDev10       get() = s("偏离10日", "Dev 10D")
    val colDev20       get() = s("偏离20日", "Dev 20D")
    val colDev30       get() = s("偏离30日", "Dev 30D")
    val colLianban      get() = s("连板",    "Streak")
    val colUpSpace      get() = s("上方空间", "Headroom")
    val colIndustry     get() = s("行业",    "Industry")
    // ── 短线题材表头悬停说明 ──
    val shortTermTipTheme get() = s(
        "题材名称：概念来自同花顺热榜，派系来自热榜股名称共性聚类，AI补充由模型归纳",
        "Theme name: concepts from THS hot plates, factions clustered from stock-name patterns, AI-added curated by model")
    val shortTermTipCategory get() = s(
        "概念 = 同花顺热榜板块；派系 = 同族名称（如 X系 / X字辈）；AI补充 = 模型归纳的新方向",
        "Concept = THS hot plate; Faction = shared name pattern; AI = model-discovered direction")
    val shortTermTipHeat get() = s(
        "热度评分：涨停数×10 + 最高板×6 + 成分数×1.2 + 均涨幅×1.5 + 热榜名次加分，用于综合排序",
        "Heat score: limit-ups×10 + max streak×6 + members×1.2 + avg change×1.5 + hot-list rank bonus")
    val shortTermTipZt get() = s(
        "成分股中当日涨停（含连板）的家数", "Number of constituents at limit-up today (incl. streaks)")
    val shortTermTipMaxLb get() = s(
        "成分股中的最高连板数", "Highest consecutive limit-up streak among constituents")
    val shortTermTipAvg get() = s(
        "成分股当日涨跌幅的简单平均", "Simple average of constituents' daily change")
    val shortTermTipMembers get() = s(
        "热榜与涨停池中关联到该题材的个股数量，非全量概念成分",
        "Hot-list / limit-up stocks linked to this theme (not full index membership)")
    val shortTermTipReason get() = s(
        "题材进入榜单的依据：热榜名次、关联标签或 AI 归纳的一句话炒作逻辑",
        "Why the theme is listed: hot-list rank, linked tags, or a one-line AI rationale")
    val shortTermTipStockName get() = s(
        "股票名称；悬停单元格可看概念标签、封板资金、首封时间与热榜名次",
        "Stock name; hover the cell for tags, seal fund, first seal time and hot rank")
    val shortTermTipChg get() = s(
        "当日涨跌幅，点击该单元格查看分时图", "Daily change; click this cell to open the intraday chart")
    val shortTermTipGain5 get() = s(
        "按日收盘价计算的过去 5 个交易日累计涨幅", "Cumulative return over the past 5 trading days")
    val shortTermTipGain10 get() = s(
        "过去 10 个交易日累计涨幅", "Cumulative return over the past 10 trading days")
    val shortTermTipGain20 get() = s(
        "过去 20 个交易日累计涨幅", "Cumulative return over the past 20 trading days")
    val shortTermTipGain30 get() = s(
        "过去 30 个交易日累计涨幅", "Cumulative return over the past 30 trading days")
    val shortTermTipDev10 get() = s(
        "10 日涨幅 − 同期指数涨幅（沪指/深成指/北证50），正数表示跑赢大盘",
        "10-day return − index return (SSE/SZSE/BSE); positive = outperforming the market")
    val shortTermTipLianban get() = s(
        "连续涨停天数，仅当日涨停股有值", "Consecutive limit-up days; only for stocks limit-up today")
    val shortTermTipUpSpace get() = s(
        "现价距涨停价的距离：沪深主板10%、创业板/科创板20%、北交所30%（ST 股与所属板块一致），已封板为 0",
        "Distance from current price to limit-up: 10% main board, 20% ChiNext/STAR, 30% BSE (ST stocks follow their board); 0 if sealed")
    val shortTermTipIndustry get() = s(
        "所属行业（优先取涨停池行业）", "Industry (limit-up pool industry preferred)")
    val colName        get() = s("名称",   "Name")
    val colSymbol      get() = s("代码",   "Symbol")
    val colGroup       get() = s("分组",   "Group")
    val colPrice       get() = s("现价",   "Price")
    val colChangePct   get() = s("涨跌幅", "Change%")
    val colQty         get() = s("持仓",   "Qty")
    val colCost        get() = s("成本价", "Cost")
    val colValue       get() = s("市值",   "Value")
    val colDayPnl      get() = s("今日盈亏", "Day P&L")
    val colPnl         get() = s("盈亏",   "P&L")
    val colPnlPct      get() = s("盈亏%",  "P&L%")
    val colCurrency    get() = s("币种",   "Currency")
    val colValueCny    get() = s("市值(CNY)", "Value (CNY)")
    val colDayPnlCny   get() = s("今日盈亏(CNY)", "Day P&L (CNY)")
    val colPnlCny      get() = s("盈亏(CNY)", "P&L (CNY)")
    val colNav         get() = s("当前净值", "NAV")
    val colOfficialChg get() = s("涨跌幅", "Change%")
    val colNavDate     get() = s("净值日期", "NAV Date")
    val colShares      get() = s("持仓份额", "Shares")
    val colCostNav     get() = s("成本净值", "Cost NAV")
    val colIndex       get() = s("指数", "Index")
    val lblPreMarket   get() = s("盘前", "Pre")
    val lblPostMarket  get() = s("盘后", "Post")
    val lblAuction     get() = s("竞价", "AUC")

    /** 手数数值格式化（不含单位前后缀）：20.4万 / 204K */
    fun lotsText(lots: Long): String {
        val a = Math.abs(lots)
        return if (isEn()) when {
            a >= 1_000_000 -> "%.2fM".format(a / 1e6)
            a >= 1_000     -> "%.0fK".format(a / 1e3)
            else           -> a.toString()
        } else when {
            a >= 1_0000_0000 -> "%.2f亿".format(a / 1e8)
            a >= 1_0000      -> "%.1f万".format(a / 1e4)
            else             -> a.toString()
        }
    }

    /** 封单文案：如 封2.3万手 / Seal 23K lots（涨停买一封单、跌停卖一封单，正负仅表方向） */
    fun sealText(lots: Long): String =
        if (isEn()) "Seal ${lotsText(lots)} lots" else "封${lotsText(lots)}手"

    /** 封单锐减通知（涨停方向：买盘支撑减弱；跌停方向：卖压衰竭可能翘板） */
    val sealShrinkTitle get() = s("封单异动提醒", "Seal order alert")
    fun sealShrinkMsgUp(name: String, from: String, to: String, pct: Int) =
        s("$name 涨停封单从 ${from}手锐减至 ${to}手（-$pct%），买盘支撑减弱，警惕开板回落",
          "$name limit-up seal shrank from ${from} to ${to} lots (-$pct%), support weakening — possible board opening")
    fun sealShrinkMsgDown(name: String, from: String, to: String, pct: Int) =
        s("$name 跌停封单从 ${from}手锐减至 ${to}手（-$pct%），卖压衰竭，或有翘板反弹机会",
          "$name limit-down seal shrank from ${from} to ${to} lots (-$pct%), selling pressure fading — possible rebound")
    val colMarket      get() = s("市场", "Market")
    val colStatus      get() = s("状态", "Status")
    val btnRefresh      get() = s("刷新",    "Refresh")
    val btnPauseRefresh get() = s("暂停刷新", "Pause")
    val btnResumeRefresh get() = s("继续刷新", "Resume")
    val tipPauseRefresh get() = s("暂停自动更新股票行情", "Pause automatic quote updates")
    val tipResumeRefresh get() = s("恢复自动更新并立即刷新一次", "Resume automatic updates and refresh now")
    val tipRefreshPaused get() = s("行情已暂停更新，点击「继续刷新」恢复", "Updates paused — click Resume to continue")
    val btnManageGroups get() = s("管理分组", "Groups")
    val btnNewGroup     get() = s("新建分组…", "New Group…")
    val tipGroupCell    get() = s("点击标签筛选该分组；点击空白处维护分组或切换视图；右键「分组」批量维护",
                                  "Click a tag to filter; click empty space to edit groups or switch views; right-click \"Group\" for bulk edit")
    val tipStockDeviation get() = s(
        "N 日累计涨幅 − 同期基准指数涨幅：沪市对上证指数、深市对深证成指、北交所对北证50、港股对恒生指数、美股对标普500；正数表示跑赢大盘，数据不足显示 --",
        "N-day cumulative return − benchmark index return: SSE Composite for Shanghai, SZSE Component for Shenzhen, BSE 50 for Beijing, HSI for Hong Kong, S&P 500 for US; positive = outperforming, -- if insufficient data")
    val tipFundChangePct get() = s(
        "国内基金净值一般当日晚间公布；QDII 基金因跨时区，净值通常延迟 1~2 个交易日公布。涨跌幅按最新已公布净值计算，QDII 显示的可能是前一交易日数据",
        "Domestic fund NAV is usually published the same evening; QDII funds (cross-timezone) typically publish 1-2 trading days later. Change% uses the latest published NAV, so QDII may show the previous trading day's figure")
    val btnAddStock     get() = s("添加股票", "Add Stock")
    val btnAddFund      get() = s("添加基金", "Add Fund")
    val btnAddFuture    get() = s("添加期货", "Add Future")
    val btnEdit         get() = s("编辑",    "Edit")
    val btnDelete       get() = s("删除",    "Delete")
    fun btnDeleteSelected(n: Int) = s("删除选中 ($n)", "Delete Selected ($n)")
    val btnSearch       get() = s("搜索",    "Search")
    val btnCreate       get() = s("新建",    "New")
    val btnRename       get() = s("重命名",  "Rename")
    val btnSetAlert     get() = s("设置提醒", "Set Alert")
    val btnDeleteAlert  get() = s("删除提醒", "Del Alert")
    val btnCopySymbol   get() = s("复制代码", "Copy Symbol")
    val btnCopyName     get() = s("复制名称", "Copy Name")
    val btnOpenBrowser  get() = s("在浏览器中打开", "Open in Browser")
    val btnClose        get() = s("关闭",     "Close")
    val btnSend         get() = s("发送",     "Send")
    val btnExportData   get() = s("导出数据", "Export Data")
    val btnImportData   get() = s("导入数据", "Import Data")
    val lblGroup        get() = s("分组:",      "Group:")
    val lblTotalValue   get() = s("总市值:",    "Total Value:")
    val lblTotalPnl     get() = s("总盈亏:",    "Total P&L:")
    val lblTodayPnl     get() = s("今日盈亏:",  "Today P&L:")
    val lblFxMissing    get() = s("汇率缺失：", "FX rate missing: ")
    val lblGlobalTitle  get() = s("全球主要指数", "Global Indices")
    val lblLastUpdate   get() = s("上次更新:",  "Updated:")
    val lblFilter       get() = s("筛选:",      "Filter:")
    val marketTabAll    get() = s("全部", "All")
    val marketTabOther  get() = s("其他", "Other")
    val cellOpen        get() = s("交易中", "Open")
    val cellClosed      get() = s("休市",   "Closed")
    val globalDelayNotice get() = s(
        "⏱ A股、港股为实时行情，台湾加权为台交所官方约5秒延迟行情；其余指数（含美股）约有15分钟数据延迟（Yahoo/新浪海外行情免费接口限制）",
        "⏱ CN & HK indices are real-time; Taiwan weighted is ~5s delayed via TWSE official; others (incl. US) lag ~15 min (free Yahoo/Sina overseas feed limitation)"
    )
    val lblMarketBreadthTitle get() = s("A股大盘", "CN Market")
    val lblAdvanceDecline     get() = s("涨跌家数", "Adv/Dec")
    val lblLimitCounts        get() = s("涨停/跌停", "Limit Up/Dn")
    val lblTotalTurnover      get() = s("三市成交额", "Turnover")
    val lblTopSector          get() = s("领涨", "Top")
    val lblBottomSector       get() = s("领跌", "Bottom")
    val lblMainFlow           get() = s("主力资金", "Main Flow")
    val lblSessionClose       get() = s("收盘", "Close")
    val lblUsMarketClosed     get() = s("美股休市", "US market closed")
    val lblFuturesPosition    get() = s("股指期货多空", "Index Futures L/S")
    val lblCitic              get() = s("中信", "CITIC")
    val lblMainForce          get() = s("主力", "Top20")
    val tipVarietyDetail      get() = s("各品种当日净加空明细", " net-add-short by variety")
    val lblForecast           get() = s("盘前研判", "Pre-open view")
    val lblSentiment          get() = s("市场天气", "Mood")
    val forecastAwaiting      get() = s("待生成", "Pending")
    val lblAiAnalysis         get() = s("AI分析", "AI analysis")
    val forecastBullish       get() = s("偏多", "Bullish lean")
    val forecastBearish       get() = s("偏空", "Bearish lean")
    val forecastNeutral       get() = s("震荡", "Neutral")
    val gapHigh               get() = s("高开", "Gap up")
    val gapFlat               get() = s("平开", "Flat open")
    val gapLow                get() = s("低开", "Gap down")
    fun gapStateLabel(state: String) = when (state) { "HIGH" -> gapHigh; "LOW" -> gapLow; else -> gapFlat }
    fun sentimentTierName(tier: String) = when (tier) {
        "freezing"   -> s("冰点", "Freezing")
        "cold"       -> s("冷清", "Chilly")
        "hot"        -> s("热烈", "Heated")
        "overheated" -> s("过热", "Overheated")
        else         -> s("正常", "Normal")
    }
    val lblGapAccuracy        get() = s("跳空命中", "Gap hit")
    val forecastVerFinal      get() = s("终版", "final")
    val forecastVerFirst      get() = s("初版", "early")
    fun forecastGapTitle(n: Int, pct: Int, hit: Int) = s(
        "近${n}次开盘跳空命中 ${pct}% ($hit/$n)",
        "Opening-gap hit rate (last $n): ${pct}% ($hit/$n)"
    )
    fun forecastAccuracyTitle(n: Int, pct: Int, correct: Int) = s(
        "近${n}次全天方向命中率 ${pct}% ($correct/$n)",
        "Full-day direction accuracy (last $n): ${pct}% ($correct/$n)"
    )
    val preOpenPendingTip     get() = s(
        "交易日 8:40 生成初版（隔夜 A50/纳指、人民币、昨日情绪极值与暴跌反转），9:15 后生成终版：并入韩国/日本早盘实时涨幅",
        "First version after 08:40 (overnight A50/Nasdaq, CNH, T-1 sentiment extremes and crash rebound); final version after 09:15 adds live KOSPI/Nikkei morning moves"
    )
    val sentimentTipHint      get() = s(
        "收盘后市场情绪温度计（描述性指标，五档：冰点/冷清/正常/热烈/过热），不参与预测与胜率统计",
        "Post-close sentiment thermometer (descriptive; Freezing/Chilly/Normal/Heated/Overheated), excluded from prediction stats"
    )
    val forecastDisclaimer    get() = s(
        "实证：隔夜信息对开盘跳空 r≈0.2，韩日早盘实时涨幅 r≈0.75；全天方向仍为低置信倾向，不构成投资建议",
        "Empirically, overnight data predicts the opening gap with r≈0.2 and live KOSPI/Nikkei morning moves with r≈0.75; full-day direction stays a low-confidence lean — not investment advice"
    )
    val statusWeekend   get() = s("休市（周末）", "Closed (Weekend)")
    fun statusPreOpen(t: String) = s("未开市（$t 开盘）", "Pre-market (opens $t)")
    val statusAMOpen    get() = s("交易中（上午盘）", "Open (AM session)")
    val statusLunch     get() = s("午休中（13:00 开盘）", "Lunch break (opens 13:00)")
    val statusPMOpen    get() = s("交易中（下午盘）", "Open (PM session)")
    val statusClosed    get() = s("已收盘", "Closed")
    val statusUsPre     get() = s("美股盘前", "US pre-market")
    val statusUsOpen    get() = s("美股盘中", "US regular")
    val statusUsPost    get() = s("美股盘后", "US after-hours")
    val statusUsClosed  get() = s("美股已收盘", "US closed")
    fun statusRateLimited(secs: Int) = s("⚠ 请求受限，刷新间隔已延长至 ${secs}s", "⚠ Rate limited, interval extended to ${secs}s")
    fun statusInterval(secs: Int) = s("${secs}s/次", "${secs}s/tick")
    val groupAllStocks     get() = s("全部股票", "All Stocks")
    val groupHoldingStocks get() = s("我的持有", "My Holdings")
    val groupAllFunds      get() = s("全部基金", "All Funds")
    val groupHoldingFunds  get() = s("我的持有", "My Holdings")
    val groupAllFutures    get() = s("全部期货", "All Futures")
    val futureDefaultGroup get() = s("常用外盘", "Popular")
    val stockDefaultGroup  get() = s("示例自选", "Starter")
    val fundDefaultGroup   get() = s("示例自选", "Starter")
    val thsSentimentIndex  get() = s("同花顺情绪指数", "THS Sentiment Index")
    val dlgAddStock      get() = s("添加股票",     "Add Stock")
    val dlgEditStock     get() = s("编辑股票",     "Edit Stock")
    val dlgAddFund       get() = s("添加基金",     "Add Fund")
    val dlgEditFund      get() = s("编辑基金",     "Edit Fund")
    val dlgAddFuture     get() = s("添加期货合约", "Add Futures Contract")
    val dlgManageGroups  get() = s("管理分组",     "Manage Groups")
    val dlgSearch        get() = s("搜索:",    "Search:")
    val dlgSymbolLbl     get() = s("代码:",    "Symbol:")
    val dlgNameLbl       get() = s("名称:",    "Name:")
    val dlgAliasLbl      get() = s("显示名称(可选):", "Display name (optional):")
    val menuRename       get() = s("修改名称", "Rename")
    val dlgAliasPrompt   get() = s("自定义显示名称（留空恢复默认名称）:", "Custom display name (leave empty to restore default):")
    val dlgCostLbl       get() = s("成本价(原币):", "Cost Price (local ccy):")
    val dlgQtyLbl        get() = s("持仓数量:", "Quantity:")
    val dlgGroupLbl      get() = s("所属分组:", "Group:")
    val dlgGroupMultiLbl get() = s("所属分组(可多选):", "Groups (multi-select):")
    val dlgNoGroupsHint  get() = s("尚未创建分组，可在「管理分组」中创建", "No groups yet — create one via Manage Groups")
    val dlgFundCodeLbl   get() = s("基金代码:", "Fund Code:")
    val dlgFundNameLbl   get() = s("基金名称:", "Fund Name:")
    val dlgCostNavLbl    get() = s("成本净值:", "Cost NAV:")
    val dlgSharesLbl     get() = s("持仓份额:", "Shares:")
    val dlgFutureGrpLbl  get() = s("分组:",    "Group:")
    val dlgNoStockFound  get() = s("未找到相关股票",     "No stocks found")
    val dlgStockAlreadyAdded get() = s("该股票已在自选中，无需重复添加", "This stock is already in your watchlist")
    val dlgQuoteLoading  get() = s("行情加载中...",      "Loading quote...")
    val dlgQuotePrevClose get() = s("昨收",             "Prev")
    val dlgNoFundFound   get() = s("未找到相关基金",     "No funds found")
    val dlgNoFutureFound get() = s("未找到相关期货合约", "No futures found")
    fun dlgConfirmDelete(name: String) = s("确定删除「${StealthName.display(name)}」？", "Delete \"${StealthName.display(name)}\"?")
    fun dlgConfirmDeleteSelected(n: Int) = s("确定删除选中的 $n 只股票？", "Delete $n selected stocks?")
    fun dlgConfirmDeleteGroup(name: String) = s("删除分组「$name」？（仅属于该分组的条目将移至其他分组）", "Delete group \"$name\"? (Items only in this group will be moved to another group.)")
    val dlgConfirmTitle  get() = s("删除确认", "Confirm Delete")
    val dlgNewGroupPrompt get() = s("输入分组名称", "Enter group name")
    val dlgNewGroupTitle get() = s("新建分组",     "New Group")
    val dlgRenamePrompt  get() = s("输入新名称",   "Enter new name")
    val dlgRenameTitle   get() = s("重命名",       "Rename")
    // 价格提醒
    val dlgSetAlertTitle  get() = s("设置价格提醒",   "Set Price Alert")
    val dlgAlertSymbol    get() = s("标的:",          "Symbol:")
    val dlgAlertTarget    get() = s("目标价格:",      "Target Price:")
    val dlgAlertType      get() = s("触发条件:",      "Trigger When:")
    val dlgAlertAbove     get() = s("价格高于目标价", "Price rises above")
    val dlgAlertBelow     get() = s("价格低于目标价", "Price falls below")
    fun dlgAlertTriggered(name: String, price: Double, target: Double) =
        s("${name} 价格 ${"%.3f".format(price)} 已${if (price >= target) "高于" else "低于"}目标价 ${"%.3f".format(target)}",
          "${name} price ${"%.3f".format(price)} ${if (price >= target) "crossed above" else "fell below"} target ${"%.3f".format(target)}")
    val dlgAlertNotifyTitle get() = s("价格提醒", "Price Alert")
    // 基金净值更新提醒
    val dlgFundNavAlertTitle get() = s("基金净值更新", "Fund NAV Updated")
    fun dlgFundNavAlertMsg(name: String, changePct: Double): String {
        val sign = if (changePct >= 0) "+" else ""
        return s(
            "${name} 今日官方净值已更新，涨跌幅 $sign${"%.2f".format(changePct)}%",
            "${name} official NAV updated today: $sign${"%.2f".format(changePct)}%"
        )
    }
    val settingsFundNavAlert    get() = s("基金净值更新时通知", "Notify when fund NAV is published")
    val settingsFundNavAlertDisabledTip get() = s(
        "基金标签页隐藏时不发送净值通知", "Not notified while the Funds tab is hidden"
    )
    val settingsPortfolioBar   get() = s("在 IDE 状态栏显示持仓盈亏（需有持仓股票）", "Show portfolio P&L in IDE status bar (requires stock holdings)")
    // 状态栏轮播
    val menuStatusBarCarousel  get() = s("在状态栏轮播", "Show in Status Bar Carousel")
    val tipStatusBarCarousel   get() = s("在 IDE 状态栏循环显示该行情；原持仓盈亏始终常驻", "Cycle this quote in the IDE status bar; holdings P&L stays pinned")
    val widgetCarouselTitle    get() = s("状态栏轮播", "Status Bar Carousel")
    val settingsCarousel       get() = s("状态栏轮播", "Status Bar Carousel")
    val settingsCarouselHint   get() = s(
        "在股票、期货、全球指数列表中右键勾选「在状态栏轮播」即可加入；原持仓盈亏仍独立常驻显示。可在此启用/停用、调整顺序、移除轮播项或设置轮播间隔。",
        "Right-click a stock, future or global index and choose \"Show in Status Bar Carousel\" to add it. Holdings P&L stays pinned separately. Enable, reorder or remove items, or set the rotation interval here."
    )
    val settingsCarouselInterval    get() = s("轮播间隔（秒）", "Carousel interval (sec)")
    val settingsCarouselIntervalTip get() = s("默认 5 秒，最低 3 秒", "Default 5 seconds, minimum 3 seconds")
    val carouselColEnabled     get() = s("轮播", "On")
    val carouselColType        get() = s("类型", "Type")
    val carouselColName        get() = s("名称", "Name")
    val carouselColSymbol      get() = s("代码", "Symbol")
    val carouselEmptyHint      get() = s("暂无轮播项，请到行情面板右键添加", "No carousel items — right-click items in the panels to add")
    val carouselBtnUp          get() = s("上移", "Up")
    val carouselBtnDown        get() = s("下移", "Down")
    val carouselBtnRemove      get() = s("移除选中", "Remove")
    fun carouselTypeLabel(kind: String) = when (kind) {
        StatusBarCarouselData.KIND_STOCK  -> s("股票", "Stock")
        StatusBarCarouselData.KIND_FUTURE -> s("期货", "Future")
        StatusBarCarouselData.KIND_GLOBAL -> s("指数", "Index")
        else -> kind
    }
    // 导入导出
    val dlgExportTitle    get() = s("导出数据",    "Export Data")
    val dlgImportSuccess  get() = s("导入成功",    "Import Successful")
    val dlgImportFailed   get() = s("导入失败，文件格式不正确", "Import failed: invalid file format")
    val dlgExportSuccess  get() = s("数据已导出至",  "Data exported to")
    // 图表
    val chartLoading     get() = s("数据加载中…", "Loading…")
    // ── 集合竞价分时 ──
    val auctionMatch     get() = s("匹配", "matched")
    val auctionUnmatched get() = s("未匹配", "unmatched")
    /** 竞价未匹配量的方向标注（买方/卖方），区别于买一/卖一档位 */
    val auctionBuy       get() = s("买方", "Bid")
    val auctionSell      get() = s("卖方", "Ask")
    val auctionBid1      get() = s("买一", "Bid1")
    val auctionAsk1      get() = s("卖一", "Ask1")
    val lblAuctionNewDay get() = s("集合竞价中，开盘后显示分时", "Call auction, intraday after open")
    fun auctionLots(n: Long) = s("${lotsText(n)}手", "${lotsText(n)} lots")
    val chartNoData      get() = s("暂无当日数据", "No data for today")
    val dlgPortfolioPnl  get() = s("总持仓盈亏走势", "Portfolio P&L History")
    val tabTradeDetail   get() = s("交易明细", "Trade Records")
    val tabPnlChart      get() = s("盈亏走势", "P&L Chart")
    val pnlNoHoldings    get() = s("暂无持仓记录", "No holdings found")
    val pnlNoRecords     get() = s("暂无交易记录", "No trade records")
    val btnPortfolioPnl  get() = s("持仓盈亏走势", "Portfolio P&L")
    // 盈亏日历
    val tabPnlCalendar   get() = s("盈亏日历", "P&L Calendar")
    val calendarToday    get() = s("今天", "Today")
    val calendarMonthPnl get() = s("当月盈亏(CNY)", "Month P&L (CNY)")
    val calendarDayPnl   get() = s("当日盈亏(CNY)", "Day P&L (CNY)")
    val calendarWinDays  get() = s("盈利", "Win")
    val calendarLoseDays get() = s("亏损", "Loss")
    val calendarWeekdays get() = s("一,二,三,四,五,六,日", "Mon,Tue,Wed,Thu,Fri,Sat,Sun")
    val calendarDetailHint get() = s("点击有数据的日期查看当日各股盈亏明细", "Click a day to see per-stock P&L breakdown")
    val calendarNoDetail   get() = s("该日无个股明细", "No per-stock breakdown for this day")
    val chartCloseTip    get() = s("关闭图表",     "Close chart")
    val chartPrevClose   get() = s("昨收",         "Prev Close")
    val chartUnsupported get() = s("当前 IDE 不支持内嵌浏览器（需 JetBrains IDE 2023.3+）", "Inline browser not supported (requires JetBrains IDE 2023.3+)")
    val chartPeriodIntraday get() = s("日内", "Intraday")
    val chartPeriodFiveDay  get() = s("五日", "5D")
    val chartPeriodDaily    get() = s("日K",  "Daily")
    val chartPeriodWeekly   get() = s("周K",  "Weekly")
    val chartPeriodMonthly  get() = s("月K",  "Monthly")
    val chartPeriodQuarterly get() = s("季K", "Qtr")
    val chartPeriodYearly    get() = s("年K", "Yr")
    val chartPeriodMinute    get() = s("分钟K", "Minute")
    val chartPeriodMin30     get() = s("30分",  "30m")
    val chartPeriodMin60     get() = s("60分",  "60m")
    val chartPeriodMin120    get() = s("120分", "120m")
    val chartPeriodFiveDayUnsupported get() = s("美股暂不支持五日分时", "5-day intraday is not available for US stocks")
    val chartPeriodQuarterYearUnsupported get() = s("美股暂不支持季K/年K", "Quarterly/yearly K is not available for US stocks")
    val chartMinuteUnsupported get() = s("当前市场暂不支持分钟K", "Minute K is not available for this market")
    val chartOpen  get() = s("开", "O")
    val chartHigh  get() = s("高", "H")
    val chartLow   get() = s("低", "L")
    val chartClose get() = s("收", "C")
    val chartVol   get() = s("量", "V")
    val chartAvg   get() = s("均价", "Avg")
    // 设置
    val settingsLanguage    get() = s("界面语言",           "Interface Language")
    val settingsLangZh      get() = s("中文",               "中文 (Chinese)")
    val settingsLangEn      get() = s("English",            "English")
    val settingsColorScheme get() = s("涨跌幅颜色",          "Color Scheme")
    val settingsRedUp       get() = s("红涨绿跌（中国惯例）", "Red=Up / Green=Down (CN)")
    val settingsRedDown     get() = s("绿涨红跌（欧美惯例）", "Green=Up / Red=Down (US/EU)")
    val settingsBlackUp     get() = s("黑涨灰跌（单色）",     "Black=Up / Gray=Down (mono)")
    val settingsBlackUpTip  get() = s("单色方案：浅色主题黑涨灰跌，深色主题自动反白保证可见",
                                      "Mono scheme: black up on light themes, auto-inverted on dark themes")
    val settingsColorCustom get() = s("自定义配色",          "Custom colors")
    val settingsColorCustomTip get() = s("自定义涨跌色，浅色与深色主题共用，请选择两边都能看清的颜色",
                                         "Custom up/down colors shared by light and dark themes; pick colors visible on both")
    val settingsCustomUp    get() = s("上涨:",               "Up:")
    val settingsCustomDown  get() = s("下跌:",               "Down:")
    val settingsColorPreview get() = s("方案预览:",           "Preview:")
    val settingsDeviationColor get() = s("股票列表偏离值列跟随涨跌幅颜色（默认使用普通文字色）",
                                         "Color stock deviation columns by gain/loss (plain text color by default)")
    val btnResetDefault     get() = s("恢复默认",            "Reset")
    // ── 持仓成本口径 ──
    val settingsCostBasis get() = s("持仓成本口径", "Position Cost Basis")
    val settingsCostBasisAvg get() = s("加权平均成本（卖出不改变成本价）",
                                       "Weighted average (selling keeps cost)")
    val settingsCostBasisDiluted get() = s("摊薄成本（卖出后按净投入重算，可能为负）",
                                           "Diluted (recomputed after selling, may be negative)")
    val settingsCostBasisTip get() = s(
        "摊薄成本 =（累计买入金额 − 累计卖出金额）÷ 当前持仓；卖出盈利超过剩余成本时显示为负数。只影响成本价、盈亏与收益率展示，不修改持仓数据。",
        "Diluted cost = (cumulative buys − cumulative sells) ÷ current position; can be negative after profit-taking. Display only; stored data is unchanged."
    )
    // ── 交易费用（设置页）──
    val settingsTradeFee get() = s("交易费用（按市场）", "Trading Fees (per market)")
    val settingsTradeFeeEnabled get() = s(
        "启用交易费用（佣金、印花税等计入成本与盈亏）",
        "Enable trading fees (commission, stamp duty etc. in cost & P&L)"
    )
    val settingsFeeMarket     get() = s("市场:",       "Market:")
    val settingsFeeMarketCn   get() = s("A股",        "A-shares")
    val settingsFeeMarketHk   get() = s("港股",        "HK")
    val settingsFeeMarketUs   get() = s("美股",        "US")
    val settingsFeeCommission get() = s("佣金率（%）:", "Commission (%):")
    val settingsFeeMinCommission get() = s("最低佣金:", "Min commission:")
    val settingsFeeStamp      get() = s("印花税率（%）:", "Stamp duty (%):")
    val settingsFeeTransfer   get() = s("过户费率（%）:", "Transfer fee (%):")
    val settingsFeeRegulatory get() = s("规费率（%）:",   "Regulatory fee (%):")
    val settingsFeeResetDefaults get() = s("恢复该市场默认", "Reset market defaults")
    val settingsFeeMarketNoteCn get() = s(
        "默认：佣金万2（最低5元，双向）、印花税万5（仅卖出）；<br>过户费万0.1、规费万0.541，均双向。",
        "Defaults: 2bp commission (min ¥5, both ways), 5bp stamp duty (sell only);<br>0.1bp transfer & 0.541bp regulatory, both ways."
    )
    val settingsFeeMarketNoteHk get() = s(
        "默认：佣金万3（最低HK$3，双向）、印花税0.1%（双向）；<br>规费0.0127%（交易费+征费+会财局费+交收费，双向）。",
        "Defaults: 3bp commission (min HK$3, both ways), 0.1% stamp duty (both ways);<br>levies 0.0127% (trading + SFC + AfRC + CCASS, both ways)."
    )
    val settingsFeeMarketNoteUs get() = s(
        "默认：主流券商零佣金；SEC 费0.00206%（仅卖出）；<br>FINRA TAF 按股计（约$0.000195/股）未计入。",
        "Defaults: zero commission; SEC fee 0.00206% (sell only);<br>FINRA TAF per-share (~$0.000195/sh) not included."
    )
    val settingsFeeTip get() = s(
        "费率按百分比填写（如万2.5 填 0.025）；修改费率后全部历史交易自动重算。",
        "Rates are percent values (e.g. 2.5bp = 0.025); changes recalculate all history automatically."
    )
    val feeCommissionShort get() = s("佣金", "Commission")
    val feeStampShort      get() = s("印花税", "Stamp")
    val feeTransferShort   get() = s("过户费", "Transfer")
    val feeRegulatoryShort get() = s("规费", "Regulatory")
    fun tradeFeeEstimate(total: String, parts: String) =
        s("预计交易费用 $total（$parts）", "Est. trading fees $total ($parts)")
    fun tradeFeeSum(total: String) = s("费用合计 $total", "Fees $total")
    val settingsNoColor     get() = s("无颜色",              "No color")
    val settingsRefreshIntervals get() = s("刷新间隔",       "Refresh Intervals")
    // ── 低使用率设置分组（汇率 / 成本口径 / 交易费率，默认折叠）──
    val settingsAdvanced get() = s("汇率 / 成本口径 / 交易费率", "Exchange Rates / Cost Basis / Trading Fees")
    val settingsAdvancedTip get() = s("点击展开或收起", "Click to expand or collapse")
    val settingsStockInterval    get() = s("股票（秒）:",     "Stocks (sec):")
    val settingsFundInterval     get() = s("基金（秒）:",     "Funds (sec):")
    val settingsGlobalInterval   get() = s("全球指数（秒）:", "Global (sec):")
    val settingsCryptoInterval   get() = s("加密行情（秒）:", "Crypto (sec):")
    // ── 汇率折算 ──
    val settingsFx            get() = s("汇率",       "Exchange Rates")
    val settingsFxEnabled     get() = s("持仓汇总折算为人民币（港股/美股按汇率换算）",
                                        "Convert holding totals to CNY (HKD/USD by FX rate)")
    val settingsFxMode        get() = s("汇率来源:",   "Rate source:")
    val settingsFxModeAuto    get() = s("实时",        "Live")
    val settingsFxModeManual  get() = s("手动",        "Manual")
    val settingsFxBasis       get() = s("美元口径:",   "USD reference:")
    val settingsFxBasisOnshore  get() = s("在岸 USDCNY", "Onshore USDCNY")
    val settingsFxBasisOffshore get() = s("离岸 USDCNH", "Offshore USDCNH")
    val settingsFxManualUsd   get() = s("USD/CNY:",   "USD/CNY:")
    val settingsFxManualHkd   get() = s("HKD/CNY:",   "HKD/CNY:")
    val settingsFxManualTip   get() = s("手动汇率在「手动」模式下直接生效，实时模式下作为取数失败时的兜底",
                                        "Manual rates apply in Manual mode, and serve as fallback when live rates are unavailable")
    val btnFxRefresh          get() = s("立即刷新",    "Refresh now")
    val fxStatusDisabled      get() = s("已关闭折算（汇总按 1:1 相加）", "Conversion off (totals summed 1:1)")
    val fxStatusNoManual      get() = s("尚未填写手动汇率", "No manual rates set")
    val fxStatusMissing       get() = s("缺失",        "missing")
    val fxSourceOnshore       get() = s("在岸",        "onshore")
    val fxSourceOffshore      get() = s("离岸",        "offshore")
    val fxSourceFallback      get() = s("备源",        "fallback")
    val fxSourceManual        get() = s("手动",        "manual")
    val fxSourceCache         get() = s("缓存",        "cached")
    val fxSourceHkd           get() = s("港元即期",    "HKD spot")
    val fxConvertedNote       get() = s("（按当前汇率折算）", "(converted at current FX rate)")
    val fxNotConvertedNote    get() = s("（汇率折算已关闭，按 1:1 相加）", "(FX conversion off; summed 1:1)")
    val settingsFeatures    get() = s("功能开关",         "Features")
    val settingsGroupPanels get() = s("行情面板",         "Market Panels")
    val settingsGroupAlerts get() = s("提醒通知",         "Alerts & Notifications")
    val settingsGroupDisplay get() = s("行情显示",        "Display")
    val settingsGroupAi     get() = s("AI 分析",         "AI Analysis")
    val settingsGroupPrivacy get() = s("隐私",           "Privacy")
    val settingsUsageStats  get() = s(
        "<html>匿名使用统计<br><font color='gray' size='2'>仅上报插件版本、IDE 类型、系统类型与已启用的面板名称，不含股票、持仓或 API Key；每 5 分钟一次在线心跳，可随时关闭</font></html>",
        "<html>Anonymous usage stats<br><font color='gray' size='2'>Sends only plugin version, IDE type, OS type and enabled panel names — never stocks, holdings or API keys. One heartbeat every 5 minutes; can be turned off anytime</font></html>"
    )
    val settingsAiBar          get() = s("显示各面板底部 AI 分析栏（关闭后不占用面板空间）",
                                          "Show the AI analysis bar at the bottom of each panel (hidden bar takes no space)")
    val settingsAiDeepAnalysis get() = s("右键菜单显示「AI 深度分析」", "Show \"AI Deep Analysis\" in context menu")
    val settingsFundPanel get() = s("显示基金标签页", "Show Funds tab")
    val settingsFuturePanel get() = s("显示期货标签页", "Show Futures tab")
    val settingsGlobalPanel get() = s("显示全球标签页（大盘概览与全球指数）", "Show Global tab (market breadth & world indices)")
    val settingsGlobalIndexPicker get() = s("显示指数:", "Shown indices:")
    val btnChooseGlobalIndexes    get() = s("选择显示指数…", "Choose indices…")
    val globalIndexPickerTitle    get() = s("选择要显示的全球指数", "Select Global Indices to Display")
    val globalIndexTabMain        get() = s("常用指数", "Common")
    val globalIndexTabMore        get() = s("更多指数（默认关闭）", "More (off by default)")
    val btnSelectAll              get() = s("全选", "All")
    // ── 指数网络状态（选择指数弹窗逐个标注；key 与 MarketDataService.SRC_* 对应）──
    val netStatusProbing          get() = s("检测中…", "Probing…")
    fun netStatusOk(src: String)          = s("可用 · $src", "OK · $src")
    fun netStatusNoData(src: String)      = s("$src 可达 · 暂无数据", "$src reachable · no data")
    fun netStatusOffline(src: String)     = s("不可达 · $src", "Unreachable · $src")
    val btnNetRecheck                     get() = s("重新检测", "Recheck")
    fun netCheckedAt(time: String)        = s("检测于 $time", "Checked at $time")
    fun hiddenOfflineNote(n: Int)         = s("已隐藏 $n 个网络不可达指数", "$n offline index(es) hidden")
    fun netSourceName(key: String) = when (key) {
        "tencent" -> s("腾讯", "Tencent")
        "sina"    -> s("新浪", "Sina")
        "em"      -> s("东财", "EastMoney")
        "yahoo"   -> "Yahoo"
        "cboe"    -> "CBOE"
        "ths"     -> s("同花顺", "THS")
        "twse"    -> s("台交所", "TWSE")
        "emF10"      -> s("东财F10", "EastMoney F10")
        "sinaKline"  -> s("新浪K线", "Sina K-line")
        "bitget"     -> "Bitget"
        "gate"       -> "Gate.io"
        "binance"    -> s("Binance镜像", "Binance mirror")
        else      -> key
    }
    val settingsUsMarketPanel get() = s("显示美股板块标签页（ETF板块涨跌幅，使用频率低可关闭）",
                                       "Show US Sectors tab (ETF sector performance, can be hidden if unused)")
    val settingsApiLogPanel   get() = s("显示日志标签页（接口请求监控，调试用途）",
                                        "Show API log tab (request monitoring, for debugging)")
    val settingsChartMA     get() = s("K线图显示均线（MA5 / MA10 / MA20）", "Show moving averages on chart (MA5 / MA10 / MA20)")
    val settingsChartVolume get() = s("K线图底部显示成交量（红绿柱）", "Show volume bars at chart bottom (red/green)")
    val settingsChartZeroLine get() = s("日内走势图显示零轴线（昨收基准，0%）", "Show zero line on intraday chart (prev-close baseline, 0%)")
    val settingsChartIntradayAvg get() = s("日内/五日走势图显示均价线（累计成交额 / 累计成交量，黄线）", "Show intraday/5-day average price line (cumulative amount / cumulative volume)")
    val settingsChartTradeMarkers get() = s("图表标注买卖点（B 买入 / S 卖出，来源：交易记录；日内仅显示当日交易）", "Mark buy/sell points on chart (B / S, from trade records; intraday shows today's only)")
    val settingsDonate  get() = s("支持作者", "Support the Author")
    val donateButton    get() = s("查看赞赏码（微信 / 支付宝）", "Show donation QR codes (WeChat / Alipay)")
    val donateWechat    get() = s("微信", "WeChat")
    val donateAlipay    get() = s("支付宝", "Alipay")
    val donateHint      get() = s("扫码自愿打赏：你的支持是 ${StealthName.pluginName()} 持续更新的动力 ❤", "Scan to tip if ${StealthName.pluginName()} helps you — your support keeps it improving ❤")
    val donateMissing   get() = s("未找到收款码图片（stocklite/donate/*.png）", "Donation QR images not found (stocklite/donate/*.png)")
    val settingsSealLots    get() = s("涨停/跌停时在涨跌幅旁显示封单手数", "Show sealed order lots at price limits")
    val settingsStealth      get() = s("隐秘模式（标的名转拼音，涨跌色抹平为灰色）", "Stealth mode (names in pinyin, up/down colors flattened)")
    val settingsStealthOff   get() = s("关闭",                            "Off")
    val settingsStealthFull  get() = s("全拼（如 GuiZhouMaoTai）",        "Full pinyin (e.g. GuiZhouMaoTai)")
    val settingsStealthAbbrev get() = s("拼音首字母（如 GZMT，更隐蔽）",  "Pinyin initials (e.g. GZMT, stealthier)")
    val settingsStealthUi    get() = s("界面文字同步转拼音（标签页/表头/按钮等）", "Also pinyin-ize UI text (tabs / headers / buttons)")
    // ── 自定义插件显示名：独立开关，与隐秘模式档位无关 ──
    val settingsStealthRename    get() = s("自定义插件名称（独立生效）", "Custom plugin name (independent)")
    val settingsStealthNameHint  get() = s("留空则不替换，建议简短", "Empty = keep original; keep it short")
    val settingsStealthNameTip   get() = s(
        "勾选后工具窗口、侧边栏与状态栏显示该名称，与隐秘模式档位无关；插件 ID、数据与更新不受影响",
        "When enabled, the tool window, stripe and status bar show this name regardless of stealth mode; plugin ID, data and updates are unaffected")
    val settingsSealShrinkAlert get() = s("封单快速减少时通知提醒（涨停开板 / 跌停翘板信号）", "Notify when sealed orders drop rapidly (board opening / rebound signal)")
    val settingsSealAlertHoldingOnly get() = s("封单提醒仅覆盖持仓股票（关闭时全部自选股均提醒）", "Only alert on held stocks (off: all watchlist stocks)")
    val settingsPriceAlerts get() = s("启用价格到价提醒", "Enable price alerts (IDE notification)")
    val settingsUpdateNotify get() = s("新版本发布时气泡提醒（每个版本仅一次）", "Balloon notification for new releases (once per version)")
    val settingsDataMgmt    get() = s("数据管理",             "Data Management")
    val settingsStockCols   get() = s("股票列设置",           "Stock Columns")
    val settingsFundCols    get() = s("基金列设置",           "Fund Columns")
    val settingsColsHint    get() = s("至少保留一列；隐藏的列可在任意时候重新勾选", "Keep at least one column; hidden columns can be re-enabled anytime")
    val settingsStockName   get() = colName
    val settingsStockShowCode get() = s("名称列同时显示代码（如 贵州茅台 (sh600519)）", "Show code next to name, e.g. Moutai (sh600519)")
    val settingsStockPrice  get() = colPrice
    val settingsStockChange get() = colChangePct
    val settingsFundName    get() = colName
    val settingsFundNav     get() = colNav
    val settingsFundOfficialChg get() = colOfficialChg
    val settingsFundNavDate get() = s("净值日期（日期变今天即说明已更新）", "NAV Date (changes to today when official NAV is published)")
    val settingsOptStockSymbol  get() = s("代码",    "Symbol")
    val settingsOptStockQty     get() = s("持仓数量", "Quantity")
    val settingsOptStockCost    get() = s("成本价",   "Cost Price")
    val settingsOptStockValue   get() = s("市值",     "Market Value")
    val settingsOptStockDayPnl  get() = s("今日盈亏", "Day P&L")
    val settingsOptStockPnl     get() = s("盈亏",     "P&L")
    val settingsOptStockPnlPct  get() = s("盈亏%",    "P&L%")
    val settingsOptFundCode     get() = s("代码",    "Code")
    val settingsOptFundShares   get() = s("持仓份额", "Shares")
    val settingsOptFundCostNav  get() = s("成本净值", "Cost NAV")
    val settingsOptFundDayPnl   get() = s("今日盈亏", "Day P&L")
    val settingsOptFundValue    get() = s("市值",     "Market Value")
    val settingsOptFundPnl      get() = s("盈亏",     "P&L")
    val settingsOptFundPnlPct   get() = s("盈亏%",    "P&L%")
    // AI 分析面板
    val tradeEditHint     get() = s("通过交易记录修改", "Edit via Trade History")
    val dlgCostEditHint   get() = s("可直接修改，保存后自动记录成本调整", "Editable; saving records a cost adjustment")
    val btnFundHoldings   get() = s("持仓明细", "Holdings Detail")
    val lblEarningsLast   get() = s("上次财报", "Last earnings")
    val lblEarningsNext   get() = s("下次财报", "Next earnings")
    val btnClosePosition  get() = s("清仓（卖出全部）",    "Close Position")
    val dlgClosePosition  get() = s("清仓确认",           "Confirm Close Position")
    val btnAddTrade       get() = s("添加交易记录",        "Add Trade")
    val btnTradeHistory   get() = s("交易记录",           "Trade History")
    val dlgAddTradeTitle  get() = s("添加交易记录",        "Add Trade Record")
    val dlgEditTradeTitle get() = s("编辑交易记录",        "Edit Trade Record")
    val dlgTradeCurrencyLbl get() = s("成交币种:",         "Currency:")
    val dlgCostCurrencyLbl  get() = s("成本币种:",         "Cost Currency:")
    val dlgTradeConfirmTitle get() = s("确认保存",         "Confirm Save")
    val dlgTradeHistory   get() = s("交易记录",           "Trade History")
    val tradeTypeBuy      get() = s("买入",              "Buy")
    val tradeTypeSell     get() = s("卖出",              "Sell")
    val tradeTypeAdjust   get() = s("调整",              "Adjust")
    val colTradeDate      get() = s("日期",              "Date")
    val colTradeType      get() = s("类型",              "Type")
    val colTradePrice     get() = s("价格",              "Price")
    val colTradeQty       get() = s("数量",              "Qty")
    val colTradeFee       get() = s("费用",              "Fee")
    val colTradeNote      get() = s("备注",              "Note")
    val dlgTradeDateLbl   get() = s("交易日期:",          "Trade Date:")
    val btnNowTrade       get() = s("现在",              "Now")
    val btnClearTime      get() = s("清除",              "Clear")
    val datePickerTip     get() = s("点击选择日期",       "Click to pick a date")
    val timePickerTip     get() = s(
        "点击选择时间（可选，未选择时只精确到日）",
        "Click to pick a time (optional; without it the trade is date-only)"
    )
    val timePickerHour    get() = s("时",                "Hour")
    val timePickerMinute  get() = s("分",                "Minute")
    val timeCandidates    get() = s("按价匹配",          "Price matches")
    val timeCandidatesLoading get() = s("匹配中…",       "Matching…")
    val timeCandidatesNone get() = s("当日无匹配时刻（非交易日或超出分时范围）", "No match that day (non-trading day or out of minute-data range)")
    val timeCandidatesNeedPrice get() = s("填写成交价后自动匹配", "Enter a price to match times")
    val timeCandidatesUnsupported get() = s("该市场暂不支持按价匹配（目前支持 A 股与加密货币）", "Price matching supports A-shares and crypto only")
    val timeCandidatesFetchFailed get() = s("分时数据获取失败，重新打开可重试", "Failed to fetch minute data; reopen to retry")
    val tradeTimeTip      get() = s(
        "价格与日期确定后会自动按成交价匹配当日分时走势填入时间；手动选择的时间不会被覆盖。",
        "After price and date are set, the time auto-fills from the day's trend at that price; manually picked times are kept."
    )
    val dlgTradeTypeLbl   get() = s("交易类型:",          "Trade Type:")
    val dlgTradePriceLbl  get() = s("成交价格:",          "Price:")
    val dlgTradeQtyLbl    get() = s("成交数量:",          "Quantity:")
    val dlgTradeNoteLbl   get() = s("备注(可选):",        "Note (optional):")
    fun validationTradePricePositive()  = s("成交价格必须大于 0", "Trade price must be > 0")
    fun validationTradeQtyPositive()    = s("成交数量必须大于 0", "Trade quantity must be > 0")
    fun validationFxDisabled() = s(
        "汇率折算已关闭，暂不能按人民币录入；请先在设置中开启汇率折算。",
        "FX conversion is disabled; enable it in Settings before entering CNY amounts."
    )
    fun currencyName(code: String): String = when (code.uppercase()) {
        "CNY" -> s("人民币", "Chinese Yuan")
        "HKD" -> s("港元", "Hong Kong Dollar")
        "USD" -> s("美元", "US Dollar")
        else  -> code
    }
    fun tradeFxConvertInfo(nativeName: String, rate: String) = s(
        "人民币将按当前汇率 1 ${nativeName} = $rate CNY 折算入库；成本与盈亏始终按${nativeName}计算。",
        "CNY entries convert at 1 $nativeName = $rate CNY; cost and P&L stay in native currency."
    )
    fun tradeFxMissing(nativeName: String) = s(
        "无法获取${nativeName}兑人民币汇率，暂不能按人民币录入；请检查设置 → 汇率折算。",
        "FX rate for $nativeName is unavailable, so CNY entry is not possible. Check Settings → FX."
    )
    fun tradePriceConfirmFx(converted: String, market: String, ratio: Double) = s(
        "录入价折合约 $converted，为现价 $market 的 ${formatRatio(ratio)} 倍，接近币种汇率量级。\n" +
        "请确认成交币种与成交价格是否匹配，仍要保存吗？",
        "Entered price converts to about $converted, ${formatRatio(ratio)}× the current price $market — close to an FX-rate magnitude.\n" +
        "Please check the currency and price. Save anyway?"
    )
    fun tradePriceConfirmExtreme(converted: String, market: String) = s(
        "录入价折合约 $converted，与现价 $market 差异过大。\n请确认价格是否填写正确，仍要保存吗？",
        "Entered price converts to about $converted, far from the current price $market.\nPlease check the price. Save anyway?"
    )
    fun tradeConvertedTip(entered: String, rate: String, native: String) = s(
        "录入价 $entered，按 $rate 折合 $native",
        "Entered $entered, converted to $native at $rate"
    )
    fun tradeLegacyCnyHint(times: String) = s(
        "成本价约为现价的 $times 倍，历史记录可能按人民币录入；如为误录，可右键「编辑」对应记录修正。",
        "Cost ≈ $times× the current price; records may have been entered in CNY. Right-click a record to edit it."
    )
    private fun formatRatio(r: Double): String =
        String.format(java.util.Locale.ROOT, if (r >= 1.0) "%.1f" else "%.2f", r)
    val btnAddTrade2      get() = s("+ 添加记录",         "+ Add Record")
    val btnAiDeepAnalysis get() = s("AI 深度分析",        "AI Deep Analysis")
    // ── 股票详情弹窗 ──
    val btnStockDetail     get() = s("股票详情", "Stock Details")
    fun dlgStockDetailTitle(name: String, symbol: String) =
        s("股票详情 — $name ($symbol)", "Stock Details — $name ($symbol)")
    fun dlgFundDetailTitle(name: String, symbol: String) =
        s("基金详情 — $name ($symbol)", "Fund Details — $name ($symbol)")
    val detailOrderBook    get() = s("盘口信息", "Quote Details")
    val detailBoards       get() = s("相关板块", "Related Boards")
    val detailTabQuote     get() = s("行情详情", "Quote")
    val detailTabFlow      get() = s("资金博弈", "Fund Flow")
    val flowTitleTip       get() = s("主力=超大单+大单，散户=中单+小单；流入/流出为主动成交额", "Main = XL + large orders; retail = medium + small orders")
    val flowMainIn         get() = s("主力流入", "Main in")
    val flowMainOut        get() = s("主力流出", "Main out")
    val flowRetailIn       get() = s("散户流入", "Retail in")
    val flowRetailOut      get() = s("散户流出", "Retail out")
    val flowMainShare      get() = s("主力成交占比", "Main share")
    val flowPct            get() = s("占比", "Share")
    fun flowNet(mainIn: Boolean, retailOut: Boolean): String =
        s("主力资金净${if (mainIn) "流入" else "流出"}，散户${if (retailOut) "流出" else "流入"}资金更多",
          "Main funds net ${if (mainIn) "inflow" else "outflow"}, retail ${if (retailOut) "outflow" else "inflow"} dominates")
    val flowEmpty          get() = s("暂无资金流向数据", "No fund-flow data")
    val flowLoading        get() = s("正在获取资金流向…", "Loading fund flow…")
    val flowChartMainNet   get() = s("主力净流入", "Main net inflow")
    val flowChartPrice     get() = s("股价涨跌幅", "Price change")
    val detailHigh         get() = s("最高", "High")
    val detailLow          get() = s("最低", "Low")
    val detailOpen         get() = s("今开", "Open")
    val detailPrevClose    get() = s("昨收", "Prev Close")
    val detailHighShort    get() = s("高", "H")
    val detailLowShort     get() = s("低", "L")
    val detailOpenShort    get() = s("开", "O")
    val detailTurnShort    get() = s("换", "T")
    val detailVolume       get() = s("成交量", "Volume")
    val detailAmount       get() = s("成交额", "Turnover Value")
    val detailTurnoverRate get() = s("换手率", "Turnover Rate")
    val detailAmplitude    get() = s("振幅", "Amplitude")
    val detailNavUnit      get() = s("单位净值", "Unit NAV")
    val detailNavCum       get() = s("累计净值", "Cum. NAV")
    val detailFundShares   get() = s("基金份额", "Fund Shares")
    val detailIopv         get() = s("实时参考净值(IOPV)", "Indicative NAV (IOPV)")
    val detailPremium      get() = s("折溢价率", "Premium / Discount")
    val detailNavDate      get() = s("净值日期", "NAV date")
    val detailPeStatic     get() = s("市盈(静)", "P/E (Static)")
    val detailEps          get() = s("每股收益", "EPS (TTM)")
    val detailPeTtm        get() = s("市盈(TTM)", "P/E (TTM)")
    val detailBps          get() = s("每股净资产", "Book / Share")
    val detailFloatShares  get() = s("流通股本", "Float Shares")
    val detailTotalCap     get() = s("总市值", "Total Cap")
    val detailFloatCap     get() = s("流通市值", "Float Cap")
    val detailPb           get() = s("市净率", "P/B")
    val detailVolShort     get() = s("量", "Vol")
    val detailAmtShort     get() = s("额", "Amt")
    val detailAfterHours   get() = s("盘后闭市", "After-hours (closed)")
    val detailAfterHoursOn get() = s("盘后交易", "After-hours")
    val detailPriceShort   get() = s("价", "Price")
    val detailLoading      get() = s("正在获取最新行情…", "Loading latest quote…")
    val detailLoadFailed   get() = s("行情获取失败，请稍后重试", "Failed to load quote, please retry")
    fun detailSource(source: String) =
        s("数据来源：$source，行情可能延迟", "Source: $source, quotes may be delayed")
    val detailUpdated      get() = s("更新:", "Updated:")
    // ── 行内分时盘口 ──
    val btnIntradayBook       get() = s("分时盘口", "Intraday & Book")
    val tipIntradayBook       get() = s("在股票行内展开分时图与买卖五档", "Expand intraday chart and five-level book in the row")
    val lblIntradayLoading    get() = s("加载分时数据…", "Loading intraday…")
    val lblIntradayFailed     get() = s("分时数据加载失败，自动重试中…", "Failed to load intraday data; retrying…")
    val lblIntradayNewDay     get() = s("新交易日，正在加载分时…", "New session, loading intraday…")
    val lblBookEmpty          get() = s("暂无盘口", "No order book")
    val lblBookColLevel       get() = s("档位", "Level")
    val lblBookColPrice       get() = s("价格", "Price")
    val lblBookColVol         get() = s("量(手)", "Vol")
    val lblBookPaused         get() = s("暂停刷新", "Paused")
    fun lblBookFreq(sec: Int) = s("${sec}s", "${sec}s")
    val settingsBookInterval  get() = s("盘口（秒）:", "Book (sec):")
    val settingsBookIntervalTip get() =
        s("行内分时盘口的刷新间隔（交易时段内生效）", "Refresh interval for inline intraday & book during trading hours")
    val btnRetry           get() = s("重试", "Retry")
    val aiPanelTitle      get() = s("AI 分析",           "AI Analysis")
    val aiAnalyzing       get() = s("正在分析，请稍候…",  "Analyzing, please wait…")
    val aiNoApiKey        get() = s("请在 Settings → Tools → StockLite → AI 分析 中填写 DeepSeek API Key。",
                                    "Please set your DeepSeek API Key in Settings → Tools → StockLite → AI Analysis.")
    val aiNoData          get() = s("暂无行情数据，请等待刷新后重试。", "No market data yet. Please wait for the next refresh.")
    val aiRefresh         get() = s("立即刷新分析",       "Refresh analysis now")
    // ── AI 对话界面（流式 / 推理过程）──
    val aiYou             get() = s("你",                 "You")
    val aiAssistant       get() = s("StockLite AI",       "StockLite AI")
    val aiDeepThink       get() = s("深度思考",           "Deep thinking")
    val aiDeepThinkTip    get() = s("开启后展示 AI 的推理过程（更慢，消耗更多 Token）；也可在设置中调整",
                                    "Show the AI reasoning trace (slower, more tokens); also configurable in Settings")
    val aiThinking        get() = s("思考过程",           "Reasoning")
    val aiThinkingLive    get() = s("正在思考…",          "Thinking…")
    fun aiThoughtFor(sec: Long) = s("已思考 ${sec} 秒",   "Thought for ${sec}s")
    val aiStop            get() = s("停止",               "Stop")
    val aiStopping        get() = s("停止中…",            "Stopping…")
    val aiStopped         get() = s("已停止生成。",       "Generation stopped.")
    val aiStoppedBrief    get() = s("已中断",             "interrupted")
    val aiCopy            get() = s("复制",               "Copy")
    val aiRetry           get() = s("重新生成",           "Regenerate")
    val aiExpand          get() = s("展开",               "Expand")
    val aiCollapse        get() = s("收起",               "Collapse")
    fun aiSnapshotSent(chars: Int) = s("行情快照（$chars 字）", "Market snapshot ($chars chars)")
    fun aiElapsed(sec: String) = s("耗时 ${sec}s",        "took ${sec}s")
    // Settings → AI
    val settingsAiSection get() = s("AI 市场分析",        "AI Market Analysis")
    val settingsAiApiKey  get() = s("DeepSeek API Key:", "DeepSeek API Key:")
    val settingsAiModel   get() = s("模型:", "Model:")
    val settingsAiHint    get() = s("填写后启用 AI 能力；底部栏与右键入口由上方「AI 分析」开关控制，点击 ↻ 手动触发分析",
                                    "Fill in to enable AI features. The bottom bar and context menu entry are controlled by the AI Analysis switches above; click ↻ to analyze.")
    val settingsAiKeyApplyTip get() = s("点击打开 DeepSeek 开放平台申请 API Key",
                                        "Open DeepSeek platform to create an API Key")
    val aiModelSupportsImage  get() = s("支持图片", "Image input")
    val aiModelFetching       get() = s("正在获取模型列表…", "Loading models…")
    fun aiModelFetched(count: Int) = s("已获取 $count 个模型", "$count models available")
    val aiModelFetchFailed    get() = s("获取模型列表失败，请检查 API Key 或网络", "Failed to load models; check API Key or network")
    val aiModelFetchEmpty     get() = s("该 Key 下没有可用模型", "No models available for this key")
    val aiModelNeedKey        get() = s("请先填写 DeepSeek API Key", "Enter DeepSeek API Key first")
    val aiModelIdTip          get() = s("模型 ID：", "Model ID: ")
    fun aiModelContextTip(n: String) = s("上下文窗口：$n tokens", "Context window: $n tokens")
    fun aiModelMaxOutputTip(n: String) = s("最大输出：$n tokens", "Max output: $n tokens")
    val aiModelInputTip       get() = s("输入模态：", "Input modalities: ")
    val aiModelInputText      get() = s("文本", "Text")
    val aiModelInputImage     get() = s("图片", "Image")
    // 验证
    fun validationCostPositive() = s("成本价必须大于 0", "Cost price must be > 0")
    fun validationQtyNotNegative() = s("持仓数量不能为负数", "Quantity cannot be negative")
    fun validationSelectGroup() = s("请至少选择一个分组", "Select at least one group")
    fun validationAlertTargetPositive() = s("目标价格必须大于 0", "Target price must be > 0")

    // ── 新股标签页 ──
    val tabIpo get() = s("新股", "New IPOs")
    val settingsSectorPanel get() = s("显示板块标签页（A股行业/概念/地域板块涨跌幅全览，默认关闭）",
                                      "Show Sectors tab (A-share industry/concept/region board overview, off by default)")
    val settingsShortTermPanel get() = s("显示短线题材标签页（热榜 + AI 聚合当前炒作题材与名称派系，默认关闭）",
                                         "Show Hot Themes tab (hot-list + AI aggregation of current speculative themes, off by default)")
    val settingsShortTermAi get() = s("短线题材启用 AI 精选（需配置 DeepSeek Key；关闭后仅用热榜聚合）",
                                      "Enable AI curation for Hot Themes (needs a DeepSeek key; off = hot-list aggregation only)")
    val settingsIpoPanel get() = s("显示新股标签页（新股申购日历与新股/次新股表现，默认关闭）",
                                   "Show New IPOs tab (subscription calendar & recent listings, off by default)")
    val colApplyDate   get() = s("申购日",    "Apply")
    val colApplyCode   get() = s("申购代码",  "Apply Code")
    val colIssuePrice  get() = s("发行价",    "Issue")
    val colIssuePe     get() = s("发行市盈率", "Issue PE")
    val colRaiseFunds  get() = s("募资(亿)",  "Funds(100M)")
    val colMaxApply    get() = s("顶格上限",  "Max Apply")
    val colListingDate get() = s("上市日",    "Listing")
    val colVsIssue     get() = s("较发行价",  "vs Issue")
    val colFirstDay    get() = s("首日涨幅",  "1st-Day")
    val ipoFilterToday   get() = s("今日申购", "Today")
    val ipoFilterWeek    get() = s("本周申购", "This Week")
    val ipoFilterPending get() = s("待上市",   "Pending List")
    val ipoStatusToday     get() = s("今日申购", "Today")
    fun ipoStatusInDays(n: Int) = s("${n}天后申购", "in $n d")
    val ipoStatusWaitListing get() = s("待上市", "To List")
    val lblRecentNew get() = s("新股/次新股表现（近90天）", "Recent Listings (last 90 days)")
    val lblIpoCalendar get() = s("新股申购日历", "IPO Calendar")
    val ipoLoadFailed  get() = s("新股数据获取失败", "Failed to load IPO data")
    val lblNoIpo       get() = s("暂无新股安排", "No upcoming IPOs")
    val btnMarkApplied   get() = s("标记已申购",     "Mark Applied")
    val btnUnmarkApplied get() = s("取消已申购标记",  "Unmark Applied")
    val ipoDefaultGroup  get() = s("自选新股", "IPO Watch")
    val ipoTooltipIndustryPe get() = s("行业市盈率: ", "Industry PE: ")
    val ipoPeAbove get() = s("（高于行业）", " (above industry)")
    val ipoPeBelow get() = s("（低于行业）", " (below industry)")
    fun ipoAlertMsg(name: String, applyCode: String, price: Double?) = s(
        "$name（申购代码 $applyCode）今日申购" +
            (if (price != null && price > 0) "，发行价 ${"%.2f".format(price)} 元" else ""),
        "$name (apply $applyCode) opens for subscription today" +
            (if (price != null && price > 0) ", issue price ${"%.2f".format(price)}" else "")
    )
    val ipoAlertTitle get() = s("今日新股申购", "IPO Subscription Today")

    // ── 加密标签页 ──
    val tabCrypto get() = s("加密", "Crypto")
    val settingsCryptoPanel get() = s("显示加密标签页（Bitget/Gate.io 等公开行情，需当前网络可直连加密交易所接口，默认关闭）",
                                      "Show Crypto tab (public quotes from Bitget/Gate.io; requires network access to exchange APIs; off by default)")
    val colHigh24h get() = s("24h最高", "24h High")
    val colLow24h  get() = s("24h最低", "24h Low")
    val btnAddCrypto   get() = s("添加币种", "Add Crypto")
    val groupAllCryptos get() = s("全部加密", "All Crypto")
    val dlgAddCrypto    get() = s("添加币种（USDT 等计价）", "Add Crypto Pair")
    val dlgNoCryptoFound get() = s("未找到相关币种；若为首次搜索，也可能是当前网络无法连接加密行情接口",
                                   "No crypto pairs found; on first search this may also mean the network cannot reach the crypto quote APIs")
    val cryptoUnitNote  get() = s("价格单位 USDT · 24小时交易", "Prices in USDT · 24/7 market")
    val cryptoDefaultGroup get() = s("主流币", "Majors")
    val cryptoSearchHint  get() = s("币种代码，如 BTC / ETH / PEPE", "Coin code, e.g. BTC / ETH / PEPE")
    val cryptoSearchScope get() = s(
        "可搜索 Gate.io 全部在售交易对（2000+，含 USDT / USDC / BTC 等计价），按币种代码前缀匹配；网络不可达时仅可搜索内置常见币种",
        "Searches all Gate.io listed trading pairs (2000+, USDT / USDC / BTC quoted), by coin-code prefix; when offline only built-in common coins can be searched"
    )
    // 网络连通状态（加密行情三源均依赖网络可直连，用户环境差异大，必须显式展示）
    val cryptoNetUnknown  get() = s("● 加密行情检测中…", "● Checking crypto feed…")
    fun cryptoNetOk(source: String)       = s("● 加密行情已连接 · $source", "● Crypto feed OK · $source")
    fun cryptoNetDegraded(source: String) = s("● 主源不可达，已切换至 $source", "● Primary feed down, switched to $source")
    fun cryptoNetPartial(n: Int)          = s("（${n} 个币种拉取失败）", " ($n symbol(s) failed)")
    val cryptoNetOffline get() = s("● 加密行情无法连接", "● Crypto feed unreachable")
    val cryptoNetOfflineDetail get() = s(
        "加密行情接口全部无法连接：当前网络可能无法直连 Bitget / Gate.io / Binance 镜像。请在 Settings → Appearance & Behavior → System Settings → HTTP Proxy 配置代理或更换网络后重试；其它标签页不受影响。",
        "All crypto quote APIs are unreachable from this network (Bitget / Gate.io / Binance mirror). Configure a proxy in Settings → Appearance & Behavior → System Settings → HTTP Proxy or switch networks; other tabs are unaffected."
    )
    val cryptoNetTooltip get() = s(
        "行情源链路：Bitget（主）→ Gate.io（备）→ data-api.binance.vision（兜底）。\n均为免费公开接口、无需注册；若全部不可达，通常是当前网络无法直连加密交易所，可配置 IDE HTTP 代理。",
        "Feed chain: Bitget (primary) → Gate.io (backup) → data-api.binance.vision (fallback).\nAll free public APIs, no sign-up. If all are unreachable, this network likely blocks exchange APIs; an IDE HTTP proxy may help."
    )

    // ── 数据源连通性检测弹窗（工具窗口标题栏"数据源状态"图标） ──
    val healthActionText   get() = s("数据源状态", "Data Source Status")
    val healthActionDesc   get() = s("检测各标签页数据源是否可用", "Check data source connectivity per tab")
    val healthDlgTitle     get() = s("数据源连通性检测", "Data Source Connectivity")
    val healthBtnTest      get() = s("立即测试", "Test now")
    val healthTesting      get() = s("正在测试全部数据源…", "Testing all sources…")
    fun healthCheckedAt(t: String) = s("检测于 $t", "Checked at $t")
    fun healthSummary(ok: Int, total: Int) = s("可用 $ok/$total", "$ok/$total available")
    fun healthLatency(ms: Long) = if (ms > 0) "${ms}ms" else "—"
    val healthColMark    get() = s("状态", "Status")
    val healthColActive  get() = s("生效", "Active")
    val healthColSource  get() = s("数据源", "Source")
    val healthColScope   get() = s("服务范围", "Scope")
    val healthColRole    get() = s("角色", "Role")
    val healthColLatency get() = s("耗时", "Latency")
    val healthColNote    get() = s("说明", "Note")
    val healthOk         get() = s("● 可用", "● OK")
    val healthNoData     get() = s("● 可达无数据", "● No data")
    val healthNoDataNote get() = s("接口响应成功但内容为空（接口变更或被拦截）",
                                   "Responded but empty (API changed or blocked)")
    val healthDown       get() = s("● 不可达", "● Down")
    val healthProbing    get() = s("… 检测中", "… Probing")
    val healthActiveNow   get() = s("● 生效中", "● In use")
    val healthActiveGuess get() = s("○ 预计生效", "○ Likely")
    val healthRolePrimary  get() = s("主源", "Primary")
    val healthRoleBackup   get() = s("备源", "Backup")
    val healthRoleFallback get() = s("兜底", "Fallback")
    val healthRoleOnly     get() = s("唯一源", "Only")
    val healthHint get() = s(
        "生效 = 当前取数实际用到的源；预计生效 = 暂无行情流量，按主备顺序推断",
        "In use = source actually used now; Likely = inferred by priority (no recent traffic)"
    )
    fun healthScopeName(scope: String) = when (scope) {
        "stock.cn"      -> s("A股实时", "A-shares")
        "stock.hk"      -> s("港股实时", "HK stocks")
        "stock.us"      -> s("美股实时", "US stocks")
        "stock.ths"     -> s("同花顺指数", "THS indices")
        "fund.nav"      -> s("基金净值", "Fund NAV")
        "fund.official" -> s("官方净值增强", "Official NAV")
        "future.rt"     -> s("期货实时", "Futures")
        "future.kline"  -> s("期货K线", "Futures K-line")
        "crypto.spot"   -> s("加密现货", "Crypto spot")
        "global.index"  -> s("全球指数", "Global indices")
        "sector.list"   -> s("板块行情", "Sector list")
        else            -> scope
    }
    /**
     * 失败原因文案。
     * @param kind [com.stocklite.plugin.util.HttpUtil.ProbeErrorKind] 的枚举名
     * @param code HTTP 状态码，-1 表示没拿到响应
     */
    fun healthReason(kind: String, code: Int, detail: String?): String = when {
        kind == "DNS"     -> s("域名解析失败", "DNS lookup failed")
        kind == "TIMEOUT" -> s("连接超时", "Connection timed out")
        kind == "SSL"     -> s("SSL 握手失败", "SSL handshake failed")
        kind == "REFUSED" -> s("连接被拒绝", "Connection refused")
        kind == "IO"      -> detail?.let { s("网络中断：$it", "Network error: $it") } ?: s("网络中断", "Network error")
        kind == "OTHER"   -> detail?.let { s("请求异常：$it", "Request failed: $it") } ?: s("请求异常", "Request failed")
        code == 403       -> s("HTTP 403（被拦截）", "HTTP 403 (blocked)")
        code == 429       -> s("HTTP 429（限流）", "HTTP 429 (rate limited)")
        code > 0          -> "HTTP $code"
        else              -> s("无响应", "No response")
    }

    // ── 批量导入股票 ──
    // 三市成交额悬浮对比
    val ttTodayCum         get() = s("今日累计", "Today")
    val ttMktSh            get() = s("沪市", "SH")
    val ttMktSz            get() = s("深市", "SZ")
    val ttMktBj            get() = s("北交所", "BSE")
    val ttPrevSameTime     get() = s("上一交易日{0}同期", "Prev trading day {0} same time")
    val ttVolUp            get() = s("放量", "Heavier volume")
    val ttVolDown          get() = s("缩量", "Lighter volume")

    // 涨跌停家数悬浮口径说明
    fun ttLimitDataDate(date: String) = s("数据日期：$date", "Data date: $date")
    val ttLimitSource      get() = s("数据来源：东方财富 涨停池 / 跌停池", "Source: EastMoney limit-up / limit-down pools")
    val ttLimitScope       get() = s("统计口径：沪深京 A 股（含主板、创业板、科创板、北交所），不含 ST / *ST 股",
                                      "Scope: Shanghai/Shenzhen/Beijing A-shares (main board, ChiNext, STAR, BSE), excluding ST / *ST stocks")
    val ttLimitSealedOnly  get() = s("仅统计封死涨跌停：炸板不计入涨停；收盘在跌停价但未封死的不计入跌停",
                                      "Sealed limits only: broken boards are not counted as limit-up; stocks closing at limit-down without a sealed sell queue are not counted")
    val ttLimitDiffHint    get() = s("同花顺等软件通常含 ST 股，家数可能更多",
                                      "Other apps (e.g. THS) usually include ST stocks, so counts may be higher")

    // ── 涨跌分布（点击「涨跌家数 / 涨停跌停」展开） ──
    val lblDistTitle       get() = s("涨跌分布", "Distribution")
    fun distDateLine(date: String) = s("数据日期 $date", "Data date $date")
    val distLoading        get() = s("分布数据加载中…", "Loading distribution…")
    val distFailed         get() = s("分布数据获取失败，稍后自动重试", "Distribution unavailable, retrying")
    val distEmpty          get() = s("暂无个股", "No stocks")
    val distChipTip        get() = s("点击查看涨跌分布", "Click to view the up/down distribution")
    val distScopeTip       get() = s("分段家数：东方财富涨跌分布（沪深A股，不含北交所）；涨停/跌停家数取涨停池/跌停池封板口径",
                                      "Segment counts: EastMoney distribution (Shanghai/Shenzhen A-shares, excluding BSE); limit counts from the limit-up / limit-down pools")
    /** 卡片 11 段标签：从上到下依次为涨停 → 跌停 */
    val distBandLabels: List<String>
        get() = listOf(
            s("涨停", "Limit up"), ">7%", s("7~5%", "7-5%"), s("5~2%", "5-2%"), s("2~0%", "2-0%"),
            s("平", "Flat"),
            s("0~2%", "0-2%"), s("2~5%", "2-5%"), s("5~7%", "5-7%"), ">7%", s("跌停", "Limit down")
        )
    fun distUpTotal(n: Int)   = s("涨 $n 家", "$n up")
    fun distDownTotal(n: Int) = s("跌 $n 家", "$n down")
    fun distListBtnUp(n: Int)   = s("涨停 $n 家", "Limit up $n")
    fun distListBtnDown(n: Int) = s("跌停 $n 家", "Limit down $n")
    fun distStreakUp(n: Int)   = s("${n}板", "${n} boards")
    fun distStreakDown(n: Int) = s("${n}天", "${n} days")
    val colDistStreakUp    get() = s("连板", "Streak")
    val colDistStreakDown  get() = s("连跌天数", "Down days")
    val colSealFund        get() = s("封单资金", "Seal")
    val colSector          get() = s("行业", "Industry")
    fun distFirstSeal(t: String)  = s("首次封板 $t", "First sealed $t")
    fun distLastSeal(t: String)   = s("最后封板 $t", "Last sealed $t")
    fun distBreakCount(n: Int)    = s("炸板 $n 次", "$n times broken")
    fun distOpenCount(n: Int)     = s("开板 $n 次", "$n times opened")
    fun distStockLimitUp(n: Int)  = s("$n 连板", "$n boards")
    fun distStockLimitDown(n: Int) = s("连续 $n 天跌停", "$n days limit-down")

    val btnBatchImport     get() = s("批量导入", "Batch Import")
    val dlgBatchImport     get() = s("批量导入股票", "Batch Import Stocks")
    val biPasteHint        get() = s("粘贴股票文本（代码 / 名称 / 名称+代码，支持简称与拼音首字母，覆盖 A 股、港股、美股；支持换行、逗号、顿号、分号、空格分隔；全大写视为美股代码）：",
                                     "Paste stock text (code / name / name+code, supports abbreviations and pinyin initials for CN/HK/US stocks; separated by newlines, commas, semicolons or spaces; ALL-CAPS tokens are treated as US tickers):")
    val biParse            get() = s("解析并校验", "Parse & Validate")
    val biShotPick         get() = s("选择截图", "Choose Image")
    val biShotPaste        get() = s("粘贴截图", "Paste Image")
    val biShotPickTip      get() = s("从本地选择券商持仓截图（请确保截图包含股票名称、代码、持仓数量、现价与成本价；支持 PNG / JPG / GIF / WebP / BMP）",
                                     "Choose a broker holdings screenshot (make sure it shows stock name, code, quantity, current price and cost price; PNG / JPG / GIF / WebP / BMP)")
    val biShotPasteTip     get() = s("识别剪贴板中的券商持仓截图（请确保截图包含股票名称、代码、持仓数量、现价与成本价；也可在粘贴框内按 Ctrl+V）",
                                     "Recognize a broker holdings screenshot from the clipboard (make sure it shows stock name, code, quantity, current price and cost price; or press Ctrl+V in the paste box)")
    val biShotNoApiKeyTip  get() = s("未配置 DeepSeek API Key，截图识别不可用。请在 Settings → Tools → StockLite → AI 分析 中填写 DeepSeek API Key。",
                                     "DeepSeek API Key is not configured, so screenshot import is unavailable. Set it in Settings → Tools → StockLite → AI Analysis.")
    val biShotClipboardEmpty get() = s("剪贴板中没有图片，请先截图或点击「选择截图」。",
                                       "No image in the clipboard. Take a screenshot first or click \"Choose Image\".")
    val biShotBadImage     get() = s("图片无法读取或格式不受支持（支持 PNG / JPG / GIF / WebP / BMP）。",
                                     "Unable to read the image or unsupported format (PNG / JPG / GIF / WebP / BMP).")
    val biShotRecognizing  get() = s("正在识别截图中的持仓…", "Recognizing holdings from screenshot…")
    fun biShotRecognized(n: Int) = s("识别到 $n 只", "Recognized $n stock(s)")
    val biShotEmpty        get() = s("未在截图中识别到股票持仓，请确认截图内容。",
                                     "No stock holdings recognized in the screenshot.")
    val biOverwriteSummary get() = s("将覆盖", "to overwrite")
    fun biOverwriteConfirm(count: Int, names: String) = s(
        "以下 $count 只股票已存在，导入将覆盖其持仓成本和数量：\n$names\n是否覆盖？",
        "$count stock(s) already exist. Importing will overwrite their cost and quantity:\n$names\nOverwrite?"
    )
    val biBtnOverwrite     get() = s("覆盖", "Overwrite")
    val biBtnSkipExists    get() = s("跳过", "Skip")
    val biBtnCancel        get() = s("取消", "Cancel")
    fun biAddedOverwritten(added: Int, overwritten: Int) = s("成功添加 $added 只，覆盖 $overwritten 只", "Imported $added, overwritten $overwritten")
    val biSelectAllValid   get() = s("全选有效", "Select Valid")
    val biClearAll         get() = s("全不选", "Clear")
    val biAssignChecked    get() = s("将勾选行分配到:", "Assign checked rows to:")
    val biResolving        get() = s("校验中", "Validating")
    val biParsedNoResult   get() = s("未能从文本中解析出股票，请检查内容格式。", "No stocks parsed from the text. Please check the format.")
    val biTooMany          get() = s("解析条目超过上限，仅校验前 {0} 条。", "Too many entries; only the first {0} were validated.")
    val biResolveFailed    get() = s("校验失败，请检查网络后重试。", "Validation failed. Please check your network and try again.")
    val biCheckedSummary   get() = s("可添加", "importable")
    val biSelectedSummary  get() = s("已勾选", "selected")
    val biNothingChecked   get() = s("请至少勾选一只可导入的股票", "Please check at least one importable stock")
    val biBadNumber        get() = s("「{0}」的成本价或数量格式不正确", "Invalid cost/quantity for {0}")
    val biAdded            get() = s("成功添加 {0} 只", "Imported {0} stock(s)")
    val biColCheck         get() = s("选择", "Add")
    val biColGroup         get() = s("分组", "Group")
    val biColStatus        get() = s("状态", "Status")
    val biStOk             get() = s("可添加", "OK")
    val biStNotFound       get() = s("未找到", "Not found")
    val biStExists         get() = s("已存在", "Added")
    val biStExistsOverwrite get() = s("已存在（导入时覆盖）", "Exists (overwrite on import)")
    val biStOverwritten    get() = s("已覆盖", "Overwritten")
    val biStAmbiguous      get() = s("重名，已取第一个", "Duplicate name, first used")
    val biStNameCorrected  get() = s("名称已按行情修正", "Name corrected")
    val biTipAmbiguous     get() = s("其他同名代码: ", "Other symbols with same name: ")
    val biTipRaw           get() = s("原文: ", "Source text: ")

    // ── 版本更新提醒 ──
    val updateAvailableTitle get() = s("发现新版本", "New version available")
    fun updateAvailableMsg(latest: String, current: String) = s(
        "${StealthName.pluginName()} v$latest 已发布（当前 v$current）。点击「前往更新」查看更新内容并下载，或在 IDE 插件市场更新后重启。",
        "${StealthName.pluginName()} v$latest is available (current v$current). Click \"Update Now\" to see what's new, or update from the IDE Plugins marketplace and restart.")
    val btnGoUpdate get() = s("前往更新", "Update Now")

    // ── 反馈回复提醒 ──
    val feedbackReplyTitle get() = s("反馈有新回复", "New reply to your feedback")
    fun feedbackReplyMsgOne(reply: String) =
        s("作者回复了你的反馈：「$reply」。点击「查看」在设置页「我的反馈」中查看。",
          "The author replied to your feedback: \"$reply\". Click \"View\" to open it in Settings > My Feedback.")
    fun feedbackReplyMsgMany(count: Int) =
        s("你有 $count 条反馈收到了作者回复。点击「查看」在设置页「我的反馈」中查看。",
          "You have $count feedback items with new replies. Click \"View\" to open them in Settings > My Feedback.")
    val btnViewFeedback get() = s("查看", "View")

    // ── 新手指引 ──
    val onbHintTitle    get() = s("${StealthName.pluginName()} 已就绪", "${StealthName.pluginName()} is ready")
    val onbHintMsg      get() = s("点击标题栏的 ? 按钮查看新手指引，每个标签页都有专属指引。",
                                  "Click the ? button in the title bar for the guide; every tab has its own tips.")
    val onbTitle        get() = s("${StealthName.pluginName()} 新手指引", "${StealthName.pluginName()} Beginner Guide")
    val onbIntro        get() = s("按标签页查看专属指引。看不到某个标签页时，可在设置里开启对应功能。",
                                  "Browse the guide by tab. If a tab is missing, enable it in Settings.")
    val onbBtnStockTab  get() = s("去股票页看看", "Go to Stocks")
    val onbBtnGlobalTab get() = s("去全球页看看", "Go to Global")
    val onbBtnFundTab   get() = s("去基金页看看", "Go to Funds")
    val onbBtnFutureTab get() = s("去期货页看看", "Go to Futures")
    val onbBtnIpoTab    get() = s("去新股页看看", "Go to IPO")
    val onbBtnSectorTab get() = s("去板块页看看", "Go to Sectors")
    val onbBtnSettings  get() = s("打开设置",     "Open Settings")
    val onbTabGeneral   get() = s("通用", "General")
    val onbTabStock     get() = s("股票", "Stocks")
    val onbTabGlobal    get() = s("全球", "Global")
    val onbTabFund      get() = s("基金", "Funds")
    val onbTabFuture    get() = s("期货", "Futures")
    val onbTabIpo       get() = s("新股", "IPO")
    val onbTabSector    get() = s("板块", "Sectors")

    // 通用
    val onbN1 get() = s("设置入口与标签页开关", "Settings & Tab Toggles")
    val onbN1Tip get() = s("标题栏齿轮打开设置；板块/新股/美股/日志等默认关闭的标签页可在这里开启。",
                           "Open Settings from the gear in the title bar; enable default-off tabs such as Sectors, IPO, US Sectors and Logs here.")
    val onbN2 get() = s("隐秘模式与插件名", "Stealth Mode & Plugin Name")
    val onbN2Tip get() = s("标题栏眼睛按钮循环切换隐秘模式；设置里可自定义插件名，防止旁人窥屏。",
                           "The eye button in the title bar cycles stealth mode; customize the plugin name in Settings to avoid shoulder surfing.")
    val onbN3 get() = s("AI 能力配置", "AI Setup")
    val onbN3Tip get() = s("设置里填入 DeepSeek Key 后，可使用底部 AI 分析栏和右键「AI 深度分析」。",
                           "Add a DeepSeek key in Settings to use the bottom AI bar and right-click AI deep analysis.")
    val onbN4 get() = s("提醒类型总览", "Alerts Overview")
    val onbN4Tip get() = s("到价、基金净值、新股申购、封单锐减、新版本和反馈回复都会气泡提醒，类型可在设置里开关。",
                           "Price, fund NAV, IPO, seal-order shrink, new-version and feedback-reply alerts all pop balloons; toggle them in Settings.")
    val onbN5 get() = s("数据备份与意见反馈", "Backup & Feedback")
    val onbN5Tip get() = s("设置页底部可一键导入/导出全部数据（换机备份），也能提交意见反馈。",
                           "Import/export all data for backup at the bottom of Settings, and send feedback there too.")

    // 股票
    val onbS1 get() = s("点涨跌幅开 K 线/分时", "Open Chart from Change%")
    val onbS1Tip get() = s("单击任意一行的「涨跌幅」单元格（不是双击行，也别点列头），图表在表格下方展开；再点同一单元格收起。",
                           "Single-click a row's Change% cell (not double-click the row, not the header) to open the chart below; click it again to close.")
    val onbS2 get() = s("图表周期与分钟 K", "Chart Periods & Minute K")
    val onbS2Tip get() = s("图表顶部可切分时/五日/日/周/月/季/年；A股和港股还支持 30/60/120 分钟 K。",
                           "Switch Intraday/5-day/Daily/Weekly/Monthly/Quarterly/Yearly at the top; A-shares and HK also support 30/60/120-minute K.")
    val onbS3 get() = s("图表缩放与双击复位", "Zoom & Double-click Reset")
    val onbS3Tip get() = s("滚轮缩放、拖动平移，悬浮看数值；双击图表恢复自适应视野。",
                           "Scroll to zoom, drag to pan and hover for values; double-click the chart to reset the view.")
    val onbS4 get() = s("图表叠加与时区", "Chart Overlays & Time Zones")
    val onbS4Tip get() = s("设置里可开关均线、成交量、零轴、均价线和买卖点 B/S；时间轴按交易所时区并对照北京时间。",
                           "Toggle MA, volume, zero line, VWAP and B/S trade markers in Settings; the axis follows the exchange time zone with a Beijing-time reference.")
    val onbS5 get() = s("股票详情", "Stock Detail")
    val onbS5Tip get() = s("右键行 →「股票详情」：换手/量比、股本市值、ETF 净值折溢价、资金博弈和相关板块。",
                           "Right-click a row > Stock Detail: turnover/volume ratio, shares/market cap, ETF NAV & premium, fund flow and related sectors.")
    val onbS6 get() = s("行内分时盘口", "Inline Order Book")
    val onbS6Tip get() = s("右键行 →「行内分时盘口」：A股买卖五档/十档，3 秒刷新，可多行同时展开。",
                           "Right-click a row > Inline Order Book: A-share 5/10 levels, refreshed every 3s, expandable on multiple rows.")
    val onbS7 get() = s("总持仓盈亏与日历", "Portfolio P/L & Calendar")
    val onbS7Tip get() = s("点击表格底部汇总栏，打开「盈亏走势」和「盈亏日历」两个页签。",
                           "Click the summary bar under the table to open the P/L trend and P/L calendar tabs.")
    val onbS8 get() = s("交易记录与成本口径", "Trades & Cost Basis")
    val onbS8Tip get() = s("右键行可添加交易记录、查看历史、一键清仓；设置里可切换加权平均/摊薄成本口径。",
                           "Right-click a row to add trades, view history or close a position; switch average/diluted cost basis in Settings.")
    val onbS9 get() = s("汇率折算", "FX Conversion")
    val onbS9Tip get() = s("币种、市值(CNY)、今日盈亏(CNY)、盈亏(CNY) 列自动折算；设置里可选自动（在岸/离岸）或手动汇率。",
                           "Currency, CNY value, CNY day P/L and CNY P/L columns convert automatically; choose auto (onshore/offshore) or manual rates in Settings.")
    val onbS10 get() = s("分组列", "Group Column")
    val onbS10Tip get() = s("点分组标签按组筛选，点空白处维护分组；右键可勾选多个分组；拖拽行调整顺序。",
                            "Click a group tag to filter, click blank space to manage groups; right-click to assign multiple groups; drag rows to reorder.")
    val onbS11 get() = s("批量操作与列表效率", "Bulk Actions & List Efficiency")
    val onbS11Tip get() = s("Ctrl/Shift 多选后批量删除或改分组，Delete 键删除；支持批量导入、三态排序、搜索过滤和暂停刷新。",
                            "Ctrl/Shift multi-select to bulk delete or regroup, Delete to remove; supports batch import, tri-state sort, filtering and pause refresh.")
    val onbS12 get() = s("提醒与状态栏", "Alerts & Status Bar")
    val onbS12Tip get() = s("右键「设置提醒」待到价通知；封单锐减会提醒；IDE 底部状态栏常驻持仓，点击看明细。",
                            "Right-click Set Alert for price alerts; seal-order shrink triggers alerts; the IDE status bar shows holdings and opens details on click.")
    val onbS13 get() = s("隐秘模式与 AI", "Stealth Mode & AI")
    val onbS13Tip get() = s("标题栏眼睛按钮切换隐秘模式；设置里可改插件名；底部 AI 分析栏和右键 AI 深度分析需先填 DeepSeek Key。",
                            "Use the eye button for stealth mode; rename the plugin in Settings; the AI bar and deep analysis need a DeepSeek key.")
    val onbS14 get() = s("ETF、情绪指数与列设置", "ETF, Sentiment Index & Columns")
    val onbS14Tip get() = s("点 ETF/LOF 名称查看基金持仓明细；可搜索添加同花顺情绪指数 883404；设置里能勾选列、调涨跌配色、导入导出和反馈。",
                            "Click an ETF/LOF name for fund holdings; add the THS sentiment index 883404 via search; configure columns, colors, import/export and feedback in Settings.")

    // 全球
    val onbG1 get() = s("市场分类标签", "Market Tabs")
    val onbG1Tip get() = s("表格上方「全部 / CN / HK / US / 其他」可快速筛选市场。",
                           "Use All / CN / HK / US / Other above the table to filter markets.")
    val onbG2 get() = s("点涨跌幅开分时", "Open Intraday from Change%")
    val onbG2Tip get() = s("单击指数涨跌幅单元格打开分时图；时间轴按交易所时区并对照北京时间。",
                           "Single-click an index Change% cell to open intraday; the axis follows the exchange time zone with a Beijing-time reference.")
    val onbG3 get() = s("涨跌家数与涨跌停", "Advancers & Limit Counts")
    val onbG3Tip get() = s("概览条显示全市场涨跌家数和涨停/跌停数，悬浮可看统计口径与时间。",
                           "The overview bar shows advancers/decliners and limit-up/down counts; hover for the statistics scope and time.")
    val onbG4 get() = s("成交额与量能", "Turnover & Volume")
    val onbG4Tip get() = s("三市成交额、同期放量/缩量、主力净流入和期指持仓都在概览条，悬浮看分市明细。",
                           "Total turnover, volume change, main inflow and index-futures positions are in the overview bar; hover for per-market details.")
    val onbG5 get() = s("盘前研判", "Pre-open Forecast")
    val onbG5Tip get() = s("8:40 初版 / 9:15 终版，给出隐含跳空和全天倾向；悬浮可看历史命中率。",
                           "First version at 8:40 and final at 9:15 with implied gap and day bias; hover for historical hit rate.")
    val onbG6 get() = s("市场天气情绪分", "Market Sentiment Score")
    val onbG6Tip get() = s("按涨跌家数、涨停生态和量能环比打分，冰点~过热五档。",
                           "Scores market breadth, limit-up ecology and volume change from freezing to overheated.")
    val onbG7 get() = s("领涨/领跌板块", "Top/Bottom Sectors")
    val onbG7Tip get() = s("概览条列出 TOP6 板块；点领涨股名称或涨幅可直接看该股分时图。",
                           "The overview bar lists top/bottom 6 sectors; click a leader name or change to open its intraday chart.")
    val onbG8 get() = s("指数管理与个性化", "Index Management")
    val onbG8Tip get() = s("设置里勾选要显示的指数（网络不可达会自动隐藏）；右键可重命名别名、拖拽排序、AI 深度分析。",
                           "Choose visible indexes in Settings (unreachable ones are hidden); right-click to rename, drag to reorder, or run AI analysis.")

    // 基金
    val onbF1 get() = s("基金持仓明细", "Fund Holdings")
    val onbF1Tip get() = s("点基金名称或右键，查看该基金持有的股票明细。",
                           "Click the fund name or right-click to view its stock holdings.")
    val onbF2 get() = s("净值 K 线与提醒", "NAV Chart & Alerts")
    val onbF2Tip get() = s("点「涨跌幅」看日/周/月净值 K 线；净值更新和新股申购会自动气泡提醒；分组列可筛选。",
                           "Click Change% for daily/weekly/monthly NAV charts; NAV updates and IPO subscriptions trigger balloons; the group column filters.")

    // 期货
    val onbU1 get() = s("分时图与重命名", "Intraday & Rename")
    val onbU1Tip get() = s("点涨跌幅单元格看分时图；右键可重命名合约、复制代码或打开浏览器。",
                           "Click a Change% cell for intraday; right-click to rename the contract, copy its code or open the browser.")
    val onbU2 get() = s("分组与外盘合约", "Groups & Global Contracts")
    val onbU2Tip get() = s("分组列可筛选和维护，拖拽行排序；内置纳指100、布伦特原油等外盘默认合约。",
                           "Filter and manage groups from the group column, drag to reorder; built-in global contracts include Nasdaq 100 and Brent crude.")

    // 新股
    val onbI1 get() = s("申购日历与标记", "IPO Calendar & Marking")
    val onbI1Tip get() = s("右键申购行可加入自选、标记已申购；悬浮发行市盈率可与行业市盈率对比。新股页默认关闭，可在设置里开启。",
                           "Right-click a subscription row to add it to watchlist or mark as applied; hover the issue P/E to compare with the industry. The IPO tab is off by default; enable it in Settings.")
    val onbI2 get() = s("次新股与申购提醒", "Recent IPOs & Alerts")
    val onbI2Tip get() = s("次新股点涨跌幅可看分时图；今日有新股申购时会自动气泡提醒。",
                           "Click a recent IPO's Change% for intraday; today's subscriptions trigger automatic balloons.")

    // 板块
    val onbC1 get() = s("分类与搜索", "Categories & Search")
    val onbC1Tip get() = s("顶部可切换行业/概念/地域板块，搜索框可快速过滤。板块页默认关闭，可在设置里开启。",
                           "Switch between industry/concept/region categories at the top and filter quickly with search. The Sectors tab is off by default; enable it in Settings.")
    val onbC2 get() = s("领涨股联动", "Leader Chart")
    val onbC2Tip get() = s("点领涨股名称或涨幅，直接在下方打开该股分时图。",
                           "Click a leader's name or change to open its intraday chart below.")

    // ── 聊天室 ──
    val tabChat          get() = s("聊天", "Chat")
    val settingsChatPanel get() = s(
        "显示聊天标签页（公共聊天，支持文字、表情与图片；开启前需阅读并同意协议）",
        "Show Chat tab (public chat with text, emoji and images; agreement required)")
    val settingsChatMessageNotify get() = s(
        "有聊天新消息时闪烁工具窗口图标提醒（类似 QQ，需保持聊天标签页开启）",
        "Flash the tool window icon for new chat messages (QQ-style; requires the Chat tab)")
    val settingsChatNotifyNeedChatTab get() = s(
        "需先开启聊天标签页",
        "Enable the Chat tab first")
    val settingsChatPaused get() = s("聊天室已被暂时关闭", "Chat is temporarily unavailable")
    fun settingsChatPausedReason(reason: String) = if (reason.isBlank()) settingsChatPaused
        else s("聊天室已被暂时关闭：$reason", "Chat is temporarily unavailable: $reason")
    val chatLoading      get() = s("聊天室连接中…", "Connecting to chat…")
    val chatEmpty        get() = s("还没有人说话，来打个招呼吧", "No messages yet — say hello")
    val chatLoadFailed   get() = s("连接失败，将自动重试", "Connection failed; retrying automatically")
    val chatRefresh      get() = s("刷新", "Refresh")
    val chatRefreshing   get() = s("刷新中…", "Refreshing…")
    val chatMutedPlaceholder get() = s("你已被限制发言", "You are restricted from posting")
    val chatSendFailed   get() = s("发送失败，请重试", "Failed to send, please retry")
    val chatSending      get() = s("发送中…", "Sending…")
    fun chatRateLimited(sec: Int) = s("发送太频繁，请 ${sec}s 后再试", "Too frequent — wait ${sec}s")
    val chatBanned       get() = s("你已被限制发言", "You are restricted from posting")
    fun chatBannedReason(reason: String) = if (reason.isBlank()) chatBanned
        else s("你已被限制发言：$reason", "You are restricted from posting: $reason")
    val chatPlaceholder  get() = s("说点什么…", "Type a message…")
    val chatSendHint     get() = s("Enter 发送 · Shift+Enter 换行", "Enter to send · Shift+Enter for new line")
    val chatEmojiButton  get() = s("表情", "Emoji")
    val chatMentionHint  get() = s("点击 @ 他", "Click to mention")
    val chatPasteHint    get() = if (isMac())
        s("支持 ⌘V 粘贴截图或图片", "⌘V to paste screenshots or images")
    else
        s("支持 Ctrl+V 粘贴截图或图片", "Ctrl+V to paste screenshots or images")
    val chatTooManyImages get() = s("单条消息最多发送 9 张图片", "Up to 9 images per message")
    val chatImageUploadFailed get() = s("图片发送失败，请重试", "Failed to send image, please retry")
    val chatImageTooLarge get() = s("图片过大，请换一张", "Image too large, please try another")
    val chatImageRejected get() = s("图片格式不支持或内容异常", "Unsupported image or invalid content")
    val chatImageDailyLimit get() = s("今日图片发送数量已达上限", "Daily image upload limit reached")
    val chatImageLoading get() = s("图片加载中…", "Loading image…")
    val chatImageFailed  get() = s("图片加载失败，点击重试", "Image failed to load — click to retry")
    val chatCopy         get() = s("复制", "Copy")
    val chatCopyAll      get() = s("复制整条消息", "Copy whole message")
    val chatCopied       get() = s("已复制到剪贴板", "Copied to clipboard")
    val chatRecall       get() = s("撤回", "Recall")
    val chatRecalling    get() = s("正在撤回…", "Recalling…")
    val chatRecallDone   get() = s("已撤回", "Message recalled")
    val chatRecallMine   get() = s("你撤回了一条消息", "You recalled a message")
    fun chatRecallOther(name: String) = s("${name} 撤回了一条消息", "$name recalled a message")
    val chatRecallExpired get() = s("超过 2 分钟，无法撤回", "Can't recall after 2 minutes")
    val chatRecallFailed get() = s("撤回失败，请稍后重试", "Failed to recall, please retry")
    val chatMentionEmpty get() = s("暂无可提及的用户", "No users to mention")
    fun chatCountdown(sec: Int) = s("请稍候，${sec}s 后可发送", "Wait ${sec}s before sending")
    fun chatCharCount(cur: Int, max: Int) = "$cur/$max"
    val chatNewMessages  get() = s("有新消息 ↓", "New messages ↓")
    val chatLoadEarlier  get() = s("加载更早的消息", "Load earlier messages")
    val chatFallbackName get() = s("用户", "User")
    val chatHeaderSubtitle get() = s("公共聊天 · 文字 / 表情 / 图片", "Public chat · text, emoji & images")
    val chatEmptyHint    get() = s("规则很简单：友善、注意间隔，支持粘贴图片和 @ 他人", "Keep it friendly, spaced out, paste images and @ mention others")
    val chatToday        get() = s("今天", "Today")
    val chatYesterday    get() = s("昨天", "Yesterday")
    val chatNoticeTitle  get() = s("聊天室使用协议与风险提示", "Chat Usage Agreement & Risk Notice")
    val chatAgreeRequired get() = s("请先阅读并勾选同意", "Please read and accept the agreement first")
    val chatAgreeAndEnable get() = s("同意并开启", "Agree & Enable")
    val chatAgreeCheckbox get() = s("我已阅读并同意上述协议与风险提示", "I have read and accept the agreement and risk notice")
    val chatReviewAgreement get() = s("阅读协议并继续", "Read agreement & continue")
    val chatAgreementRequired get() = s(
        "进入聊天室前，请先阅读并同意使用协议与风险提示",
        "Please read and accept the agreement and risk notice before entering the chat")
    val chatContentBlocked get() = s("内容包含违规信息，已被拦截", "Message blocked: prohibited content")
    val chatTooLong get() = s("内容过长，请精简后再发", "Message too long, please shorten it")
    val chatNoticeVersionLabel get() = s("协议版本", "Agreement version")
    val chatNoticeText get() = s(
        """
        聊天室为公共交流区，支持文字、表情与图片，请遵守以下约定：
        1. 禁止发布任何荐股、代客理财、代操盘、带单、收益承诺等内容；
        2. 禁止拉群、添加微信/QQ/公众号，禁止发布二维码、任何站外联系方式或违规图片；
        3. 禁止发布广告、诈骗、违法、色情、暴力、侮辱诽谤及他人隐私信息；
        4. 聊天室内容由用户发布，不代表插件作者观点，不构成任何投资建议；
        5. 违规内容将被删除，相关身份可能被禁言或封禁；
        6. 为保障秩序，系统会记录设备标识与 IP 哈希用于风控，消息保留 180 天；
        7. 两次发言之间至少间隔 5 秒，请勿刷屏。
        """.trimIndent(),
        """
        This chat is a public channel supporting text, emoji and images. By continuing you agree:
        1. No stock recommendations, paid portfolio management, trade calls, or profit promises;
        2. No group invites, WeChat/QQ/official-account IDs, QR codes, off-platform contacts, or inappropriate images;
        3. No ads, fraud, illegal, sexual, violent, defamatory, or private content;
        4. Messages are posted by users and do not represent the developer, nor constitute investment advice;
        5. Violating messages will be removed and the identity may be muted or banned;
        6. A device ID and hashed IP are recorded for moderation; messages are kept for 180 days;
        7. There is a minimum 5-second interval between messages — no flooding.
        """.trimIndent())

    // ── 云端备份 / 恢复 ──
    val btnCloudBackup get() = s("云端备份 / 恢复", "Cloud Backup / Restore")
    val cloudBackupTitle get() = s("云端备份与恢复", "Cloud Backup & Restore")
    val cloudSectionsTitle get() = s("选择要备份的大项", "Sections to back up")
    val cloudSecHoldings get() = s("持仓与交易", "Holdings & Trades")
    val cloudSecHoldingsTip get() = s("股票/基金/期货/加密自选、分组、持仓与交易记录",
                                      "Stocks/funds/futures/crypto watchlists, groups, positions and trade records")
    val cloudSecLanguage get() = s("界面语言", "Interface Language")
    val cloudSecLanguageTip get() = s("设置页「界面语言」标题下的全部设置",
                                      "Everything under Interface Language in Settings")
    val cloudSecColors get() = s("涨跌幅颜色", "Color Scheme")
    val cloudSecColorsTip get() = s("设置页「涨跌幅颜色」：配色方案与自定义涨跌色",
                                    "Color Scheme: palette and custom up/down colors")
    val cloudSecRefresh get() = s("刷新间隔", "Refresh Intervals")
    val cloudSecRefreshTip get() = s("设置页「刷新间隔」：股票/盘口/基金/全球/加密刷新间隔",
                                     "Refresh Intervals: stock, order book, fund, global and crypto intervals")
    val cloudSecFeatures get() = s("功能开关", "Features")
    val cloudSecFeaturesTip get() = s("设置页「功能开关」标题下的全部设置：行情面板、提醒通知、行情显示、隐秘模式与 AI 分析入口（隐私统计开关除外）",
                                      "Everything under Features: panels, alerts, chart display, stealth mode and AI entry toggles (usage statistics toggle excluded)")
    val cloudSecCarousel get() = s("状态栏轮播", "Status Bar Carousel")
    val cloudSecCarouselTip get() = s("设置页「状态栏轮播」：轮播标的、启用状态、顺序与轮播间隔",
                                      "Status Bar Carousel: items, enabled state, order and rotation interval")
    val cloudSecAi get() = s("AI 市场分析", "AI Market Analysis")
    val cloudSecAiTip get() = s("设置页「AI 市场分析」：默认模型（不含 DeepSeek API Key）",
                                "AI Market Analysis: default model (DeepSeek API key excluded)")
    val cloudSecAiEnhance get() = s("AI 功能增强", "AI Enhancements")
    val cloudSecAiEnhanceTip get() = s("设置页「AI 功能增强」：实时行情注入、联网搜索与深度推理（不含 Tavily Key）",
                                       "AI Enhancements: real-time data injection, web search and deep reasoning (Tavily key excluded)")
    val cloudSecStockCols get() = s("股票列设置", "Stock Columns")
    val cloudSecStockColsTip get() = s("设置页「股票列设置」：可见列、列顺序、列宽与名称列显示代码",
                                       "Stock Columns: visible columns, column order, widths and code-in-name")
    val cloudSecFundCols get() = s("基金列设置", "Fund Columns")
    val cloudSecFundColsTip get() = s("设置页「基金列设置」：可见列与列宽",
                                      "Fund Columns: visible columns and widths")
    val cloudSecFx get() = s("汇率", "Exchange Rates")
    val cloudSecFxTip get() = s("设置页「汇率」：折算开关、模式、基准与手动汇率",
                                "Exchange Rates: conversion toggle, mode, rate basis and manual rates")
    val cloudSecCostBasis get() = s("持仓成本口径", "Position Cost Basis")
    val cloudSecCostBasisTip get() = s("设置页「持仓成本口径」：加权平均成本 / 摊薄成本",
                                       "Position Cost Basis: weighted average or diluted cost")
    val cloudSecTradeFee get() = s("交易费用（按市场）", "Trading Fees (per market)")
    val cloudSecTradeFeeTip get() = s("设置页「交易费用（按市场）」：启用开关与各市场费率方案",
                                      "Trading Fees (per market): enable toggle and per-market fee profiles")
    val cloudSecMarket get() = s("市场与研判", "Markets & Forecast")
    val cloudSecMarketTip get() = s("全球指数列表/隐藏/别名/排序、新股申购标记、盘前研判历史记录",
                                    "Global index list/hidden/aliases/order, IPO apply marks and forecast history")
    val cloudSecOther get() = s("其他偏好", "Other Preferences")
    val cloudSecOtherTip get() = s("分时盘口展开状态、期货/加密列宽等未单独分组的偏好",
                                   "Expanded order book state, futures/crypto column widths and other ungrouped preferences")
    val cloudBackupSection get() = s("备份到云端", "Back Up to Cloud")
    val cloudCodeLabel get() = s("备份码：", "Backup code:")
    val cloudBtnCopy get() = s("复制", "Copy")
    val cloudBtnViewCode get() = s("查看备份码", "View Code")
    val cloudBtnBackup get() = s("备份到云端", "Back Up")
    val cloudBtnDelete get() = s("删除云端备份", "Delete Cloud Backup")
    val cloudRestoreSection get() = s("从备份码恢复", "Restore from Code")
    val cloudRestoreCodeLabel get() = s("备份码：", "Backup code:")
    val cloudRestorePlaceholder get() = s("例如 299-385", "e.g. 299-385")
    val cloudBtnRestore get() = s("从备份码恢复", "Restore")
    val cloudUndoBtn get() = s("撤销上次恢复", "Undo Last Restore")
    val cloudUndoHint get() = s("恢复前会自动保存本机快照", "A local snapshot is saved before each restore")
    val cloudNoBackup get() = s("当前设备还没有云端备份", "No cloud backup for this device yet")
    val cloudLoading get() = s("正在查询云端备份…", "Checking cloud backup…")
    val cloudUploading get() = s("正在备份到云端…", "Uploading backup…")
    val cloudRestoring get() = s("正在恢复…", "Restoring…")
    val cloudDeleting get() = s("正在删除云端备份…", "Deleting cloud backup…")
    val cloudCodeCopied get() = s("备份码已复制到剪贴板", "Backup code copied to clipboard")
    val cloudBackupSuccess get() = s("备份成功。请妥善保存备份码，在新设备输入即可恢复；本设备随时可再次查看。",
                                     "Backup complete. Keep the code safe to restore on another device; you can view it here anytime.")
    val cloudNetError get() = s("网络连接失败，请检查网络后重试", "Network error, please check your connection and retry")
    val cloudRateLimited get() = s("操作过于频繁，请稍后再试", "Too frequent, please try again later")
    val cloudPayloadTooLarge get() = s("备份数据过大，无法上传", "Backup data is too large to upload")
    val cloudRequestFailed get() = s("请求失败", "Request failed")
    val cloudNoSectionSelected get() = s("请至少选择一个大项", "Select at least one section")
    val cloudRestoreCodeRequired get() = s("请输入备份码", "Please enter a backup code")
    val cloudRestoreNotFound get() = s("备份码无效或备份不存在", "Invalid backup code or backup not found")
    val cloudRestoreConfirmTitle get() = s("确认恢复备份", "Confirm Restore")
    fun cloudRestoreConfirmMsg(time: String, version: String, sections: String) = s(
        "<html>即将用云端备份（${if (time.isBlank()) "未知时间" else time}${if (version.isBlank()) "" else "，v$version"}）覆盖本机以下大项：<br><b>$sections</b><br><br>" +
            "未包含的大项、本机设备标识与 AI 密钥不受影响；恢复前会自动保存本机快照，可用「撤销上次恢复」还原。<br>是否继续？</html>",
        "<html>Overwrite these local sections with the cloud backup (${if (time.isBlank()) "unknown time" else time}${if (version.isBlank()) "" else ", v$version"})?<br><b>$sections</b><br><br>" +
            "Other sections, device identity and AI keys are untouched; a local snapshot is saved first so you can Undo Last Restore.<br>Continue?</html>"
    )
    val cloudRestoreSuccess get() = s("恢复成功，界面已刷新", "Restore complete; UI refreshed")
    val cloudRestoreSuccessTitle get() = s("恢复完成", "Restore Complete")
    val cloudRestoreFailed get() = s("恢复失败", "Restore failed")
    val cloudRestoreCancelled get() = s("已取消恢复", "Restore cancelled")
    val cloudRestoreUnsupported get() = s("备份来自更高版本的插件，请先升级插件后再恢复", "This backup is from a newer plugin version; please update the plugin first")
    val cloudRestoreInvalid get() = s("备份内容格式无效，无法恢复", "Backup content is invalid and cannot be restored")
    val cloudDeleteConfirmTitle get() = s("删除云端备份", "Delete Cloud Backup")
    val cloudDeleteConfirmText get() = s("确定删除本设备的云端备份？已分享出去的备份码将立即失效。", "Delete this device's cloud backup? Any shared backup code will stop working immediately.")
    val cloudDeleted get() = s("云端备份已删除", "Cloud backup deleted")
    val cloudViewSuccess get() = s("已获取云端备份信息", "Cloud backup loaded")
    val cloudUndoConfirmTitle get() = s("撤销上次恢复", "Undo Last Restore")
    fun cloudUndoConfirmMsg(sections: String) = s(
        "将本机以下大项还原为恢复前的快照：$sections。是否继续？",
        "Revert these local sections to the pre-restore snapshot: $sections. Continue?"
    )
    val cloudUndoSucceeded get() = s("已撤销上次恢复", "Last restore undone")
    val cloudUndoUnavailable get() = s("没有可用的恢复快照", "No restore snapshot available")
    val cloudMetaPrefix get() = s("云端备份：", "Cloud backup: ")
    val cloudListSep get() = s("、", ", ")
}
