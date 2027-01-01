package com.stocklite.plugin.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ex.SingleConfigurableEditor
import com.intellij.openapi.project.Project
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.stocklite.plugin.service.AiAnalysisService
import com.stocklite.plugin.service.ChatMessageWatcher
import com.stocklite.plugin.service.ChatService
import com.stocklite.plugin.service.ChatToolWindowFlasher
import com.stocklite.plugin.service.FeedbackService
import com.stocklite.plugin.service.FxRateService
import com.stocklite.plugin.service.PortfolioWatcherService
import com.stocklite.plugin.service.UsageStatsService
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.state.StatusBarCarouselData
import com.stocklite.plugin.state.TradeFeeProfileData
import com.stocklite.plugin.ui.PortfolioStatusWidget
import com.stocklite.plugin.ui.common.QuoteRenderer
import com.stocklite.plugin.ui.dialogs.ChatAgreementDialog
import com.stocklite.plugin.ui.dialogs.CloudBackupDialog
import com.stocklite.plugin.ui.dialogs.ImportExportDialog
import com.stocklite.plugin.util.HttpUtil
import com.stocklite.plugin.util.L10n
import com.stocklite.plugin.util.UpdateChecker
import java.awt.Color
import java.awt.Component
import java.awt.GraphicsEnvironment
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.MouseInfo
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.event.ItemEvent
import javax.swing.*
import kotlin.math.roundToInt

class StockliteConfigurable : Configurable {

    companion object {
        private const val FEEDBACK_URL = "http://fanshu.xyz:8080/api/admin/message"
        /** 反馈邮箱固定值：回复走插件内"我的反馈"，无需用户提供联系方式 */
        private const val FEEDBACK_EMAIL = "StockLite"
        /** 拉取模型列表失败/拉取前的展示名兜底（接口返回 name 后以接口为准） */
        private val KNOWN_MODEL_NAMES = mapOf(
            "deepseek-flash" to "DeepSeek-V4.1-Flash",
            "deepseek-v4-pro" to "DeepSeek-V4-Pro"
        )
        private const val DEEPSEEK_KEY_APPLY_URL = "https://platform.deepseek.com/api_keys"

        /**
         * 以单页对话框打开 StockLite 设置。
         * 不使用 showSettingsDialog(project, Class)：该重载会先构建完整设置树并实例化所有插件的
         * Configurable 来查找目标页，冷启动首次点击会卡顿十余秒；改为直接构造单页设置对话框，
         * 既只创建本页，也保留「应用」按钮；窗口尺寸与位置由 [StockliteSettingsDialog] 按屏幕自适应。
         */
        fun openSettingsDialog(project: Project?) {
            StockliteSettingsDialog(project, StockliteConfigurable()).show()
        }
    }

    // 语言
    private val langRadios = linkedMapOf(
        "ZH" to JRadioButton(L10n.settingsLangZh),
        "EN" to JRadioButton(L10n.settingsLangEn)
    )
    init { ButtonGroup().also { g -> langRadios.values.forEach { g.add(it) } } }

    // 颜色方案
    private val colorRadios = linkedMapOf(
        "RED_UP"   to JRadioButton(L10n.settingsRedUp),
        "RED_DOWN" to JRadioButton(L10n.settingsRedDown),
        "BLACK_UP" to JRadioButton(L10n.settingsBlackUp).apply { toolTipText = L10n.settingsBlackUpTip },
        "CUSTOM"   to JRadioButton(L10n.settingsColorCustom).apply { toolTipText = L10n.settingsColorCustomTip },
        "NONE"     to JRadioButton(L10n.settingsNoColor)
    )
    init { ButtonGroup().also { g -> colorRadios.values.forEach { g.add(it) } } }
    /** 股票列表偏离值列是否跟随涨跌幅配色（默认关闭） */
    private val deviationColorCheckBox = JBCheckBox(L10n.settingsDeviationColor)

    // 持仓成本口径（AVG=加权平均；DILUTED=摊薄成本）
    private val costBasisRadios = linkedMapOf(
        "AVG"     to JRadioButton(L10n.settingsCostBasisAvg),
        "DILUTED" to JRadioButton(L10n.settingsCostBasisDiluted).apply {
            toolTipText = L10n.settingsCostBasisTip
        }
    )
    init { ButtonGroup().also { g -> costBasisRadios.values.forEach { g.add(it) } } }

    // ── 交易费用（按市场三套方案，费用实时计入成本与盈亏）──
    private val feeMarketKeys = listOf(
        StockliteState.FEE_MARKET_CN, StockliteState.FEE_MARKET_HK, StockliteState.FEE_MARKET_US
    )

    /** 编辑中的单市场费用方案（文本缓冲；切换市场时先存后取） */
    private class PendingFeeProfile(
        var commissionPercent: String = "0",
        var minCommission: String = "0",
        var stampDutyPercent: String = "0",
        var transferPercent: String = "0",
        var regulatoryPercent: String = "0"
    )

    private val tradeFeeEnabledCheckBox = JBCheckBox(L10n.settingsTradeFeeEnabled)
    private val tradeFeeMarketCombo = JComboBox(arrayOf(
        L10n.settingsFeeMarketCn, L10n.settingsFeeMarketHk, L10n.settingsFeeMarketUs
    ))
    private val feeCommissionField   = JBTextField(7)
    private val feeMinCommissionField = JBTextField(7)
    private val feeStampField        = JBTextField(7)
    private val feeTransferField     = JBTextField(7)
    private val feeRegulatoryField   = JBTextField(7)
    private val feeMarketNoteLabel   = JLabel(" ").apply {
        foreground = Color.GRAY
    }
    private val feeResetDefaultsBtn  = JButton(L10n.settingsFeeResetDefaults)
    private val pendingFeeProfiles = linkedMapOf<String, PendingFeeProfile>()
    private var loadingFeeProfile = false

    // 自定义配色（一对涨/跌色，浅色与深色主题共用；点色块自动选中"自定义"）
    private val customUpButton = JButton().apply {
        preferredSize = java.awt.Dimension(96, 24)
        iconTextGap = 6
        addActionListener { pickCustomColor(up = true) }
    }
    private val customDownButton = JButton().apply {
        preferredSize = java.awt.Dimension(96, 24)
        iconTextGap = 6
        addActionListener { pickCustomColor(up = false) }
    }
    private val customPreview  = JLabel()
    private val resetCustomBtn = JButton(L10n.btnResetDefault).apply {
        addActionListener { resetCustomColors() }
    }
    private var pendingCustomUp  : Color = QuoteRenderer.parseHex(StockliteState.CUSTOM_UP_DEFAULT, Color(0xE53935))
    private var pendingCustomDown: Color = QuoteRenderer.parseHex(StockliteState.CUSTOM_DOWN_DEFAULT, Color(0x2E9D4F))

    init {
        // 切换配色方案时同步预览，并启用/禁用自定义取色控件
        colorRadios.values.forEach { rb -> rb.addItemListener { updateCustomColorUI() } }
    }

    // 隐秘模式（防偷窥）：关闭 / 全拼 / 拼音首字母
    private val stealthRadios = linkedMapOf(
        "OFF"  to JRadioButton(L10n.settingsStealthOff),
        "FULL" to JRadioButton(L10n.settingsStealthFull),
        "ABBR" to JRadioButton(L10n.settingsStealthAbbrev)
    )
    init { ButtonGroup().also { g -> stealthRadios.values.forEach { g.add(it) } } }
    // 隐秘模式子选项：标签页/表头/按钮等静态界面文字也转拼音（StealthChrome）
    private val stealthUiCheckBox = JBCheckBox(L10n.settingsStealthUi)
    // 独立开关：自定义插件显示名（与隐秘模式档位无关）
    private val stealthRenameCheckBox = JBCheckBox(L10n.settingsStealthRename)
    private val stealthNameField = JBTextField(16).apply {
        toolTipText = L10n.settingsStealthNameTip
        isEnabled = false
    }

    init {
        stealthRenameCheckBox.addActionListener {
            stealthNameField.isEnabled = stealthRenameCheckBox.isSelected
        }
    }

    // 刷新间隔 spinners
    private val stockIntervalSpinner  = JSpinner(SpinnerNumberModel(5, 3, 60, 1))
    private val fundIntervalSpinner   = JSpinner(SpinnerNumberModel(30, 10, 120, 5))
    private val globalIntervalSpinner = JSpinner(SpinnerNumberModel(5, 3, 60, 1))
    private val cryptoIntervalSpinner = JSpinner(SpinnerNumberModel(5, 3, 60, 1))
    private val bookIntervalSpinner   = JSpinner(SpinnerNumberModel(3, 2, 30, 1)).apply {
        toolTipText = L10n.settingsBookIntervalTip
    }

    // 汇率折算（港股/美股持仓 → 人民币汇总）
    private val fxEnabledCheckBox = JBCheckBox(L10n.settingsFxEnabled)
    private val fxModeCombo  = JComboBox(arrayOf(L10n.settingsFxModeAuto, L10n.settingsFxModeManual))
    private val fxBasisCombo = JComboBox(arrayOf(L10n.settingsFxBasisOnshore, L10n.settingsFxBasisOffshore))
    private val fxUsdField = JBTextField(8).apply { toolTipText = L10n.settingsFxManualTip }
    private val fxHkdField = JBTextField(8).apply { toolTipText = L10n.settingsFxManualTip }
    private val fxStatusLabel = JLabel("").apply { foreground = Color.GRAY }
    private val fxRefreshBtn  = JButton(L10n.btnFxRefresh)

    init {
        fxModeCombo.addActionListener { updateFxFieldState() }
        fxEnabledCheckBox.addActionListener { updateFxFieldState() }
        fxRefreshBtn.addActionListener {
            fxRefreshBtn.isEnabled = false
            ApplicationManager.getApplication().executeOnPooledThread {
                runCatching { FxRateService.refreshNow() }
                SwingUtilities.invokeLater {
                    fxRefreshBtn.isEnabled = true
                    updateFxStatusLabel()
                }
            }
        }
    }

    // 功能开关
    private val fundPanelCheckBox       = JBCheckBox(L10n.settingsFundPanel)
    private val futurePanelCheckBox     = JBCheckBox(L10n.settingsFuturePanel)
    private val globalPanelCheckBox     = JBCheckBox(L10n.settingsGlobalPanel)
    // 全球指数显示选择（弹窗编辑，apply 前暂存；对应 state.hiddenGlobalIndexes / enabledOptionalIndexes）
    private var pendingHiddenGlobalIndexes: MutableSet<String> = HashSet()
    private var pendingOptionalGlobalIndexes: MutableSet<String> = HashSet()
    private val globalIndexPickerBtn    = JButton()
    private val cryptoPanelCheckBox     = JBCheckBox(L10n.settingsCryptoPanel)
    private val sectorPanelCheckBox     = JBCheckBox(L10n.settingsSectorPanel)
    private val shortTermPanelCheckBox  = JBCheckBox(L10n.settingsShortTermPanel)
    private val shortTermAiCheckBox     = JBCheckBox(L10n.settingsShortTermAi)
    private val ipoPanelCheckBox        = JBCheckBox(L10n.settingsIpoPanel)
    private val usMarketPanelCheckBox   = JBCheckBox(L10n.settingsUsMarketPanel)
    private val apiLogPanelCheckBox     = JBCheckBox(L10n.settingsApiLogPanel)
    // 聊天室：开启前弹协议，远程关闭时置灰并显示原因
    private val chatPanelCheckBox       = JBCheckBox(L10n.settingsChatPanel)
    private val chatMessageNotifyCheckBox = JBCheckBox(L10n.settingsChatMessageNotify)
    private val chatRemoteHint          = JLabel().apply {
        font = font.deriveFont(font.size - 1f)
        foreground = Color(0xCC3333)
        isVisible = false
    }
    private var chatCheckReverting = false
    private var chatNotifyReverting = false
    private val chatConfigListener: () -> Unit = { applyChatRemoteState() }
    private val alertsCheckBox          = JBCheckBox(L10n.settingsPriceAlerts)
    private val fundNavAlertCheckBox    = JBCheckBox(L10n.settingsFundNavAlert)
    private val updateNotifyCheckBox    = JBCheckBox(L10n.settingsUpdateNotify)
    private val portfolioBarCheckBox    = JBCheckBox(L10n.settingsPortfolioBar)

