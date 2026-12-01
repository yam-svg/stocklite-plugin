package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ui.DialogWrapper
import com.stocklite.plugin.service.MarketDataService
import com.stocklite.plugin.state.StockBoard
import com.stocklite.plugin.state.StockDetail
import com.stocklite.plugin.state.StockFundFlow
import com.stocklite.plugin.state.StockFundFlowTrend
import com.stocklite.plugin.state.StockFundInfo
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.Fmt
import com.stocklite.plugin.ui.common.FundFlowTrendChart
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.StealthName
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.Arc2D
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.swing.Action
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.border.AbstractBorder
import javax.swing.border.EmptyBorder

/**
 * A 股股票详情（非模态）。打开即拉取最新快照，不订阅定时刷新。
 * 同一实例可通过 reload() 切换标的；窗口销毁时通过 onClosed 通知调用方释放引用。
 */
class StockDetailDialog(
    initialSymbol: String,
    initialName: String,
    private val onClosed: () -> Unit
) : DialogWrapper(false) {

    private var symbol = initialSymbol
    private var displayName = initialName
    private var loadSeq = 0
    private var closed = false

    private val cards = JPanel(CardLayout())
    private lateinit var contentPanel: JPanel
    private var fittedFundMode: Boolean? = null

    // ── 头部 ─────────────────────────────────────────────────────────────
    private val nameLabel = dimLabel("", 12f)
    private val priceLabel = JLabel("--").apply { font = font.deriveFont(Font.BOLD, 34f) }
    private val changeLabel = JLabel("").apply { font = font.deriveFont(Font.PLAIN, 14f) }
    private val hHigh   = statValue()
    private val hOpen   = statValue()
    private val hVolume = statValue()
    private val hLow    = statValue()
    private val hTurn   = statValue()
    private val hAmount = statValue()

    // ── 盘口信息 ─────────────────────────────────────────────────────────
    private val oHigh        = valueLabel()
    private val oOpen        = valueLabel()
    private val oLow         = valueLabel()
    private val oPrev        = valueLabel()
    private val oVolume      = valueLabel()
    private val oTurn        = valueLabel()
    private val oAmount      = valueLabel()
    private val oAmp         = valueLabel()
    private val oPeStatic    = valueLabel()
    private val oEps         = valueLabel()
    private val oPeTtm       = valueLabel()
    private val oBps         = valueLabel()
    private val oFloatShares = valueLabel()
    private val oTotalCap    = valueLabel()
    private val oFloatCap    = valueLabel()
    private val oPb          = valueLabel()

    // ── 场内基金（ETF/LOF）字段 ───────────────────────────────────────────
    private val fHigh    = valueLabel()
    private val fOpen    = valueLabel()
    private val fLow     = valueLabel()
    private val fPrev    = valueLabel()
    private val fVolume  = valueLabel()
    private val fAmp     = valueLabel()
    private val fNavUnit = valueLabel()
    private val fShares  = valueLabel()
    private val fNavCum  = valueLabel()
    private val fIopv    = valueLabel()
    private val fPremium = valueLabel()
    private val gridHost = JPanel(BorderLayout())
    private lateinit var stockGrid: JPanel
    private lateinit var fundGrid: JPanel

    // ── 盘后 ─────────────────────────────────────────────────────────────
    private val afterPanel  = JPanel(FlowLayout(FlowLayout.LEFT, 16, 0))
    private val afterTitle  = JLabel("").apply { font = font.deriveFont(Font.BOLD, 13f) }
    private val afterPrice  = JLabel("")
    private val afterVolume = JLabel("")
    private val afterAmount = JLabel("")

    // ── 相关板块 ─────────────────────────────────────────────────────────
    private val boardsRow   = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0))
    private val boardsPanel = JPanel(BorderLayout(0, 6)).apply {
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(1, 0, 0, 0,
                UIManager.getColor("Separator.foreground") ?: Color.GRAY),
            EmptyBorder(8, 0, 0, 0)
        )
        add(JLabel(L10n.detailBoards).apply { font = font.deriveFont(Font.BOLD, 13f) },
            BorderLayout.NORTH)
        add(boardsRow, BorderLayout.CENTER)
        isVisible = false
    }

    // ── 资金博弈 ─────────────────────────────────────────────────────────
    private var activeFlow = false
    private val flowCards  = JPanel(CardLayout())
    private val flowHeadline = JLabel("").apply { font = font.deriveFont(Font.BOLD, 19f) }
    private val flowShareLine = JLabel("").apply {
        font = font.deriveFont(Font.PLAIN, 13f)
        foreground = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
    }
    private val flowMainIn    = FlowBlock(L10n.flowMainIn, alignRight = true)
    private val flowMainOut   = FlowBlock(L10n.flowMainOut)
    private val flowRetailIn  = FlowBlock(L10n.flowRetailIn, alignRight = true)
    private val flowRetailOut = FlowBlock(L10n.flowRetailOut)
    private val donut = DonutChart()
    // 分时资金趋势：环形图下方追加，数据缺失（港股/美股/无分时源）时整块隐藏
    private val flowChart = FundFlowTrendChart()
    private val flowChartHost = JPanel(BorderLayout()).apply {
        isOpaque = false
        isVisible = false
        add(flowChart, BorderLayout.CENTER)
    }
    /** 已请求过分时趋势的加载序号，避免反复点击 Tab 重复拉取 */
    private var trendSeq = -1
    private var lastTrend: StockFundFlowTrend? = null
    /** 为容纳分时图而撑高窗口前的 (原高度, 撑高后高度)；用户未手动改高度时缩回 */
    private var chartResize: Pair<Int, Int>? = null

    // ── Tab 切换 ─────────────────────────────────────────────────────────
    private val quoteTab = TabLabel(L10n.detailTabQuote) { selectTab(false) }
    private val flowTab  = TabLabel(L10n.detailTabFlow) { selectTab(true) }
    // BoxLayout 而非 FlowLayout：后者在左对齐时首个组件还会额外加 hgap，tab 与下方内容错开 18px
    private val tabBar = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.X_AXIS)
        border = EmptyBorder(8, 16, 4, 16)
        add(quoteTab)
        add(Box.createHorizontalStrut(18))
        add(flowTab)
        isVisible = false
    }

    // ── 底部 ─────────────────────────────────────────────────────────────
    private val refreshBtn  = JButton("↻ ${L10n.btnRefresh}")
    private val retryBtn    = JButton(L10n.btnRetry)
    private val updatedLabel = dimLabel("", 11f)
    private val sourceLabel  = dimLabel("", 10f)

    init {
        title = L10n.dlgStockDetailTitle(StealthName.display(displayName), symbol)
        isModal = false
        isResizable = true
        init()

        refreshBtn.addActionListener { load() }
        retryBtn.addActionListener { load() }
        window?.addWindowListener(object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent?) = notifyClosed()
        })
        load()
    }

    override fun createCenterPanel(): JComponent {
        val loadingPanel = JPanel(GridBagLayout()).apply {
            add(JLabel(L10n.detailLoading).apply { font = font.deriveFont(Font.PLAIN, 13f) })
        }

        val errorPanel = JPanel(GridBagLayout()).apply {
            add(JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(JLabel(L10n.detailLoadFailed).apply {
                    alignmentX = Component.CENTER_ALIGNMENT
                    font = font.deriveFont(Font.PLAIN, 13f)
                })
                add(Box.createVerticalStrut(10))
                add(retryBtn.apply { alignmentX = Component.CENTER_ALIGNMENT })
            })
        }

        cards.add(loadingPanel, "loading")
        cards.add(errorPanel, "error")
        cards.add(buildDataPanel(), "data")
        cards.add(buildFlowPanel(), "flow")
        showCard("loading")
        quoteTab.selected = true

        contentPanel = JPanel(BorderLayout()).apply {
            preferredSize = Dimension(600, 592)
            add(tabBar, BorderLayout.NORTH)
            add(cards, BorderLayout.CENTER)
        }
        return contentPanel
    }

    /**
     * 首次拿到数据后按内容实际高度收紧窗口（股票 8 行 / 基金 6 行差异明显），
     * 仅在股票/基金类型切换时调整一次，不覆盖用户手动拉伸的尺寸。
     */
    private fun fitHeight(isFund: Boolean) {
        if (fittedFundMode == isFund) return
        fittedFundMode = isFund
        val w = window ?: return
        if (!w.isShowing) return
        contentPanel.preferredSize = null
        contentPanel.revalidate()
        contentPanel.preferredSize = Dimension(600, contentPanel.preferredSize.height)
        val keepWidth = maxOf(w.width, 600)
        w.pack()
        if (w.width != keepWidth) w.size = Dimension(keepWidth, w.height)
    }

    private fun buildFlowPanel(): JComponent {
        // 「主力散户博弈」标题与 Tab 重复，去掉后只留结论与占比；口径说明挂到标题悬浮提示
        flowHeadline.toolTipText = L10n.flowTitleTip
        val header = JPanel(BorderLayout(0, 4)).apply {
            isOpaque = false
            add(flowHeadline, BorderLayout.CENTER)
            add(flowShareLine, BorderLayout.SOUTH)
        }

        val leftCol = flowColumn(flowMainOut, flowRetailOut)
        val rightCol = flowColumn(flowMainIn, flowRetailIn)
        // 三列布局：左右各占一半留白，环形图始终居中；列随行高伸展，块内文字自行贴边
        val center = JPanel(GridBagLayout()).apply {
            isOpaque = false
            val c = GridBagConstraints().apply {
                gridy = 0
                weightx = 1.0
                weighty = 1.0
                fill = GridBagConstraints.BOTH
            }
            c.gridx = 0; c.anchor = GridBagConstraints.WEST; add(leftCol, c)
            c.gridx = 1; c.weightx = 0.0; c.fill = GridBagConstraints.NONE
            c.insets = Insets(0, 24, 0, 24); add(donut, c)
            c.gridx = 2; c.weightx = 1.0; c.fill = GridBagConstraints.BOTH
            c.insets = Insets(0, 0, 0, 0); c.anchor = GridBagConstraints.EAST; add(rightCol, c)
        }

        // 纵向三行：标题 / 环形图区 / 分时图。分时图所在行吃掉卡片剩余高度，
        // 切到资金 Tab 时不会在图表下方留出空白，同时图表高度随窗口伸缩
        val body = JPanel(GridBagLayout()).apply {
            isOpaque = false
            border = EmptyBorder(4, 0, 0, 0)
            val c = GridBagConstraints().apply {
                gridx = 0
                weightx = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.NORTHWEST
            }
            c.gridy = 0; add(header, c)
            c.gridy = 1; add(center, c)
            c.gridy = 2
            c.weighty = 1.0
            c.fill = GridBagConstraints.BOTH
            c.insets = Insets(14, 0, 0, 0)
            add(flowChartHost, c)
        }
        val empty = JPanel(GridBagLayout()).apply {
            isOpaque = false
            add(JLabel(L10n.flowEmpty).apply { font = font.deriveFont(Font.PLAIN, 13f) })
        }
        val loading = JPanel(GridBagLayout()).apply {
            isOpaque = false
            add(JLabel(L10n.flowLoading).apply {
                font = font.deriveFont(Font.PLAIN, 13f)
                foreground = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
            })
        }
        flowCards.add(body, "body")
        flowCards.add(empty, "empty")
        flowCards.add(loading, "loading")

        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = EmptyBorder(12, 16, 8, 16)
            add(flowCards, BorderLayout.CENTER)
        }
    }

    /** 资金列：主力在上、散户在下，贴着环形图上下象限；块宽随列宽，文字按左右贴边 */
    private fun flowColumn(top: FlowBlock, bottom: FlowBlock): JPanel =
        JPanel(GridBagLayout()).apply {
            isOpaque = false
            val c = GridBagConstraints().apply {
                gridx = 0
                weightx = 1.0
                weighty = 1.0
                fill = GridBagConstraints.HORIZONTAL
                anchor = GridBagConstraints.NORTHWEST
            }
            add(top, c)
            c.gridy = 1
            c.anchor = GridBagConstraints.SOUTHWEST
            add(bottom, c)
        }

    private fun buildDataPanel(): JComponent {
        val header = JPanel(BorderLayout(16, 0)).apply {
            add(JPanel(BorderLayout(0, 2)).apply {
                add(nameLabel, BorderLayout.NORTH)
                add(priceLabel, BorderLayout.CENTER)
                add(changeLabel, BorderLayout.SOUTH)
            }, BorderLayout.CENTER)
            add(JPanel(GridLayout(2, 3, 16, 4)).apply {
                preferredSize = Dimension(320, 52)
                add(statCell(L10n.detailHighShort, hHigh))
                add(statCell(L10n.detailOpenShort, hOpen))
                add(statCell(L10n.detailVolShort, hVolume))
                add(statCell(L10n.detailLowShort, hLow))
                add(statCell(L10n.detailTurnShort, hTurn))
                add(statCell(L10n.detailAmtShort, hAmount))
            }, BorderLayout.EAST)
        }

        stockGrid = JPanel(GridLayout(8, 2, 32, 10)).apply {
            add(pairCell(L10n.detailHigh, oHigh))
            add(pairCell(L10n.detailOpen, oOpen))
            add(pairCell(L10n.detailLow, oLow))
            add(pairCell(L10n.detailPrevClose, oPrev))
            add(pairCell(L10n.detailVolume, oVolume))
            add(pairCell(L10n.detailTurnoverRate, oTurn))
            add(pairCell(L10n.detailAmount, oAmount))
            add(pairCell(L10n.detailAmplitude, oAmp))
            add(pairCell(L10n.detailPeStatic, oPeStatic))
            add(pairCell(L10n.detailEps, oEps))
            add(pairCell(L10n.detailPeTtm, oPeTtm))
            add(pairCell(L10n.detailBps, oBps))
            add(pairCell(L10n.detailFloatShares, oFloatShares))
            add(pairCell(L10n.detailTotalCap, oTotalCap))
            add(pairCell(L10n.detailFloatCap, oFloatCap))
            add(pairCell(L10n.detailPb, oPb))
        }
        fundGrid = JPanel(GridLayout(6, 2, 32, 10)).apply {
            add(pairCell(L10n.detailHigh, fHigh))
            add(pairCell(L10n.detailOpen, fOpen))
            add(pairCell(L10n.detailLow, fLow))
            add(pairCell(L10n.detailPrevClose, fPrev))
            add(pairCell(L10n.detailVolume, fVolume))
            add(pairCell(L10n.detailAmplitude, fAmp))
            add(pairCell(L10n.detailNavUnit, fNavUnit))
            add(pairCell(L10n.detailNavCum, fNavCum))
            add(pairCell(L10n.detailIopv, fIopv))
            add(pairCell(L10n.detailPremium, fPremium))
            add(pairCell(L10n.detailFundShares, fShares))
        }
        gridHost.add(stockGrid, BorderLayout.CENTER)

        afterPanel.apply {
            add(afterTitle)
            add(afterPrice)
            add(afterVolume)
            add(afterAmount)
            isVisible = false
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0,
                    UIManager.getColor("Separator.foreground") ?: Color.GRAY),
                EmptyBorder(8, 0, 0, 0)
            )
        }

        // GridBag 纵向排列：内容按自然高度，余量由底部空白吸收，避免 8 行/5 行两种网格被拉伸变形
        val body = JPanel(GridBagLayout())
        val gc = GridBagConstraints().apply {
            gridx = 0
            weightx = 1.0
            fill = GridBagConstraints.HORIZONTAL
            anchor = GridBagConstraints.NORTHWEST
        }
        gc.gridy = 0
        gc.insets = Insets(0, 0, 8, 0)
        body.add(JLabel(L10n.detailOrderBook).apply { font = font.deriveFont(Font.BOLD, 14f) }, gc)
        gc.gridy = 1
        gc.insets = Insets(0, 0, 10, 0)
        body.add(gridHost, gc)
        gc.gridy = 2
        gc.insets = Insets(0, 0, 0, 0)
        body.add(afterPanel, gc)
        gc.gridy = 3
        gc.insets = Insets(0, 0, 4, 0)
        body.add(boardsPanel, gc)
        gc.gridy = 4
        gc.insets = Insets(0, 0, 0, 0)
        body.add(sourceLabel, gc)
        gc.gridy = 5
        gc.weighty = 1.0
        gc.fill = GridBagConstraints.BOTH
        body.add(JPanel(), gc)

        return JPanel(BorderLayout(0, 10)).apply {
            border = EmptyBorder(12, 16, 8, 16)
            add(header, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
    }

    override fun createActions(): Array<Action> =
        arrayOf(cancelAction.also {
            (it as? DialogWrapper.CancelAction)?.putValue(Action.NAME, L10n.btnClose)
        })

    override fun createSouthAdditionalPanel(): JPanel =
        JPanel(BorderLayout()).apply {
            border = EmptyBorder(0, 14, 4, 14)
            add(JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
                add(refreshBtn)
                add(updatedLabel)
            }, BorderLayout.WEST)
        }

    override fun dispose() {
        notifyClosed()
        super.dispose()
    }

    /** 同一窗口切换标的：更新标题并重新拉取最新数据 */
    fun reload(newSymbol: String, newName: String) {
        if (closed) return
        symbol = newSymbol
        displayName = newName
        title = L10n.dlgStockDetailTitle(StealthName.display(displayName), symbol)
        load()
    }

    private fun notifyClosed() {
        if (closed) return
        closed = true
        onClosed()
    }

    private fun load() {
        val seq = ++loadSeq
        showCard("loading")
        tabBar.isVisible = false
        updatedLabel.text = ""
        sourceLabel.text = ""
        trendSeq = -1
        lastTrend = null
        renderFlowTrend(null)
        val sym = symbol
        val flowSupported = MarketDataService.supportsStockFlow(sym)
        ApplicationManager.getApplication().executeOnPooledThread {
            val detail = try { MarketDataService.getStockDetail(sym) } catch (_: Exception) { null }
            val boards = if (detail != null) {
                try { MarketDataService.getStockBoards(sym) } catch (_: Exception) { emptyList() }
            } else emptyList()
            val fund = if (detail?.isFund == true) {
                try { MarketDataService.getStockFundInfo(sym) } catch (_: Exception) { null }
            } else null
            SwingUtilities.invokeLater {
                if (closed || seq != loadSeq) return@invokeLater
                if (detail == null) {
                    showCard("error")
                } else {
                    render(detail, fund)
                    renderBoards(boards)
                    // 资金博弈仅 A 股：港/美股不展示该 Tab，直接显示行情页
                    renderFlow(null, loading = flowSupported)
                    if (!flowSupported) activeFlow = false
                    tabBar.isVisible = flowSupported
                    showCard(if (activeFlow) "flow" else "data")
                    if (activeFlow) ensureFlowTrend()
                    SwingUtilities.invokeLater { if (!closed && seq == loadSeq) fitHeight(detail.isFund) }
                }
            }
            // 资金流接口偶发限流，重试可能耗时数秒：不阻塞行情页，后台取回后再填入
            val flow = if (detail != null && flowSupported) {
                try { MarketDataService.getStockFundFlow(sym) } catch (_: Exception) { null }
            } else null
            SwingUtilities.invokeLater {
                if (closed || seq != loadSeq) return@invokeLater
                renderFlow(flow)
            }
        }
    }

    /** 分时趋势仅在打开资金 Tab 时拉取：东财分时接口较慢，避免行情 Tab 白等 */
    private fun ensureFlowTrend() {
        val seq = loadSeq
        if (closed || trendSeq == seq) {
            renderFlowTrend(lastTrend)
            return
        }
        trendSeq = seq
        val sym = symbol
        ApplicationManager.getApplication().executeOnPooledThread {
            val trend = try { MarketDataService.getStockFundFlowTrend(sym) }
                        catch (_: Exception) { null }
            SwingUtilities.invokeLater {
                if (closed || seq != loadSeq) return@invokeLater
                lastTrend = trend
                renderFlowTrend(trend)
            }
        }
    }

    private fun selectTab(flow: Boolean) {
        if (activeFlow == flow) return
        activeFlow = flow
        quoteTab.selected = !flow
        flowTab.selected = flow
        if (tabBar.isVisible) showCard(if (flow) "flow" else "data")
        if (flow) ensureFlowTrend()
    }

    private fun render(d: StockDetail, fund: StockFundInfo?) {
        val scheme = StockliteState.getInstance().colorScheme
        val up   = QuoteRenderer.positiveColor(scheme)
        val down = QuoteRenderer.negativeColor(scheme)

        fun moveColor(v: Double?): Color = when {
            v == null || v == 0.0 -> defaultFg()
            v > 0 -> up ?: defaultFg()
            else -> down ?: defaultFg()
        }
        fun vsPrevColor(v: Double?): Color {
            val prev = d.prevClose
            return when {
                v == null || prev == null || v == prev -> defaultFg()
                v > prev -> up ?: defaultFg()
                else -> down ?: defaultFg()
            }
        }

        title = if (d.isFund) L10n.dlgFundDetailTitle(StealthName.display(displayName), symbol)
                else L10n.dlgStockDetailTitle(StealthName.display(displayName), symbol)
        nameLabel.text = "${StealthName.display(displayName)}  $symbol"
        priceLabel.text = priceText(d.price)
        priceLabel.foreground = moveColor(d.change)

        val moveParts = ArrayList<String>(2)
        d.change?.let { moveParts += (if (it >= 0) "+" else "") + "%.2f".format(it) }
        d.changePercent?.let { moveParts += (if (it >= 0) "+" else "") + "%.2f%%".format(it) }
        changeLabel.text = moveParts.joinToString("  ")
        changeLabel.foreground = moveColor(d.change)

        hHigh.text   = priceText(d.high); hHigh.foreground = vsPrevColor(d.high)
        hOpen.text   = priceText(d.open); hOpen.foreground = vsPrevColor(d.open)
        hVolume.text = lotsText(d.volumeLots)
        hLow.text    = priceText(d.low); hLow.foreground = vsPrevColor(d.low)
        hTurn.text   = pctText(d.turnoverRate)
        hAmount.text = amountText(d.amountYuan)

        // 港股金额为港元口径，详情网格补充币种；A 股/美股维持原样
        val ccy = if (d.symbol.startsWith("hk", ignoreCase = true)) "港元" else ""
        fun withCcy(text: String, v: Double?) = if (v == null) text else text + ccy
        oHigh.text        = priceText(d.high); oHigh.foreground = vsPrevColor(d.high)
        oOpen.text        = priceText(d.open); oOpen.foreground = vsPrevColor(d.open)
        oLow.text         = priceText(d.low); oLow.foreground = vsPrevColor(d.low)
        oPrev.text        = priceText(d.prevClose); oPrev.foreground = defaultFg()
        oVolume.text      = lotsText(d.volumeLots)
        oTurn.text        = pctText(d.turnoverRate)
        oAmount.text      = withCcy(amountText(d.amountYuan), d.amountYuan)
        oAmp.text         = pctText(d.amplitude)
        oPeStatic.text    = finText(d.peStatic)
        oEps.text         = finText(d.epsTtm)
        oPeTtm.text       = finText(d.peTtm)
        oBps.text         = finText(d.bps)
        oFloatShares.text = sharesText(d.floatShares)
        oTotalCap.text    = withCcy(sharesText(d.totalCapYuan), d.totalCapYuan)
        oFloatCap.text    = withCcy(sharesText(d.floatCapYuan), d.floatCapYuan)
        oPb.text          = finText(d.pb)

        // 场内基金换成净值/份额字段；同一窗口切换标的时按最新类型整块替换
        val grid = if (d.isFund) fundGrid else stockGrid
        if (gridHost.componentCount == 0 || gridHost.getComponent(0) !== grid) {
            gridHost.removeAll()
            gridHost.add(grid, BorderLayout.CENTER)
            gridHost.revalidate()
        }
        if (d.isFund) {
            fHigh.text    = priceText(d.high); fHigh.foreground = vsPrevColor(d.high)
            fOpen.text    = priceText(d.open); fOpen.foreground = vsPrevColor(d.open)
            fLow.text     = priceText(d.low); fLow.foreground = vsPrevColor(d.low)
            fPrev.text    = priceText(d.prevClose); fPrev.foreground = defaultFg()
            fVolume.text  = lotsText(d.volumeLots)
            fAmp.text     = pctText(d.amplitude)
            fNavUnit.text = navText(fund?.navUnit)
            fNavCum.text  = navText(fund?.navCum)
            fShares.text  = fundSharesText(fund?.shares)
            fIopv.text    = navText(fund?.iopv)
            fPremium.text = signedPctText(fund?.premiumRate)
            fPremium.foreground = moveColor(fund?.premiumRate)
        }

        val hasAfterHours = d.afterHoursVolumeLots != null || d.afterHoursAmountYuan != null
        afterPanel.isVisible = hasAfterHours
        if (hasAfterHours) {
            afterTitle.text = afterHoursLabel()
            afterPrice.text = "${L10n.detailPriceShort} ${priceText(d.price)}"
            afterPrice.foreground = moveColor(d.change)
            afterVolume.text = "${L10n.detailVolume} ${lotsText(d.afterHoursVolumeLots)}"
            afterAmount.text = "${L10n.detailAmount} ${amountText(d.afterHoursAmountYuan)}"
        }

        updatedLabel.text = "${L10n.detailUpdated} ${timeText(d.quoteTime)}"
        val navDate = fund?.navDate.orEmpty()
        sourceLabel.text = when {
            d.source.isBlank() -> ""
            d.isFund && navDate.isNotEmpty() -> "${L10n.detailSource(d.source)} · ${L10n.detailNavDate} $navDate"
            else -> L10n.detailSource(d.source)
        }
        afterPanel.revalidate()
        afterPanel.repaint()
    }

    /** 相关板块：圆角标签，板块名 + 涨跌幅；无数据时整块隐藏 */
    private fun renderBoards(boards: List<StockBoard>) {
        boardsRow.removeAll()
        val scheme = StockliteState.getInstance().colorScheme
        for (b in boards) {
            val pct = b.changePercent
            val tone = when {
                pct == null || pct == 0.0 -> null
                pct > 0 -> QuoteRenderer.positiveColor(scheme)
                else -> QuoteRenderer.negativeColor(scheme)
            }
            val nameLbl = JLabel(b.name).apply {
                font = font.deriveFont(Font.PLAIN, 12f)
                alignmentX = Component.CENTER_ALIGNMENT
            }
            val pctLbl = JLabel(
                pct?.let { (if (it >= 0) "+" else "") + "%.2f%%".format(it) } ?: "--"
            ).apply {
                font = font.deriveFont(Font.BOLD, 12f)
                foreground = tone ?: defaultFg()
                alignmentX = Component.CENTER_ALIGNMENT
            }
            val tint = tone?.let { Color(it.red, it.green, it.blue, 28) }
                ?: Color(128, 128, 128, 20)
            boardsRow.add(JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
                border = ChipBorder(tint)
                preferredSize = Dimension(86, 50)
                maximumSize = preferredSize
                add(Box.createVerticalGlue())
                add(nameLbl)
                add(Box.createVerticalStrut(1))
                add(pctLbl)
                add(Box.createVerticalGlue())
            })
        }
        boardsPanel.isVisible = boards.isNotEmpty()
        boardsPanel.revalidate()
        boardsPanel.repaint()
    }

    private class ChipBorder(private val fill: Color) : AbstractBorder() {
        override fun paintBorder(c: Component, g: Graphics, x: Int, y: Int, w: Int, h: Int) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = fill
            g2.fillRoundRect(x, y, w - 1, h - 1, 12, 12)
            g2.dispose()
        }
        override fun getBorderInsets(c: Component): Insets = Insets(4, 4, 4, 4)
    }

    /** 资金博弈：四块金额 + 占比环；取不到数据时显示占位 */
    private fun renderFlow(f: StockFundFlow?, loading: Boolean = false) {
        if (loading || f == null || f.total <= 0.0) {
            // 分时趋势独立拉取，金额缺失时保留已画好的图，不随占位卡一起清掉
            (flowCards.layout as CardLayout).show(flowCards, if (loading) "loading" else "empty")
            return
        }
        (flowCards.layout as CardLayout).show(flowCards, "body")
        val scheme = StockliteState.getInstance().colorScheme
        val up = QuoteRenderer.positiveColor(scheme)
        val down = QuoteRenderer.negativeColor(scheme)
        // 素色模式下没有涨跌色，用蓝/橙区分流入流出
        val mainInColor = up ?: Color(72, 114, 196)
        val mainOutColor = down ?: Color(214, 138, 68)
        val retailInColor = tint(mainInColor, 0.55)
        val retailOutColor = tint(mainOutColor, 0.55)

        flowHeadline.text = L10n.flowNet(f.mainNet >= 0.0, f.retailNet <= 0.0)
        flowShareLine.text = "${L10n.flowMainShare} ${"%.2f%%".format(f.mainShare * 100)}"
        flowMainIn.set(mainInColor, f.mainIn, f.mainIn / f.total)
        flowMainOut.set(mainOutColor, f.mainOut, f.mainOut / f.total)
        flowRetailIn.set(retailInColor, f.retailIn, f.retailIn / f.total)
        flowRetailOut.set(retailOutColor, f.retailOut, f.retailOut / f.total)
        donut.setSlices(
            listOf(
                f.mainIn to mainInColor,
                f.retailIn to retailInColor,
                f.retailOut to retailOutColor,
                f.mainOut to mainOutColor
            )
        )
    }

    /** 分时趋势：不足两点时隐藏图表，不影响环形图与四项金额 */
    private fun renderFlowTrend(trend: StockFundFlowTrend?) {
        val show = trend != null && trend.points.size >= 2
        if (trend != null && show) flowChart.setData(trend) else flowChart.clear()
        if (flowChartHost.isVisible != show) {
            flowChartHost.isVisible = show
            flowChartHost.revalidate()
            flowChartHost.repaint()
            flowCards.revalidate()
            if (show) growForChart() else shrinkForChart()
        }
    }

    /**
     * 分时图首次出现时把窗口撑高到能完整显示（受屏幕高度限制）。
     * fitHeight 已按无图内容固定过 preferredSize，这里重算后再调整窗口高度。
     */
    private fun growForChart() {
        val w = window ?: return
        if (!w.isShowing || chartResize != null || fittedFundMode == null) return
        contentPanel.preferredSize = null
        contentPanel.revalidate()
        val pref = contentPanel.preferredSize
        val keepWidth = maxOf(w.width, 600)
        val screenH = (w.graphicsConfiguration?.bounds?.height ?: 1080) - 80
        val target = minOf(pref.height, screenH)
        contentPanel.preferredSize = Dimension(keepWidth, pref.height)
        if (target > w.height) {
            chartResize = w.height to target
            w.size = Dimension(keepWidth, target)
        }
    }

    /** 图表隐藏时（切到无分时数据的标的）缩回原高度；用户手动改过高度则保持不动 */
    private fun shrinkForChart() {
        val resize = chartResize ?: return
        chartResize = null
        val w = window ?: return
        if (!w.isShowing || w.height != resize.second) return
        contentPanel.preferredSize = null
        contentPanel.revalidate()
        contentPanel.preferredSize = Dimension(600, contentPanel.preferredSize.height)
        w.size = Dimension(w.width, resize.first)
    }

    private fun flowMoney(v: Double): String =
        if (v >= 1e8) "%.2f亿".format(v / 1e8) else "%.0f万".format(v / 1e4)

    private fun tint(c: Color, ratio: Double): Color {
        val bg = UIManager.getColor("Panel.background") ?: Color.WHITE
        fun mix(a: Int, b: Int) = (a + (b - a) * ratio).toInt().coerceIn(0, 255)
        return Color(mix(c.red, bg.red), mix(c.green, bg.green), mix(c.blue, bg.blue))
    }

    /** 单块金额：标签在上、金额居中、占比在下；三行绑定成一块，不随窗口高度散开 */
    private inner class FlowBlock(private val caption: String, private val alignRight: Boolean = false) : JPanel(GridBagLayout()) {
        private val dot = JLabel()
        private val amount = JLabel("--").apply { font = font.deriveFont(Font.BOLD, 21f) }
        private val share = JLabel("").apply {
            font = font.deriveFont(Font.PLAIN, 12f)
            foreground = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
        }

        init {
            isOpaque = false
            val captionLabel = JLabel(caption).apply {
                font = font.deriveFont(Font.PLAIN, 13f)
                foreground = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
            }
            val valueRow = JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.X_AXIS)
                add(dot)
                add(Box.createHorizontalStrut(6))
                add(amount)
            }
            val c = GridBagConstraints().apply {
                gridx = 0
                weightx = 1.0
                anchor = if (alignRight) GridBagConstraints.NORTHEAST else GridBagConstraints.NORTHWEST
            }
            c.gridy = 0; add(captionLabel, c)
            c.gridy = 1; c.insets = Insets(4, 0, 2, 0); add(valueRow, c)
            c.gridy = 2; c.insets = Insets(0, 0, 0, 0); add(share, c)
        }

        fun set(color: Color, value: Double, pct: Double) {
            dot.icon = DotIcon(color, 10)
            amount.text = flowMoney(value)
            amount.foreground = color
            share.text = "${L10n.flowPct} ${"%.1f%%".format(pct * 100)}"
        }
    }

    private inner class TabLabel(text: String, private val onPick: () -> Unit) : JLabel(text) {
        var selected = false
            set(value) {
                field = value
                refresh()
            }

        init {
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent?) = onPick()
            })
            refresh()
        }

        private fun refresh() {
            font = font.deriveFont(Font.BOLD, 13f)
            foreground = if (selected) UIManager.getColor("Label.foreground") ?: Color.BLACK
                         else UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
            val accent = UIManager.getColor("Link.activeForeground") ?: Color(85, 140, 230)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 2, 0, if (selected) accent else Color(0, 0, 0, 0)),
                EmptyBorder(2, 0, 3, 0)
            )
        }
    }

    private class DotIcon(private val color: Color, private val size: Int) : Icon {
        override fun getIconWidth() = size
        override fun getIconHeight() = size
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = color
            g2.fillOval(x, y, size, size)
            g2.dispose()
        }
    }

    /** 四段占比环形图：从 12 点方向顺时针绘制，段间留细缝 */
    private class DonutChart : JComponent() {
        private var slices: List<Pair<Double, Color>> = emptyList()

        init {
            isOpaque = false
            preferredSize = Dimension(170, 170)
        }

        fun setSlices(list: List<Pair<Double, Color>>) {
            slices = list
            repaint()
        }

        override fun paintComponent(g: Graphics) {
            val total = slices.sumOf { it.first }
            if (total <= 0.0) return
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val size = Math.min(Math.min(width, height), 190) - 12
                if (size <= 0) return
                val stroke = BasicStroke(
                    (size * 0.23).toFloat(), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND
                )
                g2.stroke = stroke
                val r = size / 2.0 - stroke.lineWidth / 2.0
                val cx = width / 2.0
                val cy = height / 2.0
                var start = 90.0
                for ((value, color) in slices) {
                    val sweep = value / total * 360.0
                    if (sweep <= 0.0) continue
                    val gap = Math.min(1.6, sweep / 8)
                    g2.color = color
                    g2.draw(
                        Arc2D.Double(
                            cx - r, cy - r, r * 2, r * 2,
                            start - gap / 2, -(sweep - gap), Arc2D.OPEN
                        )
                    )
                    start -= sweep
                }
            } finally {
                g2.dispose()
            }
        }
    }

    private fun showCard(name: String) {
        (cards.layout as CardLayout).show(cards, name)
    }

    // ── 小组件 ───────────────────────────────────────────────────────────

    private fun valueLabel(): JLabel = JLabel("—").apply {
        font = font.deriveFont(Font.BOLD, 14f)
        horizontalAlignment = SwingConstants.RIGHT
    }

    private fun statValue(): JLabel = JLabel("—").apply {
        font = font.deriveFont(Font.BOLD, 14f)
    }

    private fun dimLabel(text: String, size: Float = 13f): JLabel = JLabel(text).apply {
        font = font.deriveFont(Font.PLAIN, size)
        foreground = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
    }

    private fun statCell(label: String, value: JLabel): JPanel =
        JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            add(dimLabel(label, 12f))
            add(value)
        }

    private fun pairCell(label: String, value: JLabel): JPanel =
        JPanel(BorderLayout()).apply {
            add(dimLabel(label), BorderLayout.WEST)
            add(value, BorderLayout.EAST)
        }

    private fun defaultFg(): Color = UIManager.getColor("Label.foreground") ?: Color.BLACK

    // ── 格式化 ───────────────────────────────────────────────────────────

    private fun priceText(v: Double?): String = v?.let { Fmt.price(it) } ?: "--"

    private fun finText(v: Double?): String = v?.let { "%.2f".format(it) } ?: "—"

    private fun pctText(v: Double?): String = v?.let { "%.2f%%".format(it) } ?: "—"

    private fun signedPctText(v: Double?): String =
        v?.let { (if (it >= 0) "+" else "") + "%.2f%%".format(it) } ?: "—"

    private fun lotsText(v: Double?): String = when {
        v == null -> "—"
        v >= 100_000 -> "%.1f万手".format(v / 10_000)
        v >= 10_000 -> "%.2f万手".format(v / 10_000)
        else -> "%.0f手".format(v)
    }

    private fun amountText(v: Double?): String = when {
        v == null -> "—"
        v >= 100_000_000 -> "%.2f亿".format(v / 100_000_000)
        v >= 10_000 -> "%.0f万".format(v / 10_000)
        else -> "%.0f".format(v)
    }

    private fun sharesText(v: Double?): String = when {
        v == null -> "—"
        v >= 100_000_000 -> "%.0f亿".format(v / 100_000_000)
        v >= 10_000 -> "%.2f万".format(v / 10_000)
        else -> "%.0f".format(v)
    }

    /** 净值类保留 4 位小数（与基金公司披露一致） */
    private fun navText(v: Double?): String = v?.let { "%.4f".format(it) } ?: "—"

    private fun fundSharesText(v: Double?): String = when {
        v == null -> "—"
        v >= 100_000_000 -> "%.2f亿".format(v / 100_000_000)
        v >= 10_000 -> "%.2f万".format(v / 10_000)
        else -> "%.0f".format(v)
    }

    private fun timeText(ms: Long?): String =
        Instant.ofEpochMilli(ms ?: System.currentTimeMillis())
            .atZone(ZoneId.of("Asia/Shanghai"))
            .format(DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))

    private fun afterHoursLabel(): String {
        val zdt = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
        val minutes = zdt.hour * 60 + zdt.minute
        return if (zdt.dayOfWeek.value <= 5 && minutes in (15 * 60 + 5) until (15 * 60 + 30))
            L10n.detailAfterHoursOn else L10n.detailAfterHours
    }
}
