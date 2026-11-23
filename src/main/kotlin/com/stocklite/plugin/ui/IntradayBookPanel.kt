package com.stocklite.plugin.ui

import com.stocklite.plugin.service.ChartDataService.ChartPoint
import com.stocklite.plugin.service.IntradayLiveSeries
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.state.StockQuote
import com.stocklite.plugin.ui.common.BookCaptionView
import com.stocklite.plugin.ui.common.Fmt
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
    private var baseFailed = false
    private var freqSec = 3
    private var paused = false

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
        updateHeader(q)
        book.setData(q.book, q.prevClose)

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
        val prev = q.prevClose.takeIf { it > 0 } ?: pts.first().prec
        if (q.quoteTime <= 0) {
            // 无交易所时间（停牌/源缺字段）时不做实时拼接，只展示基准
            chart.setSeries(pts, prev, null)
            return
        }
        val merged = IntradayLiveSeries.merge(
            pts, q.price, prev, q.volumeShares, q.amountYuan, q.quoteTime)
        chart.setSeries(merged, prev, null)
    }

    private fun updateHeader(q: StockQuote) {
        priceLabel.text = if (q.price > 0) Fmt.price(q.price) else "--"
        pctLabel.text = String.format(Locale.ROOT, "%+.2f%%", q.changePercent)
        val color = when {
            q.changePercent > 0 -> QuoteRenderer.positiveColor(com.stocklite.plugin.state.StockliteState.getInstance().colorScheme)
            q.changePercent < 0 -> QuoteRenderer.negativeColor(com.stocklite.plugin.state.StockliteState.getInstance().colorScheme)
            else -> null
        } ?: UIManager.getColor("Label.foreground")
        priceLabel.foreground = color
        pctLabel.foreground = color

        val vol = fmtLots(q.volumeShares)
        val amt = fmtAmount(q.amountYuan)
        infoLabel.text = "${L10n.detailVolShort} $vol   ${L10n.detailAmtShort} $amt"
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