    // 状态栏轮播管理（apply 前暂存：勾选启用/上移下移/移除选中）
    private data class PendingCarouselRow(
        val kind: String,
        val symbol: String,
        val createdAt: Long,
        var enabled: Boolean = true
    )
    private val pendingCarouselRows = mutableListOf<PendingCarouselRow>()
    private val carouselTableModel = object : javax.swing.table.AbstractTableModel() {
        override fun getRowCount() = pendingCarouselRows.size
        override fun getColumnCount() = 4
        override fun getColumnName(c: Int) = when (c) {
            0 -> L10n.carouselColEnabled
            1 -> L10n.carouselColType
            2 -> L10n.carouselColName
            3 -> L10n.carouselColSymbol
            else -> ""
        }
        override fun getColumnClass(c: Int): Class<*> =
            if (c == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(r: Int, c: Int) = c == 0
        override fun getValueAt(r: Int, c: Int): Any {
            val item = pendingCarouselRows.getOrNull(r) ?: return ""
            return when (c) {
                0 -> item.enabled
                1 -> L10n.carouselTypeLabel(item.kind)
                2 -> carouselDisplayName(item.kind, item.symbol)
                3 -> item.symbol
                else -> ""
            }
        }
        override fun setValueAt(aValue: Any?, r: Int, c: Int) {
            if (c == 0 && r in pendingCarouselRows.indices) {
                pendingCarouselRows[r].enabled = aValue as? Boolean ?: false
                fireTableCellUpdated(r, c)
            }
        }
    }
    private val carouselTable = JBTable(carouselTableModel).apply {
        rowHeight = 24
        tableHeader.reorderingAllowed = false
        selectionModel.selectionMode = ListSelectionModel.MULTIPLE_INTERVAL_SELECTION
        setShowGrid(false)
        columnModel.getColumn(0).preferredWidth = 44
        columnModel.getColumn(0).maxWidth = 56
        columnModel.getColumn(1).preferredWidth = 60
        columnModel.getColumn(2).preferredWidth = 180
        columnModel.getColumn(3).preferredWidth = 110
    }
    private val carouselIntervalSpinner = JSpinner(
        SpinnerNumberModel(
            StockliteState.CAROUSEL_INTERVAL_DEFAULT_SEC,
            StockliteState.CAROUSEL_INTERVAL_MIN_SEC,
            StockliteState.CAROUSEL_INTERVAL_MAX_SEC,
            1
        )
    ).apply {
        toolTipText = L10n.settingsCarouselIntervalTip
        preferredSize = java.awt.Dimension(70, preferredSize.height)
    }
    private val carouselUpBtn = JButton(L10n.carouselBtnUp)
    private val carouselDownBtn = JButton(L10n.carouselBtnDown)
    private val carouselRemoveBtn = JButton(L10n.carouselBtnRemove)
    private val carouselEmptyLabel = JLabel(L10n.carouselEmptyHint).apply {
        font = font.deriveFont(java.awt.Font.PLAIN, 11f)
        foreground = Color.GRAY
        isVisible = false
    }
    init {
        carouselUpBtn.addActionListener { moveSelectedCarouselRow(-1) }
        carouselDownBtn.addActionListener { moveSelectedCarouselRow(1) }
        carouselRemoveBtn.addActionListener { removeSelectedCarouselRows() }
    }
    private val stockShowCodeCheckBox   = JBCheckBox(L10n.settingsStockShowCode)
    private val chartMACheckBox         = JBCheckBox(L10n.settingsChartMA)
    private val chartVolumeCheckBox     = JBCheckBox(L10n.settingsChartVolume)
    private val chartZeroLineCheckBox   = JBCheckBox(L10n.settingsChartZeroLine)
    private val chartIntradayAvgCheckBox = JBCheckBox(L10n.settingsChartIntradayAvg)
    private val tradeMarkerCheckBox     = JBCheckBox(L10n.settingsChartTradeMarkers)
    private val sealLotsCheckBox        = JBCheckBox(L10n.settingsSealLots)
    private val sealShrinkCheckBox      = JBCheckBox(L10n.settingsSealShrinkAlert)
    private val sealHoldingOnlyCheckBox = JBCheckBox(L10n.settingsSealAlertHoldingOnly)
    private val aiBarCheckBox           = JBCheckBox(L10n.settingsAiBar)
    private val aiDeepAnalysisCheckBox  = JBCheckBox(L10n.settingsAiDeepAnalysis)
    private val usageStatsCheckBox      = JBCheckBox(L10n.settingsUsageStats)

    /** 未填 API Key 时 AI 分析栏开关不可用且显示为关闭；填入 Key 后恢复上次设定 */
    private var apiKeyPresentAtReset = false
    private var resettingAiBar       = false

    // 支持作者（打赏）：无状态设置项，仅弹赞赏码对话框
    private val donateButton = javax.swing.JButton(L10n.donateButton)

    // AI 分析
    private val apiKeyField    = JPasswordField(30)
    /** 未填写 Key 时显示在输入框旁，点击打开 DeepSeek 开放平台申请页 */
    private val deepseekKeyLinkLabel = JLabel(
        "<html><a href='$DEEPSEEK_KEY_APPLY_URL'>$DEEPSEEK_KEY_APPLY_URL</a></html>"
    ).apply {
        toolTipText = L10n.settingsAiKeyApplyTip
        cursor = java.awt.Cursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                try { java.awt.Desktop.getDesktop().browse(java.net.URI(DEEPSEEK_KEY_APPLY_URL)) }
                catch (_: Exception) {}
            }
        })
    }
    private val modelCombo     = JComboBox<AiAnalysisService.DeepSeekModelInfo>().apply {
        renderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component {
                val info = value as? AiAnalysisService.DeepSeekModelInfo
                super.getListCellRendererComponent(
                    list, info?.let { modelDisplayText(it) } ?: "", index, isSelected, cellHasFocus
                )
                toolTipText = info?.let { modelTooltip(it) }
                return this
            }
        }
        addActionListener { updateModelComboTooltip() }
    }
    private val fetchModelsBtn = JButton("↻").apply { toolTipText = "从 DeepSeek 获取可用模型列表" }
    private val modelHintLabel = JLabel("").apply {
        font = font.deriveFont(java.awt.Font.PLAIN, 11f)
        foreground = Color.GRAY
    }
    /** 模型列表请求序号：只应用最新一次请求的回调，丢弃过期结果 */
    private var modelFetchSeq = 0
    private var lastRequestedModelKey = ""
    private var modelDebounceTimer: javax.swing.Timer? = null
    private val balanceLabel   = JLabel("").apply {
        font = font.deriveFont(java.awt.Font.PLAIN, 11f)
        foreground = java.awt.Color.GRAY
    }
    private val queryBalanceBtn = JButton("查询余额")

    // AI 功能增强
    private val aiInjectDataCheckBox = JBCheckBox(
        "<html>注入实时行情数据<br><font color='gray' size='2'>将当前价格、涨跌幅等发送给 AI，提升分析准确性</font></html>"
    )
    private val aiWebSearchCheckBox = JBCheckBox(
        "<html>联网搜索（需要 Tavily API Key）<br><font color='gray' size='2'>让 AI 搜索相关新闻、公告、财报等最新信息</font></html>"
    )
    private val tavilyKeyField       = JPasswordField(25)
    private val webSearchRoundsSpinner = JSpinner(SpinnerNumberModel(8, 2, 20, 1))
    private val tavilyLinkLabel = JLabel(
        "<html><a href='https://tavily.com'>免费获取 Tavily Key</a></html>"
    ).apply {
        cursor = java.awt.Cursor(java.awt.Cursor.HAND_CURSOR)
        addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                try { java.awt.Desktop.getDesktop().browse(java.net.URI("https://tavily.com")) }
                catch (_: Exception) {}
            }
        })
    }
    private val aiDeepReasonCheckBox = JBCheckBox(
        "<html>深度推理模式（开启思考模式，推理强度 max）<br><font color='gray' size='2'>分析更深入，但速度更慢、消耗 Token 更多；关闭时使用非思考模式</font></html>"
    )
    // Tavily Key 行，整体显示/隐藏
    private lateinit var tavilyRow: JPanel

    // 股票列（顺序与表格列一致）
    private val stockColumns get() = listOf(
        "name"        to L10n.settingsStockName,
        "symbol"      to L10n.settingsOptStockSymbol,
        "group"       to L10n.colGroup,
        "quantity"    to L10n.settingsOptStockQty,
        "cost"        to L10n.settingsOptStockCost,
        "price"       to L10n.settingsStockPrice,
        "currency"    to L10n.colCurrency,
        "changePercent" to L10n.settingsStockChange,
        "dev5"        to L10n.colDev5,
        "dev10"       to L10n.colDev10,
        "dev20"       to L10n.colDev20,
        "dev30"       to L10n.colDev30,
        "marketValue" to L10n.settingsOptStockValue,
        "marketValueCny" to L10n.colValueCny,
        "dayPnl"      to L10n.settingsOptStockDayPnl,
        "dayPnlCny"   to L10n.colDayPnlCny,
        "pnl"         to L10n.settingsOptStockPnl,
        "pnlCny"      to L10n.colPnlCny,
        "pnlPercent"  to L10n.settingsOptStockPnlPct
    )

    // 基金列（顺序与表格列一致）
    private val fundColumns get() = listOf(
        "name"        to L10n.settingsFundName,
        "group"       to L10n.colGroup,
        "nav"         to L10n.settingsFundNav,
        "changePercent" to L10n.settingsFundOfficialChg,
        "navDate"     to L10n.settingsFundNavDate,
        "code"        to L10n.settingsOptFundCode,
        "shares"      to L10n.settingsOptFundShares,
        "costNav"     to L10n.settingsOptFundCostNav,
        "marketValue" to L10n.settingsOptFundValue,
        "dayPnl"      to L10n.settingsOptFundDayPnl,
        "pnl"         to L10n.settingsOptFundPnl,
        "pnlPercent"  to L10n.settingsOptFundPnlPct
    )

    private val stockBoxes = mutableMapOf<String, JBCheckBox>()
    private val fundBoxes  = mutableMapOf<String, JBCheckBox>()
    /** 列设置的"至少保留一列"提示；用户尝试取消最后一列时闪红反馈 */
    private val stockColsHint = hintLabel()
    private val fundColsHint  = hintLabel()
    /** reset() 期间程序化勾选会触发监听器，此时不执行"至少一列"拦截 */
    private var resettingColumnBoxes = false

    private fun hintLabel() = JLabel(L10n.settingsColsHint).apply {
        font = font.deriveFont(java.awt.Font.PLAIN, 11f)
        foreground = Color.GRAY
    }

    /** 取消最后一列时恢复勾选并闪红提示：列设置至少保留一列 */
    private fun guardAtLeastOneColumn(boxes: Map<String, JBCheckBox>, hint: JLabel) {
        boxes.values.forEach { cb ->
            cb.addItemListener { e ->
                if (resettingColumnBoxes || e.stateChange != ItemEvent.DESELECTED) return@addItemListener
                if (boxes.values.any { it.isSelected }) return@addItemListener
                cb.isSelected = true
                hint.foreground = Color(0xE53935)
                javax.swing.Timer(1600) { hint.foreground = Color.GRAY }.apply { isRepeats = false }.start()
            }
        }
    }

    // 意见反馈（不参与 isModified/apply，点击即发送）
    private val feedbackArea    = JTextArea(4, 40).apply { lineWrap = true; wrapStyleWord = true }
    private val feedbackSendBtn = JButton("发送反馈")
    private val feedbackStatus  = JLabel("").apply {
        font = font.deriveFont(java.awt.Font.PLAIN, 11f)
        foreground = java.awt.Color.GRAY
    }
    // 我的反馈历史（Supabase 后端已配置时显示；长文本截断，tooltip 显示全文）
    private val feedbackTipRenderer = object : javax.swing.table.DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): java.awt.Component {
            toolTipText = value?.toString()?.takeIf { it.isNotEmpty() }
            return super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
        }
    }
    /** 内容/回复列的自动换行渲染器：按当前列宽折行，行高随内容自适应 */
    private val feedbackWrapRenderer = object : JTextArea(), javax.swing.table.TableCellRenderer {
        init { lineWrap = true; wrapStyleWord = true }
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): java.awt.Component {
            font = table.font
            text = value?.toString() ?: ""
            foreground = if (isSelected) table.selectionForeground else table.foreground
            background = if (isSelected) table.selectionBackground else table.background
            border = UIManager.getBorder("Table.cellPadding") ?: javax.swing.border.EmptyBorder(2, 4, 2, 4)
            return this
        }
    }
    private val feedbackHistoryModel = object : javax.swing.table.DefaultTableModel(
        arrayOf<Any>("时间", "反馈内容", "状态", "回复"), 0
    ) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private val feedbackHistoryTable = JBTable(feedbackHistoryModel).apply {
        rowHeight = 24
        tableHeader.reorderingAllowed = false
        selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        for (i in 0 until columnCount) {
            columnModel.getColumn(i).cellRenderer =
                if (i == 1 || i == 3) feedbackWrapRenderer else feedbackTipRenderer
            columnModel.getColumn(i).preferredWidth = intArrayOf(110, 260, 60, 240)[i]
        }
        // 拖动列宽后重新折行计算行高
        columnModel.addColumnModelListener(object : javax.swing.event.TableColumnModelListener {
            override fun columnAdded(e: javax.swing.event.TableColumnModelEvent?) {}
            override fun columnRemoved(e: javax.swing.event.TableColumnModelEvent?) {}
            override fun columnMoved(e: javax.swing.event.TableColumnModelEvent?) {}
            override fun columnMarginChanged(e: javax.swing.event.ChangeEvent?) { updateFeedbackRowHeights() }
            override fun columnSelectionChanged(e: javax.swing.event.ListSelectionEvent?) {}
        })
    }
    private val feedbackRefreshBtn = JButton("刷新")
    private val feedbackDeleteBtn  = JButton("删除选中")
    /** 与表格行一一对应的反馈 id（服务端主键），删除时用 */
    private val feedbackIds = mutableListOf<String>()
    /** "我的反馈"整块面板：无反馈数据时隐藏 */
    private var feedbackHistorySection: JPanel? = null

    override fun getDisplayName() = "StockLite"

    override fun createComponent(): JComponent {
        val panel = JPanel(GridBagLayout())
        val gbc = GridBagConstraints().apply {
            insets = Insets(2, 8, 2, 8)
            anchor = GridBagConstraints.WEST
            fill   = GridBagConstraints.HORIZONTAL
            weightx = 1.0
            gridx   = 0
        }

        fun sepInto(target: JPanel, c: GridBagConstraints, text: String, row: Int) {
            c.gridy = row; c.insets = Insets(12, 8, 2, 8)
            target.add(JSeparator(), c)
            c.gridy = row + 1; c.insets = Insets(2, 8, 4, 8)
            target.add(JLabel("<html><b>$text</b></html>"), c)
        }

        fun sep(text: String, row: Int) = sepInto(panel, gbc, text, row)

        fun optionalRow(key: String, label: String, boxes: MutableMap<String, JBCheckBox>, row: Int) {
            gbc.gridy = row; gbc.insets = Insets(2, 8, 2, 8)
            val cb = JBCheckBox(label); boxes[key] = cb; panel.add(cb, gbc)
        }

        fun intervalRow(label: String, spinner: JSpinner, row: Int) {
            gbc.gridy = row; gbc.insets = Insets(2, 8, 2, 8)
            val rowPanel = JPanel().apply {
                layout = java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)
                add(JLabel(label))
                spinner.preferredSize = java.awt.Dimension(70, spinner.preferredSize.height)
                add(spinner)
            }
            panel.add(rowPanel, gbc)
        }

        var row = 0

        // ── 界面语言 ──
        sep(L10n.settingsLanguage, row); row += 2
        langRadios.values.forEach { rb -> gbc.gridy = row++; panel.add(rb, gbc) }

        // ── 颜色方案 ──
        sep(L10n.settingsColorScheme, row); row += 2
        colorRadios.values.forEach { rb ->
            gbc.gridy = row++; gbc.insets = Insets(2, 8, 2, 8)
            panel.add(rb, gbc)
            if (rb === colorRadios["CUSTOM"]) {
                // 自定义配色的取色控件：仅选中"自定义"时可用
                gbc.gridy = row++; gbc.insets = Insets(2, 44, 2, 8)
                panel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
                    add(JLabel(L10n.settingsCustomUp)); add(customUpButton)
                    add(Box.createHorizontalStrut(14))
                    add(JLabel(L10n.settingsCustomDown)); add(customDownButton)
                    add(Box.createHorizontalStrut(14))
                    add(resetCustomBtn)
                }, gbc)
            }
        }
        // 方案预览：颜色随当前选中的方案（含自定义）变化
        gbc.gridy = row++; gbc.insets = Insets(2, 24, 2, 8)
        panel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
            add(JLabel(L10n.settingsColorPreview)); add(customPreview)
        }, gbc)
        gbc.gridy = row++; gbc.insets = Insets(2, 24, 2, 8)
        panel.add(deviationColorCheckBox, gbc)
        gbc.insets = Insets(2, 8, 2, 8)  // 恢复后续区块的默认缩进

        // ── 刷新间隔 ──
        sep(L10n.settingsRefreshIntervals, row); row += 2
        intervalRow(L10n.settingsStockInterval,  stockIntervalSpinner,  row++)
        intervalRow(L10n.settingsBookInterval,   bookIntervalSpinner,   row++)
        intervalRow(L10n.settingsFundInterval,   fundIntervalSpinner,   row++)
        intervalRow(L10n.settingsGlobalInterval, globalIntervalSpinner, row++)
        intervalRow(L10n.settingsCryptoInterval, cryptoIntervalSpinner, row++)

        // ── 功能开关（按用途分组，灰体小标题 + 缩进复选框）──
        sep(L10n.settingsFeatures, row); row += 2

        fun group(text: String, row: Int): Int {
            gbc.gridy = row; gbc.insets = Insets(8, 12, 2, 8)
            panel.add(JLabel("<html><font color='gray'><b>$text</b></font></html>"), gbc)
            return row + 1
        }
        fun cbRow(cb: JComponent, row: Int): Int {
            gbc.gridy = row; gbc.insets = Insets(2, 24, 2, 8)
            panel.add(cb, gbc)
            return row + 1
        }

        row = group(L10n.settingsGroupPanels, row)
        // 股票标签页固定显示不可关，其余按展示顺序排列；子选项紧跟所属复选项
        fun subRow(cb: JComponent, row: Int): Int {
            gbc.gridy = row; gbc.insets = Insets(2, 44, 2, 8)
            panel.add(cb, gbc)
            return row + 1
        }
        row = cbRow(fundPanelCheckBox, row)
        row = cbRow(futurePanelCheckBox, row)
        row = cbRow(globalPanelCheckBox, row)
        // 全球标签页的子选项：选择显示哪些全球指数
        val globalIndexRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
            add(JLabel(L10n.settingsGlobalIndexPicker))
            add(globalIndexPickerBtn)
        }
        row = subRow(globalIndexRow, row)
        globalIndexPickerBtn.addActionListener {
            val dlg = com.stocklite.plugin.ui.dialogs.GlobalIndexPickerDialog(
                pendingHiddenGlobalIndexes, pendingOptionalGlobalIndexes)
            if (dlg.showAndGet()) {
                pendingHiddenGlobalIndexes     = dlg.hiddenSymbols().toMutableSet()
                pendingOptionalGlobalIndexes   = dlg.enabledOptionalSymbols().toMutableSet()
                updateGlobalIndexPickerText()
            }
        }
        row = cbRow(cryptoPanelCheckBox, row)
        row = cbRow(sectorPanelCheckBox, row)
        row = cbRow(shortTermPanelCheckBox, row)
        // 短线题材的子选项：AI 精选
        row = subRow(shortTermAiCheckBox, row)
        row = cbRow(ipoPanelCheckBox, row)
        row = cbRow(usMarketPanelCheckBox, row)
        row = cbRow(apiLogPanelCheckBox, row)
        // 聊天室：勾选时先弹协议；远程关闭时置灰并在下方说明原因
        row = cbRow(chatPanelCheckBox, row)
        // 聊天室子选项：新消息图标闪烁提醒
        row = subRow(chatMessageNotifyCheckBox, row)
        gbc.gridy = row; gbc.insets = Insets(0, 44, 2, 8)
        panel.add(chatRemoteHint, gbc); row++
        gbc.insets = Insets(2, 8, 2, 8)
        row = group(L10n.settingsGroupAlerts, row)
        listOf(alertsCheckBox, fundNavAlertCheckBox, sealShrinkCheckBox).forEach { cb -> row = cbRow(cb, row) }
        // 封单提醒的子选项：更深一级缩进表明从属关系
        gbc.gridy = row; gbc.insets = Insets(2, 44, 2, 8)
        panel.add(sealHoldingOnlyCheckBox, gbc); row++
        gbc.gridy = row; gbc.insets = Insets(2, 24, 2, 8)
        panel.add(updateNotifyCheckBox, gbc); row++
        row = group(L10n.settingsGroupDisplay, row)
        listOf(chartMACheckBox, chartVolumeCheckBox, chartZeroLineCheckBox, chartIntradayAvgCheckBox, tradeMarkerCheckBox, sealLotsCheckBox, portfolioBarCheckBox).forEach { cb -> row = cbRow(cb, row) }
        // 隐秘模式三态单选：灰体小标题 + 与复选框同缩进，保持与其他分组一致的视觉层级
        row = group(L10n.settingsStealth, row)
        stealthRadios.values.forEach { rb ->
            gbc.gridy = row; gbc.insets = Insets(2, 24, 2, 8)
            panel.add(rb, gbc); row++
        }
        // 隐秘模式子选项：与三态单选对齐
        gbc.gridy = row; gbc.insets = Insets(2, 24, 2, 8)
        panel.add(stealthUiCheckBox, gbc); row++
        gbc.gridy = row; gbc.insets = Insets(2, 24, 2, 8)
        // 行内间距用 strut 控制：FlowLayout 的 hgap 会在最左侧多缩进 6px，导致与同组复选框对不齐
        panel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
            add(stealthRenameCheckBox)
            add(javax.swing.Box.createHorizontalStrut(8))
            add(stealthNameField)
            add(javax.swing.Box.createHorizontalStrut(8))
            add(JLabel("<html><font color='gray' size='2'>${L10n.settingsStealthNameHint}</font></html>"))
        }, gbc); row++
        gbc.insets = Insets(2, 8, 2, 8)  // 恢复后续区块的默认缩进

        // 隐私：匿名使用统计（只含版本/系统/面板开关，关闭后彻底停止上报）
        row = group(L10n.settingsGroupPrivacy, row)
        row = cbRow(usageStatsCheckBox, row)

        // AI 分析入口：底部栏与右键菜单各自独立开关
        row = group(L10n.settingsGroupAi, row)
        listOf(aiBarCheckBox, aiDeepAnalysisCheckBox).forEach { cb -> row = cbRow(cb, row) }

        // ── 状态栏轮播管理 ──
        sep(L10n.settingsCarousel, row); row += 2
        gbc.gridy = row++; gbc.insets = Insets(0, 8, 4, 8)
        panel.add(JLabel("<html><font color='gray' size='2'>${L10n.settingsCarouselHint}</font></html>"), gbc)
        intervalRow(L10n.settingsCarouselInterval, carouselIntervalSpinner, row++)
        gbc.gridy = row++; gbc.insets = Insets(2, 8, 2, 8)
        val carouselScroll = JBScrollPane(carouselTable).apply {
            preferredSize = java.awt.Dimension(440, 110)
        }
        val carouselBtnCol = JPanel().apply {
            layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS)
            listOf(carouselUpBtn, carouselDownBtn, carouselRemoveBtn).forEach { btn ->
                btn.alignmentX = java.awt.Component.LEFT_ALIGNMENT
                btn.maximumSize = java.awt.Dimension(96, btn.preferredSize.height)
                add(btn)
                add(Box.createVerticalStrut(4))
            }
            add(Box.createVerticalGlue())
        }
        val carouselPanel = JPanel(java.awt.BorderLayout(6, 0)).apply {
            add(carouselScroll, java.awt.BorderLayout.CENTER)
            add(carouselBtnCol, java.awt.BorderLayout.EAST)
        }
        panel.add(carouselPanel, gbc)
        gbc.gridy = row++; gbc.insets = Insets(0, 8, 4, 8)
        panel.add(carouselEmptyLabel, gbc)
        gbc.insets = Insets(2, 8, 2, 8)

        // ── AI 分析 ──
        sep(L10n.settingsAiSection, row); row += 2
        gbc.gridy = row++
        val aiKeyRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
            add(JLabel(L10n.settingsAiApiKey))
            add(Box.createHorizontalStrut(4))
            add(apiKeyField)
            add(Box.createHorizontalStrut(8))
            add(deepseekKeyLinkLabel)
        }
        panel.add(aiKeyRow, gbc)
        gbc.gridy = row++
        val aiModelRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
            add(JLabel(L10n.settingsAiModel))
            add(Box.createHorizontalStrut(4))
            add(modelCombo)
            add(Box.createHorizontalStrut(4))
            add(fetchModelsBtn)
        }
        panel.add(aiModelRow, gbc)
        fetchModelsBtn.addActionListener { loadModels(String(apiKeyField.password)) }
        gbc.gridy = row++; gbc.insets = Insets(0, 28, 2, 8)
        panel.add(modelHintLabel, gbc)
        gbc.insets = Insets(2, 8, 2, 8)
        gbc.gridy = row++
        val balanceRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
            add(queryBalanceBtn); add(Box.createHorizontalStrut(8)); add(balanceLabel)
        }
        panel.add(balanceRow, gbc)
        queryBalanceBtn.addActionListener { queryBalance(String(apiKeyField.password)) }
        gbc.gridy = row++
        panel.add(JLabel("<html><font color='gray'><i>${L10n.settingsAiHint}</i></font></html>"), gbc)

        // ── AI 功能增强 ──
        sep("AI 功能增强", row); row += 2
        gbc.gridy = row++; panel.add(aiInjectDataCheckBox, gbc)
        gbc.gridy = row++; panel.add(aiWebSearchCheckBox, gbc)

        tavilyRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 4, 0)).apply {
            add(JLabel("Tavily Key："))
            add(tavilyKeyField)
            add(Box.createHorizontalStrut(6))
            add(tavilyLinkLabel)
            add(Box.createHorizontalStrut(16))
            add(JLabel("最大搜索轮次："))
            webSearchRoundsSpinner.preferredSize = java.awt.Dimension(60, webSearchRoundsSpinner.preferredSize.height)
            add(webSearchRoundsSpinner)
            add(Box.createHorizontalStrut(4))
            add(JLabel("<html><font color='gray'>（2 ~ 20）</font></html>"))
        }
        gbc.gridy = row++; gbc.insets = Insets(0, 24, 2, 8)
        panel.add(tavilyRow, gbc)
        gbc.insets = Insets(2, 8, 2, 8)

        gbc.gridy = row++; panel.add(aiDeepReasonCheckBox, gbc)

        // 联网搜索开关联动 Tavily Key 行的显示
        aiWebSearchCheckBox.addActionListener { updateTavilyVisibility() }

        // ── 数据管理 ──
        sep(L10n.settingsDataMgmt, row); row += 2
        gbc.gridy = row++
        val importExportBtn = JButton(L10n.btnExportData + " / " + L10n.btnImportData)
        importExportBtn.addActionListener { ImportExportDialog().show() }
        panel.add(importExportBtn, gbc)
        gbc.gridy = row++
        val cloudBackupBtn = JButton(L10n.btnCloudBackup)
        cloudBackupBtn.addActionListener { CloudBackupDialog().show() }
        panel.add(cloudBackupBtn, gbc)

        // ── 股票列 ──
        sep(L10n.settingsStockCols, row); row += 2
        gbc.gridy = row++; gbc.insets = Insets(0, 8, 2, 8)
        panel.add(stockColsHint, gbc)
        gbc.insets = Insets(2, 8, 2, 8)
        for ((key, label) in stockColumns) {
            optionalRow(key, label, stockBoxes, row++)
            if (key == "name") {
                // 名称列的子选项：显示代码
                gbc.gridy = row++; gbc.insets = Insets(2, 24, 2, 8)
                panel.add(stockShowCodeCheckBox, gbc)
                gbc.insets = Insets(2, 8, 2, 8)
            }
        }
        guardAtLeastOneColumn(stockBoxes, stockColsHint)
        stockBoxes["name"]?.addItemListener {
            stockShowCodeCheckBox.isEnabled = stockBoxes["name"]?.isSelected == true
        }

        // ── 基金列 ──
        sep(L10n.settingsFundCols, row); row += 2
        gbc.gridy = row++; gbc.insets = Insets(0, 8, 2, 8)
        panel.add(fundColsHint, gbc)
        gbc.insets = Insets(2, 8, 2, 8)
        for ((key, label) in fundColumns) optionalRow(key, label, fundBoxes, row++)
        guardAtLeastOneColumn(fundBoxes, fundColsHint)

        // ── 汇率 / 成本口径 / 交易费率（使用率较低：收进底部可折叠分组，默认折叠）──
        val advancedPanel = JPanel(GridBagLayout())
        val advGbc = GridBagConstraints().apply {
            insets = Insets(2, 8, 2, 8)
            anchor = GridBagConstraints.WEST
            fill   = GridBagConstraints.HORIZONTAL
            weightx = 1.0
            gridx   = 0
        }
        var advRow = 0

        // 汇率折算
        sepInto(advancedPanel, advGbc, L10n.settingsFx, advRow); advRow += 2
        advGbc.insets = Insets(2, 8, 2, 8)
        advGbc.gridy = advRow++
        advancedPanel.add(fxEnabledCheckBox, advGbc)
        advGbc.gridy = advRow++
        advancedPanel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
            add(JLabel(L10n.settingsFxMode)); add(fxModeCombo)
            add(Box.createHorizontalStrut(14))
            add(JLabel(L10n.settingsFxBasis)); add(fxBasisCombo)
        }, advGbc)
        advGbc.gridy = advRow++
        advancedPanel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
            add(JLabel(L10n.settingsFxManualUsd)); add(fxUsdField)
            add(Box.createHorizontalStrut(14))
            add(JLabel(L10n.settingsFxManualHkd)); add(fxHkdField)
            add(Box.createHorizontalStrut(14))
            add(fxRefreshBtn)
        }, advGbc)
        advGbc.gridy = advRow++
        advancedPanel.add(fxStatusLabel, advGbc)

        // 持仓成本口径
        sepInto(advancedPanel, advGbc, L10n.settingsCostBasis, advRow); advRow += 2
        costBasisRadios.values.forEach { rb ->
            advGbc.gridy = advRow++; advGbc.insets = Insets(2, 8, 2, 8)
            advancedPanel.add(rb, advGbc)
        }
        advGbc.gridy = advRow++; advGbc.insets = Insets(0, 8, 4, 8)
        advancedPanel.add(JLabel("<html><font color='gray' size='2'>${L10n.settingsCostBasisTip}</font></html>"), advGbc)
        advGbc.insets = Insets(2, 8, 2, 8)

        // 交易费用（按市场方案：佣金/印花税/过户费/规费，计入成本与盈亏）
        sepInto(advancedPanel, advGbc, L10n.settingsTradeFee, advRow); advRow += 2
        advGbc.gridy = advRow++; advGbc.insets = Insets(2, 8, 2, 8)
        advancedPanel.add(tradeFeeEnabledCheckBox, advGbc)
        // 市场 / 佣金 / 最低佣金
        advGbc.gridy = advRow++
        advancedPanel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
            add(JLabel(L10n.settingsFeeMarket)); add(tradeFeeMarketCombo)
            add(Box.createHorizontalStrut(14))
            add(JLabel(L10n.settingsFeeCommission)); add(feeCommissionField)
            add(Box.createHorizontalStrut(14))
            add(JLabel(L10n.settingsFeeMinCommission)); add(feeMinCommissionField)
        }, advGbc)
        // 印花税 / 过户费
        advGbc.gridy = advRow++
        advancedPanel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
            add(JLabel(L10n.settingsFeeStamp)); add(feeStampField)
            add(Box.createHorizontalStrut(14))
            add(JLabel(L10n.settingsFeeTransfer)); add(feeTransferField)
        }, advGbc)
        // 规费 / 恢复默认
        advGbc.gridy = advRow++
        advancedPanel.add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
            add(JLabel(L10n.settingsFeeRegulatory)); add(feeRegulatoryField)
            add(Box.createHorizontalStrut(14))
            add(feeResetDefaultsBtn)
        }, advGbc)
        // 该市场默认口径说明：独占一行、默认字号，随面板宽度换行
        advGbc.gridy = advRow++; advGbc.insets = Insets(4, 8, 2, 8)
        advancedPanel.add(feeMarketNoteLabel, advGbc)
        advGbc.gridy = advRow++; advGbc.insets = Insets(0, 8, 4, 8)
        advancedPanel.add(JLabel("<html><font color='gray' size='2'>${L10n.settingsFeeTip}</font></html>"), advGbc)
        advGbc.insets = Insets(2, 8, 2, 8)

        // 市场切换先保存当前输入再载入目标市场；费率变更由 apply() 统一落盘并重算
        tradeFeeMarketCombo.addActionListener { switchFeeMarket() }
        feeResetDefaultsBtn.addActionListener { resetCurrentFeeMarketDefaults() }
        tradeFeeEnabledCheckBox.addActionListener { updateFeeFieldState() }

        // 折叠标题：默认收起，点击展开/收起
        gbc.gridy = row; gbc.insets = Insets(12, 8, 2, 8)
        panel.add(JSeparator(), gbc)
        val advancedToggle = JLabel().apply {
            cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
            toolTipText = L10n.settingsAdvancedTip
        }
        gbc.gridy = row + 1; gbc.insets = Insets(2, 8, 4, 8)
        panel.add(advancedToggle, gbc)
        row += 2
        var advancedExpanded = false
        fun renderAdvancedToggle() {
            advancedToggle.text = "<html><b>${if (advancedExpanded) "▼" else "▶"} ${L10n.settingsAdvanced}</b></html>"
        }
        renderAdvancedToggle()
        advancedPanel.isVisible = false
        advancedToggle.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent) {
                advancedExpanded = !advancedExpanded
                advancedPanel.isVisible = advancedExpanded
                renderAdvancedToggle()
                panel.revalidate()
                panel.repaint()
            }
        })
        gbc.gridy = row++; gbc.insets = Insets(0, 0, 0, 0)
        panel.add(advancedPanel, gbc)
        gbc.insets = Insets(2, 8, 2, 8)

        // ── 意见反馈 ──
        sep("意见反馈", row); row += 2
        gbc.gridy = row++
        panel.add(JBScrollPane(feedbackArea).apply {
            preferredSize = java.awt.Dimension(420, 90)
        }, gbc)
        gbc.gridy = row++
        val feedbackRow = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0)).apply {
            add(feedbackSendBtn)
            add(Box.createHorizontalStrut(8))
            add(feedbackStatus)
        }
        panel.add(feedbackRow, gbc)
        feedbackSendBtn.addActionListener { sendFeedback() }

        // 我的反馈历史（仅在配置了 Supabase 反馈后端时显示；旧通道不支持查询回复）
        if (FeedbackService.configured) {
            gbc.gridy = row++
            val historyHeader = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 6, 0)).apply {
                add(JLabel("我的反馈"))
                add(feedbackRefreshBtn)
                add(feedbackDeleteBtn)
            }
            val historySection = JPanel(java.awt.BorderLayout()).apply {
                add(historyHeader, java.awt.BorderLayout.NORTH)
                add(JBScrollPane(feedbackHistoryTable).apply {
                    preferredSize = java.awt.Dimension(420, 160)
                }, java.awt.BorderLayout.CENTER)
            }
            feedbackHistorySection = historySection
            panel.add(historySection, gbc)
            feedbackRefreshBtn.addActionListener { loadFeedbackHistory() }
            feedbackDeleteBtn.addActionListener { deleteSelectedFeedback() }
        }

        // ── 支持作者（打赏） ──
        sep(L10n.settingsDonate, row); row += 2
        gbc.gridy = row++; gbc.insets = Insets(2, 8, 8, 8)
        panel.add(donateButton, gbc)
        donateButton.addActionListener { com.stocklite.plugin.ui.dialogs.DonateDialog().show() }

        // 撑开底部
        gbc.gridy = row; gbc.weighty = 1.0; gbc.fill = GridBagConstraints.BOTH
        panel.add(JPanel(), gbc)

        chatPanelCheckBox.addActionListener { onChatCheckToggled() }
        chatMessageNotifyCheckBox.addActionListener { onChatNotifyToggled() }
        fundPanelCheckBox.addActionListener { updateFundNavAlertState() }
        ChatService.addConfigListener(chatConfigListener)
        // 打开设置时后台刷新远程开关，失败保持上次已知状态（离线也能看到正确置灰）
        ChatService.refreshConfigAsync()

        reset()
        // API Key 变化时同步「底部 AI 分析栏」开关：无 Key 置灰并关闭，填入 Key 恢复上次设定
        apiKeyField.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(e: javax.swing.event.DocumentEvent)  = onApiKeyEdited()
            override fun removeUpdate(e: javax.swing.event.DocumentEvent)  = onApiKeyEdited()
            override fun changedUpdate(e: javax.swing.event.DocumentEvent) = onApiKeyEdited()
        })
        return JBScrollPane(panel).apply { border = null }
    }

    private fun onApiKeyEdited() {
        if (resettingAiBar) return
        val hasKey = String(apiKeyField.password).isNotBlank()
        deepseekKeyLinkLabel.isVisible = !hasKey
        aiBarCheckBox.isEnabled = hasKey
        aiBarCheckBox.toolTipText = if (hasKey) null else "请先填写 DeepSeek API Key"
        when {
            !hasKey             -> aiBarCheckBox.isSelected = false
            // 新填入 Key：按上次保存的开关设定恢复（默认开启）
            !apiKeyPresentAtReset -> aiBarCheckBox.isSelected =
                StockliteState.getInstance().enableAiAnalysisBar
        }
        apiKeyPresentAtReset = hasKey
        scheduleModelFetch()
    }

    /** 输入停顿后再拉取模型列表，避免每次按键都请求接口 */
    private fun scheduleModelFetch() {
        modelDebounceTimer?.stop()
        modelDebounceTimer = null
        val key = String(apiKeyField.password).trim()
        if (key.isEmpty()) {
            lastRequestedModelKey = ""
            modelHintLabel.text = ""
            return
        }
        if (key == lastRequestedModelKey) return
        modelDebounceTimer = javax.swing.Timer(600) {
            modelDebounceTimer = null
            loadModels(String(apiKeyField.password))
        }.apply {
            isRepeats = false
            start()
        }
    }

    private fun modelDisplayText(info: AiAnalysisService.DeepSeekModelInfo): String {
        val displayName = info.name.ifBlank { KNOWN_MODEL_NAMES[info.id].orEmpty() }
        val base = displayName.ifBlank { info.id }
        val extras = ArrayList<String>(2)
        if (displayName.isNotBlank() && displayName != info.id) extras.add(info.id)
        if (info.supportsImage) extras.add(L10n.aiModelSupportsImage)
        return if (extras.isEmpty()) base else "$base（${extras.joinToString(" · ")}）"
    }

    private fun modelTooltip(info: AiAnalysisService.DeepSeekModelInfo): String {
        val lines = ArrayList<String>(5)
        lines.add("<b>${htmlEscape(modelDisplayText(info))}</b>")
        lines.add(L10n.aiModelIdTip + htmlEscape(info.id))
        info.contextWindow?.let { lines.add(L10n.aiModelContextTip(String.format("%,d", it))) }
        info.maxOutputTokens?.let { lines.add(L10n.aiModelMaxOutputTip(String.format("%,d", it))) }
        if (info.inputModalities.isNotEmpty()) {
            val modalities = info.inputModalities.joinToString(" / ") { modality ->
                when (modality.lowercase()) {
                    "text" -> L10n.aiModelInputText
                    "image" -> L10n.aiModelInputImage
                    else -> htmlEscape(modality)
                }
            }
            lines.add(L10n.aiModelInputTip + modalities)
        }
        return "<html>" + lines.joinToString("<br>") + "</html>"
    }

    private fun htmlEscape(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun updateModelComboTooltip() {
        modelCombo.toolTipText = (modelCombo.selectedItem as? AiAnalysisService.DeepSeekModelInfo)
            ?.let { modelTooltip(it) }
    }

    /** 按模型 ID 选中下拉项；列表中还没有时先加入占位项（旧模型名会归一化为当前默认模型） */
    private fun selectModelInCombo(id: String) {
        val normalized = AiAnalysisService.normalizeModelId(id)
        for (i in 0 until modelCombo.itemCount) {
            val item = modelCombo.getItemAt(i)
            if (item?.id == normalized) {
                modelCombo.selectedItem = item
                return
            }
        }
        val placeholder = AiAnalysisService.DeepSeekModelInfo(
            id = normalized,
            name = KNOWN_MODEL_NAMES[normalized] ?: ""
        )
        modelCombo.addItem(placeholder)
        modelCombo.selectedItem = placeholder
    }

    /** 聊天协议尚未同意时弹窗确认；同意后写入协议版本 */
    private fun ensureChatAgreementAccepted(): Boolean {
        val state = StockliteState.getInstance()
        val version = ChatService.noticeVersion()
        if (state.chatNoticeAcceptedVersion == version) return true
        if (!ChatAgreementDialog(version, ChatService.noticeText()).showAndGet()) return false
        state.mutation { state.chatNoticeAcceptedVersion = version }
        return true
    }

    /** 勾选聊天室先弹协议；拒绝则回滚勾选。取消勾选无需协议 */
    private fun onChatCheckToggled() {
        if (!chatCheckReverting && chatPanelCheckBox.isSelected && !ensureChatAgreementAccepted()) {
            chatCheckReverting = true
            try {
                chatPanelCheckBox.isSelected = !chatPanelCheckBox.isSelected
            } finally {
                chatCheckReverting = false
            }
        }
        updateChatNotifyState()
    }

    /** 勾选新消息提醒先弹协议；拒绝则回滚勾选。取消勾选无需协议 */
    private fun onChatNotifyToggled() {
        if (!chatNotifyReverting && chatMessageNotifyCheckBox.isSelected && !ensureChatAgreementAccepted()) {
            chatNotifyReverting = true
            try {
                chatMessageNotifyCheckBox.isSelected = !chatMessageNotifyCheckBox.isSelected
            } finally {
                chatNotifyReverting = false
            }
        }
    }

    /** 新消息提醒依赖聊天标签页与远程开关：不可用时置灰并说明原因，保留原勾选 */
    private fun updateChatNotifyState() {
        val state = StockliteState.getInstance()
        val remoteAvailable = !state.chatRemoteChecked || state.chatRemoteEnabled
        chatMessageNotifyCheckBox.isEnabled = remoteAvailable && chatPanelCheckBox.isSelected
        chatMessageNotifyCheckBox.toolTipText = when {
            !remoteAvailable -> L10n.settingsChatPausedReason(ChatService.disabledReason())
            !chatPanelCheckBox.isSelected -> L10n.settingsChatNotifyNeedChatTab
            else -> null
        }
    }

    /** 基金标签页隐藏时不发送净值通知：对应通知开关置灰并保留原勾选，重新显示后恢复 */
    private fun updateFundNavAlertState() {
        val fundVisible = fundPanelCheckBox.isSelected
        fundNavAlertCheckBox.isEnabled = fundVisible
        fundNavAlertCheckBox.toolTipText =
            if (fundVisible) null else L10n.settingsFundNavAlertDisabledTip
    }

    /** 远程关闭时置灰并附带原因；恢复后重新可用，保留用户原有勾选 */
    private fun applyChatRemoteState() {
        val state = StockliteState.getInstance()
        val available = !state.chatRemoteChecked || state.chatRemoteEnabled
        chatPanelCheckBox.isEnabled = available
        if (!available) {
            val reason = L10n.settingsChatPausedReason(ChatService.disabledReason())
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            chatRemoteHint.text = "<html><div style='width:420px'>$reason</div></html>"
            chatRemoteHint.isVisible = true
            chatPanelCheckBox.toolTipText = L10n.settingsChatPausedReason(ChatService.disabledReason())
        } else {
            chatRemoteHint.isVisible = false
            chatPanelCheckBox.toolTipText = null
        }
        updateChatNotifyState()
    }

    override fun disposeUIResources() {
        modelDebounceTimer?.stop()
        modelDebounceTimer = null
        modelFetchSeq++
        ChatService.removeConfigListener(chatConfigListener)
    }

    /** 打开系统取色器；选完自动勾选"自定义"并即时刷新色块/预览 */
    private fun pickCustomColor(up: Boolean) {
        val chosen = javax.swing.JColorChooser.showDialog(
            if (up) customUpButton else customDownButton,
            if (up) L10n.settingsCustomUp else L10n.settingsCustomDown,
            if (up) pendingCustomUp else pendingCustomDown
        ) ?: return
        if (up) pendingCustomUp = chosen else pendingCustomDown = chosen
        updateCustomColorUI()
    }

    private fun resetCustomColors() {
        pendingCustomUp   = QuoteRenderer.parseHex(StockliteState.CUSTOM_UP_DEFAULT, Color(0xE53935))
        pendingCustomDown = QuoteRenderer.parseHex(StockliteState.CUSTOM_DOWN_DEFAULT, Color(0x2E9D4F))
        updateCustomColorUI()
    }

    private fun updateCustomColorUI() {
        val scheme = colorRadios.entries.firstOrNull { it.value.isSelected }?.key ?: "RED_UP"
        val customActive = scheme == "CUSTOM"
        // 只有选中"自定义"时才开放取色交互
        customUpButton.isEnabled = customActive
        customDownButton.isEnabled = customActive
        resetCustomBtn.isEnabled = customActive

        fun style(btn: JButton, c: Color) {
            btn.background = c
            btn.text = colorToHex(c)
            // 色块图标保证在 IntelliJ 主题下也可见（部分 LAF 会覆盖按钮背景色）
            btn.icon = object : javax.swing.Icon {
                override fun getIconWidth() = 16
                override fun getIconHeight() = 16
                override fun paintIcon(comp: java.awt.Component?, g: java.awt.Graphics, x: Int, y: Int) {
                    g.color = c
                    g.fillRect(x, y, 16, 16)
                    g.color = Color.GRAY
                    g.drawRect(x, y, 15, 15)
                }
            }
            // 按亮度切换文字黑白，任何底色下 hex 都清晰可读
            val lum = 0.299 * c.red + 0.587 * c.green + 0.114 * c.blue
            btn.foreground = if (lum > 140) Color.BLACK else Color.WHITE
            btn.isOpaque = true
            btn.isContentAreaFilled = true
        }
        style(customUpButton, pendingCustomUp)
        style(customDownButton, pendingCustomDown)

        // 预览跟随当前方案：预置方案用其真实配色，无颜色时用默认文字色
        val neutral = customPreview.foreground ?: Color.GRAY
        val (up, down) = when (scheme) {
            "RED_UP"   -> QuoteRenderer.RED to QuoteRenderer.GREEN
            "RED_DOWN" -> QuoteRenderer.GREEN to QuoteRenderer.RED
            "BLACK_UP" -> QuoteRenderer.MONO_UP to QuoteRenderer.MONO_DOWN
            "CUSTOM"   -> pendingCustomUp to pendingCustomDown
            else       -> neutral to neutral
        }
        customPreview.text = "<html><span style='color:${QuoteRenderer.hex(up)}'><b>▲ +1.23%</b></span>" +
            "&nbsp;&nbsp;<span style='color:${QuoteRenderer.hex(down)}'><b>▼ -1.23%</b></span></html>"
    }

    private fun colorToHex(c: Color): String =
        String.format(java.util.Locale.ROOT, "#%02X%02X%02X", c.red, c.green, c.blue)

    /** 按钮文案：选择显示指数… (可见数/总数)，可见性规则与 visibleGlobalIndexes 一致 */
    private fun updateGlobalIndexPickerText() {
        val all = com.stocklite.plugin.service.MarketDataService.GLOBAL_INDEXES
        val visible = all.count {
            if (it.optional) it.symbol in pendingOptionalGlobalIndexes
            else it.symbol !in pendingHiddenGlobalIndexes
        }
        globalIndexPickerBtn.text = "${L10n.btnChooseGlobalIndexes} (${visible}/${all.size})"
    }

    // ── 状态栏轮播表格辅助 ──

    private fun carouselDisplayName(kind: String, symbol: String): String {
        val st = StockliteState.getInstance()
        return when (kind) {
            StatusBarCarouselData.KIND_STOCK -> st.stocks.firstOrNull { it.symbol == symbol }
                ?.let { it.alias.ifBlank { it.name } } ?: symbol
            StatusBarCarouselData.KIND_FUTURE -> st.futures.firstOrNull { it.symbol == symbol }
                ?.let { it.alias.ifBlank { it.name } } ?: symbol
            StatusBarCarouselData.KIND_GLOBAL -> st.globalIndexAliases[symbol]?.takeIf { it.isNotBlank() }
                ?: com.stocklite.plugin.service.MarketDataService.GLOBAL_INDEXES
                    .firstOrNull { it.symbol == symbol }
                    ?.let { if (L10n.isEn()) it.nameEn else it.nameCn } ?: symbol
            else -> symbol
        }
    }

    private fun updateCarouselEmptyHint() {
        carouselEmptyLabel.isVisible = pendingCarouselRows.isEmpty()
    }

    private fun moveSelectedCarouselRow(delta: Int) {
        val from = carouselTable.selectedRow
        val to = from + delta
        if (from !in pendingCarouselRows.indices || to !in pendingCarouselRows.indices) return
        val item = pendingCarouselRows.removeAt(from)
        pendingCarouselRows.add(to, item)
        carouselTableModel.fireTableDataChanged()
        carouselTable.setRowSelectionInterval(to, to)
    }

    private fun removeSelectedCarouselRows() {
        val rows = carouselTable.selectedRows.sortedDescending()
        if (rows.isEmpty()) return
        rows.forEach { if (it in pendingCarouselRows.indices) pendingCarouselRows.removeAt(it) }
        carouselTableModel.fireTableDataChanged()
        updateCarouselEmptyHint()
    }

    override fun isModified(): Boolean {
        val state = StockliteState.getInstance()
        val sv = state.effectiveStockColumns()
        val fv = state.effectiveFundColumns()
        val selectedScheme = colorRadios.entries.firstOrNull { it.value.isSelected }?.key ?: "RED_UP"
        val selectedCostBasis = costBasisRadios.entries.firstOrNull { it.value.isSelected }?.key
            ?: StockliteState.COST_BASIS_AVG
        val selectedLang   = langRadios.entries.firstOrNull  { it.value.isSelected }?.key ?: "ZH"
        val selectedStealth = stealthRadios.entries.firstOrNull { it.value.isSelected }?.key ?: "OFF"
        val stateUpColor    = QuoteRenderer.parseHex(state.customUpColor, Color(0xE53935))
        val stateDownColor  = QuoteRenderer.parseHex(state.customDownColor, Color(0x2E9D4F))
        val selectedModelId = (modelCombo.selectedItem as? AiAnalysisService.DeepSeekModelInfo)?.id
            ?: AiAnalysisService.DEFAULT_MODEL
        return stockBoxes.any { (k, cb) -> cb.isSelected != sv.contains(k) } ||
               fundBoxes.any  { (k, cb) -> cb.isSelected != fv.contains(k) } ||
               stockShowCodeCheckBox.isSelected != state.showStockCodeInName ||
               selectedScheme != state.colorScheme ||
               deviationColorCheckBox.isSelected != state.deviationFollowsColor ||
               selectedCostBasis != state.costBasisMode ||
               tradeFeeEnabledCheckBox.isSelected != state.tradeFeeEnabled ||
               feeProfilesModified(state) ||
               pendingCustomUp != stateUpColor ||
               pendingCustomDown != stateDownColor ||
               selectedLang   != state.language ||
               selectedStealth != state.stealthMode ||
               stealthUiCheckBox.isSelected != state.stealthUiText ||
               stealthRenameCheckBox.isSelected != state.stealthRenameEnabled ||
               stealthNameField.text.trim() != state.stealthDisplayName ||
               (stockIntervalSpinner.value as Int)  != state.refreshIntervalStock ||
               (bookIntervalSpinner.value as Int)   != state.refreshIntervalBook  ||
               (fundIntervalSpinner.value as Int)   != state.refreshIntervalFund  ||
               (globalIntervalSpinner.value as Int) != state.refreshIntervalGlobal ||
               (cryptoIntervalSpinner.value as Int) != state.refreshIntervalCrypto ||
               fxEnabledCheckBox.isSelected != state.fxEnabled ||
               (fxModeCombo.selectedIndex == 1) != (state.fxMode == "MANUAL") ||
               (fxBasisCombo.selectedIndex == 1) != (state.fxRateBasis == "OFFSHORE") ||
               (fxUsdField.text.trim().toDoubleOrNull() ?: 0.0) != state.fxManualUsdCny ||
               (fxHkdField.text.trim().toDoubleOrNull() ?: 0.0) != state.fxManualHkdCny ||
               fundPanelCheckBox.isSelected    != state.enableFundPanel   ||
               futurePanelCheckBox.isSelected  != state.enableFuturePanel ||
               globalPanelCheckBox.isSelected  != state.enableGlobalPanel ||
               pendingHiddenGlobalIndexes != state.hiddenGlobalIndexes.toSet() ||
               pendingOptionalGlobalIndexes != state.enabledOptionalIndexes.toSet() ||
               cryptoPanelCheckBox.isSelected  != state.enableCryptoPanel ||
               sectorPanelCheckBox.isSelected  != state.enableSectorPanel ||
               shortTermPanelCheckBox.isSelected != state.enableShortTermPanel ||
               shortTermAiCheckBox.isSelected  != state.enableShortTermAi ||
               ipoPanelCheckBox.isSelected     != state.enableIpoPanel   ||
               usMarketPanelCheckBox.isSelected != state.enableUsMarketPanel ||
               apiLogPanelCheckBox.isSelected  != state.enableApiLogPanel   ||
               chatPanelCheckBox.isSelected    != state.enableChatPanel      ||
               chatMessageNotifyCheckBox.isSelected != state.enableChatMessageNotify ||
               alertsCheckBox.isSelected       != state.enablePriceAlerts ||
               fundNavAlertCheckBox.isSelected != state.enableFundNavAlert ||
               portfolioBarCheckBox.isSelected != state.enablePortfolioStatusBar ||
               pendingCarouselRows.filter { it.enabled }.map { it.kind to it.symbol } !=
                   state.statusBarCarouselItems.map { it.kind to it.symbol } ||
               (carouselIntervalSpinner.value as Int) != state.effectiveCarouselIntervalSec() ||
               chartMACheckBox.isSelected      != state.enableChartMA ||
               chartVolumeCheckBox.isSelected  != state.enableChartVolume ||
               chartZeroLineCheckBox.isSelected != state.enableChartZeroLine ||
               chartIntradayAvgCheckBox.isSelected != state.enableChartIntradayAvg ||
               tradeMarkerCheckBox.isSelected  != state.showTradeMarkers ||
               sealLotsCheckBox.isSelected     != state.enableSealLots ||
               sealShrinkCheckBox.isSelected   != state.enableSealShrinkAlert ||
               sealHoldingOnlyCheckBox.isSelected != state.sealAlertHoldingOnly ||
               updateNotifyCheckBox.isSelected != state.enableUpdateNotify ||
               aiBarCheckBox.isSelected        != state.isAiAnalysisBarActive() ||
               aiDeepAnalysisCheckBox.isSelected != state.enableAiDeepAnalysis ||
               String(apiKeyField.password)        != state.deepseekApiKey ||
               AiAnalysisService.normalizeModelId(selectedModelId) !=
                   AiAnalysisService.normalizeModelId(state.deepseekModel)  ||
               aiInjectDataCheckBox.isSelected  != state.aiInjectRealTimeData  ||
               aiWebSearchCheckBox.isSelected      != state.aiEnableWebSearch        ||
               String(tavilyKeyField.password)     != state.aiTavilyApiKey           ||
               (webSearchRoundsSpinner.value as Int) != state.aiWebSearchMaxRounds   ||
               aiDeepReasonCheckBox.isSelected  != state.aiEnableDeepReasoning ||
               usageStatsCheckBox.isSelected   != state.enableUsageStats
    }

    override fun apply() {
        val state = StockliteState.getInstance()
        val prevDeepseekKey = state.deepseekApiKey.trim()
        val selectedModelId = (modelCombo.selectedItem as? AiAnalysisService.DeepSeekModelInfo)?.id
            ?: AiAnalysisService.normalizeModelId(state.deepseekModel)
        val prevUpdateNotify = state.enableUpdateNotify
        val prevUsageStats = state.enableUsageStats
        val prevChatPanelEnabled = state.enableChatPanel
        val prevChatMessageNotify = state.enableChatMessageNotify
        val prevStealth = state.stealthMode
        val prevStealthUi = state.stealthUiText
        val prevRenameEnabled = state.stealthRenameEnabled
        val prevStealthName = state.stealthDisplayName
        val prevFxKey = "${state.fxEnabled}|${state.fxMode}|${state.fxRateBasis}|${state.fxManualUsdCny}|${state.fxManualHkdCny}"
        val prevCostBasis = state.costBasisMode
        val prevCarousel = state.statusBarCarouselItems.map { it.kind to it.symbol }
        val prevCarouselInterval = state.effectiveCarouselIntervalSec()
        val prevFeeKey = feeSettingsKey(state)
        val newFeeProfiles = buildFeeProfiles()
        // 所有设置字段在跨进程事务内一次性「读远端 → 改内存 → 立即落盘」：
        // 避免改完只置脏、延迟落盘期间被另一窗口的并发写入通过 syncLocked 覆盖回旧值。
        state.mutation {
            // 设置页拦截了取消最后一列；这里仍兜底默认列，避免异常状态下出现零列表格
            state.stockVisibleColumns = ArrayList(
                stockBoxes.filter { it.value.isSelected }.keys.sorted()
                    .ifEmpty { StockliteState.DEFAULT_STOCK_COLUMNS.sorted() })
            state.fundVisibleColumns = ArrayList(
                fundBoxes.filter { it.value.isSelected }.keys.sorted()
                    .ifEmpty { StockliteState.DEFAULT_FUND_COLUMNS.sorted() })
            // 保存完整可见列集合后，旧版"仅在列表里存可选列"的兼容合并逻辑不再生效
            state.columnSelectionV2 = true
            state.showStockCodeInName = stockShowCodeCheckBox.isSelected
            state.colorScheme = colorRadios.entries.firstOrNull { it.value.isSelected }?.key ?: "RED_UP"
            state.deviationFollowsColor = deviationColorCheckBox.isSelected
            state.costBasisMode = costBasisRadios.entries.firstOrNull { it.value.isSelected }?.key
                ?: StockliteState.COST_BASIS_AVG
            state.tradeFeeEnabled  = tradeFeeEnabledCheckBox.isSelected
            state.tradeFeeProfiles = newFeeProfiles
            state.customUpColor   = colorToHex(pendingCustomUp)
            state.customDownColor = colorToHex(pendingCustomDown)
            state.language    = langRadios.entries.firstOrNull  { it.value.isSelected }?.key ?: "ZH"
            state.stealthMode = stealthRadios.entries.firstOrNull { it.value.isSelected }?.key ?: "OFF"
            state.stealthUiText = stealthUiCheckBox.isSelected
            state.stealthRenameEnabled = stealthRenameCheckBox.isSelected
            state.stealthDisplayName = stealthNameField.text.trim()
            state.refreshIntervalStock  = stockIntervalSpinner.value  as Int
            state.refreshIntervalBook   = bookIntervalSpinner.value   as Int
            state.refreshIntervalFund   = fundIntervalSpinner.value   as Int
            state.refreshIntervalGlobal = globalIntervalSpinner.value as Int
            state.refreshIntervalCrypto = cryptoIntervalSpinner.value as Int
            state.fxEnabled       = fxEnabledCheckBox.isSelected
            state.fxMode          = if (fxModeCombo.selectedIndex == 1) "MANUAL" else "AUTO"
            state.fxRateBasis     = if (fxBasisCombo.selectedIndex == 1) "OFFSHORE" else "ONSHORE"
            state.fxManualUsdCny  = fxUsdField.text.trim().toDoubleOrNull() ?: 0.0
            state.fxManualHkdCny  = fxHkdField.text.trim().toDoubleOrNull() ?: 0.0
            state.enableFundPanel     = fundPanelCheckBox.isSelected
            state.enableFuturePanel   = futurePanelCheckBox.isSelected
            state.enableGlobalPanel   = globalPanelCheckBox.isSelected
            state.hiddenGlobalIndexes = ArrayList(pendingHiddenGlobalIndexes.sorted())
            state.enabledOptionalIndexes = ArrayList(pendingOptionalGlobalIndexes.sorted())
            state.enableCryptoPanel   = cryptoPanelCheckBox.isSelected
            state.enableSectorPanel   = sectorPanelCheckBox.isSelected
            state.enableShortTermPanel = shortTermPanelCheckBox.isSelected
            state.enableShortTermAi    = shortTermAiCheckBox.isSelected
            state.enableIpoPanel      = ipoPanelCheckBox.isSelected
            state.enableUsMarketPanel = usMarketPanelCheckBox.isSelected
            state.enableApiLogPanel   = apiLogPanelCheckBox.isSelected
            state.enableChatPanel     = chatPanelCheckBox.isSelected
            state.enableChatMessageNotify = chatMessageNotifyCheckBox.isSelected
            state.enablePriceAlerts        = alertsCheckBox.isSelected
            state.enableFundNavAlert       = fundNavAlertCheckBox.isSelected
            state.enablePortfolioStatusBar = portfolioBarCheckBox.isSelected
            state.statusBarCarouselIntervalSec = StockliteState.normalizeCarouselIntervalSec(
                carouselIntervalSpinner.value as Int
            )
            state.statusBarCarouselItems = ArrayList(
                pendingCarouselRows.filter { it.enabled }.map { p ->
                    StatusBarCarouselData().apply {
                        kind = p.kind
                        symbol = p.symbol
                        createdAt = p.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                    }
                })
            state.enableChartMA = chartMACheckBox.isSelected
            state.enableChartVolume = chartVolumeCheckBox.isSelected
            state.enableChartZeroLine = chartZeroLineCheckBox.isSelected
            state.enableChartIntradayAvg = chartIntradayAvgCheckBox.isSelected
            state.showTradeMarkers = tradeMarkerCheckBox.isSelected
            state.enableSealLots = sealLotsCheckBox.isSelected
            state.enableSealShrinkAlert = sealShrinkCheckBox.isSelected
            state.sealAlertHoldingOnly  = sealHoldingOnlyCheckBox.isSelected
            state.enableUpdateNotify    = updateNotifyCheckBox.isSelected
            // 未填 API Key 时开关显示为关闭，此时不覆写已保存的设定，填入 Key 后自动恢复
            if (String(apiKeyField.password).isNotBlank()) state.enableAiAnalysisBar = aiBarCheckBox.isSelected
            state.enableAiDeepAnalysis   = aiDeepAnalysisCheckBox.isSelected
            state.deepseekApiKey     = String(apiKeyField.password)
            state.deepseekModel      = selectedModelId
            state.aiInjectRealTimeData  = aiInjectDataCheckBox.isSelected
            state.aiEnableWebSearch     = aiWebSearchCheckBox.isSelected
            state.aiTavilyApiKey        = String(tavilyKeyField.password)
            state.aiWebSearchMaxRounds  = webSearchRoundsSpinner.value as Int
            state.aiEnableDeepReasoning = aiDeepReasonCheckBox.isSelected
            state.enableUsageStats      = usageStatsCheckBox.isSelected
        }
        // Key 变更后立即拉取新 Key 的模型列表（打开设置时已自动拉取，这里处理在弹窗内改 Key 后直接点 Apply）
        val newDeepseekKey = state.deepseekApiKey.trim()
        if (newDeepseekKey.isNotEmpty() && newDeepseekKey != prevDeepseekKey) {
            modelDebounceTimer?.stop()
            modelDebounceTimer = null
            loadModels(newDeepseekKey)
        }
        // 汇率设置改动后立即生效：手动模式重算、实时模式清缓存并重新拉取
        val newFxKey = "${state.fxEnabled}|${state.fxMode}|${state.fxRateBasis}|${state.fxManualUsdCny}|${state.fxManualHkdCny}"
        if (newFxKey != prevFxKey) FxRateService.onSettingsChanged()
        // 费率变更后按新方案重算全部历史持仓（成本价/已实现盈亏），再统一刷新状态栏与面板
        val feeChanged = feeSettingsKey(state) != prevFeeKey
        if (feeChanged) state.recalcAllFromTradeRecords()
        if (prevCostBasis != state.costBasisMode || feeChanged)
            PortfolioWatcherService.getInstance().refreshNow()
        updateFxStatusLabel()
        // 关闭状态栏组件后立即清空其渲染数据，避免残留
        if (!state.enablePortfolioStatusBar) PortfolioStatusWidget.update(0.0, 0.0, 0.0, emptyList())
        // 轮播项顺序/启用状态变更后立即刷新状态栏
        if (prevCarousel != state.statusBarCarouselItems.map { it.kind to it.symbol })
            state.notifyCarouselChanged()
        // 轮播间隔变更后立即按新间隔重启定时器
        if (prevCarouselInterval != state.effectiveCarouselIntervalSec())
            PortfolioStatusWidget.refreshCarouselInterval()
        // 重新打开「新版本提醒」时立即补查一次，无需等待下一轮周期
        if (!prevUpdateNotify && state.enableUpdateNotify) UpdateChecker.checkNowAsync()
        // 聊天提醒开关变化：关闭/聊天标签页关闭时立即停止闪烁；首次开启时重置基线
        val chatNotifyActive = state.enableChatPanel && state.enableChatMessageNotify
        if ((prevChatMessageNotify && !chatNotifyActive) || (prevChatPanelEnabled && !state.enableChatPanel))
            ChatToolWindowFlasher.stop()
        if (chatNotifyActive && (!prevChatMessageNotify || !prevChatPanelEnabled)) {
            ChatMessageWatcher.resetBaseline()
            ChatMessageWatcher.start()
        } else if (prevChatMessageNotify && !state.enableChatMessageNotify) {
            ChatMessageWatcher.resetBaseline()
        }
        // 面板开关或统计开关变化后立即刷新一次；重新开启统计时绕过节流
        if (state.enableUsageStats) {
            UsageStatsService.getInstance().requestPing(force = !prevUsageStats)
        }
        state.notifyColumnSettingsChanged()
        state.notifyLanguageChanged()
        state.notifyRefreshIntervalChanged()
        state.notifyFeatureToggleChanged()
        // 档位/界面文字/改名开关或名称任一变化都要广播（StealthChrome 重刷文案，StealthTitleService 改窗口标题）
        if (prevStealth != state.stealthMode || prevStealthUi != state.stealthUiText ||
            prevRenameEnabled != state.stealthRenameEnabled ||
            prevStealthName != state.stealthDisplayName) state.notifyStealthChanged()
    }

    override fun reset() {
        val state = StockliteState.getInstance()
        val sv = state.effectiveStockColumns()
        val fv = state.effectiveFundColumns()
        resettingColumnBoxes = true
        try {
            stockBoxes.forEach { (k, cb) -> cb.isSelected = k in sv }
            fundBoxes.forEach  { (k, cb) -> cb.isSelected = k in fv }
        } finally {
            resettingColumnBoxes = false
        }
        stockShowCodeCheckBox.isSelected = state.showStockCodeInName
        stockShowCodeCheckBox.isEnabled  = stockBoxes["name"]?.isSelected == true
        // 提示文字恢复常态（上次操作可能处于闪红状态）
        stockColsHint.foreground = Color.GRAY
        fundColsHint.foreground  = Color.GRAY
        pendingCustomUp   = QuoteRenderer.parseHex(state.customUpColor, Color(0xE53935))
        pendingCustomDown = QuoteRenderer.parseHex(state.customDownColor, Color(0x2E9D4F))
        (colorRadios[state.colorScheme] ?: colorRadios["RED_UP"])?.isSelected = true
        deviationColorCheckBox.isSelected = state.deviationFollowsColor
        (costBasisRadios[state.costBasisMode] ?: costBasisRadios[StockliteState.COST_BASIS_AVG])
            ?.isSelected = true
        // 交易费用：回填启用状态与各市场方案（默认停在 A股）
        tradeFeeEnabledCheckBox.isSelected = state.tradeFeeEnabled
        loadingFeeProfile = true
        try {
            tradeFeeMarketCombo.selectedIndex = 0
        } finally {
            loadingFeeProfile = false
        }
        feeMarketKeys.forEach { key -> pendingFeeProfiles[key] = toPending(state.feeProfileOf(key)) }
        loadFeeFields(StockliteState.FEE_MARKET_CN)
        updateFeeFieldState()
        updateCustomColorUI()
        (langRadios[state.language]     ?: langRadios["ZH"])?.isSelected = true
        (stealthRadios[state.stealthMode] ?: stealthRadios["OFF"])?.isSelected = true
        stealthUiCheckBox.isSelected = state.stealthUiText
        stealthRenameCheckBox.isSelected = state.stealthRenameEnabled
        stealthNameField.isEnabled = state.stealthRenameEnabled
        stealthNameField.text = state.stealthDisplayName
        stockIntervalSpinner.value  = state.refreshIntervalStock
        bookIntervalSpinner.value   = state.refreshIntervalBook
        fundIntervalSpinner.value   = state.refreshIntervalFund
        globalIntervalSpinner.value = state.refreshIntervalGlobal
        cryptoIntervalSpinner.value = state.refreshIntervalCrypto
        fxEnabledCheckBox.isSelected = state.fxEnabled
        fxModeCombo.selectedIndex    = if (state.fxMode == "MANUAL") 1 else 0
        fxBasisCombo.selectedIndex   = if (state.fxRateBasis == "OFFSHORE") 1 else 0
        fxUsdField.text = if (state.fxManualUsdCny > 0) state.fxManualUsdCny.toString() else ""
        fxHkdField.text = if (state.fxManualHkdCny > 0) state.fxManualHkdCny.toString() else ""
        updateFxFieldState()
        updateFxStatusLabel()
        fundPanelCheckBox.isSelected     = state.enableFundPanel
        futurePanelCheckBox.isSelected   = state.enableFuturePanel
        globalPanelCheckBox.isSelected   = state.enableGlobalPanel
        pendingHiddenGlobalIndexes = state.hiddenGlobalIndexes.toHashSet()
        pendingOptionalGlobalIndexes = state.enabledOptionalIndexes.toHashSet()
        updateGlobalIndexPickerText()
        cryptoPanelCheckBox.isSelected   = state.enableCryptoPanel
        sectorPanelCheckBox.isSelected   = state.enableSectorPanel
        shortTermPanelCheckBox.isSelected = state.enableShortTermPanel
        shortTermAiCheckBox.isSelected    = state.enableShortTermAi
        ipoPanelCheckBox.isSelected      = state.enableIpoPanel
        usMarketPanelCheckBox.isSelected = state.enableUsMarketPanel
        apiLogPanelCheckBox.isSelected   = state.enableApiLogPanel
        chatPanelCheckBox.isSelected     = state.enableChatPanel
        chatMessageNotifyCheckBox.isSelected = state.enableChatMessageNotify
        applyChatRemoteState()
        alertsCheckBox.isSelected       = state.enablePriceAlerts
        fundNavAlertCheckBox.isSelected = state.enableFundNavAlert
        updateFundNavAlertState()
        portfolioBarCheckBox.isSelected = state.enablePortfolioStatusBar
        carouselIntervalSpinner.value = state.effectiveCarouselIntervalSec()
        pendingCarouselRows.clear()
        state.statusBarCarouselItems.forEach { item ->
            if (pendingCarouselRows.none { it.kind == item.kind && it.symbol == item.symbol }) {
                pendingCarouselRows.add(
                    PendingCarouselRow(item.kind, item.symbol, item.createdAt, enabled = true)
                )
            }
        }
        carouselTableModel.fireTableDataChanged()
        updateCarouselEmptyHint()
        chartMACheckBox.isSelected      = state.enableChartMA
        chartVolumeCheckBox.isSelected  = state.enableChartVolume
        chartZeroLineCheckBox.isSelected = state.enableChartZeroLine
        chartIntradayAvgCheckBox.isSelected = state.enableChartIntradayAvg
        tradeMarkerCheckBox.isSelected  = state.showTradeMarkers
        sealLotsCheckBox.isSelected     = state.enableSealLots
        sealShrinkCheckBox.isSelected   = state.enableSealShrinkAlert
        sealHoldingOnlyCheckBox.isSelected = state.sealAlertHoldingOnly
        updateNotifyCheckBox.isSelected = state.enableUpdateNotify
        resettingAiBar = true
        try {
            apiKeyField.text = state.deepseekApiKey
            apiKeyPresentAtReset = state.deepseekApiKey.isNotBlank()
            deepseekKeyLinkLabel.isVisible = !apiKeyPresentAtReset
            // 未填 Key 时开关置灰并显示为关闭：底部 AI 栏无 Key 不生效
            aiBarCheckBox.isSelected = state.isAiAnalysisBarActive()
            aiBarCheckBox.isEnabled  = apiKeyPresentAtReset
            aiBarCheckBox.toolTipText = if (apiKeyPresentAtReset) null else "请先在下方填写 DeepSeek API Key"
            aiDeepAnalysisCheckBox.isSelected  = state.enableAiDeepAnalysis
        } finally { resettingAiBar = false }
        // 编辑 Key 产生的防抖计时器与在途请求作废；模型先按保存值占位（旧模型名归一化），有 Key 时自动拉取完整列表
        modelDebounceTimer?.stop()
        modelDebounceTimer = null
        modelFetchSeq++
        fetchModelsBtn.isEnabled = true
        selectModelInCombo(state.deepseekModel)
        modelHintLabel.text = ""
        modelHintLabel.foreground = Color.GRAY
        if (state.deepseekApiKey.isNotBlank()) {
            loadModels(state.deepseekApiKey)
        } else {
            lastRequestedModelKey = ""
        }
        // AI 功能增强
        aiInjectDataCheckBox.isSelected  = state.aiInjectRealTimeData
        aiWebSearchCheckBox.isSelected   = state.aiEnableWebSearch
        tavilyKeyField.text              = state.aiTavilyApiKey
        webSearchRoundsSpinner.value     = state.aiWebSearchMaxRounds
        aiDeepReasonCheckBox.isSelected  = state.aiEnableDeepReasoning
        usageStatsCheckBox.isSelected    = state.enableUsageStats
        loadFeedbackHistory()
        if (::tavilyRow.isInitialized) updateTavilyVisibility()
    }

    /** 汇率控件联动：仅「手动」模式可编辑汇率值，仅「实时」模式可选美元口径 */
    private fun updateFxFieldState() {
        val enabled = fxEnabledCheckBox.isSelected
        val manual  = fxModeCombo.selectedIndex == 1
        fxModeCombo.isEnabled  = enabled
        fxBasisCombo.isEnabled = enabled && !manual
        fxUsdField.isEnabled   = enabled && manual
        fxHkdField.isEnabled   = enabled && manual
        fxRefreshBtn.isEnabled = enabled && !manual
    }

    private fun updateFxStatusLabel() {
        fxStatusLabel.text = FxRateService.statusText()
    }

    // ── 交易费用分组辅助 ──

    private fun currentFeeMarketKey(): String =
        feeMarketKeys.getOrElse(tradeFeeMarketCombo.selectedIndex) { StockliteState.FEE_MARKET_CN }

    /** 把当前输入框内容存回所选市场的缓冲 */
    private fun stashFeeFields() {
        if (loadingFeeProfile) return
        val key = currentFeeMarketKey()
        val p = pendingFeeProfiles.getOrPut(key) { PendingFeeProfile() }
        p.commissionPercent = feeCommissionField.text.trim()
        p.minCommission     = feeMinCommissionField.text.trim()
        p.stampDutyPercent  = feeStampField.text.trim()
        p.transferPercent   = feeTransferField.text.trim()
        p.regulatoryPercent = feeRegulatoryField.text.trim()
    }

    private fun switchFeeMarket() {
        stashFeeFields()
        loadFeeFields(currentFeeMarketKey())
    }

    private fun loadFeeFields(market: String) {
        loadingFeeProfile = true
        try {
            val p = pendingFeeProfiles.getOrPut(market) { PendingFeeProfile() }
            feeCommissionField.text  = p.commissionPercent
            feeMinCommissionField.text = p.minCommission
            feeStampField.text       = p.stampDutyPercent
            feeTransferField.text    = p.transferPercent
            feeRegulatoryField.text  = p.regulatoryPercent
            feeMarketNoteLabel.text =
                "<html><font color='gray'>${feeMarketNote(market)}</font></html>"
        } finally {
            loadingFeeProfile = false
        }
    }

    private fun feeMarketNote(market: String): String = when (market) {
        StockliteState.FEE_MARKET_HK -> L10n.settingsFeeMarketNoteHk
        StockliteState.FEE_MARKET_US -> L10n.settingsFeeMarketNoteUs
        else -> L10n.settingsFeeMarketNoteCn
    }

    private fun resetCurrentFeeMarketDefaults() {
        val market = currentFeeMarketKey()
        pendingFeeProfiles[market] = toPending(StockliteState.defaultFeeProfile(market))
        loadFeeFields(market)
    }

    private fun toPending(p: TradeFeeProfileData) = PendingFeeProfile(
        fmtFeeNumber(p.commissionPercent),
        fmtFeeNumber(p.minCommission),
        fmtFeeNumber(p.stampDutyPercent),
        fmtFeeNumber(p.transferPercent),
        fmtFeeNumber(p.regulatoryPercent)
    )

    /** 去掉末尾无意义的 0（0.00541 → "0.00541"），避免 isModified 因格式反复触发 */
    private fun fmtFeeNumber(v: Double): String =
        if (v <= 0.0) "0"
        else java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()

    private fun parseFeeNumber(text: String): Double =
        text.trim().toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0

    private fun updateFeeFieldState() {
        val on = tradeFeeEnabledCheckBox.isSelected
        tradeFeeMarketCombo.isEnabled  = on
        feeCommissionField.isEnabled   = on
        feeMinCommissionField.isEnabled = on
        feeStampField.isEnabled        = on
        feeTransferField.isEnabled     = on
        feeRegulatoryField.isEnabled   = on
        feeResetDefaultsBtn.isEnabled  = on
    }

    /** 由文本缓冲构建待保存的方案列表（apply 落盘用） */
    private fun buildFeeProfiles(): MutableList<TradeFeeProfileData> {
        stashFeeFields()
        val state = StockliteState.getInstance()
        return feeMarketKeys.mapTo(ArrayList()) { key ->
            // 未经 reset 的兜底：按已保存方案初始化，避免把费率清零
            val p = pendingFeeProfiles.getOrPut(key) { toPending(state.feeProfileOf(key)) }
            TradeFeeProfileData().apply {
                market = key
                commissionPercent = parseFeeNumber(p.commissionPercent)
                minCommission     = parseFeeNumber(p.minCommission)
                stampDutyPercent  = parseFeeNumber(p.stampDutyPercent)
                transferPercent   = parseFeeNumber(p.transferPercent)
                regulatoryPercent = parseFeeNumber(p.regulatoryPercent)
            }
        }
    }

    /** 费用设置指纹：仅当启用状态或任一费率变化时才触发历史重算 */
    private fun feeSettingsKey(state: StockliteState): String = buildString {
        append(state.tradeFeeEnabled)
        for (key in feeMarketKeys) {
            val p = state.feeProfileOf(key)
            append('|').append(p.commissionPercent).append(',').append(p.minCommission)
                .append(',').append(p.stampDutyPercent)
                .append(',').append(p.transferPercent).append(',').append(p.regulatoryPercent)
        }
    }

    private fun feeProfilesModified(state: StockliteState): Boolean {
        stashFeeFields()
        for (key in feeMarketKeys) {
            val pend = pendingFeeProfiles[key] ?: continue
            val cur  = state.feeProfileOf(key)
            fun diff(a: String, b: Double) = Math.abs(parseFeeNumber(a) - b) > 1e-9
            if (diff(pend.commissionPercent, cur.commissionPercent) ||
                diff(pend.minCommission, cur.minCommission) ||
                diff(pend.stampDutyPercent, cur.stampDutyPercent) ||
                diff(pend.transferPercent, cur.transferPercent) ||
                diff(pend.regulatoryPercent, cur.regulatoryPercent)
            ) return true
        }
        return false
    }

    /** Tavily Key 行跟随联网搜索开关显示/隐藏 */
    private fun updateTavilyVisibility() {
        if (::tavilyRow.isInitialized) tavilyRow.isVisible = aiWebSearchCheckBox.isSelected
    }

    /** 后台线程提交意见反馈；回复邮箱选填，留空时仍以 StockLite 提交（保持后台兼容） */
    private fun sendFeedback() {
        val content = feedbackArea.text.trim()
        if (content.isEmpty()) {
            feedbackStatus.text = "请先填写反馈内容"
            feedbackStatus.foreground = java.awt.Color(0xCC, 0x33, 0x33)
            return
        }
        feedbackSendBtn.isEnabled = false
        feedbackStatus.foreground = java.awt.Color.GRAY
        feedbackStatus.text = "发送中…"
        val useSupabase = FeedbackService.configured
        com.intellij.openapi.application.ApplicationManager.getApplication()
            .executeOnPooledThread {
                var ok = false
                var viaFallback = false
                var failHint = ""
                if (useSupabase) {
                    ok = FeedbackService.submit(content, FEEDBACK_EMAIL)
                    if (ok) {
                        // 双通道：同时走旧留言接口触发邮箱通知；失败不影响主流程（反馈已入库）
                        postLegacyFeedback(content)
                    } else {
                        // Supabase 域名在大陆被阻断/密钥被拒时回落旧通道，避免反馈彻底发不出去
                        val (legacyOk, code) = postLegacyFeedback(content)
                        ok = legacyOk; viaFallback = legacyOk
                        if (!legacyOk) failHint = "（HTTP $code）"
                    }
                } else {
                    val (legacyOk, code) = postLegacyFeedback(content)
                    ok = legacyOk
                    if (!legacyOk) failHint = "（HTTP $code）"
                }
                javax.swing.SwingUtilities.invokeLater {
                    feedbackSendBtn.isEnabled = true
                    if (ok) {
                        feedbackArea.text = ""
                        feedbackStatus.text =
                            if (viaFallback) "已通过备用通道发送（暂不能查看回复），感谢你的反馈！"
                            else "发送成功，感谢你的反馈！"
                        feedbackStatus.foreground = java.awt.Color.GRAY
                        if (useSupabase && !viaFallback) loadFeedbackHistory()
                    } else {
                        feedbackStatus.text = "发送失败$failHint，请稍后重试"
                        feedbackStatus.foreground = java.awt.Color(0xCC, 0x33, 0x33)
                    }
                }
            }
    }

    /** 旧单向留言通道（Supabase 不可用/失败时降级），仅支持提交不支持查回复 */
    private fun postLegacyFeedback(content: String): Pair<Boolean, Int> {
        val payload = org.json.JSONObject()
            .put("content", content)
            .put("email", FEEDBACK_EMAIL)
            .toString()
        val (code, raw) = HttpUtil.post(FEEDBACK_URL, payload, timeoutMs = 15_000, label = "feedback-legacy")
        val ok = code == 200 && try {
            org.json.JSONObject(raw ?: "").optInt("code") == 20000
        } catch (_: Exception) { false }
        return ok to code
    }

    /** 后台拉取本机反馈历史填入表格；配置页打开/重置、发送成功及删除后调用。无数据时隐藏整个区块 */
    private fun loadFeedbackHistory() {
        if (!FeedbackService.configured) return
        com.intellij.openapi.application.ApplicationManager.getApplication()
            .executeOnPooledThread {
                val items = FeedbackService.fetchMine()
                // 打开「我的反馈」即视为已看到回复：标记为已提醒，避免稍后再弹气泡
                items?.filter { it.reply.isNotBlank() }?.map { it.id }?.takeIf { it.isNotEmpty() }?.let { ids ->
                    StockliteState.getInstance().mutation {
                        val state = StockliteState.getInstance()
                        ids.forEach { id ->
                            if (id !in state.feedbackReplyNotifiedIds) state.feedbackReplyNotifiedIds.add(id)
                        }
                    }
                }
                javax.swing.SwingUtilities.invokeLater {
                    feedbackHistoryModel.rowCount = 0
                    feedbackIds.clear()
                    if (items == null) {
                        feedbackHistoryModel.addRow(arrayOf("", "反馈历史加载失败，点击\"刷新\"重试", "", ""))
                    } else {
                        items.forEach {
                            feedbackIds += it.id
                            feedbackHistoryModel.addRow(arrayOf(
                                it.time,
                                it.content,
                                if (it.reply.isBlank()) "待回复" else "已回复",
                                when {
                                    it.reply.isBlank()      -> ""
                                    it.repliedTime.isBlank() -> it.reply
                                    else                      -> "${it.reply}（${it.repliedTime}）"
                                }
                            ))
                        }
                    }
                    // 区块可见性：有数据才显示；加载失败时保留显示以便看到错误提示
                    val section = feedbackHistorySection ?: return@invokeLater
                    val show = items == null || items.isNotEmpty()
                    if (section.isVisible != show) {
                        section.isVisible = show
                        section.parent?.revalidate()
                    }
                    if (show) updateFeedbackRowHeights()
                }
            }
    }

    /** 删除表格中选中的反馈（二次确认）；成功后重新加载，全删完则区块自动隐藏 */
    private fun deleteSelectedFeedback() {
        val row = feedbackHistoryTable.selectedRow
        if (row < 0 || row >= feedbackIds.size) {
            feedbackStatus.text = "请先在\"我的反馈\"列表中点击选中一条"
            feedbackStatus.foreground = java.awt.Color(0xCC, 0x33, 0x33)
            return
        }
        val id = feedbackIds[row]
        if (com.intellij.openapi.ui.Messages.showYesNoDialog(
                feedbackHistoryTable, "确定删除这条反馈吗？删除后不可恢复。", "删除反馈",
                com.intellij.openapi.ui.Messages.getQuestionIcon()
            ) != com.intellij.openapi.ui.Messages.YES
        ) return
        feedbackDeleteBtn.isEnabled = false
        com.intellij.openapi.application.ApplicationManager.getApplication()
            .executeOnPooledThread {
                val ok = FeedbackService.delete(id)
                javax.swing.SwingUtilities.invokeLater {
                    feedbackDeleteBtn.isEnabled = true
                    if (ok) loadFeedbackHistory()
                    else {
                        feedbackStatus.text = "删除失败，请稍后重试"
                        feedbackStatus.foreground = java.awt.Color(0xCC, 0x33, 0x33)
                    }
                }
            }
    }

    /** 按当前列宽重新折行计算各行高（自动换行内容随列宽/数据变化） */
    private fun updateFeedbackRowHeights() {
        val table = feedbackHistoryTable
        for (row in 0 until table.rowCount) {
            var h = 24
            for (col in 0 until table.columnCount) {
                val width = table.columnModel.getColumn(col).width
                if (width <= 0) continue
                val renderer = table.columnModel.getColumn(col).cellRenderer ?: continue
                val comp = renderer.getTableCellRendererComponent(
                    table, table.getValueAt(row, col), false, false, row, col) ?: continue
                comp.setBounds(0, 0, width, 10_000)
                h = maxOf(h, comp.preferredSize.height)
            }
            table.setRowHeight(row, h)
        }
    }

    /**
     * 后台线程请求 DeepSeek /models，回调 EDT 更新 modelCombo 与下方提示。
     * 下拉项保存完整模型元数据用于展示，保存时只写模型 ID；仅应用最新一次请求的结果。
     */
    private fun loadModels(apiKey: String) {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            modelHintLabel.text = L10n.aiModelNeedKey
            modelHintLabel.foreground = Color(0xCC, 0x33, 0x33)
            return
        }
        lastRequestedModelKey = key
        val seq = ++modelFetchSeq
        fetchModelsBtn.isEnabled = false
        modelHintLabel.text = L10n.aiModelFetching
        modelHintLabel.foreground = Color.GRAY
        ApplicationManager.getApplication().executeOnPooledThread {
            val models = AiAnalysisService.fetchModels(key)
            SwingUtilities.invokeLater {
                if (seq != modelFetchSeq) return@invokeLater
                fetchModelsBtn.isEnabled = true
                if (models == null) {
                    modelHintLabel.text = L10n.aiModelFetchFailed
                    modelHintLabel.foreground = Color(0xCC, 0x33, 0x33)
                    return@invokeLater
                }
                if (models.isEmpty()) {
                    modelHintLabel.text = L10n.aiModelFetchEmpty
                    modelHintLabel.foreground = Color(0xCC, 0x33, 0x33)
                    return@invokeLater
                }
                modelHintLabel.text = L10n.aiModelFetched(models.size)
                modelHintLabel.foreground = Color.GRAY
                val currentId = (modelCombo.selectedItem as? AiAnalysisService.DeepSeekModelInfo)?.id
                val savedId = AiAnalysisService.normalizeModelId(StockliteState.getInstance().deepseekModel)
                modelCombo.removeAllItems()
                models.forEach { modelCombo.addItem(it) }
                // 优先保留当前选中；其次已保存的模型；都没有则选第一个
                val target = models.firstOrNull { it.id == currentId }
                    ?: models.firstOrNull { it.id == savedId }
                    ?: models.first()
                modelCombo.selectedItem = target
                updateModelComboTooltip()
            }
        }
    }

    private fun queryBalance(apiKey: String) {
        if (apiKey.isBlank()) { balanceLabel.text = "请先填写 API Key"; return }
        queryBalanceBtn.isEnabled = false
        balanceLabel.text = "查询中…"
        ApplicationManager.getApplication()
            .executeOnPooledThread {
                val result = AiAnalysisService.fetchBalance(apiKey)
                SwingUtilities.invokeLater {
                    queryBalanceBtn.isEnabled = true
                    balanceLabel.text = result ?: "查询失败，请检查 API Key 或网络"
                    balanceLabel.foreground = if (result != null) Color.GRAY
                                             else Color(0xCC, 0x33, 0x33)
                }
            }
    }
}

