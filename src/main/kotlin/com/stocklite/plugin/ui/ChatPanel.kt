package com.stocklite.plugin.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import com.stocklite.plugin.service.ChatMessageWatcher
import com.stocklite.plugin.service.ChatService
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.ChatAvatar
import com.stocklite.plugin.ui.dialogs.ChatAgreementDialog
import com.stocklite.plugin.util.L10n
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
import java.awt.RenderingHints
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.geom.RoundRectangle2D
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.ScrollPaneConstants
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.text.AbstractDocument
import javax.swing.text.AttributeSet
import javax.swing.text.DocumentFilter

/**
 * 聊天室面板：公共纯文本聊天。
 *
 * 视觉结构：顶部身份栏、浅色消息区（日期分隔 + 分组气泡）、圆角输入卡片。
 * - 对方消息靠左、自己靠右，头像由服务端种子确定性生成；连续同一人 5 分钟内合并头像与昵称。
 * - 轮询：仅在标签页可见时每 5 秒拉一次固定快照（服务端 CDN 缓存 5 秒），
 *   切走或隐藏立即停止，不在后台空转。
 * - 发言：服务端强制间隔（默认 5 秒），本地在输入框占位文字里显示倒计时；
 *   失败保留草稿，网络超时重试沿用同一 client_msg_id，避免重复入库。
 * - 门禁：协议未同意或远程关闭时显示拦截卡片，不进入轮询。
 */
class ChatPanel : JPanel(BorderLayout()), StockliteState.LanguageListener {

    private companion object {
        const val CARD_CHAT = "chat"
        const val CARD_BLOCKED = "blocked"
        const val POLL_MS = 5_000
        const val SNAPSHOT_LIMIT = 50
        const val GROUP_MS = 5 * 60_000L

        val PANEL_BG      = JBColor(Color(0xFFFFFF), Color(0x1E1F22))
        val LIST_BG       = JBColor(Color(0xF6F7F9), Color(0x1B1C1E))
        val CARD_BG       = JBColor(Color(0xFFFFFF), Color(0x26282C))
        val MINE_BG       = JBColor(Color(0x2563EB), Color(0x3B82F6))
        val MINE_FG       = Color.WHITE
        val OTHER_BG      = JBColor(Color(0xFFFFFF), Color(0x2E3035))
        val OTHER_BORDER  = JBColor(Color(0xE4E7EC), Color(0x3A3D42))
        val TEXT_FG       = JBColor(Color(0x1F2328), Color(0xE6EDF3))
        val NAME_FG       = JBColor(Color(0x4B5563), Color(0xB9C0C8))
        val HINT_FG       = JBColor(Color(0x8A919C), Color(0x8B929C))
        val ERROR_FG      = JBColor(Color(0xD14343), Color(0xFF7B72))
        val DIVIDER       = JBColor(Color(0xE8EAEE), Color(0x34363B))
        val DAY_BG        = JBColor(Color(0xE9ECF1), Color(0x303237))
        val INPUT_BORDER  = JBColor(Color(0xDFE3EA), Color(0x3F4248))
        val ACCENT        = JBColor(Color(0x2563EB), Color(0x3B82F6))
        val ACCENT_HOVER  = JBColor(Color(0x1D4ED8), Color(0x60A5FA))
        val ACCENT_OFF    = JBColor(Color(0xC9D3E3), Color(0x3A414D))
        val LINK_FG       = JBColor(Color(0x2563EB), Color(0x6EA8FF))

        fun formatTime(ms: Long): String {
            if (ms <= 0L) return ""
            val t = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
            val today = LocalDate.now()
            return if (t.toLocalDate() == today) t.format(DateTimeFormatter.ofPattern("HH:mm"))
            else t.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        }

        fun formatDay(ms: Long): String {
            if (ms <= 0L) return ""
            val d = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()
            val today = LocalDate.now()
            return when (d) {
                today -> L10n.chatToday
                today.minusDays(1) -> L10n.chatYesterday
                else -> d.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
            }
        }

        fun escapeHtml(s: String): String = s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }

    private val state = StockliteState.getInstance()

    // ── 顶部身份栏 ──
    private val headerAvatar = JLabel()
    private val headerName = JLabel().apply {
        font = font.deriveFont(Font.BOLD, font.size + 1f)
        foreground = TEXT_FG
    }
    private val headerSub = JLabel(L10n.chatHeaderSubtitle).apply {
        font = font.deriveFont(font.size - 1f)
        foreground = HINT_FG
    }
    private val statusLabel = JLabel().apply {
        font = font.deriveFont(font.size - 1f)
        foreground = HINT_FG
        horizontalAlignment = SwingConstants.RIGHT
        isVisible = false
    }
    private val refreshBtn = JButton(L10n.chatRefresh).apply {
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        foreground = LINK_FG
        font = font.deriveFont(font.size - 1f)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = JBUI.Borders.empty(JBUI.scale(2), JBUI.scale(6))
    }

