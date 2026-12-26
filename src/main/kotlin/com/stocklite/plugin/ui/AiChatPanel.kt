package com.stocklite.plugin.ui

import com.intellij.openapi.application.ApplicationManager
import com.intellij.ui.components.JBScrollPane
import com.stocklite.plugin.service.AiAnalysisService
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.ui.common.UiTheme
import com.stocklite.plugin.util.L10n
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.swing.*
import javax.swing.event.HyperlinkEvent

/**
 * 通用 AI 多轮对话面板（流式 + 推理过程可见）。
 *
 * 顶部：可滚动的对话记录，按 agent 式排版渲染：
 *   - 用户消息右对齐气泡；首条行情快照默认折叠，可展开回看
 *   - AI 消息左侧卡片，正文流式输出；深度思考开启时展示可折叠的「思考过程」块
 *   - 每条 AI 回复附带耗时、复制、重新生成
 * 底部：单行输入框 + 发送/停止按钮。
 *
 * 使用方式：
 * 1. 将本组件嵌入父容器。
 * 2. 调用 [startConversation] 开启对话并自动发送第一条分析请求。
 * 3. 用户可在输入框中继续提问；按 Enter 或点击"发送"即可。
 *
 * @param onAfterResponse  每次 AI 回复后的回调，参数为最新余额字符串（可能为 null）。
 */