// ── 单页设置对话框：按屏幕自适应尺寸并居中 ──────────────────────────────

/** 对话框高度占屏幕可用区域的目标比例，宽度按高×宽高比推导，整体更接近方形 */
private const val SETTINGS_DIALOG_HEIGHT_RATIO = 0.72
private const val SETTINGS_DIALOG_ASPECT_RATIO = 1.2

/** 对话框宽高上下限（逻辑像素），避免大屏上过大、小屏上过小 */
private const val SETTINGS_DIALOG_MAX_WIDTH = 820
private const val SETTINGS_DIALOG_MAX_HEIGHT = 900
private const val SETTINGS_DIALOG_MIN_WIDTH = 680
private const val SETTINGS_DIALOG_MIN_HEIGHT = 420

/** 对话框与屏幕四边的最小留白及留白占屏幕可用区域的比例，取较大值 */
private const val SETTINGS_DIALOG_MIN_MARGIN_X = 32
private const val SETTINGS_DIALOG_MIN_MARGIN_Y = 36
private const val SETTINGS_DIALOG_MARGIN_X_RATIO = 0.06
private const val SETTINGS_DIALOG_MARGIN_Y_RATIO = 0.08

/**
 * StockLite 设置单页对话框。
 *
 * 不持久化窗口位置与大小（getDimensionServiceKey 返回 null），每次打开都按当前屏幕重新计算：
 * 高度取可用高度的 72%（420～900），宽度取「高度 × 1.2」（680～820），整体更接近方形；
 * 同时保证四周留白，位置在屏幕可用区域内居中，不会贴边或超出任务栏。
 */
