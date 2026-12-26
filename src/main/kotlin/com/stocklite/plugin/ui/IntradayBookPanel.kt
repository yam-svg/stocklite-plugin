package com.stocklite.plugin.ui

import com.stocklite.plugin.service.ChartDataService.ChartPoint
import com.stocklite.plugin.service.IntradayLiveSeries
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.ui.common.BookCaptionView
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.IntradayHover
import com.stocklite.plugin.ui.common.MiniIntradayChart
import com.stocklite.plugin.ui.common.OrderBookView
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.util.L10n
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.UIManager

/**
 * 股票行内「分时盘口」：左侧分时图，右侧五档盘口，顶部现价/涨跌幅/量额/行情时间。
 * 自身不拉数据；由 StockPanel 的轮询器推入快照，基准分时在展开时加载。
 */
class IntradayBookPanel : JPanel(BorderLayout()) {

    companion object {
        const val PANEL_HEIGHT = 198
        /** 低于该宽度时分时图与五档改为上下排布，避免五档把曲线区挤到几十像素 */
        private const val NARROW_WIDTH = 460
        private val CN_ZONE = ZoneId.of("Asia/Shanghai")
        private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
    }

    private val chart = MiniIntradayChart()
    private val book  = OrderBookView()

    private val priceLabel = JLabel("--").apply { font = font.deriveFont(Font.BOLD, 15f) }
    private val pctLabel   = JLabel("--").apply { font = font.deriveFont(Font.BOLD, 12f) }
    private val infoLabel  = JLabel("").apply { foreground = mutedColor() }
    private val timeLabel  = JLabel("").apply { foreground = mutedColor() }
    private val freqLabel  = JLabel("").apply { foreground = mutedColor() }
    private val sepLabel   = JLabel("│").apply { foreground = mutedColor() }
    /** 五档列表头：放在顶部行、五档列正上方，与数值列同宽对齐 */
    private val captionView = BookCaptionView()

