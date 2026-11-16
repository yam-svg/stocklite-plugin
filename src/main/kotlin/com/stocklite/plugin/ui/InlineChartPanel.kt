package com.stocklite.plugin.ui

import com.intellij.openapi.application.ApplicationManager
import com.stocklite.plugin.service.ChartDataService
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.CefChartBrowser
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.StealthName
import com.stocklite.plugin.util.TradeMarkerUtil
import java.awt.*
import java.time.Instant
import java.time.ZoneId
import javax.swing.*

class InlineChartPanel : JPanel(BorderLayout()) {

    companion object {
        const val PANEL_HEIGHT = 280

        // Period constants
        const val PERIOD_INTRADAY = "INTRADAY"
        const val PERIOD_DAILY    = "DAILY"
        const val PERIOD_WEEKLY   = "WEEKLY"
        const val PERIOD_MONTHLY  = "MONTHLY"
    }

    private var chartBrowser: CefChartBrowser? = null
    private var loadId = 0

    // Current chart state for reload-on-period-change
    private var currentName      = ""
    private var currentSymbol    = ""
    private var currentMarket    = ""
    private var currentChangePct = 0.0
    private var currentPrevClose = 0.0
    private var currentFetchIntraday: (() -> List<ChartDataService.ChartPoint>)? = null
    private var currentPeriod    = PERIOD_INTRADAY

    private val infoLabel     = JLabel("", SwingConstants.LEFT)
    private val closeBtn      = JButton("✕")
    private val browserHolder = JPanel(BorderLayout())

    // Period toggle buttons
    private val periodBtns = linkedMapOf(
        PERIOD_INTRADAY to JButton(),
        PERIOD_DAILY    to JButton(),
        PERIOD_WEEKLY   to JButton(),
        PERIOD_MONTHLY  to JButton()
    )