private class StockliteSettingsDialog(project: Project?, configurable: StockliteConfigurable) :
    SingleConfigurableEditor(project, configurable, "", true) {

    override fun getDimensionServiceKey(): String? = null

    override fun getInitialSize(): java.awt.Dimension = settingsDialogSize()

    override fun getInitialLocation(): java.awt.Point {
        val size = settingsDialogSize()
        val area = settingsDialogScreenArea()
        return java.awt.Point(
            area.x + (area.width - size.width) / 2,
            area.y + (area.height - size.height) / 2
        )
    }
}

/** 设置对话框所在显示器的可用区域（扣除任务栏等系统栏），优先取鼠标当前所在屏幕 */
private fun settingsDialogScreenArea(): Rectangle {
    val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val pointer = runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull()
    val device = pointer?.let { p -> env.screenDevices.firstOrNull { it.defaultConfiguration.bounds.contains(p) } }
        ?: env.defaultScreenDevice
    val gc = device.defaultConfiguration
    val bounds = gc.bounds
    val insets = runCatching { Toolkit.getDefaultToolkit().getScreenInsets(gc) }.getOrDefault(Insets(0, 0, 0, 0))
    return Rectangle(
        bounds.x + insets.left,
        bounds.y + insets.top,
        (bounds.width - insets.left - insets.right).coerceAtLeast(1),
        (bounds.height - insets.top - insets.bottom).coerceAtLeast(1)
    )
}