    private val bookWrap = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = BorderFactory.createEmptyBorder(0, 8, 0, 0)
        preferredSize = Dimension(180, 0)
        add(book, BorderLayout.CENTER)
    }
    private val body = JPanel(BorderLayout())
    private var narrowMode = false
    private lateinit var headerBar: JPanel

    private var quote: StockQuote? = null
    private var base: List<ChartPoint>? = null
    private var hover: IntradayHover? = null
    private var baseFailed = false
    private var freqSec = 3
    private var paused = false

    /** 集合竞价采样：时间（秒）、撮合价、增量匹配量（手）；仅竞价窗口内累积 */
    private data class AuctionSample(val time: Long, val price: Double, val lots: Double)
    private val auctionSamples = mutableListOf<AuctionSample>()
    private var auctionLastQuoteMs = 0L
    private var auctionLastCumLots = 0.0
    private var auctionStarted = false

    /** 展开中的行进入新交易日时通知 StockPanel 重载基准（内部做冷却） */
    var onBaseStale: (() -> Unit)? = null

    init {
        background = UIManager.getColor("Table.background") ?: background
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0,
                UIManager.getColor("Separator.separatorColor") ?: Color.GRAY),
            BorderFactory.createEmptyBorder(2, 8, 2, 8)
        )
        preferredSize = Dimension(0, PANEL_HEIGHT)

        val headerLeft = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            add(priceLabel); add(pctLabel)
            add(sepLabel)
            add(infoLabel); add(timeLabel); add(freqLabel)
        }
        // 右端为五档表头（与五档列等宽对齐）；收起通过右键菜单操作
        val header = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(headerLeft, BorderLayout.CENTER)
            add(captionView, BorderLayout.EAST)
        }
        headerBar = header

        body.isOpaque = false
        body.add(chart, BorderLayout.CENTER)
        body.add(bookWrap, BorderLayout.EAST)
        chart.onHoverChanged = { h ->
            hover = h
            refreshHeader()
        }

        add(header, BorderLayout.NORTH)
        add(body, BorderLayout.CENTER)

        updateFreqLabel()

        // 宽度变化时切换布局：宽→图左五档右；窄→图在上、五档双栏在下
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = applyResponsive(width)
        })
    }

    private fun applyResponsive(w: Int) {
        if (w <= 0) return
        val narrow = w < NARROW_WIDTH
        if (narrow != narrowMode) {
            narrowMode = narrow
            book.setCompact(narrow)
            body.removeAll()
            if (narrow) {
                bookWrap.border = BorderFactory.createEmptyBorder(4, 0, 0, 0)
                bookWrap.preferredSize = Dimension(0, OrderBookView.COMPACT_HEIGHT)
                body.add(chart, BorderLayout.CENTER)
                body.add(bookWrap, BorderLayout.SOUTH)
            } else {
                bookWrap.border = BorderFactory.createEmptyBorder(0, 8, 0, 0)
                bookWrap.preferredSize = Dimension(180, 0)
                body.add(chart, BorderLayout.CENTER)
                body.add(bookWrap, BorderLayout.EAST)
            }
            body.revalidate()
            body.repaint()
        }
        // 表头按宽度逐级精简，避免 FlowLayout 换行把面板撑出固定高度
        timeLabel.isVisible = !narrow && w >= 640
        infoLabel.isVisible = if (narrow) w >= 400 else w >= 540
        sepLabel.isVisible = infoLabel.isVisible
        freqLabel.isVisible = w >= 340
        captionView.isVisible = !narrow
        headerBar.revalidate()
    }

    fun setFrequency(sec: Int) {
        freqSec = sec
        updateFreqLabel()
    }

    fun setPaused(p: Boolean) {
        paused = p
        updateFreqLabel()
    }

    fun setQuote(q: StockQuote?) {
        if (q != null) {
            val prev = quote
            // 静默刷新与 5 秒列表刷新可能交叉返回，丢弃时间戳倒退的旧帧
            if (prev != null && q.quoteTime > 0 && prev.quoteTime > 0 && q.quoteTime < prev.quoteTime) return
        }
        quote = q
        if (q != null) collectAuctionSample(q)
        rebuild()
    }

    fun setBase(points: List<ChartPoint>?) {
        base = points
        baseFailed = points == null
        rebuild()
    }

    fun hasBase(): Boolean = base?.isNotEmpty() == true

    fun applyLanguage() {
        captionView.repaint()
        updateFreqLabel()
        rebuild()
    }

    private fun updateFreqLabel() {
        freqLabel.text = if (paused) L10n.lblBookPaused else L10n.lblBookFreq(freqSec)
    }

    private fun rebuild() {
        val q = quote
        if (q == null) {
            chart.setSeries(emptyList(), 0.0, L10n.lblIntradayLoading)
            book.setData(null, 0.0)
            return
        }
        refreshHeader()
        book.setData(q.book, q.prevClose)

        val prev = q.prevClose.takeIf { it > 0 }
            ?: base?.firstOrNull()?.prec?.takeIf { it > 0 } ?: 0.0
        if (renderAuctionIfNeeded(prev)) return

        val pts = base
        if (pts == null || pts.isEmpty()) {
            chart.setSeries(emptyList(), q.prevClose,
                if (baseFailed) L10n.lblIntradayFailed else L10n.lblIntradayLoading)
            return
        }
        val qSec = q.quoteTime / 1000
        if (q.quoteTime > 0 && IntradayLiveSeries.dayKey(qSec) != IntradayLiveSeries.dayKey(pts.last().time)) {
            val placeholder = if (MarketDataService.isInAStockAuction()) L10n.lblAuctionNewDay else L10n.lblIntradayNewDay
            chart.setSeries(emptyList(), q.prevClose, placeholder)
            onBaseStale?.invoke()
            return
        }
        if (q.quoteTime <= 0) {
            // 无交易所时间（停牌/源缺字段）时不做实时拼接，只展示基准
            chart.setSeries(pts, prev, null)
            return
        }
        val merged = IntradayLiveSeries.merge(
            pts, q.price, prev, q.volumeShares, q.amountYuan, q.quoteTime)
        chart.setSeries(merged, prev, null)
    }

    /** 竞价窗口内累积腾讯竞价快照；过滤非当日、非竞价时段与新浪回退的昨收帧 */
    private fun collectAuctionSample(q: StockQuote) {
        if (!MarketDataService.isInAStockAuction() || q.quoteTime <= 0 || q.price <= 0) return
        val zdt = Instant.ofEpochMilli(q.quoteTime).atZone(CN_ZONE)
        val today = Instant.ofEpochMilli(System.currentTimeMillis()).atZone(CN_ZONE).toLocalDate()
        if (zdt.toLocalDate() != today) return
        val hm = zdt.hour * 60 + zdt.minute
        if (hm < 9 * 60 + 15 || hm >= 9 * 60 + 30) return
        if (q.quoteTime <= auctionLastQuoteMs) return
        // 面板常驻到新交易日时，先丢弃上一交易日的残留采样
        val dayKey = IntradayLiveSeries.dayKey(q.quoteTime / 1000)
        if (auctionSamples.firstOrNull()?.let { IntradayLiveSeries.dayKey(it.time) } != dayKey) resetAuction()
        // 首帧必须来自竞价源：9:15–9:25 带 isAuction 标记；9:25–9:30 定格帧无标记，
        // 以有撮合量放行，避免把新浪竞价期「现价 0 → 昨收」的回退帧当成竞价点
        if (!auctionStarted) {
            if (!q.isAuction && (q.volumeShares ?: 0) <= 0) return
            auctionStarted = true
        }

        // 匹配量优先取竞价专用字段（手），回退累计成交量折算；9:25 前 f[6] 为 0，必须走专用字段
        val cumLots = q.auctionMatchLots?.toDouble()?.takeIf { it > 0 }
            ?: (q.volumeShares?.toDouble()?.takeIf { it > 0 }?.let { it / 100.0 }) ?: 0.0
        val lots = (cumLots - auctionLastCumLots).coerceAtLeast(0.0)
        if (cumLots > 0) auctionLastCumLots = cumLots
        auctionLastQuoteMs = q.quoteTime
        // 9:25 定格后的行情时间仍可能落在 9:25:0x：统一钳到 9:25，避免点落在固定轴之外
        val t = minOf(q.quoteTime / 1000, auctionBounds().second)
        val last = auctionSamples.lastOrNull()
        if (last != null && t <= last.time) {
            auctionSamples[auctionSamples.size - 1] = last.copy(price = q.price, lots = last.lots + lots)
        } else {
            auctionSamples.add(AuctionSample(t, q.price, lots))
        }
    }

    /** 当日 9:15 / 9:25 的 epoch 秒，作为竞价图固定轴 */
    private fun auctionBounds(): Pair<Long, Long> {
        val day = Instant.ofEpochMilli(System.currentTimeMillis()).atZone(CN_ZONE).toLocalDate()
        return day.atTime(9, 15).atZone(CN_ZONE).toEpochSecond() to
            day.atTime(9, 25).atZone(CN_ZONE).toEpochSecond()
    }

    private fun resetAuction() {
        auctionSamples.clear()
        auctionLastQuoteMs = 0L
        auctionLastCumLots = 0.0
        auctionStarted = false
    }

    /**
     * 竞价期用采样点画独立竞价图；9:25 定格后保留，直到当日分钟线出现才切回常规分时，
     * 避免 9:30 一过就闪回上一交易日的曲线。返回 true 表示分时图已由竞价分支接管。
     */
    private fun renderAuctionIfNeeded(prev: Double): Boolean {
        if (auctionSamples.isEmpty()) return false
        val today = IntradayLiveSeries.dayKey(System.currentTimeMillis() / 1000)
        val sampleDay = auctionSamples.firstOrNull()?.let { IntradayLiveSeries.dayKey(it.time) }
        if (sampleDay != today) {
            resetAuction()
            return false
        }
        if (!MarketDataService.isInAStockAuction()) {
            val baseToday = base?.lastOrNull()?.let { IntradayLiveSeries.dayKey(it.time) == today } ?: false
            // 竞价窗口已结束且今日分钟线到位：清空采样，交回常规分时链路
            if (baseToday) {
                resetAuction()
                return false
            }
        }
        val (start, end) = auctionBounds()
        val pts = auctionSamples.map { s ->
            ChartPoint(s.time, s.price, s.price, s.price, s.price,
                s.lots * 100.0, Double.NaN, prev)
        }
        chart.setSeries(pts, prev, null, start, end)
        return true
    }

    /** 头部随悬浮状态切换：有悬浮点显示悬浮点行情，鼠标移出恢复实时行情 */
    private fun refreshHeader() {
        val q = quote ?: return
        val h = hover
        if (h == null) updateHeader(q) else updateHoverHeader(h, q)
    }

    private fun updateHoverHeader(h: IntradayHover, q: StockQuote) {
        val p = h.point
        priceLabel.text = if (p.value > 0) Fmt.price(p.value) else "--"
        val prev = baselinePrevClose(q)
        val pct = if (prev > 0) (p.value - prev) / prev * 100 else null
        pctLabel.text = if (pct != null) String.format(Locale.ROOT, "%+.2f%%", pct) else "--"
        applyQuoteColor(pct)
        val avg = if (p.hasAvg) Fmt.price(p.avg) else "--"
        val vol = if (p.hasVolume) {
            String.format(Locale.ROOT, "%.0f%s", p.volume / 100, if (L10n.isEn()) " lots" else "手")
        } else "--"
        infoLabel.text = "${L10n.chartAvg} $avg   ${L10n.detailVolShort} $vol"
        timeLabel.text = h.clock
    }

    private fun baselinePrevClose(q: StockQuote): Double =
        q.prevClose.takeIf { it > 0 }
            ?: base?.firstOrNull()?.prec?.takeIf { it > 0 } ?: 0.0

    private fun applyQuoteColor(pct: Double?) {
        val scheme = com.stocklite.plugin.state.StockliteState.getInstance().colorScheme
        val color = when {
            pct == null || pct == 0.0 -> null
            pct > 0 -> QuoteRenderer.positiveColor(scheme)
            else -> QuoteRenderer.negativeColor(scheme)
        } ?: UIManager.getColor("Label.foreground")
        priceLabel.foreground = color
        pctLabel.foreground = color
    }

    private fun updateHeader(q: StockQuote) {
        priceLabel.text = if (q.price > 0) Fmt.price(q.price) else "--"
        pctLabel.text = String.format(Locale.ROOT, "%+.2f%%", q.changePercent)
        applyQuoteColor(q.changePercent)

        val vol = fmtLots(q.volumeShares)
        val amt = fmtAmount(q.amountYuan)
        // 竞价期「量」本身即累计匹配量，这里只补「未匹配」；方向按买方/卖方标注
        val auctionInfo = q.auctionUnmatchedLots?.takeIf { it != 0L }?.let { u ->
            val dir = if (u > 0) L10n.auctionBuy else L10n.auctionSell
            "  ${L10n.auctionUnmatched} $dir${fmtLots(kotlin.math.abs(u) * 100L)}"
        } ?: ""
        infoLabel.text = "${L10n.detailVolShort} $vol   ${L10n.detailAmtShort} $amt$auctionInfo"
        timeLabel.text = if (q.quoteTime > 0)
            Instant.ofEpochMilli(q.quoteTime).atZone(CN_ZONE).format(TIME_FMT) else ""
    }

    private fun fmtLots(shares: Long?): String {
        if (shares == null || shares <= 0) return "--"
        val lots = shares / 100.0
        return when {
            lots >= 1e8 -> String.format(Locale.ROOT, "%.2f亿手", lots / 1e8)
            lots >= 1e4 -> String.format(Locale.ROOT, "%.2f万手", lots / 1e4)
            else -> String.format(Locale.ROOT, "%.0f手", lots)
        }
    }

    private fun fmtAmount(yuan: Double?): String {
        if (yuan == null || yuan <= 0) return "--"
        return when {
            yuan >= 1e8 -> String.format(Locale.ROOT, "%.2f亿", yuan / 1e8)
            yuan >= 1e4 -> String.format(Locale.ROOT, "%.2f万", yuan / 1e4)
            else -> String.format(Locale.ROOT, "%.0f", yuan)
        }
    }

    private fun mutedColor() = UIManager.getColor("Label.disabledForeground")
        ?: UIManager.getColor("Label.foreground")
}