    // ── 消息列表 ──
    private val listPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        border = BorderFactory.createEmptyBorder(JBUI.scale(4), 0, JBUI.scale(4), 0)
    }
    private val scroll = JBScrollPane(listPanel).apply {
        border = BorderFactory.createEmptyBorder()
        background = LIST_BG
        viewport.background = LIST_BG
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBar.unitIncrement = JBUI.scale(18)
    }
    private val emptyTitle = JLabel(L10n.chatEmpty, SwingConstants.CENTER).apply {
        font = font.deriveFont(font.size + 1f)
        foreground = NAME_FG
        alignmentX = Component.CENTER_ALIGNMENT
    }
    private val emptySub = JLabel(L10n.chatEmptyHint, SwingConstants.CENTER).apply {
        font = font.deriveFont(font.size - 1f)
        foreground = HINT_FG
        alignmentX = Component.CENTER_ALIGNMENT
    }
    private val emptyPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
        alignmentX = Component.CENTER_ALIGNMENT
        add(emptyTitle)
        add(Box.createVerticalStrut(JBUI.scale(6)))
        add(emptySub)
    }
    private val loadEarlierBtn = JButton(L10n.chatLoadEarlier).apply {
        isVisible = false
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        foreground = LINK_FG
        font = font.deriveFont(font.size - 1f)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
    private val loadEarlierBar = JPanel(FlowLayout(FlowLayout.CENTER, 0, JBUI.scale(2))).apply {
        isOpaque = false
        add(loadEarlierBtn)
    }

    // ── 输入区 ──
    private val input = ChatInput()
    private val sendBtn = AccentButton(L10n.btnSend).apply {
        preferredSize = JBUI.size(68, 30)
        font = font.deriveFont(font.size - 0.5f)
    }
    private val countLabel = JLabel().apply {
        font = font.deriveFont(font.size - 1f)
        foreground = HINT_FG
    }
    private val sendHint = JLabel(L10n.chatSendHint).apply {
        font = font.deriveFont(font.size - 1f)
        foreground = HINT_FG
    }
    private val newMsgBtn = JButton(L10n.chatNewMessages).apply {
        isVisible = false
        isContentAreaFilled = false
        isBorderPainted = false
        isFocusPainted = false
        foreground = LINK_FG
        font = font.deriveFont(font.size - 1f)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
    private val newMsgRow = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(14), 0)).apply {
        isOpaque = false
        isVisible = false
        add(newMsgBtn)
    }

    // ── 卡片：正常聊天 / 协议或暂停拦截 ──
    private val cards = JPanel(CardLayout()).apply { isOpaque = false }
    private val chatCard = JPanel(BorderLayout()).apply { background = LIST_BG }
    private val blockedCard = JPanel(BorderLayout())
    private val blockedMsg = JLabel("", SwingConstants.CENTER).apply {
        font = font.deriveFont(font.size + 0.5f)
        foreground = NAME_FG
        alignmentX = Component.CENTER_ALIGNMENT
    }
    private val blockedBtn = AccentButton("").apply {
        alignmentX = Component.CENTER_ALIGNMENT
        preferredSize = JBUI.size(150, 32)
        isVisible = false
    }

    // ── 状态 ──
    private val messages = LinkedHashMap<String, ChatService.ChatMessage>()
    /** 刚发出、快照尚未带回的消息：保护 20 秒，避免被 CDN 滞后快照误删 */
    private val localSentAt = HashMap<String, Long>()
    private val bubbles = mutableListOf<ChatMessageRow>()
    private var wantedActive = false
    private var running = false
    private var polling = false
    private var sending = false
    private var profileLoading = false
    private var profileReady = false
    private var loadingHistory = false
    private var historyExhausted = false
    private var pendingNew = false
    private var maxLen = 300
    private var lastBubbleWidth = -1
    /** 贴底跟随：布局尺寸变化时持续把滚动条钉在底部，用户主动上滚后解除 */
    private var pinBottom = true
    private var lastScrollMax = -1
    private var lastScrollVisible = -1
    private var snapScheduled = false
    private var viewActive = false
    /** 网络超时重试沿用同一 client_msg_id，避免"其实已入库"时重复发言 */
    private var retryMsgId: String? = null
    private var retryMsgText: String? = null

    private val uiTimer = Timer(500) { updateInputState() }
    private val pollTimer = Timer(POLL_MS) { pollNow() }

    private val configListener: () -> Unit = {
        maxLen = ChatService.maxLen()
        updateInputState()
        applyActive()
    }

    init {
        isOpaque = true
        background = PANEL_BG
        buildChatCard()
        buildBlockedCard()

        cards.add(chatCard, CARD_CHAT)
        cards.add(blockedCard, CARD_BLOCKED)
        add(buildHeaderPanel(), BorderLayout.NORTH)
        add(cards, BorderLayout.CENTER)

        installInputBehavior()
        installScrollBehavior()

        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) applyActive()
        }

        state.addLanguageListener(this)
        ChatService.addConfigListener(configListener)

        maxLen = ChatService.maxLen()
        updateProfileUi()
        updateTexts()
        updateInputState()
    }

    // ── 构建 ──

    private fun buildHeaderPanel(): JPanel {
        val identity = JPanel(BorderLayout(JBUI.scale(10), 0)).apply {
            isOpaque = false
            add(headerAvatar, BorderLayout.WEST)
            add(JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(headerName)
                add(Box.createVerticalStrut(JBUI.scale(2)))
                add(headerSub)
            }, BorderLayout.CENTER)
        }
        val right = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            isOpaque = false
            add(statusLabel, BorderLayout.CENTER)
            add(refreshBtn, BorderLayout.EAST)
        }
        return JPanel(BorderLayout(JBUI.scale(10), 0)).apply {
            background = PANEL_BG
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, JBUI.scale(1), 0, DIVIDER),
                BorderFactory.createEmptyBorder(
                    JBUI.scale(9), JBUI.scale(14), JBUI.scale(9), JBUI.scale(14))
            )
            add(identity, BorderLayout.WEST)
            add(right, BorderLayout.EAST)
        }
    }

    private fun buildChatCard() {
        // 输入卡片：圆角底 + 细描边，内部自带上/下留白，替代系统默认的方框
        val inputCard = RoundedPanel(JBUI.scale(12), CARD_BG, INPUT_BORDER).apply {
            layout = BorderLayout(0, JBUI.scale(4))
            border = BorderFactory.createEmptyBorder(
                JBUI.scale(8), JBUI.scale(10), JBUI.scale(6), JBUI.scale(10))
        }
        val inputScroll = JBScrollPane(input).apply {
            border = BorderFactory.createEmptyBorder()
            isOpaque = false
            viewport.isOpaque = false
            viewport.background = CARD_BG
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            preferredSize = Dimension(JBUI.scale(120), JBUI.scale(62))
        }
        val footer = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(countLabel, BorderLayout.WEST)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(10), 0)).apply {
                isOpaque = false
                add(sendHint)
                add(sendBtn)
            }, BorderLayout.EAST)
        }
        inputCard.add(inputScroll, BorderLayout.CENTER)
        inputCard.add(footer, BorderLayout.SOUTH)

        val south = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            isOpaque = false
            border = BorderFactory.createEmptyBorder(
                JBUI.scale(6), JBUI.scale(14), JBUI.scale(10), JBUI.scale(14))
            add(newMsgRow, BorderLayout.NORTH)
            add(inputCard, BorderLayout.CENTER)
        }

        chatCard.add(loadEarlierBar, BorderLayout.NORTH)
        chatCard.add(scroll, BorderLayout.CENTER)
        chatCard.add(south, BorderLayout.SOUTH)
    }

    private fun buildBlockedCard() {
        blockedCard.background = PANEL_BG
        val box = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        box.add(Box.createVerticalGlue())
        blockedMsg.alignmentX = Component.CENTER_ALIGNMENT
        box.add(blockedMsg)
        box.add(Box.createVerticalStrut(JBUI.scale(14)))
        box.add(blockedBtn)
        box.add(Box.createVerticalGlue())
        blockedCard.add(box, BorderLayout.CENTER)
        blockedBtn.addActionListener { blockedAction?.invoke() }
    }

    private var blockedAction: (() -> Unit)? = null

    // ── 交互 ──

    private fun installInputBehavior() {
        (input.document as AbstractDocument).documentFilter = object : DocumentFilter() {
            override fun insertString(fb: FilterBypass, offset: Int, string: String?, attrs: AttributeSet?) {
                val s = string ?: return
                val room = maxLen - fb.document.length
                if (room <= 0) return
                super.insertString(fb, offset, if (s.length <= room) s else s.substring(0, room), attrs)
            }

            override fun replace(fb: FilterBypass, offset: Int, length: Int, string: String?, attrs: AttributeSet?) {
                val s = string ?: ""
                val room = maxLen - (fb.document.length - length)
                if (room <= 0) {
                    if (length > 0) super.replace(fb, offset, length, "", attrs)
                    return
                }
                super.replace(fb, offset, length, if (s.length <= room) s else s.substring(0, room), attrs)
            }
        }
        input.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = updateInputState()
            override fun removeUpdate(e: DocumentEvent) = updateInputState()
            override fun changedUpdate(e: DocumentEvent) = updateInputState()
        })
        input.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER && !e.isShiftDown) {
                    e.consume()
                    sendMessage()
                }
            }
        })
        sendBtn.addActionListener { sendMessage() }
        refreshBtn.addActionListener { refreshNow() }
        newMsgBtn.addActionListener { scrollToBottom() }
        loadEarlierBtn.addActionListener { loadEarlier() }
    }

    private fun installScrollBehavior() {
        val sb = scroll.verticalScrollBar
        sb.addAdjustmentListener {
            val geometryChanged = sb.maximum != lastScrollMax || sb.visibleAmount != lastScrollVisible
            lastScrollMax = sb.maximum
            lastScrollVisible = sb.visibleAmount
            when {
                pinBottom && geometryChanged -> scheduleSnapToBottom()
                pinBottom && !isAtBottom() -> {
                    // 仅滚动值变化且离开底部：用户主动上滚，解除贴底
                    pinBottom = false
                    updateNewMessageButton()
                }
                !pinBottom && isAtBottom() -> {
                    pinBottom = true
                    pendingNew = false
                }
            }
            if (isAtBottom()) pendingNew = false
            updateNewMessageButton()
        }
        scroll.viewport.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) {
                updateBubbleWidths()
                if (pinBottom) scheduleSnapToBottom()
            }
        })
    }

    /** 布局完成后把滚动条钉到底部；几何变化时多次触发，合并到一次 invokeLater */
    private fun scheduleSnapToBottom() {
        if (snapScheduled) return
        snapScheduled = true
        SwingUtilities.invokeLater {
            snapScheduled = false
            if (pinBottom) {
                val sb = scroll.verticalScrollBar
                sb.value = sb.maximum
            }
            updateNewMessageButton()
        }
    }

    /** StocklitePanel 在标签页切换时调用；窗口隐藏时由 HierarchyListener 兜底停轮询 */
    fun setActive(active: Boolean) {
        wantedActive = active
        applyActive()
    }

    private fun applyActive() {
        if (!ChatService.isAvailable()) {
            stopRunning()
            return
        }
        if (!refreshGateUi()) {
            stopRunning()
            return
        }
        updateProfileUi()
        if (!wantedActive || !isShowing) {
            viewActive = false
            stopRunning()
            return
        }
        val newlyShown = !viewActive
        viewActive = true
        // 聊天页可见时停止图标闪烁，并由面板自身轮询、标记已读
        ChatMessageWatcher.setViewing(this, true)
        if (!running) {
            running = true
            uiTimer.start()
            pollTimer.start()
            ensureProfileAsync()
            pollNow()
        }
        if (newlyShown) scrollToBottom()
    }

    private fun stopRunning() {
        running = false
        polling = false
        uiTimer.stop()
        pollTimer.stop()
        ChatMessageWatcher.setViewing(this, false)
    }

    /** 远程关闭或协议未同意时展示拦截卡片；返回是否允许进入聊天 */
    private fun refreshGateUi(): Boolean {
        if (!ChatService.isRemoteEnabled()) {
            showBlocked(L10n.settingsChatPausedReason(ChatService.disabledReason()), null, null)
            return false
        }
        if (state.chatNoticeAcceptedVersion != ChatService.noticeVersion()) {
            showBlocked(L10n.chatAgreementRequired, L10n.chatReviewAgreement) { openAgreementDialog() }
            return false
        }
        (cards.layout as CardLayout).show(cards, CARD_CHAT)
        return true
    }

    private fun showBlocked(message: String, actionText: String?, action: (() -> Unit)?) {
        val width = JBUI.scale(430)
        blockedMsg.text = "<html><div style='width:${width}px;text-align:center'>${escapeHtml(message)}</div></html>"
        blockedAction = action
        blockedBtn.text = actionText ?: ""
        blockedBtn.isVisible = action != null && !actionText.isNullOrBlank()
        (cards.layout as CardLayout).show(cards, CARD_BLOCKED)
    }

    private fun openAgreementDialog() {
        val version = ChatService.noticeVersion()
        if (ChatAgreementDialog(version, ChatService.noticeText()).showAndGet()) {
            state.mutation { state.chatNoticeAcceptedVersion = version }
            applyActive()
        }
    }

    private fun updateProfileUi() {
        headerName.text = state.chatUsername.ifBlank { L10n.chatLoading }
        val seed = state.chatAvatarSeed.ifBlank { ChatService.deviceId() }
        headerAvatar.icon = ChatAvatar.icon(seed, JBUI.scale(32))
    }

    private fun updateTexts() {
        headerSub.text = L10n.chatHeaderSubtitle
        emptyTitle.text = L10n.chatEmpty
        emptySub.text = L10n.chatEmptyHint
        sendBtn.text = L10n.btnSend
        refreshBtn.text = L10n.chatRefresh
        sendHint.text = L10n.chatSendHint
        newMsgBtn.text = L10n.chatNewMessages
        loadEarlierBtn.text = L10n.chatLoadEarlier
        updateProfileUi()
        updateInputState()
    }

    private fun updateInputState() {
        val ban = ChatService.currentBan()
        val muted = ban != null
        if (input.isEnabled == muted) input.isEnabled = !muted
        if (input.isEditable == muted) input.isEditable = !muted
        val remain = ChatService.secondsUntilSend()
        input.placeholder = when {
            muted -> L10n.chatMutedPlaceholder
            remain > 0 -> L10n.chatCountdown(remain)
            else -> L10n.chatPlaceholder
        }
        input.repaint()
        val len = input.text.codePointCount(0, input.text.length)
        countLabel.text = L10n.chatCharCount(len, maxLen)
        sendBtn.isEnabled = running && profileReady && !sending && !muted &&
            remain == 0 && input.text.isNotBlank() && ChatService.isRemoteEnabled()
    }

    /** 空闲态状态栏：禁言时持续展示原因，否则清空 */
    private fun updateIdleStatus() {
        val b = ChatService.currentBan()
        setStatus(b?.let { L10n.chatBannedReason(it.reason) }, b != null)
    }

    private fun refreshNow() {
        if (!running) {
            applyActive()
            return
        }
        setStatus(L10n.chatRefreshing)
        ensureProfileAsync(force = true)
        pollNow(fresh = true)
    }

    private fun setStatus(text: String?, error: Boolean = false) {
        statusLabel.text = text ?: ""
        statusLabel.foreground = if (error) ERROR_FG else HINT_FG
        statusLabel.toolTipText = text
        statusLabel.isVisible = !text.isNullOrBlank()
    }

    // ── 网络 ──

    private fun ensureProfileAsync(force: Boolean = false) {
        if (profileLoading) return
        profileLoading = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val profile = runCatching { ChatService.ensureProfile(force) }.getOrNull()
            ApplicationManager.getApplication().invokeLater {
                profileLoading = false
                profileReady = profile != null
                updateProfileUi()
                // 身份到达后重绘一次：此前渲染的本人历史消息需要改到右侧
                if (profileReady && messages.isNotEmpty()) renderMessages()
                if (!profileReady) setStatus(L10n.chatLoadFailed, true) else updateIdleStatus()
                updateInputState()
            }
        }
    }

    private fun pollNow(fresh: Boolean = false) {
        if (polling || !running) return
        polling = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val snap = runCatching { ChatService.fetchSnapshot(fresh) }.getOrNull()
            ApplicationManager.getApplication().invokeLater {
                polling = false
                if (!running) return@invokeLater
                if (snap == null) {
                    setStatus(L10n.chatLoadFailed, true)
                    return@invokeLater
                }
                if (!snap.config.enabled) {
                    stopRunning()
                    showBlocked(L10n.settingsChatPausedReason(snap.config.disabledReason), null, null)
                    return@invokeLater
                }
                if (maxLen != snap.config.maxLen) maxLen = snap.config.maxLen
                mergeMessages(snap.messages)
                ChatMessageWatcher.markSeen(snap.messages)
                updateProfileUi()
                updateIdleStatus()
                updateInputState()
            }
        }
    }

    private fun mergeMessages(incoming: List<ChatService.ChatMessage>) {
        val incomingIds = HashSet<String>(incoming.size)
        for (m in incoming) if (m.id.isNotBlank()) incomingIds.add(m.id)
        val oldest = incoming.minOfOrNull { it.createdAt } ?: Long.MAX_VALUE
        val now = System.currentTimeMillis()
        // 快照只包含可见消息：窗口内被后台隐藏/删除的必须同步移除；
        // 当快照不足 50 条时它就是全量可见集合，此前的历史若不在其中同样已不可见
        val authoritative = incoming.size < SNAPSHOT_LIMIT
        var removed = 0
        val it = messages.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key in incomingIds) continue
            // 自己刚发的消息可能还没进 CDN 快照，宽限期内不删
            val sentAt = localSentAt[e.key]
            if (sentAt != null && now - sentAt < 20_000) continue
            if (authoritative || incoming.isEmpty() || e.value.createdAt >= oldest) {
                it.remove()
                removed++
            }
        }
        localSentAt.entries.removeIf { now - it.value >= 20_000 }
        var added = 0
        for (m in incoming) {
            if (m.id.isBlank()) continue
            if (messages.put(m.id, m) == null) added++
            localSentAt.remove(m.id)
        }
        if (incoming.size < SNAPSHOT_LIMIT) historyExhausted = true
        if (added > 0 && bubbles.isNotEmpty() && !isAtBottom()) pendingNew = true
        if (added > 0 || removed > 0 || bubbles.isEmpty()) renderMessages()
        updateHistoryButton()
    }

    private fun sendMessage() {
        val text = input.text.trim()
        if (text.isEmpty() || sending || !profileReady) return
        if (ChatService.currentBan() != null) {
            updateInputState()
            return
        }
        if (ChatService.secondsUntilSend() > 0) return

        sending = true
        setStatus(L10n.chatSending)
        updateInputState()

        val clientMsgId = if (retryMsgText == text) {
            retryMsgId ?: UUID.randomUUID().toString()
        } else UUID.randomUUID().toString()
        retryMsgId = clientMsgId
        retryMsgText = text

        ApplicationManager.getApplication().executeOnPooledThread {
            var result = runCatching { ChatService.send(text, clientMsgId) }
                .getOrElse { ChatService.SendResult.Failed(-1, it.message) }
            // 服务端身份被清理时自动重建一次，避免用户手动重开
            if (result === ChatService.SendResult.NoProfile) {
                ChatService.ensureProfile(force = true)
                result = runCatching { ChatService.send(text, clientMsgId) }
                    .getOrElse { ChatService.SendResult.Failed(-1, it.message) }
            }
            val finalResult = result
            ApplicationManager.getApplication().invokeLater {
                sending = false
                handleSendResult(finalResult, text)
                updateInputState()
            }
        }
    }

    private fun handleSendResult(r: ChatService.SendResult, sentText: String) {
        when (r) {
            is ChatService.SendResult.Ok -> {
                // 发送期间用户可能已经改了草稿，只清空与本次发送一致的内容
                if (input.text.trim() == sentText) input.text = ""
                retryMsgId = null
                retryMsgText = null
                updateIdleStatus()
                messages[r.message.id] = r.message
                localSentAt[r.message.id] = System.currentTimeMillis()
                ChatMessageWatcher.markSeen(listOf(r.message))
                pendingNew = false
                renderMessages()
                scrollToBottom()
            }
            is ChatService.SendResult.RateLimited -> {
                ChatService.markRateLimited(r.retryAfterSec)
                setStatus(L10n.chatRateLimited(r.retryAfterSec), true)
            }
            is ChatService.SendResult.Banned -> {
                retryMsgId = null; retryMsgText = null
                setStatus(L10n.chatBannedReason(r.reason), true)
            }
            is ChatService.SendResult.Disabled -> {
                retryMsgId = null; retryMsgText = null
                stopRunning()
                showBlocked(L10n.settingsChatPausedReason(r.reason), null, null)
            }
            is ChatService.SendResult.Rejected -> {
                retryMsgId = null; retryMsgText = null
                setStatus(when (r.code) {
                    "blocked"  -> L10n.chatContentBlocked
                    "too_long" -> L10n.chatTooLong
                    else       -> L10n.chatSendFailed
                }, true)
            }
            ChatService.SendResult.NoProfile -> {
                profileReady = false
                ensureProfileAsync()
                setStatus(L10n.chatSendFailed, true)
            }
            is ChatService.SendResult.Failed -> {
                setStatus(L10n.chatSendFailed, true)
            }
        }
    }

    private fun loadEarlier() {
        if (loadingHistory || historyExhausted) return
        val oldest = messages.values.minByOrNull { it.createdAt } ?: return
        if (oldest.createdAt <= 0L) {
            historyExhausted = true
            updateHistoryButton()
            return
        }
        loadingHistory = true
        updateHistoryButton()
        ApplicationManager.getApplication().executeOnPooledThread {
            val list = runCatching { ChatService.fetchHistory(oldest.createdAt) }.getOrNull()
            ApplicationManager.getApplication().invokeLater {
                loadingHistory = false
                when {
                    list == null -> setStatus(L10n.chatLoadFailed, true)
                    list.isEmpty() -> historyExhausted = true
                    else -> {
                        list.forEach { messages.putIfAbsent(it.id, it) }
                        renderMessages()
                    }
                }
                updateHistoryButton()
            }
        }
    }

    // ── 渲染 ──

    private fun renderMessages() {
        val sb = scroll.verticalScrollBar
        val atBottom = pinBottom || isAtBottom()
        val oldMax = sb.maximum
        val oldValue = sb.value

        bubbles.clear()
        listPanel.removeAll()

        val sorted = messages.values.sortedWith(compareBy({ it.createdAt }, { it.id }))
        if (sorted.isEmpty()) {
            listPanel.add(Box.createVerticalGlue())
            listPanel.add(emptyPanel)
            listPanel.add(Box.createVerticalGlue())
        } else {
            // 服务端不下发 device_id（避免被拿来冒充），用唯一的服务端用户名判断"是我"
            val myName = state.chatUsername
            val width = maxBubbleWidth()
            var prev: ChatService.ChatMessage? = null
            var lastDay = ""
            for (m in sorted) {
                val day = formatDay(m.createdAt)
                if (day.isNotEmpty() && day != lastDay) {
                    lastDay = day
                    prev = null
                    listPanel.add(DayRow(day))
                }
                val mine = myName.isNotBlank() && m.username == myName
                val grouped = prev != null &&
                    prev.username == m.username &&
                    m.createdAt - prev.createdAt in 1..GROUP_MS
                val row = ChatMessageRow(
                    m, mine = mine,
                    avatarSeed = m.avatarSeed.ifBlank { m.username },
                    showAvatar = !grouped,
                    showMeta = !grouped,
                    initialMaxWidth = width
                )
                bubbles.add(row)
                listPanel.add(row)
                prev = m
            }
            listPanel.add(Box.createVerticalGlue())
        }
        listPanel.revalidate()
        listPanel.repaint()

        lastBubbleWidth = maxBubbleWidth()
        pinBottom = atBottom
        SwingUtilities.invokeLater {
            if (atBottom) sb.value = sb.maximum
            else sb.value = (oldValue + (sb.maximum - oldMax)).coerceIn(0, sb.maximum)
            updateNewMessageButton()
        }
    }

    private fun maxBubbleWidth(): Int {
        val w = scroll.viewport.width.takeIf { it > 0 } ?: JBUI.scale(480)
        return (w * 0.66).toInt().coerceIn(JBUI.scale(180), JBUI.scale(520))
    }

    private fun updateBubbleWidths() {
        val w = maxBubbleWidth()
        if (w == lastBubbleWidth) return
        lastBubbleWidth = w
        bubbles.forEach { it.setMaxWidth(w) }
        listPanel.revalidate()
        listPanel.repaint()
    }

    private fun isAtBottom(): Boolean {
        val sb = scroll.verticalScrollBar
        val slack = JBUI.scale(10)
        return sb.maximum <= 0 || sb.value + sb.visibleAmount >= sb.maximum - slack
    }

    private fun scrollToBottom() {
        pinBottom = true
        pendingNew = false
        updateNewMessageButton()
        scheduleSnapToBottom()
    }

    private fun updateNewMessageButton() {
        val show = pendingNew && !isAtBottom()
        newMsgBtn.isVisible = show
        newMsgRow.isVisible = show
    }

    private fun updateHistoryButton() {
        loadEarlierBtn.isVisible = messages.isNotEmpty() && !historyExhausted
        loadEarlierBar.isVisible = loadEarlierBtn.isVisible
        loadEarlierBtn.isEnabled = !loadingHistory
        loadEarlierBtn.text = if (loadingHistory) L10n.chatLoading else L10n.chatLoadEarlier
    }

    // ── 语言 ──

    override fun onLanguageChanged() {
        updateTexts()
        updateHistoryButton()
        if (cards.isVisible) applyActive()
    }

    fun dispose() {
        stopRunning()
        state.removeLanguageListener(this)
        ChatService.removeConfigListener(configListener)
    }

    // ── 输入框（空文本时绘制占位/倒计时） ──

    private class ChatInput : JTextArea(3, 24) {
        var placeholder: String = ""

        init {
            lineWrap = true
            wrapStyleWord = true
            font = font.deriveFont(font.size + 1f)
            foreground = TEXT_FG
            caretColor = TEXT_FG
            background = CARD_BG
            border = BorderFactory.createEmptyBorder(
                JBUI.scale(2), JBUI.scale(2), JBUI.scale(2), JBUI.scale(2))
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            if (text.isEmpty() && placeholder.isNotEmpty()) {
                val g2 = g.create() as Graphics2D
                try {
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    g2.color = HINT_FG
                    g2.font = font
                    val fm = g2.fontMetrics
                    g2.drawString(placeholder, insets.left + JBUI.scale(6), insets.top + fm.ascent + JBUI.scale(2))
                } finally {
                    g2.dispose()
                }
            }
        }
    }

    // ── 单条消息 ──

    private class ChatMessageRow(
        private val message: ChatService.ChatMessage,
        private val mine: Boolean,
        avatarSeed: String,
        showAvatar: Boolean,
        showMeta: Boolean,
        initialMaxWidth: Int
    ) : JPanel(BorderLayout()) {

        private val textLabel = JLabel().apply {
            foreground = if (mine) MINE_FG else TEXT_FG
            verticalAlignment = SwingConstants.TOP
        }
        private val bubble = BubblePanel(mine)
        private var maxWidth = initialMaxWidth

        init {
            isOpaque = false
            // 与顶部身份栏相同的左右边距，保证头像与标题栏对齐
            border = JBUI.Borders.empty(JBUI.scale(4), JBUI.scale(14))
            alignmentX = Component.LEFT_ALIGNMENT

            // 头像始终顶对齐；合并分组时保留同宽占位，气泡缩进不跳动
            val avatar = JPanel(BorderLayout()).apply {
                isOpaque = false
                preferredSize = JBUI.size(32, 32)
                if (showAvatar) {
                    add(JLabel(ChatAvatar.icon(avatarSeed, JBUI.scale(32))), BorderLayout.NORTH)
                }
            }

            val content = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                isOpaque = false
                alignmentX = if (mine) Component.RIGHT_ALIGNMENT else Component.LEFT_ALIGNMENT
                if (showMeta) {
                    // 微信式：昵称/时间紧贴气泡一侧，自己的消息只显示时间
                    val label = if (mine) formatTime(message.createdAt)
                                else "${message.username} · ${formatTime(message.createdAt)}"
                    add(JLabel(label).apply {
                        font = font.deriveFont(font.size - 2f)
                        foreground = HINT_FG
                        alignmentX = if (mine) Component.RIGHT_ALIGNMENT else Component.LEFT_ALIGNMENT
                    })
                    add(Box.createVerticalStrut(JBUI.scale(4)))
                }
                bubble.alignmentX = if (mine) Component.RIGHT_ALIGNMENT else Component.LEFT_ALIGNMENT
                add(bubble)
            }

            bubble.border = if (mine) {
                JBUI.Borders.empty(JBUI.scale(6), JBUI.scale(11))
            } else {
                BorderFactory.createCompoundBorder(
                    javax.swing.border.LineBorder(OTHER_BORDER, 1, true),
                    JBUI.Borders.empty(JBUI.scale(5), JBUI.scale(10))
                )
            }
            bubble.add(textLabel, BorderLayout.CENTER)

            // 整行只占内容宽度并贴左/贴右，气泡随文本自然收缩
            val side = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false
                if (mine) { add(content, BorderLayout.CENTER); add(avatar, BorderLayout.EAST) }
                else { add(avatar, BorderLayout.WEST); add(content, BorderLayout.CENTER) }
            }
            add(side, if (mine) BorderLayout.EAST else BorderLayout.WEST)

            applyText()
        }

        /** 整行铺满列表宽度供左右对齐，但高度锁死为首选高度，避免 BoxLayout 纵向拉伸 */
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)

        fun setMaxWidth(px: Int) {
            if (px == maxWidth) return
            maxWidth = px
            applyText()
            revalidate()
            repaint()
        }

        /**
         * 按文本实际宽度决定是否换行：短消息自然包裹（不拉满整行），
         * 超过上限才固定宽度换行，与微信气泡一致。
         * 中文不能依赖 HTML 的 width 断行（Swing 会按整段不可断词撑开），
         * 这里用 FontMetrics 逐字测量后插入 <br>。
         */
        private fun applyText() {
            val fm = textLabel.getFontMetrics(textLabel.font)
            val textMax = (maxWidth - JBUI.scale(32 + 8) - JBUI.scale(22))
                .coerceAtLeast(JBUI.scale(96))
            textLabel.text = "<html>${wrapHtml(message.content, fm, textMax)}</html>"
        }

        private fun wrapHtml(text: String, fm: java.awt.FontMetrics, maxPx: Int): String {
            val sb = StringBuilder(text.length + 16)
            val paragraphs = text.split('\n')
            paragraphs.forEachIndexed { pi, para ->
                if (pi > 0) sb.append("<br>")
                if (para.isEmpty()) return@forEachIndexed
                var start = 0
                while (start < para.length) {
                    var end = start
                    var lastSpace = -1
                    var width = 0
                    while (end < para.length) {
                        val cp = para.codePointAt(end)
                        val next = end + Character.charCount(cp)
                        val w = fm.stringWidth(para.substring(end, next))
                        if (width + w > maxPx && end > start) break
                        width += w
                        if (cp == ' '.code) lastSpace = end
                        end = next
                        if (width > maxPx) break
                    }
                    // 英文尽量在空格处断行，避免把单词拦腰截断
                    var cut = end
                    if (cut < para.length && lastSpace > start && end - lastSpace <= 12) cut = lastSpace + 1
                    sb.append(escapeHtml(para.substring(start, cut)))
                    start = cut
                    if (start < para.length) sb.append("<br>")
                }
            }
            return sb.toString()
        }
    }

    /** 圆角气泡背景：只画底色/描边，不拦截子组件绘制 */
    private class BubblePanel(private val mine: Boolean) : JPanel(BorderLayout()) {
        init { isOpaque = false }

        /** 气泡高度贴合内容，避免被 BoxLayout 纵向拉伸 */
        override fun getMaximumSize(): Dimension = preferredSize

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = if (mine) MINE_BG else OTHER_BG
                val r = JBUI.scale(13) * 2f
                g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), r, r))
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    /** 通用圆角底：输入卡片与日期标签共用 */
    private open class RoundedPanel(
        private val radius: Int,
        private val fill: Color,
        private val stroke: Color?
    ) : JPanel() {
        init { isOpaque = false }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                val w = width - 1f
                val h = height - 1f
                val r = radius * 2f
                g2.color = fill
                g2.fill(RoundRectangle2D.Float(0f, 0f, w, h, r, r))
                if (stroke != null) {
                    g2.color = stroke
                    g2.stroke = BasicStroke(1f)
                    g2.draw(RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, r, r))
                }
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    /**
     * 日期整行：自身左对齐铺满宽度，内部把胶囊居中。
     * 不能直接给胶囊设 CENTER_ALIGNMENT——BoxLayout 会把日期和消息行的对齐线取平均，
     * 导致所有消息整体右移、日期反而贴到最左侧。
     */
    private class DayRow(text: String) : JPanel(FlowLayout(FlowLayout.CENTER, 0, 0)) {
        init {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            border = JBUI.Borders.empty(JBUI.scale(5), 0)
            add(DayLabel(text))
        }

        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    /** 日期分隔：居中的浅色小胶囊 */
    private class DayLabel(text: String) : RoundedPanel(JBUI.scale(8), DAY_BG, null) {
        init {
            layout = FlowLayout(FlowLayout.CENTER, JBUI.scale(8), JBUI.scale(2))
            border = JBUI.Borders.empty(JBUI.scale(6), 0)
            add(JLabel(text).apply {
                font = font.deriveFont(font.size - 2f)
                foreground = HINT_FG
            })
        }

        /** 锁死宽高，否则 BoxLayout 会把胶囊拉伸成一大块空白区 */
        override fun getMaximumSize(): Dimension = preferredSize
    }

    /** 主按钮：自绘圆角强调色，悬停提亮，禁用降饱和 */
    private class AccentButton(text: String) : JButton(text) {
        init {
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            foreground = Color.WHITE
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            isRolloverEnabled = true
            border = JBUI.Borders.empty(JBUI.scale(4), JBUI.scale(14))
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = when {
                    !isEnabled -> ACCENT_OFF
                    model.isRollover || model.isPressed -> ACCENT_HOVER
                    else -> ACCENT
                }
                val r = JBUI.scale(8) * 2f
                g2.fill(RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), r, r))
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }
}
