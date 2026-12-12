package com.stocklite.plugin.ui

import com.intellij.ui.JBColor
import com.stocklite.plugin.service.ApiLogEntry
import com.stocklite.plugin.service.ApiLogger
import com.stocklite.plugin.ui.common.UiTheme
import org.json.JSONArray
import org.json.JSONObject
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.border.MatteBorder

class ApiLogPanel : JPanel(BorderLayout()) {

    private val PAGE_SIZE = 20

    private var allEntries: List<ApiLogEntry> = emptyList()
    private var currentPage = 0
    private val expandedIds = mutableSetOf<Long>()

    /** 当前已渲染的行 id，下标与 listPanel 子组件一一对应；增量更新靠它算差异 */
    private var renderedIds: List<Long> = emptyList()
    private var renderedHint: JComponent? = null

    /** 行组件按日志 id 复用：日志刷新/翻页都不再重建 JLabel 和展开后的详情 */
    private val rowCache = object : LinkedHashMap<Long, LogItemPanel>(64, 0.75f, true) {}

    // ── toolbar ──────────────────────────────────────────────────────────
    private val countLabel  = JLabel("共 0 条").apply { font = font.deriveFont(11f); foreground = UiTheme.DIM_FG }
    private val clearBtn    = JButton("清除").apply   { font = font.deriveFont(11f) }
    private val failOnlyBtn = JButton("仅失败").apply {
        font           = font.deriveFont(11f)
        isFocusPainted = false
    }
    private var showFailOnly = false

    // ── list ─────────────────────────────────────────────────────────────
    private val listPanel  = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val scrollPane = JScrollPane(listPanel).apply {
        border = null
        verticalScrollBarPolicy   = JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED
        horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER
    }

    // ── pager ─────────────────────────────────────────────────────────────
    private val prevBtn = JButton("‹ 上一页").apply { font = font.deriveFont(11f) }
    private val nextBtn = JButton("下一页 ›").apply { font = font.deriveFont(11f) }
    private val pageLbl = JLabel("").apply         { font = font.deriveFont(11f); foreground = UiTheme.DIM_FG }

    private val userEngaged get() = expandedIds.isNotEmpty() || currentPage > 0

    private val visibleEntries get() =
        if (showFailOnly) allEntries.filter { !it.success } else allEntries

    /**
     * 性能护栏：日志 tab 不可见时完全不渲染（只记脏标记，切回可见再补画）；
     * 可见时用一次性 Timer 合并突发日志，刷新频率封顶约 2 次/秒。
     * 行情轮询每次 HTTP 请求都会打日志，若不加护栏等于轮询频率 × 重建。
     */
    private var stale = false
    private val renderTimer = Timer(500) {
        if (isShowing) renderPage() else stale = true
    }.apply { isRepeats = false }

    private val visibilityWatcher = object : java.awt.event.ComponentAdapter() {
        override fun componentShown(e: java.awt.event.ComponentEvent?) {
            if (stale && !userEngaged) { stale = false; renderPage() }
        }
    }

    private fun scheduleRender() {
        if (!isShowing) { stale = true; return }
        if (!renderTimer.isRunning) renderTimer.start()
    }

    private val logListener: () -> Unit = {
        allEntries = ApiLogger.getAll()
        // 计数标签成本低，始终刷新；列表走节流 + 增量插入
        updateCountLabel()
        // 用户正在翻页/展开时不动列表，避免打断阅读
        if (!userEngaged) scheduleRender()
    }

    init {
        buildUI()
        addComponentListener(visibilityWatcher)
        ApiLogger.addListener(logListener)
        allEntries = ApiLogger.getAll()
        renderPage()
    }

    private fun buildUI() {
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(JLabel("API 日志").apply { font = font.deriveFont(Font.BOLD, 12f) })
            add(countLabel)
            add(failOnlyBtn)
            add(clearBtn)
        }
        updateFailOnlyStyle()
        failOnlyBtn.addActionListener {
            showFailOnly = !showFailOnly
            currentPage  = 0
            expandedIds.clear()
            updateFailOnlyStyle()
            renderPage(resetScroll = true)
        }
        // 清除是用户主动动作：立即补一次渲染（监听器走节流，不能保证即时）
        clearBtn.addActionListener {
            ApiLogger.clear()
            allEntries = ApiLogger.getAll()
            expandedIds.clear(); currentPage = 0; rowCache.clear()
            renderPage(resetScroll = true)
        }