class AiChatPanel(
    private val onAfterResponse: ((String?) -> Unit)? = null
) : JPanel(BorderLayout()) {

    /** 一条对话记录；[isContext] 的首条用户消息为行情快照，默认折叠 */
    private class Entry(
        val role: String,
        var content: String = "",
        var reasoning: String = "",
        var elapsedMs: Long = 0L,
        val isContext: Boolean = false,
        var isError: Boolean = false,
        var stopped: Boolean = false,
        var reasoningExpanded: Boolean = true,
        var contextExpanded: Boolean = false
    ) {
        val time: String = LocalTime.now().format(TIME_FMT)

        companion object {
            private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
        }
    }

    /** 已完成的回复若命中这些前缀，视为错误信息（红色展示且不进入上下文） */
    private val errorReplies = listOf(
        "网络请求失败", "API Key 无效", "DeepSeek 账户余额不足", "请求过于频繁",
        "请求失败", "响应为空", "解析响应失败", "AI 未返回有效内容",
        "AI 思考过程未产出正文", "AI 思考过程耗尽", "AI 返回错误",
        "解析搜索结果失败", "分析失败", "工具调用解析失败"
    )

    private val entries    = mutableListOf<Entry>()
    private var systemPrompt = ""
    private var hintText: String? = null
    private var isStreaming  = false
    @Volatile private var cancelled = false
    /** 正在流式填充的 AI 记录 */
    private var live: Entry? = null
    private var renderPending = false
    /** 是否跟随到底部：只由用户滚动改变，避免流式增长时自动失去跟随 */
    private var pinnedToBottom = true
    /** 用户上滑阅读时暂缓重排，等回到底部或流结束时再补渲染，避免阅读位置被反复重置 */
    private var renderDeferred = false

    // IDE 配色
    private val bgColor  = UIManager.getColor("TextArea.background") ?: Color(0x2B, 0x2B, 0x2B)
    private val fgColor  = UIManager.getColor("TextArea.foreground") ?: Color(0xBB, 0xBB, 0xBB)
    private val dimColor = UIManager.getColor("Label.disabledForeground") ?: Color(0x88, 0x88, 0x88)
    private val sepColor = UIManager.getColor("Separator.foreground") ?: Color(0x55, 0x55, 0x55)
    private val linkColor = UiTheme.hex(UIManager.getColor("Link.activeForeground") ?: Color(0x589DF6))
    /** 用户气泡 / AI 卡片 / 思考块底色：由当前主题背景向文字色微调而来 */
    private val userBubbleBg = UiTheme.panelBgTint(0.10)
    private val aiBubbleBg   = UiTheme.panelBgTint(0.05)
    private val thinkBg      = UiTheme.panelBgTint(0.07)

    // ── 显示区域（HTML 渲染）────────────────────────────────────────────
    private val displayPane = JTextPane().apply {
        contentType = "text/html"
        isEditable  = false
        background  = bgColor
        border      = BorderFactory.createEmptyBorder(6, 10, 6, 10)
    }
    private val scroll = JBScrollPane(displayPane).apply {
        border = null
        verticalScrollBar.unitIncrement = 16
    }

    // ── 输入区域 ────────────────────────────────────────────────────────
    private val inputField = JTextField().apply {
        toolTipText = "输入问题后按 Enter 或点击发送"
        font = Font(Font.SANS_SERIF, Font.PLAIN, 12)
    }

    private val sendBtn = JButton(L10n.btnSend).apply {
        preferredSize = Dimension(64, 28)
        font = Font(Font.SANS_SERIF, Font.PLAIN, 12)
    }

    /** 流式增量合并渲染：避免每个 delta 都重排 HTML 造成闪烁 */
    private val renderTimer = Timer(70) {
        renderPending = false
        render()
    }

    init {
        val inputRow = JPanel(BorderLayout(4, 0)).apply {
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, sepColor),
                BorderFactory.createEmptyBorder(4, 6, 4, 6)
            )
            add(inputField, BorderLayout.CENTER)
            add(sendBtn,    BorderLayout.EAST)
        }

        add(scroll,   BorderLayout.CENTER)
        add(inputRow, BorderLayout.SOUTH)

        sendBtn.addActionListener    { onPrimaryAction() }
        inputField.addActionListener { onPrimaryAction() }
        displayPane.addHyperlinkListener { e ->
            if (e.eventType == HyperlinkEvent.EventType.ACTIVATED) {
                e.description?.let { handleLink(it) }
            }
        }
        // 用户主动滚动时更新「是否跟随到底部」：上滑即停止跟随，滑回底部恢复跟随。
        // 只监听鼠标/滚轮动作，避免内容重排触发的模型变化误判为用户滚动。
        scroll.addMouseWheelListener {
            SwingUtilities.invokeLater { updatePinnedByPosition() }
        }
        scroll.verticalScrollBar.addAdjustmentListener { e ->
            if (e.valueIsAdjusting) pinnedToBottom = isNearBottom()
        }
        scroll.verticalScrollBar.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseReleased(e: java.awt.event.MouseEvent) {
                SwingUtilities.invokeLater { updatePinnedByPosition() }
            }
        })

        setInputEnabled(false)
    }

    // ── Public API ──────────────────────────────────────────────────────

    /**
     * 开启新对话（清空历史），并立即以 [initialUserContent] 作为第一条用户消息发起请求。
     */
    fun startConversation(sysPrompt: String, initialUserContent: String) {
        if (isStreaming) return
        systemPrompt = sysPrompt
        hintText     = null
        entries.clear()
        entries.add(Entry("user", initialUserContent, isContext = true))
        entries.add(Entry("assistant"))
        render()
        launch()
    }

    /**
     * 显示一条提示文字（非对话状态），例如"暂无数据"或"请填写 API Key"。
     */
    fun showHint(text: String) {
        if (isStreaming) return
        hintText = text
        entries.clear()
        live = null
        setInputEnabled(false)
        render()
    }

    // ── 请求流程 ────────────────────────────────────────────────────────

    private fun launch() {
        val apiKey = StockliteState.getInstance().deepseekApiKey.trim()
        if (apiKey.isEmpty()) {
            showHint(L10n.aiNoApiKey)
            onAfterResponse?.invoke(null)
            return
        }
        val target = entries.lastOrNull()?.takeIf { it.role == "assistant" } ?: return
        // 错误与已停止的回复不进入上下文，避免后续追问被污染
        val apiHistory = entries
            .filter { it !== target && !it.isError && !it.stopped && it.content.isNotBlank() }
            .map { it.role to it.content }

        target.content           = ""
        target.reasoning         = ""
        target.elapsedMs         = 0L
        target.isError           = false
        target.stopped           = false
        target.reasoningExpanded = true

        live       = target
        cancelled  = false
        // 新一轮请求从底部开始跟随，避免上一轮用户上滑导致的暂缓态影响新的对话
        pinnedToBottom = true
        renderDeferred = false
        setStreamingUi(true)
        render()

        val startedAt = System.currentTimeMillis()
        ApplicationManager.getApplication().executeOnPooledThread {
            val reply = try {
                AiAnalysisService.chatStream(
                    systemPrompt, apiHistory, apiKey,
                    AiAnalysisService.StreamSink(
                        onReasoning = { chunk -> SwingUtilities.invokeLater {
                            target.reasoning += chunk
                            target.reasoningExpanded = true
                            scheduleRender()
                        } },
                        onContent = { chunk -> SwingUtilities.invokeLater {
                            // 正文开始输出后，思考块自动收起，保持正文在视野内
                            if (target.content.isEmpty()) target.reasoningExpanded = false
                            target.content += chunk
                            scheduleRender()
                        } },
                        onStep = { step -> SwingUtilities.invokeLater {
                            target.reasoning =
                                if (target.reasoning.isBlank()) step
                                else target.reasoning.trimEnd() + "\n" + step
                            scheduleRender()
                        } }
                    ),
                    isCancelled = { cancelled }
                )
            } catch (_: Exception) {
                "请求失败，请稍后重试。"
            }
            val balance = if (cancelled) null else AiAnalysisService.fetchBalance(apiKey)
            SwingUtilities.invokeLater { finish(target, reply, startedAt, balance) }
        }
    }

    private fun finish(target: Entry, reply: String, startedAt: Long, balance: String?) {
        renderTimer.stop()
        target.elapsedMs = System.currentTimeMillis() - startedAt
        if (cancelled && reply.isBlank()) {
            target.stopped           = true
            target.content           = L10n.aiStopped
            target.reasoningExpanded = false
        } else {
            target.content           = reply
            target.stopped           = cancelled
            target.isError           = isErrorReply(reply)
            if (target.reasoning.isNotBlank()) target.reasoningExpanded = false
        }
        live = null
        cancelled = false
        setStreamingUi(false)
        render()
        if (!target.isError && !target.stopped) inputField.requestFocusInWindow()
        onAfterResponse?.invoke(balance)
    }

    private fun scheduleRender() {
        if (renderPending) return
        renderPending = true
        renderTimer.restart()
    }

    private fun onPrimaryAction() {
        if (isStreaming) {
            // 停止生成：读取线程检测到标志后返回已生成的部分
            cancelled        = true
            sendBtn.isEnabled = false
            sendBtn.text      = L10n.aiStopping
            return
        }
        val text = inputField.text.trim()
        if (text.isEmpty()) return
        if (StockliteState.getInstance().deepseekApiKey.trim().isEmpty()) {
            showHint(L10n.aiNoApiKey); return
        }
        inputField.text = ""
        hintText        = null
        entries.add(Entry("user", text))
        entries.add(Entry("assistant"))
        render()
        launch()
    }

    // ── 渲染 ────────────────────────────────────────────────────────────

    /**
     * 根据 [entries] 重新渲染整个对话区域（HTML）。
     * 滚动位置：停在底部时自动跟随流式内容；用户向上滚动后保持原位，不打断阅读。
     */
    private fun render() {
        // 用户上滑阅读期间不重排（重排会重置滚动位置），等回到底部或流式结束时再补渲染
        if (isStreaming && !pinnedToBottom) {
            renderDeferred = true
            return
        }
        renderDeferred = false

        val bar      = scroll.verticalScrollBar
        val atBottom = pinnedToBottom || isNearBottom()
        val oldValue = bar.value

        val body = StringBuilder()
        if (entries.isEmpty()) {
            body.append("<div style='color:${css(dimColor)};'>${escHtml(hintText ?: L10n.aiAnalyzing)}</div>")
        } else {
            entries.forEachIndexed { i, e ->
                body.append(if (e.role == "user") renderUser(i, e) else renderAssistant(i, e))
            }
        }

        displayPane.text = buildHtml(body.toString())
        SwingUtilities.invokeLater {
            SwingUtilities.invokeLater {
                bar.value = if (atBottom) bar.maximum else oldValue.coerceAtMost(bar.maximum)
            }
        }
    }

    private fun isNearBottom(): Boolean {
        val bar = scroll.verticalScrollBar
        return bar.maximum - (bar.value + bar.visibleAmount) <= 32
    }

    /** 鼠标滚动/点击滚动条后刷新跟随状态，并补上阅读期间暂缓的渲染 */
    private fun updatePinnedByPosition() {
        pinnedToBottom = isNearBottom()
        if (pinnedToBottom && renderDeferred) render()
    }

    private fun renderUser(i: Int, e: Entry): String {
        val dim  = css(dimColor)
        val meta = "<div align='right' style='color:$dim; font-size:10px; margin:0 2px 3px 0;'>" +
            "${escHtml(L10n.aiYou)} · ${e.time}</div>"

        val card = if (e.isContext) {
            val title  = L10n.aiSnapshotSent(e.content.length)
            val toggle = if (e.contextExpanded) L10n.aiCollapse else L10n.aiExpand
            val content = if (e.contextExpanded) {
                "<div style='margin-top:4px; font-size:10px; font-family:monospace; color:${css(fgColor)};'>" +
                    escHtml(e.content).replace("\n", "<br>") + "</div>"
            } else ""
            "<span style='color:${css(fgColor)}; font-size:11px;'>📊 ${escHtml(title)}</span> " +
                "<a href='c:$i' style='color:$linkColor;'>${escHtml(toggle)}</a>" + content
        } else {
            "<div align='right' style='color:${css(fgColor)};'>" +
                escHtml(e.content).replace("\n", "<br>") + "</div>"
        }

        return "<div style='margin:8px 0;'>$meta" +
            "<table width='100%' cellpadding='7' cellspacing='0' bgcolor='${css(userBubbleBg)}'>" +
            "<tr><td>$card</td></tr></table></div>"
    }

    private fun renderAssistant(i: Int, e: Entry): String {
        val dim    = css(dimColor)
        val isLive = e === live

        val head = StringBuilder()
        head.append("<div style='margin:4px 2px 4px 0; font-size:10px; color:$dim;'>")
        head.append("🤖 ${escHtml(L10n.aiAssistant)} · ${e.time}")
        if (e.elapsedMs > 0) head.append(" · ${escHtml(L10n.aiElapsed(secText(e.elapsedMs)))}")
        if (e.stopped) head.append(" · ${escHtml(L10n.aiStoppedBrief)}")
        head.append("</div>")

        val body = StringBuilder()
        if (e.reasoning.isNotBlank()) body.append(renderThinking(i, e))
        when {
            e.content.isNotBlank() && e.isError ->
                body.append("<div style='color:${css(UiTheme.ERROR_FG)};'>" +
                    escHtml(e.content).replace("\n", "<br>") + "</div>")
            e.content.isNotBlank() ->
                body.append("<div style='line-height:1.65;'>${mdToHtml(e.content)}" +
                    (if (isLive) cursor() else "") + "</div>")
            isLive ->
                body.append("<div style='color:$dim;'>" +
                    escHtml(if (e.reasoning.isBlank()) L10n.aiAnalyzing else L10n.aiThinkingLive) +
                    cursor() + "</div>")
        }

        val lastAssistant = entries.indexOfLast { it.role == "assistant" }
        if (!isLive && i == lastAssistant && e.content.isNotBlank()) {
            // 出错/已停止时也保留「重新生成」入口，否则失败后只能手动重新输入问题；
            // 停止占位文案没有复制价值，不提供复制
            val parts = mutableListOf<String>()
            if (!e.isError && !(e.stopped && e.content == L10n.aiStopped))
                parts.add("<a href='copy:$i' style='color:$linkColor;'>${escHtml(L10n.aiCopy)}</a>")
            parts.add("<a href='retry:$i' style='color:$linkColor;'>${escHtml(L10n.aiRetry)}</a>")
            body.append("<div style='margin-top:5px; font-size:10px;'>" +
                parts.joinToString("&nbsp;&nbsp;") + "</div>")
        }

        return "<div style='margin:10px 0;'>$head" +
            "<table width='100%' cellpadding='8' cellspacing='0' bgcolor='${css(aiBubbleBg)}'>" +
            "<tr><td>$body</td></tr></table></div>"
    }

    /** 可折叠的思考过程块：流式时自动展开，正文开始后收起为一行摘要 */
    private fun renderThinking(i: Int, e: Entry): String {
        val dim = css(dimColor)
        val streamingThinking = e === live && e.content.isBlank()
        val title = if (streamingThinking) L10n.aiThinkingLive else L10n.aiThoughtFor(e.elapsedMs / 1000)
        val arrow = if (e.reasoningExpanded) "▾" else "▸"
        val body  = if (e.reasoningExpanded) {
            "<div style='margin-top:4px; font-size:10px; line-height:1.45; color:$dim;'>" +                escHtml(e.reasoning).replace("\n", "<br>") + "</div>"
        } else ""
        return "<table width='100%' cellpadding='7' cellspacing='0' bgcolor='${css(thinkBg)}'>" +
            "<tr><td><a href='r:$i' style='color:$dim; text-decoration:none; font-size:11px;'>" +
            "💭 ${escHtml(L10n.aiThinking)} · ${escHtml(title)} $arrow</a>$body</td></tr></table>"
    }

    private fun handleLink(link: String) {
        val parts = link.split(":")
        val index = parts.getOrNull(1)?.toIntOrNull() ?: -1
        when (parts.getOrNull(0)) {
            "r" -> entries.getOrNull(index)?.let {
                it.reasoningExpanded = !it.reasoningExpanded; render()
            }
            "c" -> entries.getOrNull(index)?.let {
                it.contextExpanded = !it.contextExpanded; render()
            }
            "copy" -> entries.getOrNull(index)?.let {
                Toolkit.getDefaultToolkit().systemClipboard
                    .setContents(StringSelection(it.content), null)
            }
            "retry" -> retry()
        }
    }

    /** 丢弃最后一条 AI 回复并重新请求 */
    private fun retry() {
        if (isStreaming || entries.isEmpty()) return
        val last = entries.indexOfLast { it.role == "assistant" }
        if (last < 0) return
        entries.removeAt(last)
        entries.add(Entry("assistant"))
        render()
        launch()
    }

    private fun isErrorReply(text: String) = errorReplies.any { text.startsWith(it) }

    private fun secText(ms: Long) = String.format(Locale.ROOT, "%.1f", ms / 1000.0)

    private fun cursor() = "<span style='color:${css(dimColor)};'>▍</span>"

    // ── Private ─────────────────────────────────────────────────────────

    /**
     * 将 Markdown 转成 HTML（JTextPane 只支持 HTML 3.2 子集）。
     * 按行解析：代码块、表格、标题、引用、有序/无序列表、分隔线各自成块，
     * 行内再处理粗体/斜体/删除线/行内代码/链接/【】小标题。
     */
    private fun mdToHtml(text: String): String {
        val lines = text.replace("\r\n", "\n").split("\n")
        val out = StringBuilder()
        val code = StringBuilder()
        val rows = ArrayList<List<String>>()
        var inCode = false

        fun emit(html: String) {
            if (out.isNotEmpty()) out.append("<br>")
            out.append(html)
        }
        fun flushCode() {
            if (code.isEmpty()) return
            val body = code.toString().trimEnd('\n').split("\n")
                .joinToString("<br>") { escHtml(it).replace(" ", "&nbsp;") }
            emit("<div style='font-family:monospace; background:${css(UiTheme.panelBgTint(0.12))};" +
                " padding:4px 6px;'>$body</div>")
            code.setLength(0)
        }
        fun flushTable() {
            if (rows.isEmpty()) return
            val sb = StringBuilder("<table border='1' cellspacing='0' cellpadding='3'>")
            rows.forEachIndexed { rowIdx, cells ->
                sb.append("<tr>")
                cells.forEach { cell ->
                    val tag = if (rowIdx == 0) "th" else "td"
                    sb.append("<$tag>").append(mdInline(cell)).append("</$tag>")
                }
                sb.append("</tr>")
            }
            sb.append("</table>")
            emit(sb.toString())
            rows.clear()
        }

        for (raw in lines) {
            val trimmed = raw.trim()
            when {
                // 代码块围栏：``` / ```kotlin
                trimmed.startsWith("```") -> {
                    flushTable()
                    if (inCode) { flushCode(); inCode = false } else inCode = true
                }
                inCode -> code.append(raw).append('\n')
                isTableRow(trimmed) -> {
                    if (!isTableSeparator(trimmed)) rows.add(splitTableRow(trimmed))
                }
                else -> {
                    flushTable()
                    when {
                        trimmed.isEmpty() -> {}
                        trimmed.matches(SECTION_RULE) -> emit("<hr>")
                        trimmed.startsWith("#") -> {
                            val level = trimmed.takeWhile { it == '#' }.length.coerceIn(1, 6)
                            val size = if (level <= 2) 13 else 12
                            emit("<b style='font-size:${size}px;'>${mdInline(trimmed.drop(level).trim())}</b>")
                        }
                        trimmed.startsWith(">") -> emit(
                            "<span style='color:${css(dimColor)};'>▎ ${mdInline(trimmed.removePrefix(">").trim())}</span>")
                        UNORDERED.containsMatchIn(trimmed) ->
                            emit("&nbsp;&nbsp;• ${mdInline(trimmed.replaceFirst(UNORDERED, ""))}")
                        ORDERED.containsMatchIn(trimmed) -> emit("&nbsp;&nbsp;${mdInline(trimmed)}")
                        else -> emit(mdInline(trimmed))
                    }
                }
            }
        }
        flushCode()
        flushTable()
        return if (out.isEmpty()) "" else out.toString()
    }

    /** Markdown 表格行：| a | b | */
    private fun isTableRow(t: String) = t.startsWith("|") && t.count { it == '|' } >= 2

    /** 表格分隔行：|---|:--:| */
    private fun isTableSeparator(t: String) = t.contains('-') && t.all { it in "|-: " }

    private fun splitTableRow(t: String) = t.trim('|').split('|').map { it.trim() }

    /** 行内 Markdown → HTML */
    private fun mdInline(text: String): String {
        var s = escHtml(text)
        s = s.replace(Regex("""\*\*(.+?)\*\*""")) { "<b>${it.groupValues[1]}</b>" }
        s = s.replace(Regex("""__(.+?)__"""))       { "<b>${it.groupValues[1]}</b>" }
        s = s.replace(Regex("""~~(.+?)~~"""))       { "<strike>${it.groupValues[1]}</strike>" }
        s = s.replace(Regex("""\*([^*\n]+?)\*"""))  { "<i>${it.groupValues[1]}</i>" }
        s = s.replace(Regex("""`([^`\n]+?)`""")) {
            "<code style='background:${css(sepColor)};padding:1px 3px;'>${it.groupValues[1]}</code>"
        }
        // [文字](链接)：本面板不处理外链，只保留文字并加下划线
        s = s.replace(Regex("""\[([^\]]+)]\(([^)]*)\)""")) { "<u>${it.groupValues[1]}</u>" }
        // 中文结构标题 【...】 加粗并换色
        val titleColor = UiTheme.hex(UIManager.getColor("Link.activeForeground") ?: Color(0x6A9FD8))
        s = s.replace(Regex("""【([^】]+)】""")) { "<b style='color:$titleColor;'>【${it.groupValues[1]}】</b>" }
        return s
    }

    private fun buildHtml(body: String): String {
        val fg = css(fgColor)
        val bg = css(bgColor)
        return """
            <html>
            <head><style>
              body { font-family: sans-serif; font-size: 11px; color: $fg; background: $bg; margin: 0; padding: 0; }
              p { margin: 4px 0; }
              b { font-weight: bold; }
              i { font-style: italic; }
              a { text-decoration: none; }
            </style></head>
            <body>$body</body>
            </html>
        """.trimIndent()
    }

    /** Color → CSS `#rrggbb` */
    private fun css(c: Color) = UiTheme.hex(c)

    /** HTML 实体转义（先转 & 再转其他） */
    private fun escHtml(s: String) = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun setInputEnabled(enabled: Boolean) {
        inputField.isEnabled = enabled
        sendBtn.isEnabled    = enabled
        sendBtn.text         = L10n.btnSend
    }

    /** 流式状态：输入框禁用，主按钮变为「停止」并始终可点 */
    private fun setStreamingUi(streaming: Boolean) {
        isStreaming          = streaming
        inputField.isEnabled = !streaming
        sendBtn.isEnabled    = true
        sendBtn.text         = if (streaming) L10n.aiStop else L10n.btnSend
    }

    private companion object {
        /** 无序列表：- / * / + 开头 */
        val UNORDERED = Regex("""^[-*+]\s+""")

        /** 有序列表：1. / 1) 开头 */
        val ORDERED = Regex("""^\d+[.)]\s+""")

        /** 分隔线：--- / *** / ___ */
        val SECTION_RULE = Regex("""^([-*_])\1{2,}$""")
    }
}