    init {
        isVisible = false
        // 隐藏时高度归零——BorderLayout 在计算首选尺寸时不会区分可见性，
        // 固定高度会导致父容器即使图表未打开也一直预留这块空间（出现空白区域）。
        preferredSize = Dimension(0, 0)
        border = BorderFactory.createMatteBorder(1, 0, 0, 0, Color(0x3A3A5A))

        // ── 标题栏 ──
        val header = JPanel(BorderLayout()).apply {
            background = Color(0x252538)
            border = BorderFactory.createEmptyBorder(4, 10, 4, 4)
        }
        infoLabel.font = infoLabel.font.deriveFont(12f)
        closeBtn.apply {
            preferredSize = Dimension(26, 26)
            isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
            font = font.deriveFont(Font.BOLD, 14f)
            toolTipText = L10n.chartCloseTip
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { close() }
        }

        // ── 周期切换栏 ──
        val periodBar = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2)).apply {
            background = Color(0x1e1e2e)
            border = BorderFactory.createEmptyBorder(0, 6, 0, 6)
        }
        periodBtns.forEach { (key, btn) ->
            btn.apply {
                isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = false
                font = font.deriveFont(11f)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                foreground = Color(0x888aaa)
                preferredSize = Dimension(38, 22)
                addActionListener { selectPeriod(key) }
            }
            periodBar.add(btn)
        }
        updatePeriodButtonTexts()
        highlightPeriodBtn(PERIOD_INTRADAY)

        header.add(infoLabel, BorderLayout.CENTER)
        header.add(closeBtn,  BorderLayout.EAST)

        val topSection = JPanel(BorderLayout())
        topSection.add(header,    BorderLayout.NORTH)
        topSection.add(periodBar, BorderLayout.SOUTH)

        add(topSection,    BorderLayout.NORTH)
        add(browserHolder, BorderLayout.CENTER)
    }

    fun showChart(
        displayName: String,
        displaySymbol: String,
        changePercent: Double,
        prevClose: Double,
        fetchData: (() -> List<ChartDataService.ChartPoint>)? = null,
        market: String = ""
    ) {
        closeBtn.toolTipText = L10n.chartCloseTip
        updatePeriodButtonTexts()

        currentName          = displayName   // 存原名，头部渲染时过隐秘模式（见 headerName）
        currentSymbol        = displaySymbol
        currentMarket        = market
        currentChangePct     = changePercent
        currentPrevClose     = prevClose
        currentFetchIntraday = fetchData

        val scheme = StockliteState.getInstance().colorScheme
        val color  = pctHexColor(changePercent, scheme)
        val sign   = if (changePercent >= 0) "+" else ""
        val pct    = "%.2f".format(changePercent)
        infoLabel.text = "<html><b>${headerName()}</b>&nbsp;&nbsp;" +
            "<span style='color:#888aaa;font-size:11px'>$displaySymbol</span>&nbsp;&nbsp;" +
            "<b style='color:$color'>$sign${pct}%</b></html>"

        // 无日内数据时默认显示日K，并禁用日内按钮
        val hasIntraday = fetchData != null
        periodBtns[PERIOD_INTRADAY]?.isEnabled = hasIntraday
        periodBtns[PERIOD_INTRADAY]?.foreground = if (hasIntraday) Color(0x888aaa) else Color(0x555568)
        val defaultPeriod = if (hasIntraday) PERIOD_INTRADAY else PERIOD_DAILY
        currentPeriod = defaultPeriod
        highlightPeriodBtn(defaultPeriod)

        preferredSize = Dimension(0, PANEL_HEIGHT)
        isVisible = true
        revalidate(); repaint()
        (parent as? JComponent)?.revalidate()
        loadCurrentPeriod()
    }

    /**
     * 直接显示预计算好的盈亏折线图（不走网络）。
     * 用于持仓历史盈亏场景，隐藏周期切换栏（只显示折线）。
     */
    fun showPnlChart(
        displayName: String,
        points: List<ChartDataService.ChartPoint>,
        totalPnl: Double
    ) {
        closeBtn.toolTipText = L10n.chartCloseTip
        updatePeriodButtonTexts()

        currentName      = displayName   // 存原名，见 headerName()
        currentSymbol    = "__pnl__"
        currentChangePct = 0.0
        currentPrevClose = 0.0
        currentFetchIntraday = null

        val scheme = StockliteState.getInstance().colorScheme
        val color  = pctHexColor(totalPnl, scheme)
        val sign   = if (totalPnl >= 0) "+" else ""
        infoLabel.text = "<html><b>${headerName()}</b>&nbsp;&nbsp;" +
            "<b style='color:$color'>$sign${Fmt.value(totalPnl)}</b></html>"

        // 隐藏周期切换栏
        periodBtns.values.forEach { it.isEnabled = false; it.foreground = Color(0x555568) }

        preferredSize = Dimension(0, PANEL_HEIGHT)
        isVisible = true
        revalidate(); repaint()
        (parent as? JComponent)?.revalidate()

        val b = ensureChartBrowser() ?: return
        val id = ++loadId
        SwingUtilities.invokeLater {
            if (loadId != id) return@invokeLater
            b.loadHtml(
                if (points.isEmpty()) errorHtml()
                else buildChartHtml(points, 0.0, 0.0, isIntraday = false, period = PERIOD_DAILY),
                "http://stocklite.local/"
            )
        }
    }

    fun close() {
        loadId++
        isVisible = false
        preferredSize = Dimension(0, 0)
        revalidate(); repaint()
        (parent as? JComponent)?.revalidate()
    }

    fun disposeResources() { chartBrowser?.dispose(); chartBrowser = null }

    private fun selectPeriod(period: String) {
        if (currentSymbol.isEmpty()) return
        if (period == PERIOD_INTRADAY && currentFetchIntraday == null) return
        currentPeriod = period
        highlightPeriodBtn(period)
        loadCurrentPeriod()
    }

    private fun loadCurrentPeriod() {
        val b = ensureChartBrowser() ?: return
        b.loadHtml(loadingHtml(), "http://stocklite.local/")
        val id = ++loadId
        val sym = currentSymbol
        val market = currentMarket
        val period = currentPeriod
        val fetchIntraday = currentFetchIntraday
        val prevClose = currentPrevClose
        val changePercent = currentChangePct

        // 买卖点标记（B/S）：K 线标全部交易记录，日内只标当天交易。
        // 记录快照在 EDT 取好，后台线程只做匹配计算，避免与交易记录增删并发。
        val st = StockliteState.getInstance()
        val tradesSnapshot: List<TradeMarkerUtil.TradeLite> =
            if (!st.showTradeMarkers) emptyList()
            else st.tradeRecords
                .filter { it.symbol == sym && (it.tradeType == "BUY" || it.tradeType == "SELL") }
                .map { TradeMarkerUtil.TradeLite(it.tradeAt, it.tradeType, it.price, it.quantity) }

        ApplicationManager.getApplication().executeOnPooledThread {
            val points = when (period) {
                PERIOD_INTRADAY -> fetchIntraday?.invoke() ?: emptyList()
                PERIOD_DAILY    -> ChartDataService.getHistoryKLine(sym, "daily",   2000)
                PERIOD_WEEKLY   -> ChartDataService.getHistoryKLine(sym, "weekly",  1000)
                PERIOD_MONTHLY  -> ChartDataService.getHistoryKLine(sym, "monthly", 300)
                else            -> fetchIntraday?.invoke() ?: emptyList()
            }
            val usePrevClose = period == PERIOD_INTRADAY  // only intraday uses prevClose baseline
            // 领涨股等入口不直接提供昨收：用最新分时价与涨跌幅反推，保证昨收基准线可用
            val baseline = if (usePrevClose && market == "CN" && prevClose <= 0.0 &&
                changePercent != 0.0 && points.isNotEmpty()) {
                val derived = points.last().value / (1.0 + changePercent / 100.0)
                if (derived.isFinite() && derived > 0.0) derived else prevClose
            } else prevClose
            // 日内无成交时刻信息，用价格反查曲线定位；K 线按交易日对齐
            val tradeMarkers =
                if (period == PERIOD_INTRADAY) TradeMarkerUtil.matchIntraday(tradesSnapshot, points.map { it.time to it.value })
                else TradeMarkerUtil.match(tradesSnapshot, points.map { it.time })
            SwingUtilities.invokeLater {
                if (loadId != id) return@invokeLater
                b.loadHtml(
                    if (points.isEmpty()) errorHtml()
                    else buildChartHtml(points, if (usePrevClose) baseline else 0.0, changePercent, isIntraday = period == PERIOD_INTRADAY, period = period, market = market, tradeMarkers = tradeMarkers),
                    "http://stocklite.local/"
                )
            }
        }
    }

    private fun updatePeriodButtonTexts() {
        periodBtns[PERIOD_INTRADAY]?.text = L10n.chartPeriodIntraday
        periodBtns[PERIOD_DAILY]?.text    = L10n.chartPeriodDaily
        periodBtns[PERIOD_WEEKLY]?.text   = L10n.chartPeriodWeekly
        periodBtns[PERIOD_MONTHLY]?.text  = L10n.chartPeriodMonthly
    }

    private fun highlightPeriodBtn(selected: String) {
        periodBtns.forEach { (key, btn) ->
            if (key == selected) {
                btn.foreground = Color(0xcdd6f4)
                btn.font = btn.font.deriveFont(Font.BOLD, 11f)
            } else {
                // 禁用的按钮保持灰暗色，不恢复为普通灰色
                if (btn.isEnabled) btn.foreground = Color(0x888aaa)
                btn.font = btn.font.deriveFont(Font.PLAIN, 11f)
            }
        }
    }

    /** 返回 null 表示 JCEF 不可用，此时已展示降级提示，调用方直接 return */
    private fun ensureChartBrowser(): CefChartBrowser? {
        chartBrowser?.let { return it }
        if (!CefChartBrowser.isSupported()) { showFallback(L10n.chartUnsupported); return null }
        val b = CefChartBrowser.create()
        if (b == null) { showFallback(L10n.chartUnsupported); return null }
        chartBrowser = b
        browserHolder.removeAll(); browserHolder.add(b.component, BorderLayout.CENTER); browserHolder.revalidate()
        return b
    }

    private fun showFallback(msg: String) {
        browserHolder.removeAll()
        browserHolder.add(JLabel(msg, SwingConstants.CENTER), BorderLayout.CENTER)
        browserHolder.revalidate()
    }

    /** 头部展示名：图表头部名称过隐秘模式（K线本体配色不动，同 mns 只混淆展示文本的取舍） */
    private fun headerName() = StealthName.display(currentName)

    private fun pctHexColor(pct: Double, scheme: String) = when {
        scheme == "NONE" || StealthName.active() -> "#888888"   // 隐秘模式抹平头部涨跌色
        pct >= 0 -> when (scheme) {
            "RED_DOWN" -> "#26a69a"
            "BLACK_UP" -> "#e6e6e6"
            "CUSTOM"   -> QuoteRenderer.customUpHex()
            else       -> "#ef5350"
        }
        else -> when (scheme) {
            "RED_DOWN" -> "#ef5350"
            "BLACK_UP" -> "#9c9c9c"
            "CUSTOM"   -> QuoteRenderer.customDownHex()
            else       -> "#26a69a"
        }
    }

    private fun loadingHtml() = minPage("<div>${L10n.chartLoading}</div>", "#cdd6f4")
    private fun errorHtml()   = minPage("<div>${L10n.chartNoData}</div>",  "#f38ba8")

    private fun minPage(body: String, color: String) = """
        <!DOCTYPE html><html><head><meta charset="UTF-8">
        <style>body{margin:0;display:flex;align-items:center;justify-content:center;
        height:100vh;background:#1e1e2e;color:$color;font:13px sans-serif;}</style>
        </head><body>$body</body></html>""".trimIndent()

    private fun buildChartHtml(
        points: List<ChartDataService.ChartPoint>,
        prevClose: Double,
        changePercent: Double,
        isIntraday: Boolean,
        period: String = PERIOD_INTRADAY,
        market: String = "",
        tradeMarkers: List<TradeMarkerUtil.Marker> = emptyList()
    ): String {
        val scheme = StockliteState.getInstance().colorScheme

        data class Pal(
            val upL: String, val upF1: String, val upF2: String,
            val dnL: String, val dnF1: String, val dnF2: String
        )
        val pal = when (scheme) {
            "RED_DOWN" -> Pal("#26a69a","rgba(38,166,154,.30)","rgba(38,166,154,.05)",
                              "#ef5350","rgba(239,83,80,.05)","rgba(239,83,80,.30)")
            "BLACK_UP" -> Pal("#e6e6e6","rgba(230,230,230,.30)","rgba(230,230,230,.05)",
                              "#9c9c9c","rgba(156,156,156,.05)","rgba(156,156,156,.30)")
            "NONE"     -> Pal("#4e9af1","rgba(78,154,241,.30)","rgba(78,154,241,.05)",
                              "#4e9af1","rgba(78,154,241,.05)","rgba(78,154,241,.30)")
            "CUSTOM"   -> {
                val u = QuoteRenderer.customUpHex()
                val d = QuoteRenderer.customDownHex()
                Pal(u, QuoteRenderer.rgba(u, 0.30), QuoteRenderer.rgba(u, 0.05),
                    d, QuoteRenderer.rgba(d, 0.05), QuoteRenderer.rgba(d, 0.30))
            }
            else       -> Pal("#ef5350","rgba(239,83,80,.30)","rgba(239,83,80,.05)",
                              "#26a69a","rgba(38,166,154,.05)","rgba(38,166,154,.30)")
        }

        val hasPrev = isIntraday && prevClose > 0.0
        val prevJs  = "%.6f".format(prevClose)
        // A 股日内：同花顺式固定交易日轴（9:30–15:00，午休压缩）+ 昨收居中的对称纵轴
        val cnIntraday = isIntraday && market == "CN" && points.isNotEmpty()
        val sessionStart = if (cnIntraday) {
            val shZone = ZoneId.of("Asia/Shanghai")
            Instant.ofEpochSecond(points.first().time).atZone(shZone)
                .toLocalDate().atTime(9, 30).atZone(shZone).toEpochSecond()
        } else 0L
        // 虚拟轴基准对齐整点，让库的自动刻度落在整 30/60 分钟
        val sessionBase = if (cnIntraday) sessionStart - sessionStart % 3600 else 0L
        // 昨收居中的对称纵轴：区间由 JS 侧 symProvider 计算（需按成交量占用的底部留白反推）
        val symOpt = if (cnIntraday && prevClose > 0.0) ",autoscaleInfoProvider:symProvider" else ""
        // 蜡烛图仅用于日/周/月K线；日内走势保持折线/面积图。
        // 且只有当绝大多数数据点都带真实开高低收时才画蜡烛图，否则保留折线/面积图（不伪造K线）
        val ohlcCount = points.count { it.hasOhlc }
        val hasOhlc = !isIntraday && points.isNotEmpty() && ohlcCount >= points.size * 0.8
        // 成交量：CN/HK 用新浪/腾讯数据（可靠）；KR/TW/IN Yahoo 返回的是合约数或未知单位，屏蔽。
        val isCnHk = market.isEmpty() || market == "CN" || market == "HK"
        val suppressVol = market in setOf("KR", "TW", "IN")
        val hasVol = StockliteState.getInstance().enableChartVolume && !suppressVol && points.any { it.hasVolume }
        // 日内均价线（VWAP）：仅日内图、设置开启、且源提供均价（或可由量近似）时绘制
        val hasAvg = isIntraday && StockliteState.getInstance().enableChartIntradayAvg && points.any { it.hasAvg }
        fun num(d: Double) = if (d.isFinite()) "%.6f".format(d) else "null"
        val rawJs = points.joinToString(",") {
            """{"time":${it.time},"price":${it.value},"open":${num(it.open)},"high":${num(it.high)},"low":${num(it.low)},"vol":${num(it.volume)},"avg":${num(it.avg)}}"""
        }
        val prevCloseLabel = L10n.chartPrevClose.replace("'", "\\'")
        val lblOpen  = L10n.chartOpen.replace("'", "\\'")
        val lblHigh  = L10n.chartHigh.replace("'", "\\'")
        val lblLow   = L10n.chartLow.replace("'", "\\'")
        val lblClose = L10n.chartClose.replace("'", "\\'")
        val lblVol   = L10n.chartVol.replace("'", "\\'")
        val lblAvg   = L10n.chartAvg.replace("'", "\\'")
        // 日内百分比图的零轴线（0% = 昨收基准），可在设置中关闭
        val zeroLineJs = if (StockliteState.getInstance().enableChartZeroLine)
            "series.createPriceLine({price:0,color:'#666688',lineWidth:1,lineStyle:LightweightCharts.LineStyle.Solid,axisLabelVisible:true,title:'$prevCloseLabel'});"
        else ""
        val timeVisible = if (isIntraday) "true" else "false"

        // ── 买卖点标记（B/S）：字母标签 + 竖直短线指向 K 线（同主流软件），+ 悬浮明细 ──
        val BUY_COL  = "#ff5b5b"   // 买入：红色标签，置于柱下方
        val SELL_COL = "#3fa7ff"   // 卖出：蓝色标签，置于柱上方
        fun jsEsc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        val lblBuy  = L10n.tradeTypeBuy
        val lblSell = L10n.tradeTypeSell
        val markersJs = tradeMarkers.joinToString(",") { m ->
            val text = (if (m.type == "BUY") "B" else "S") + if (m.trades.size > 1) "×${m.trades.size}" else ""
            """{time:${m.time},type:'${m.type}',text:'$text'}"""
        }
        val tradeTipsJs = tradeMarkers.joinToString(",") { m ->
            val buy = m.type == "BUY"
            val col = if (buy) BUY_COL else SELL_COL
            val tip = m.trades.joinToString("&nbsp;&nbsp;") { t ->
                val priceTxt = if (t.price > 0) Fmt.price(t.price) else "--"
                "${if (buy) lblBuy else lblSell} ${Fmt.qty(t.quantity)} @ $priceTxt"
            }
            val span = "<span style=\"color:$col\">$tip</span>"
            "${m.time}:\"${jsEsc(span)}\""
        }

        // 初始可见 K 线根数（滚动查看历史；日K显示半年，周K显示2年，月K显示5年）
        val initBars = when (period) {
            PERIOD_DAILY   -> 120
            PERIOD_WEEKLY  -> 104
            PERIOD_MONTHLY -> 60
            else           -> 0   // 日内：fitContent
        }

        return """<!DOCTYPE html><html><head><meta charset="UTF-8">
<style>
*{margin:0;padding:0;box-sizing:border-box;}
html,body{height:100%;}
body{background:#1e1e2e;overflow:hidden;display:flex;flex-direction:column;}
#infobar{height:22px;flex-shrink:0;padding:0 8px;
  font:11px/22px system-ui,sans-serif;white-space:nowrap;overflow:hidden;
  color:#888aaa;border-bottom:1px solid #252538;}
#chart{width:100%;flex:1;min-height:0;position:relative;}
.hl-lbl{position:absolute;font:10px/1.4 system-ui,sans-serif;white-space:nowrap;
  padding:1px 4px;border-radius:2px;pointer-events:none;z-index:5;display:none;}
.tm-lbl{position:absolute;font:bold 10px/14px system-ui,sans-serif;white-space:nowrap;
  padding:0 3px;border-radius:2px;pointer-events:none;z-index:6;display:none;color:#fff;}
.tm-line{position:absolute;width:1px;pointer-events:none;z-index:6;display:none;}
</style>
</head><body>
<div id="infobar"></div><div id="chart"><div id="hi" class="hl-lbl"></div><div id="lo" class="hl-lbl"></div></div>
<script src="https://unpkg.com/lightweight-charts@4.2.0/dist/lightweight-charts.standalone.production.js"></script>
<script>
(function(){
  var PREV=$prevJs, HAS=${if (hasPrev) "true" else "false"}, HAS_OHLC=${if (hasOhlc) "true" else "false"};
  var HAS_VOL=${if (hasVol) "true" else "false"};
  // 右侧价格区上下留白：底部留给成交量柱
  var MT=HAS_VOL?0.08:0.08, MB=HAS_VOL?0.28:0.08;
  var IS_CN=${if (isCnHk) "true" else "false"};
  var ISINTRADAY=${if (isIntraday) "true" else "false"};
  var UP='${pal.upL}', DN='${pal.dnL}';
  var raw=[$rawJs];
  var MARKERS=[$markersJs];
  var TM_BUY='$BUY_COL', TM_SELL='$SELL_COL';
  var TRADE_TIPS={$tradeTipsJs};
  // ── A 股日内：压缩午休的固定交易日轴（9:30–15:00）──
  var COMPRESS=${if (cnIntraday) "true" else "false"};
  var S0=$sessionStart, SB=$sessionBase, LUNCH=90, SESSION_END=241;
  function synth(t){
    if(!COMPRESS) return t;
    var off=Math.round((t-S0)/60);
    return SB+(off<=120?off:off-LUNCH+1)*60;
  }
  function synthOff(t){return Math.round((t-SB)/60);}
  function realMins(off){return off<=120?(9*60+30+off):(13*60+(off-121));}
  function clockOf(t){
    var m=realMins(synthOff(t));
    return String(Math.floor(m/60)).padStart(2,'0')+':'+String(m%60).padStart(2,'0');
  }
  function sessionLabel(t){
    var off=synthOff(t);
    if(off===120) return '11:30/13:00';
    var m=Math.round(realMins(off)/5)*5;
    return String(Math.floor(m/60)).padStart(2,'0')+':'+String(m%60).padStart(2,'0');
  }
  if(COMPRESS){
    // 只保留真实交易分钟（剔除集合竞价与午休时段）；虚拟轴上不出现重复时间点
    raw=raw.filter(function(d){var o=Math.round((d.time-S0)/60);return o>=0&&(o<=120||(o>=210&&o<=330));});
    raw.forEach(function(d){d.time=synth(d.time);});
    MARKERS.forEach(function(m){m.time=synth(m.time);});
    var tt={};Object.keys(TRADE_TIPS).forEach(function(k){tt[synth(Number(k))]=TRADE_TIPS[k];});
    TRADE_TIPS=tt;
  }
  // 昨收居中：右侧留白底部更大（成交量），返回的自动缩放区间也取不对称值，
  // 经边距缩放后的可见区间对称于 ±V、0% 恰好落在价格区中线
  function symProvider(){
    if(!COMPRESS||!(PREV>0)) return null;
    var up=0, dn=0;
    for(var si=0;si<raw.length;si++){
      var sp=(raw[si].price-PREV)/PREV*100;
      if(sp>up) up=sp;
      if(-sp>dn) dn=-sp;
    }
    var v=Math.max(up/(1-2*MT), dn/(1-2*MB), 0.1)*1.05;
    return {priceRange:{minValue:-v*(1-2*MB), maxValue:v*(1-2*MT)}};
  }
  // 盘中把轴补到 15:00（whitespace），右侧留白，走势随时间向右生长
  function tailWhitespace(){
    var out=[];
    if(!COMPRESS) return out;
    var from=raw.length?(synthOff(raw[raw.length-1].time)+1):0;
    for(var o=from;o<=SESSION_END;o++) out.push({time:SB+o*60});
    return out;
  }
  var barByTime={};raw.forEach(function(d){barByTime[d.time]=d;});
  var priceMap={};raw.forEach(function(d){priceMap[d.time]=d.price;});
  var volMap={};raw.forEach(function(d){if(d.vol!=null&&d.vol>0) volMap[d.time]=d.vol;});
  // 每根K线相对上一根收盘价的涨跌幅，用于蜡烛图悬浮提示
  var pctMap={};
  for(var pi=1;pi<raw.length;pi++){
    var prevC=raw[pi-1].price;
    if(prevC>0) pctMap[raw[pi].time]=(raw[pi].price-prevC)/prevC*100;
  }

  var el=document.getElementById('chart'), tip=document.getElementById('infobar');
  var chart=LightweightCharts.createChart(el,{
    width:el.clientWidth, height:el.clientHeight,
    layout:{background:{color:'#1e1e2e'},textColor:'#cdd6f4'},
    grid:{vertLines:{color:'#252538'},horzLines:{color:'#252538'}},
    crosshair:{mode:LightweightCharts.CrosshairMode.Normal},
    timeScale:{timeVisible:$timeVisible,secondsVisible:false,borderColor:'#3a3a5a',
      tickMarkFormatter:function(t,type){
        if(COMPRESS) return sessionLabel(t);
        var d=new Date(t*1000);
        var TM=LightweightCharts.TickMarkType;
        if(type===TM.Year) return d.getFullYear()+'年';
        if(type===TM.Month) return (d.getMonth()+1)+'月';
        if(type===TM.DayOfMonth) return (d.getMonth()+1)+'月'+d.getDate()+'日';
        return String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
      }},
    rightPriceScale:{borderColor:'#3a3a5a',
      scaleMargins:{top:MT,bottom:MB}},
    localization:{
      priceFormatter:(HAS&&!HAS_OHLC)
        ?function(p){return(p>=0?'+':'')+p.toFixed(2)+'%';}
        :function(p){return p.toFixed(3);},
      timeFormatter:function(t){
        if(COMPRESS) return clockOf(t);
        var d=new Date(t*1000);
        if(ISINTRADAY) return d.getFullYear()+'/'+(d.getMonth()+1)+'/'+d.getDate()
          +' '+String(d.getHours()).padStart(2,'0')+':'+String(d.getMinutes()).padStart(2,'0');
        return d.getFullYear()+'/'+(d.getMonth()+1)+'/'+d.getDate();
      }},
  });

  var series;
  if(HAS_OHLC){
    // 真实K线：蜡烛图，绝对价格坐标（不做涨跌幅换算，避免失真）
    // K线固定“涨红跌绿”，不随涨跌颜色方案切换（该方案仅影响普通折线/面积图）
    var CU='#ef5350', CD='#26a69a';
    series=chart.addCandlestickSeries({
      upColor:CU, downColor:CD, borderUpColor:CU, borderDownColor:CD,
      wickUpColor:CU, wickDownColor:CD, priceLineVisible:false, lastValueVisible:true,
    });
    series.setData(raw.map(function(d,i){
      var o=d.open!=null?d.open:d.price, h=d.high!=null?d.high:d.price, l=d.low!=null?d.low:d.price;
      var c=d.price, bc;
      if(c>o) bc=CU; else if(c<o) bc=CD;
      else{ var pct=i>0?(c-raw[i-1].price)/raw[i-1].price:0; bc=pct>=0?CU:CD; }
      return{time:d.time,open:o,high:Math.max(h,o,c),low:Math.min(l,o,c),close:c,
             color:bc,borderColor:bc,wickColor:bc};
    }));
    if(HAS){
      series.createPriceLine({price:PREV,color:'#666688',lineWidth:1,
        lineStyle:LightweightCharts.LineStyle.Dashed,axisLabelVisible:true,title:'$prevCloseLabel'});
    }
    // 均线 MA5 / MA10 / MA20（由设置控制）
    var MA_DEFS=${if (StockliteState.getInstance().enableChartMA) "[{n:5,color:'#f5c518'},{n:10,color:'#2196f3'},{n:20,color:'#e040fb'}]" else "[]"};
    var maSeries=MA_DEFS.map(function(def){
      var s=chart.addLineSeries({color:def.color,lineWidth:1,priceLineVisible:false,lastValueVisible:false,crosshairMarkerVisible:false});
      var maData=[];
      for(var mi=def.n-1;mi<raw.length;mi++){
        var sum=0;
        for(var mj=mi-def.n+1;mj<=mi;mj++) sum+=raw[mj].price;
        maData.push({time:raw[mi].time,value:sum/def.n});
      }
      s.setData(maData);
      return{s:s,n:def.n,color:def.color,data:maData};
    });
  } else if(HAS){
    var data=raw.map(function(d){return{time:d.time,value:(d.price-PREV)/PREV*100};});
    if(COMPRESS) data=data.concat(tailWhitespace());
    series=chart.addBaselineSeries({
      baseValue:{type:'price',price:0},
      topLineColor:UP, topFillColor1:'${pal.upF1}', topFillColor2:'${pal.upF2}',
      bottomLineColor:DN, bottomFillColor1:'${pal.dnF1}', bottomFillColor2:'${pal.dnF2}',
      lineWidth:2, priceLineVisible:false, lastValueVisible:true$symOpt,
    });
    $zeroLineJs
    series.setData(data);
  } else {
    var data=raw.map(function(d){return{time:d.time,value:d.price};});
    if(COMPRESS) data=data.concat(tailWhitespace());
    series=chart.addAreaSeries({lineColor:UP,topColor:'${pal.upF1}',bottomColor:'${pal.upF2}',
      lineWidth:2,priceLineVisible:false,lastValueVisible:true});
    series.setData(data);
  }

  // ── 日内均价线（VWAP）：与主图共用坐标（有昨收时为相对昨收的百分比）──
  var HAS_AVG=${if (hasAvg) "true" else "false"};
  var AVG_COL='#e8c547';
  var avgMap={};
  if(HAS_AVG){
    var avgSeries=chart.addLineSeries({color:AVG_COL,lineWidth:1,priceLineVisible:false,
      lastValueVisible:false,crosshairMarkerVisible:false});
    avgSeries.setData(raw.filter(function(d){return d.avg!=null;}).map(function(d){
      avgMap[d.time]=d.avg;
      return {time:d.time,value:HAS?((d.avg-PREV)/PREV*100):d.avg};
    }));
  }

  // ── 成交量柱（底部叠加层，红绿与主图涨跌色一致）──
  var volSeries=null;
  function fmtVol(v){
    if(v==null||!isFinite(v)||v<=0) return '';
    if(IS_CN){
      if(v>=1e8) return (v/1e8).toFixed(2)+'亿';
      if(v>=1e4) return (v/1e4).toFixed(2)+'万';
      return Math.round(v).toString();
    }
    if(v>=1e9) return (v/1e9).toFixed(2)+'B';
    if(v>=1e6) return (v/1e6).toFixed(2)+'M';
    if(v>=1e3) return (v/1e3).toFixed(1)+'K';
    return Math.round(v).toString();
  }
  if(HAS_VOL){
    volSeries=chart.addHistogramSeries({
      priceFormat:{type:'volume'},
      priceScaleId:'',
      priceLineVisible:false,
      lastValueVisible:false,
    });
    volSeries.priceScale().applyOptions({
      scaleMargins:{top:0.74,bottom:0},
    });
    volSeries.setData(raw.map(function(d,i){
      var v=(d.vol!=null&&d.vol>0)?d.vol:0;
      var col;
      if(HAS_OHLC){
        var o=d.open!=null?d.open:d.price;
        col=d.price>=o?'#ef5350':'#26a69a';
      } else if(HAS){
        col=d.price>=PREV?UP:DN;
      } else {
        col=(i>0&&d.price<raw[i-1].price)?DN:UP;
      }
      return {time:d.time,value:v,color:col};
    }));
  }

  (function(){
    var INIT_BARS=$initBars;
    if(INIT_BARS>0&&raw.length>INIT_BARS){
      chart.timeScale().setVisibleRange({
        from:raw[raw.length-INIT_BARS].time,
        to:raw[raw.length-1].time
      });
    } else {
      chart.timeScale().fitContent();
    }
  })();

  chart.subscribeCrosshairMove(function(p){
    if(!p.point||!p.time){tip.innerHTML='';return;}
    var sd=p.seriesData&&p.seriesData.get(series);
    if(!sd){tip.innerHTML='';return;}
    var dt=new Date(p.time*1000);
    var ts=COMPRESS
      ?clockOf(p.time)
      :(ISINTRADAY
        ?(String(dt.getHours()).padStart(2,'0')+':'+String(dt.getMinutes()).padStart(2,'0'))
        :(dt.getFullYear()+'-'+String(dt.getMonth()+1).padStart(2,'0')+'-'+String(dt.getDate()).padStart(2,'0')));
    if(HAS_OHLC){
      var pct=pctMap[p.time];
      var col=sd.close>sd.open?CU:(sd.close<sd.open?CD:(pct!=null&&pct<0?CD:CU));
      var pctTxt=(pct!=null)?('&nbsp;&nbsp;'+(pct>=0?'+':'')+pct.toFixed(2)+'%'):'';
      var maTxt='';
      if(typeof maSeries!=='undefined'){
        maSeries.forEach(function(ma){
          var idx=-1;
          for(var mi=0;mi<ma.data.length;mi++){if(ma.data[mi].time===p.time){idx=mi;break;}}
          if(idx>=0) maTxt+='&nbsp;&nbsp;<span style="color:'+ma.color+'">MA'+ma.n+' '+ma.data[idx].value.toFixed(3)+'</span>';
        });
      }
      tip.innerHTML='<span style="color:#888aaa">'+ts+'</span>'
        +'&nbsp;&nbsp;<b style="color:'+col+'">'+pctTxt.trim()+'</b>'
        +'&nbsp;&nbsp;<span style="color:#cdd6f4">$lblOpen <b style="color:'+col+'">'+sd.open.toFixed(3)+'</b>'
        +'&nbsp;$lblHigh <b style="color:'+col+'">'+sd.high.toFixed(3)+'</b>'
        +'&nbsp;$lblLow <b style="color:'+col+'">'+sd.low.toFixed(3)+'</b>'
        +'&nbsp;$lblClose <b style="color:'+col+'">'+sd.close.toFixed(3)+'</b></span>'
        +maTxt
        +(HAS_VOL&&volMap[p.time]?'&nbsp;&nbsp;<span style="color:#888aaa">$lblVol <b style="color:'+col+'">'+fmtVol(volMap[p.time])+'</b></span>':'')
        +(TRADE_TIPS[p.time]?'&nbsp;&nbsp;'+TRADE_TIPS[p.time]:'');
      return;
    }
    var val=sd.value!==undefined?sd.value:(sd.lowerValue!==undefined?sd.lowerValue:null);
    if(val===null){tip.innerHTML='';return;}
    var price=priceMap[p.time];
    var pct=pctMap[p.time];
    // 日内 baseline：val 已是相对昨收的涨跌幅；其他折线图：用 pctMap 计算逐 bar 涨跌幅
    var chgPct=HAS?val:pct;
    var col=chgPct!=null?(chgPct>=0?UP:DN):'#cdd6f4';
    var sign=chgPct!=null&&chgPct>=0?'+':'';
    var priceTxt=price!=null?(HAS_OHLC||HAS?price.toFixed(3):((price>=0?'+':'')+price.toFixed(2))):null;
    var avgTxt=avgMap[p.time]!=null?'&nbsp;&nbsp;<span style="color:'+AVG_COL+'">$lblAvg <b>'+avgMap[p.time].toFixed(3)+'</b></span>':'';
    tip.innerHTML='<span style="color:#888aaa">'+ts+'</span>'
      +(chgPct!=null?'&nbsp;&nbsp;<b style="color:'+col+'">'+sign+chgPct.toFixed(2)+'%</b>':'')
      +(priceTxt!=null?'&nbsp;&nbsp;<b style="color:'+col+'">'+priceTxt+'</b>':'')
      +avgTxt
      +(HAS_VOL&&volMap[p.time]?'&nbsp;&nbsp;<span style="color:#888aaa">$lblVol <b style="color:'+col+'">'+fmtVol(volMap[p.time])+'</b></span>':'')
      +(TRADE_TIPS[p.time]?'&nbsp;&nbsp;'+TRADE_TIPS[p.time]:'');
  });

  // ── 可见区间最高/最低价标注 ──────────────────────────────────────────
  var hiEl=document.getElementById('hi'), loEl=document.getElementById('lo');

  function updateHiLo(){
    var lr=chart.timeScale().getVisibleLogicalRange();
    if(!lr) return;
    var from=Math.max(0,Math.floor(lr.from)), to=Math.min(raw.length-1,Math.ceil(lr.to));
    var hiVal=-Infinity, loVal=Infinity, hiTime=0, loTime=0;
    for(var i=from;i<=to;i++){
      var d=raw[i];
      var h=d.high!=null?d.high:d.price, l=d.low!=null?d.low:d.price;
      if(HAS_OHLC){ if(h>hiVal){hiVal=h;hiTime=d.time;} if(l<loVal){loVal=l;loTime=d.time;} }
      else{ if(d.price>hiVal){hiVal=d.price;hiTime=d.time;} if(d.price<loVal){loVal=d.price;loTime=d.time;} }
    }
    if(!isFinite(hiVal)||!isFinite(loVal)||hiVal===loVal){hiEl.style.display='none';loEl.style.display='none';return;}

    function place(labelEl, val, time, isHi){
      // baseline series 用百分比坐标，area/candle 用绝对价格坐标
      var coordVal=(HAS&&!HAS_OHLC)?((val-PREV)/PREV*100):val;
      var y=series.priceToCoordinate(coordVal);
      var x=chart.timeScale().timeToCoordinate(time);
      if(y==null||x==null){labelEl.style.display='none';return;}
      var col=isHi?'#ef5350':'#26a69a';
      labelEl.textContent=val.toFixed(3);
      labelEl.style.color=col;
      labelEl.style.background='rgba(20,20,36,.85)';
      labelEl.style.border='1px solid '+col;
      labelEl.style.display='block';
      var lw=labelEl.offsetWidth||44, lh=labelEl.offsetHeight||16;
      var priceAxisW=62;
      var cx=Math.min(Math.max(x-lw/2, 2), el.clientWidth-priceAxisW-lw-2);
      labelEl.style.left=cx+'px';
      labelEl.style.top=(isHi?y-lh-4:y+4)+'px';
    }
    place(hiEl, hiVal, hiTime, true);
    place(loEl, loVal, loTime, false);
  }

  chart.timeScale().subscribeVisibleLogicalRangeChange(updateHiLo);
  updateHiLo();

  // ── 买卖点标记：字母标签 + 竖直短线指向对应 K 线（买入在下、卖出在上）──
  var TM_GAP=2, TM_LEN=12;
  var tmEls=MARKERS.map(function(m){
    var col=m.type==='BUY'?TM_BUY:TM_SELL;
    var ln=document.createElement('div');ln.className='tm-line';ln.style.background=col;
    var lb=document.createElement('div');lb.className='tm-lbl';lb.style.background=col;lb.textContent=m.text;
    el.appendChild(ln);el.appendChild(lb);
    return {m:m,ln:ln,lb:lb};
  });
  function updateTradeMarkers(){
    tmEls.forEach(function(o){
      var m=o.m,d=barByTime[m.time];
      var x=chart.timeScale().timeToCoordinate(m.time);
      var hide=function(){o.ln.style.display='none';o.lb.style.display='none';};
      if(!d||x==null){hide();return;}
      // 可视范围外的 bar 返回的是视口外坐标（非 null），越界直接隐藏，避免标签贴边假显示
      var priceAxisW=62;
      if(x<2||x>el.clientWidth-priceAxisW-2){hide();return;}
      var buy=m.type==='BUY';
      var anchor=buy?(d.low!=null?d.low:d.price):(d.high!=null?d.high:d.price);
      var coord=(HAS&&!HAS_OHLC)?((anchor-PREV)/PREV*100):anchor;
      var y=series.priceToCoordinate(coord);
      if(y==null){hide();return;}
      o.lb.style.display='block';
      var lw=o.lb.offsetWidth||16, lh=o.lb.offsetHeight||14;
      var lx=Math.min(Math.max(x-lw/2,2),el.clientWidth-priceAxisW-lw-2);
      var x2=Math.round(x), ly, lineTop, lineH;
      if(buy){
        ly=Math.min(y+TM_GAP+TM_LEN,el.clientHeight-lh-2);
        lineTop=y+TM_GAP; lineH=Math.max(ly-lineTop,0);
      }else{
        ly=Math.max(y-TM_GAP-TM_LEN-lh,2);
        lineTop=ly+lh; lineH=Math.max(y-TM_GAP-lineTop,0);
      }
      o.lb.style.left=lx+'px'; o.lb.style.top=ly+'px';
      o.ln.style.left=x2+'px'; o.ln.style.top=lineTop+'px'; o.ln.style.height=lineH+'px';
      o.ln.style.display=lineH>0?'block':'none';
    });
  }
  chart.timeScale().subscribeVisibleLogicalRangeChange(updateTradeMarkers);
  updateTradeMarkers();
  // 结算兜底：加载初期的 range 事件可能落在布局过渡态（宽度未定/fitContent 前后），
  // 若最后一个事件恰好把标记误判为视口外且再无后续事件，标记会一直隐藏；延迟重算一次消除该竞态
  setTimeout(function(){ updateHiLo(); updateTradeMarkers(); }, 400);

  new ResizeObserver(function(){
    chart.applyOptions({width:el.clientWidth,height:el.clientHeight});
    updateHiLo();
    updateTradeMarkers();
  }).observe(el);
})();
</script></body></html>"""
    }
}