        val pagerBar = JPanel(FlowLayout(FlowLayout.CENTER, 8, 4))
        pagerBar.add(prevBtn); pagerBar.add(pageLbl); pagerBar.add(nextBtn)
        prevBtn.addActionListener { if (currentPage > 0) { currentPage--; renderPage(resetScroll = true) } }
        nextBtn.addActionListener {
            val max = ((visibleEntries.size - 1) / PAGE_SIZE).coerceAtLeast(0)
            if (currentPage < max) { currentPage++; renderPage(resetScroll = true) }
        }

        add(toolbar,    BorderLayout.NORTH)
        add(scrollPane, BorderLayout.CENTER)
        add(pagerBar,   BorderLayout.SOUTH)
    }

    private fun updateFailOnlyStyle() {
        if (showFailOnly) {
            failOnlyBtn.foreground = UiTheme.ERROR_FG
            failOnlyBtn.font       = failOnlyBtn.font.deriveFont(Font.BOLD, 11f)
        } else {
            failOnlyBtn.foreground = null
            failOnlyBtn.font       = failOnlyBtn.font.deriveFont(Font.PLAIN, 11f)
        }
    }

    private fun countText(total: Int, fail: Int) = buildString {
        append("共 $total 条")
        if (fail > 0) append("  失败 $fail")
    }

    private fun renderPage(resetScroll: Boolean = false) {
        val entries = visibleEntries
        val total   = entries.size
        val maxPage = if (total == 0) 0 else (total - 1) / PAGE_SIZE
        currentPage = currentPage.coerceIn(0, maxPage)

        updateCountLabel()
        pageLbl.text      = if (total == 0) "无数据" else "第 ${currentPage + 1} / ${maxPage + 1} 页"
        prevBtn.isEnabled = currentPage > 0
        nextBtn.isEnabled = currentPage < maxPage

        val start = currentPage * PAGE_SIZE
        val end   = minOf(start + PAGE_SIZE, total)
        val page  = if (start >= total) emptyList() else entries.subList(start, end)

        val changed = if (page.isEmpty()) showEmptyHint() else syncRows(page)
        trimRowCache()
        if (changed) {
            listPanel.revalidate()
            listPanel.repaint()
        }
        if (resetScroll) scrollPane.verticalScrollBar.value = 0
    }

    private fun updateCountLabel() {
        val text = countText(allEntries.size, allEntries.count { !it.success })
        if (countLabel.text != text) countLabel.text = text
    }

    private fun showEmptyHint(): Boolean {
        if (renderedHint != null) return false
        listPanel.removeAll()
        renderedIds = emptyList()
        renderedHint = emptyHint().also { listPanel.add(it) }
        return true
    }

    /**
     * 只增删与当前页不一致的行，已渲染的行组件（含展开的详情）原样复用。
     * 日志是头插：典型增量是「顶部新增 N 条、尾部移出 N 条」，按尾部/头部重合对齐，
     * 避免整页摘除导致滚动条跳回顶部。
     */
    private fun syncRows(page: List<ApiLogEntry>): Boolean {
        if (renderedHint != null) {
            listPanel.remove(renderedHint)
            renderedHint = null
        }
        val desiredIds = page.map { it.id }
        if (desiredIds == renderedIds) return false

        var overlap = minOf(renderedIds.size, desiredIds.size)
        while (overlap > 0) {
            var same = true
            for (j in 0 until overlap) {
                if (desiredIds[desiredIds.size - overlap + j] != renderedIds[j]) { same = false; break }
            }
            if (same) break
            overlap--
        }

        if (overlap > 0) {
            for (i in renderedIds.size - 1 downTo overlap) listPanel.remove(i)
            // 倒序插到 0 号位：最终顺序仍是 page[0], page[1], …
            for (i in overlap - 1 downTo 0) listPanel.add(rowFor(page[i]), 0)
        } else {
            listPanel.removeAll()
            page.forEach { listPanel.add(rowFor(it)) }
        }
        renderedIds = desiredIds
        return true
    }

    private fun rowFor(entry: ApiLogEntry): LogItemPanel =
        rowCache.getOrPut(entry.id) { LogItemPanel(entry) }

    private fun trimRowCache() {
        if (rowCache.size <= ROW_CACHE_LIMIT) return
        val visible = renderedIds.toHashSet()
        val it = rowCache.entries.iterator()
        while (rowCache.size > ROW_CACHE_LIMIT && it.hasNext()) {
            if (it.next().key !in visible) it.remove()
        }
    }

    private fun emptyHint() = JLabel("暂无日志，等待接口请求…").apply {
        font = font.deriveFont(12f)
        foreground = UiTheme.DIM_FG
        horizontalAlignment = SwingConstants.CENTER
    }

    // ── 单条日志行 ────────────────────────────────────────────────────────

    inner class LogItemPanel(private val entry: ApiLogEntry) : JPanel(BorderLayout()) {

        /** JSON pretty-print 只在真正需要展示/复制时才做，且只做一次 */
        private val formattedBody by lazy { formatBody(entry.responseBody) }

        /** 详情区（多个 JScrollPane/JTextArea）延迟到首次展开才构建：折叠行只画头部 */
        private var detail: JComponent? = null

        private val arrowLbl = JLabel("▸").apply {
            font      = font.deriveFont(10f)
            foreground = LOG_SUB
        }

        private fun ensureDetail(): JComponent =
            detail ?: buildDetail().also { detail = it; add(it, BorderLayout.CENTER) }

        init {
            // 行间距并进边框（原先用 VerticalStrut 占位，行组件无法按下标一一对应）
            border     = BorderFactory.createCompoundBorder(
                MatteBorder(0, 0, 1, 0, LOG_SEP),
                EmptyBorder(0, 0, 2, 0)
            )
            background = LOG_BG
            isOpaque   = true

            val header = buildHeader()
            add(header, BorderLayout.NORTH)

            val expanded = entry.id in expandedIds
            arrowLbl.text = if (expanded) "▾" else "▸"
            if (expanded) ensureDetail()

            header.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            header.addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    val nowExpanded = entry.id !in expandedIds
                    if (nowExpanded) expandedIds.add(entry.id) else expandedIds.remove(entry.id)
                    arrowLbl.text = if (nowExpanded) "▾" else "▸"
                    if (nowExpanded) ensureDetail().isVisible = true else detail?.isVisible = false
                    revalidate(); repaint()
                    SwingUtilities.getAncestorOfClass(JScrollPane::class.java, this@LogItemPanel)
                        ?.let { it.revalidate(); it.repaint() }
                }
            })
        }

        private fun buildHeader(): JPanel {
            val p = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
                background = LOG_BG; isOpaque = true
            }
            p.add(JLabel(if (entry.success) "✓" else "✗").apply {
                font      = font.deriveFont(Font.BOLD, 12f)
                foreground = if (entry.success) LOG_OK else LOG_ERR
            })
            p.add(JLabel(entry.time).apply {
                font      = font.deriveFont(11f)
                foreground = LOG_SUB
            })
            p.add(JLabel(" ${entry.method} ").apply {
                font       = font.deriveFont(Font.BOLD, 10f)
                foreground = LOG_METHOD_FG
                background = LOG_METHOD_BG
                isOpaque   = true
                border     = EmptyBorder(1, 3, 1, 3)
            })
            p.add(JLabel(" ${entry.label} ").apply {
                font       = font.deriveFont(Font.BOLD, 11f)
                foreground = UiTheme.TEXT_FG
                background = LOG_LABEL_BG
                isOpaque   = true
                border     = EmptyBorder(1, 4, 1, 4)
            })
            p.add(JLabel("${entry.durationMs}ms").apply {
                font      = font.deriveFont(11f)
                foreground = when {
                    entry.durationMs < 500  -> LOG_OK
                    entry.durationMs < 2000 -> LOG_WARN
                    else                    -> LOG_ERR
                }
            })
            p.add(JLabel(if (entry.statusCode == -1) "ERR" else "HTTP ${entry.statusCode}").apply {
                font      = font.deriveFont(10f)
                foreground = if (entry.success) LOG_SUB else LOG_ERR_SOFT
            })
            p.add(arrowLbl)
            return p
        }

        private fun buildDetail(): JPanel {
            val bg = LOG_DETAIL_BG

            fun sectionLabel(text: String) = JLabel(text).apply {
                font       = font.deriveFont(Font.BOLD, 10f)
                foreground = LOG_SUB
                border     = EmptyBorder(6, 10, 2, 10)
            }

            fun textArea(content: String, rows: Int = 4) = JTextArea(content).apply {
                isEditable    = false
                lineWrap      = true
                wrapStyleWord = true
                font          = Font(Font.MONOSPACED, Font.PLAIN, 11)
                foreground    = UiTheme.TEXT_FG
                background    = bg
                border        = EmptyBorder(2, 10, 6, 10)
                this.rows     = rows
            }

            val detail = JPanel().apply {
                layout     = BoxLayout(this, BoxLayout.Y_AXIS)
                background = bg
                isOpaque   = true
                border     = EmptyBorder(0, 0, 4, 0)
            }

            // ── 完整 URL ──
            detail.add(sectionLabel("URL"))
            val urlArea = textArea(entry.url, rows = 2)
            detail.add(JScrollPane(urlArea).apply { border = null; maximumSize = Dimension(Int.MAX_VALUE, 60) })

            // ── Referer（若存在）──
            if (!entry.referer.isNullOrBlank()) {
                detail.add(sectionLabel("Referer"))
                detail.add(textArea(entry.referer, rows = 1).also {
                    it.rows = 1
                })
            }

            // ── 请求体（POST）──
            if (!entry.requestBody.isNullOrBlank()) {
                detail.add(sectionLabel("请求体"))
                val reqFmt = formatBody(entry.requestBody)
                val reqArea = textArea(reqFmt, rows = 5)
                detail.add(JScrollPane(reqArea).apply { border = null; maximumSize = Dimension(Int.MAX_VALUE, 120) })
            }

            // ── 响应体 ──
            detail.add(sectionLabel("响应体"))
            val respArea = textArea(formattedBody, rows = 8)
            detail.add(JScrollPane(respArea).apply { border = null; maximumSize = Dimension(Int.MAX_VALUE, 200) })

            // ── 操作按钮栏 ──
            val btnBar = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 4)).apply {
                background = bg; isOpaque = true
            }

            val curlBtn = JButton("复制为 cURL").apply { font = font.deriveFont(10f); isFocusPainted = false }
            val copyBtn = JButton("复制响应体").apply  { font = font.deriveFont(10f); isFocusPainted = false }

            curlBtn.addActionListener {
                copyToClipboard(buildCurl(entry))
                flashButton(curlBtn, "已复制 ✓", "复制为 cURL")
            }
            copyBtn.addActionListener {
                copyToClipboard(formattedBody)
                flashButton(copyBtn, "已复制 ✓", "复制响应体")
            }

            btnBar.add(curlBtn); btnBar.add(copyBtn)
            detail.add(btnBar)

            return detail
        }
    }

    fun dispose() {
        renderTimer.stop()
        removeComponentListener(visibilityWatcher)
        ApiLogger.removeListener(logListener)
    }

    companion object {

        // 日志面板配色：深色沿用原 Catppuccin 色值，浅色取对应可读色
        val LOG_BG        = JBColor(Color(0xFFFFFF), Color(0x181825))
        val LOG_DETAIL_BG = JBColor(Color(0xF7F8FA), Color(0x1E1E2E))
        val LOG_SEP       = JBColor(Color(0xE4E7EC), Color(0x313244))
        val LOG_SUB       = JBColor(Color(0x808690), Color(0x6C7086))
        val LOG_OK        = JBColor(Color(0x2E7D32), Color(0xA6E3A1))
        val LOG_WARN      = JBColor(Color(0xB26A00), Color(0xF9E2AF))
        val LOG_ERR       = JBColor(Color(0xC62828), Color(0xF38BA8))
        val LOG_ERR_SOFT  = JBColor(Color(0xC62828), Color(0xEBA0AC))
        val LOG_METHOD_FG = JBColor(Color(0x1565C0), Color(0x89B4FA))
        val LOG_METHOD_BG = JBColor(Color(0xEDF3FB), Color(0x1E1E2E))
        val LOG_LABEL_BG  = JBColor(Color(0xE9ECF1), Color(0x313244))

        /** 行组件缓存上限：足够覆盖翻页回看，又不会长期占住大量 JTextArea */
        private const val ROW_CACHE_LIMIT = 80

        private fun formatBody(raw: String?): String {
            if (raw.isNullOrBlank()) return "(无响应体)"
            val trimmed = raw.trim()
            if (trimmed.startsWith("{")) {
                return try { JSONObject(trimmed).toString(2) } catch (_: Exception) { raw }
            }
            if (trimmed.startsWith("[")) {
                return try { JSONArray(trimmed).toString(2) } catch (_: Exception) { raw }
            }
            return raw
        }

        private fun buildCurl(e: ApiLogEntry): String = buildString {
            append("curl -X ${e.method}")
            append(" \\\n  '${e.url}'")
            append(" \\\n  -H 'User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36'")
            if (!e.referer.isNullOrBlank()) append(" \\\n  -H 'Referer: ${e.referer}'")
            if (e.method == "POST" && !e.requestBody.isNullOrBlank()) {
                append(" \\\n  -H 'Content-Type: application/json'")
                val escaped = e.requestBody.replace("'", "'\\''")
                append(" \\\n  -d '${escaped}'")
            }
        }

        private fun copyToClipboard(text: String) {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }

        private fun flashButton(btn: JButton, flash: String, original: String) {
            btn.text = flash
            Timer(1500) { btn.text = original }.also { it.isRepeats = false; it.start() }
        }
    }
}