/** 按屏幕可用区域计算设置对话框的初始尺寸 */
private fun settingsDialogSize(): java.awt.Dimension {
    val area = settingsDialogScreenArea()
    val marginX = maxOf(SETTINGS_DIALOG_MIN_MARGIN_X, (area.width * SETTINGS_DIALOG_MARGIN_X_RATIO).roundToInt())
    val marginY = maxOf(SETTINGS_DIALOG_MIN_MARGIN_Y, (area.height * SETTINGS_DIALOG_MARGIN_Y_RATIO).roundToInt())
    val maxWidth = (area.width - marginX * 2).coerceAtLeast(320)
    val maxHeight = (area.height - marginY * 2).coerceAtLeast(240)
    val height = (area.height * SETTINGS_DIALOG_HEIGHT_RATIO).roundToInt()
        .coerceAtLeast(minOf(SETTINGS_DIALOG_MIN_HEIGHT, maxHeight))
        .coerceAtMost(minOf(SETTINGS_DIALOG_MAX_HEIGHT, maxHeight))
    val width = (height * SETTINGS_DIALOG_ASPECT_RATIO).roundToInt()
        .coerceAtLeast(minOf(SETTINGS_DIALOG_MIN_WIDTH, maxWidth))
        .coerceAtMost(minOf(SETTINGS_DIALOG_MAX_WIDTH, maxWidth))
    return java.awt.Dimension(width, height)
}
