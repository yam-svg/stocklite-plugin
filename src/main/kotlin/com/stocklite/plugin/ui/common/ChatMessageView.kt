package com.stocklite.plugin.ui.common

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.stocklite.plugin.service.ChatService
import com.stocklite.plugin.service.ChatService.ChatImage
import com.stocklite.plugin.util.L10n
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseListener
import java.awt.event.MouseMotionListener
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities

/**
 * 聊天消息富文本视图：同一气泡内混排文字、内置表情与图片，支持鼠标拖选与复制。
 *
 * 正文 [content] 是唯一数据源：[图片] 占位标记按顺序对应 [images]，
 * 表情是 Unicode 字符，渲染时替换为内置图标；@用户名 高亮显示。
 * 自身实现换行排版（中文逐字可断、英文按词优先），以便气泡按内容自然收缩。
 */
class ChatMessageView(
    private val content: String,
    private val images: List<ChatImage>,
    private val myUsername: String,
    private val mine: Boolean,
    private var maxWidth: Int,
    baseFont: Font,
    private val onResize: () -> Unit = {},
    private val onCopied: () -> Unit = {},
    /** 自己消息可撤回的截止时间（毫秒时间戳）；<= 0 表示不显示撤回菜单 */
    private val recallDeadline: Long = 0L,
    private val onRecall: (() -> Unit)? = null
) : JComponent(), MouseListener, MouseMotionListener {

    private enum class Kind { TEXT, EMOJI, IMAGE }

    private class Placed(
        val kind: Kind,
        val start: Int,
        val end: Int,
        val x: Float,
        var y: Float,
        val w: Float,
        val h: Float,
        val style: Int = 0,
        val text: String = "",
        val font: Font? = null,
        val fm: FontMetrics? = null,
        val icon: Icon? = null,
        val meta: ChatImage? = null,
        val bitmap: BufferedImage? = null,
        val failed: Boolean = false
    )

    private class Line(
        val items: List<Placed>,
        val top: Float,
        val height: Float,
        val firstIndex: Int,
        val endIndex: Int
    )

    private val normalFont: Font = baseFont
    private val boldFont: Font = baseFont.deriveFont(Font.BOLD)
    private val normalFm: FontMetrics = getFontMetrics(normalFont)
    private val boldFm: FontMetrics = getFontMetrics(boldFont)
    private val emojiSize: Int = JBUI.scale(20)
    private val imageMaxHeight: Int = JBUI.scale(240)
    private val radius: Float = JBUI.scale(10).toFloat()
    private val smallFont: Font = baseFont.deriveFont(baseFont.size - 1f)

    /** 0 普通，1 @他人，2 @我 */
    private val styles: ByteArray = ByteArray(content.length)

    private val lines = ArrayList<Line>()
    private var imageItems = emptyList<Placed>()
    private val requestedIds = HashSet<String>()

    private var selAnchor = -1
    private var selFocus = -1
    private var dragging = false
    private var pressX = 0
    private var pressY = 0
    private var pressedOnImage = false
    private var lastPreferred = Dimension(1, 1)

    private val baseTextColor: Color = if (mine) Color.WHITE else TEXT_FG
    private val mentionColor: Color = if (mine) Color(0xFFE6A8) else LINK_FG
    private val mentionMeColor: Color = if (mine) Color(0xFFF3C4) else MENTION_ME_FG
    private val selectionColor: Color = if (mine) Color(255, 255, 255, 72) else SELECT_BG

    init {
        isOpaque = false
        isFocusable = true
        cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
        markMentions()
        addMouseListener(this)
        addMouseMotionListener(this)
        // 平台主快捷键：Windows/Linux 为 Ctrl，macOS 为 Command
        val shortcutMask = try {
            Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx().takeIf { it != 0 }
                ?: java.awt.event.InputEvent.CTRL_DOWN_MASK
        } catch (_: Throwable) {
            java.awt.event.InputEvent.CTRL_DOWN_MASK
        }
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                val shortcut = (e.modifiersEx and shortcutMask) == shortcutMask
                if (shortcut && e.keyCode == KeyEvent.VK_C) {
                    e.consume()
                    copySelectionOrAll()
                } else if (shortcut && e.keyCode == KeyEvent.VK_A) {
                    e.consume()
                    selAnchor = 0
                    selFocus = content.length
                    repaint()
                }
            }
        })
        layoutContent()
    }

    private fun markMentions() {
        for (m in MENTION_RE.findAll(content)) {
            val name = m.groupValues[1]
            val style: Byte = if (myUsername.isNotBlank() && name == myUsername) 2 else 1
            for (i in m.range.first until m.range.last + 1) {
                if (i in styles.indices) styles[i] = style
            }
        }
    }

    private fun styleAt(index: Int): Int =
        if (index in styles.indices) styles[index].toInt() else 0

    private fun fontFor(style: Int): Font = if (style == 0) normalFont else boldFont
    private fun fmFor(style: Int): FontMetrics = if (style == 0) normalFm else boldFm

    fun setMaxWidth(px: Int) {
        val w = px.coerceAtLeast(JBUI.scale(60))
        if (w == maxWidth) return
        maxWidth = w
        layoutContent()
        revalidate()
        repaint()
    }

    override fun getPreferredSize(): Dimension = lastPreferred

    override fun getMaximumSize(): Dimension = preferredSize

    override fun getMinimumSize(): Dimension = Dimension(1, lastPreferred.height)

    // ── 排版 ──

    private sealed class Token {
        class Text(val text: String, val start: Int) : Token()
        class Emoji(val emoji: String, val start: Int) : Token()
        class Image(val meta: ChatImage, val start: Int) : Token()
        class Newline(val start: Int) : Token()
    }

    private fun tokenize(): List<Token> {
        val out = ArrayList<Token>(content.length)
        var i = 0
        var imageIndex = 0
        while (i < content.length) {
            val c = content[i]
            if (c == '\n') {
                out.add(Token.Newline(i))
                i++
                continue
            }
            if (imageIndex < images.size && content.startsWith(IMAGE_MARK, i)) {
                out.add(Token.Image(images[imageIndex], i))
                imageIndex++
                i += IMAGE_MARK.length
                continue
            }
            val emoji = ChatEmoji.matchAt(content, i)
            if (emoji != null) {
                out.add(Token.Emoji(emoji, i))
                i += emoji.length
                continue
            }
            val style = styleAt(i)
            if (c == ' ' || c == '\t') {
                var j = i + 1
                while (j < content.length && (content[j] == ' ' || content[j] == '\t') &&
                    styleAt(j) == style && !content.startsWith(IMAGE_MARK, j) &&
                    ChatEmoji.matchAt(content, j) == null
                ) j++
                out.add(Token.Text(content.substring(i, j).replace('\t', ' '), i))
                i = j
                continue
            }
            if (isWordChar(c)) {
                var j = i + 1
                while (j < content.length && isWordChar(content[j]) && styleAt(j) == style &&
                    !content.startsWith(IMAGE_MARK, j)
                ) j++
                out.add(Token.Text(content.substring(i, j), i))
                i = j
                continue
            }
            out.add(Token.Text(content.substring(i, i + 1), i))
            i++
        }
        // 防御：正文标记数量少于图片数时，把剩余图片追加到末尾
        while (imageIndex < images.size) {
            out.add(Token.Image(images[imageIndex], content.length))
            imageIndex++
        }
        return out
    }

    private fun isWordChar(c: Char): Boolean =
        c.code < 128 && (c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' || c == '\'')

    private fun layoutContent() {
        val maxW = maxWidth.coerceAtLeast(JBUI.scale(40)).toFloat()
        val result = ArrayList<Line>()
        val imagePlaced = ArrayList<Placed>()

        val lineItems = ArrayList<Placed>()
        var cursorX = 0f
        var lineHeight = normalFm.height.toFloat()
        var lineTop = 0f
        var lineStartIndex = 0
        var lineEndIndex = 0

        fun finishLine() {
            if (lineItems.isEmpty() && result.isNotEmpty()) return
            val top = lineTop
            for (item in lineItems) {
                item.y = when (item.kind) {
                    Kind.IMAGE -> top + (lineHeight - item.h) / 2f
                    Kind.EMOJI -> top + (lineHeight - item.h) / 2f
                    Kind.TEXT -> top + (lineHeight - item.h)
                }.coerceAtLeast(top)
            }
            result.add(
                Line(
                    items = ArrayList(lineItems),
                    top = top,
                    height = lineHeight,
                    firstIndex = lineStartIndex,
                    endIndex = lineEndIndex
                )
            )
            lineItems.clear()
            lineTop += lineHeight
            cursorX = 0f
            lineHeight = normalFm.height.toFloat()
        }

        fun beginLineIfNeeded(startIdx: Int) {
            if (lineItems.isEmpty()) lineStartIndex = startIdx
        }

        fun appendText(text: String, start: Int) {
            val style = styleAt(start)
            val font = fontFor(style)
            val fm = fmFor(style)
            beginLineIfNeeded(start)
            val last = lineItems.lastOrNull()
            if (last != null && last.kind == Kind.TEXT && last.style == style && last.end == start) {
                val merged = last.text + text
                val nw = fm.stringWidth(merged).toFloat()
                lineItems[lineItems.size - 1] = Placed(
                    kind = Kind.TEXT, start = last.start, end = start + text.length,
                    x = last.x, y = 0f, w = nw, h = fm.height.toFloat(),
                    style = style, text = merged, font = font, fm = fm
                )
                cursorX = last.x + nw
            } else {
                val w = fm.stringWidth(text).toFloat()
                lineItems.add(
                    Placed(
                        kind = Kind.TEXT, start = start, end = start + text.length,
                        x = cursorX, y = 0f, w = w, h = fm.height.toFloat(),
                        style = style, text = text, font = font, fm = fm
                    )
                )
                cursorX += w
            }
            lineEndIndex = start + text.length
            lineHeight = maxOf(lineHeight, fm.height.toFloat())
        }

        fun addTextToken(text: String, start: Int) {
            val fm = fmFor(styleAt(start))
            val w = fm.stringWidth(text).toFloat()
            val whitespace = text.isBlank()
            if (cursorX > 0f && cursorX + w > maxW) {
                finishLine()
            }
            if (whitespace && cursorX == 0f) {
                lineStartIndex = start + text.length
                lineEndIndex = start + text.length
                return
            }
            if (w > maxW - JBUI.scale(4) && text.length > 1) {
                // 超长单词按字符折行
                var idx = 0
                var cur = start
                while (idx < text.length) {
                    val cp = text.codePointAt(idx)
                    val n = Character.charCount(cp)
                    val chunk = text.substring(idx, idx + n)
                    val cw = fmFor(styleAt(cur)).stringWidth(chunk).toFloat()
                    if (cursorX > 0f && cursorX + cw > maxW) finishLine()
                    appendText(chunk, cur)
                    idx += n
                    cur += n
                }
                return
            }
            appendText(text, start)
        }

        for (token in tokenize()) {
            when (token) {
                is Token.Newline -> {
                    if (lineItems.isEmpty()) {
                        // 连续换行或开头换行：保留空行，避免多行文本被压扁
                        result.add(
                            Line(
                                items = emptyList(),
                                top = lineTop,
                                height = normalFm.height.toFloat(),
                                firstIndex = token.start,
                                endIndex = token.start
                            )
                        )
                        lineTop += normalFm.height
                        lineStartIndex = token.start + 1
                        lineEndIndex = token.start + 1
                    } else {
                        finishLine()
                    }
                }
                is Token.Text -> addTextToken(token.text, token.start)
                is Token.Emoji -> {
                    val w = emojiSize.toFloat()
                    if (cursorX > 0f && cursorX + w > maxW) finishLine()
                    beginLineIfNeeded(token.start)
                    val item = Placed(
                        kind = Kind.EMOJI, start = token.start, end = token.start + token.emoji.length,
                        x = cursorX, y = 0f, w = w, h = w,
                        icon = ChatEmoji.icon(token.emoji, emojiSize)
                    )
                    lineItems.add(item)
                    cursorX += w
                    lineEndIndex = item.end
                    lineHeight = maxOf(lineHeight, w + JBUI.scale(2))
                }
                is Token.Image -> {
                    val meta = token.meta
                    val bitmap = ChatImageStore.peek(meta.id)
                    val failed = bitmap == null && ChatImageStore.isFailed(meta.id)
                    val srcW = (bitmap?.width ?: meta.width).let { if (it > 0) it else 220 }
                    val srcH = (bitmap?.height ?: meta.height).let { if (it > 0) it else 140 }
                    var dw = srcW.toDouble()
                    var dh = srcH.toDouble()
                    val scale = minOf(
                        1.0,
                        (maxW - JBUI.scale(2)) / dw,
                        imageMaxHeight.toDouble() / dh
                    )
                    dw *= scale
                    dh *= scale
                    val finalW = dw.toFloat().coerceAtLeast(JBUI.scale(64).toFloat())
                    val finalH = dh.toFloat().coerceAtLeast(JBUI.scale(40).toFloat())
                    if (cursorX > 0f && cursorX + finalW > maxW) finishLine()
                    beginLineIfNeeded(token.start)
                    val item = Placed(
                        kind = Kind.IMAGE, start = token.start, end = token.start + IMAGE_MARK.length,
                        x = cursorX, y = 0f, w = finalW, h = finalH,
                        meta = meta, bitmap = bitmap, failed = failed
                    )
                    lineItems.add(item)
                    imagePlaced.add(item)
                    cursorX += finalW
                    lineEndIndex = item.end
                    lineHeight = maxOf(lineHeight, finalH)
                }
            }
        }
        if (lineItems.isNotEmpty() || result.isEmpty()) {
            if (lineItems.isEmpty()) {
                lineStartIndex = content.length
                lineEndIndex = content.length
            }
            finishLine()
        }

        var maxLineW = 0f
        for (line in result) {
            for (item in line.items) {
                maxLineW = maxOf(maxLineW, item.x + item.w)
            }
        }
        lines.clear()
        lines.addAll(result)
        imageItems = imagePlaced
        lastPreferred = Dimension(
            kotlin.math.ceil(maxLineW.toDouble()).toInt().coerceAtLeast(1) + JBUI.scale(2),
            kotlin.math.ceil(lineTop.toDouble()).toInt().coerceAtLeast(normalFm.height)
        )
        requestMissingImages()
    }

    private fun requestMissingImages() {
        for (item in imageItems) {
            val id = item.meta?.id ?: continue
            if (item.bitmap != null || item.failed) continue
            if (!requestedIds.add(id)) continue
            ChatImageStore.request(id) {
                requestedIds.remove(id)
                SwingUtilities.invokeLater {
                    if (isValid || parent != null) relayoutAndNotify()
                }
            }
        }
    }

    private fun relayoutAndNotify() {
        layoutContent()
        revalidate()
        repaint()
        onResize()
    }

    // ── 绘制 ──

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            val selLo = selectionStart()
            val selHi = selectionEnd()
            val hasSel = selLo >= 0 && selHi > selLo
            for (line in lines) {
                for (item in line.items) {
                    if (hasSel && item.end > selLo && item.start < selHi) {
                        paintSelection(g2, item, selLo, selHi)
                    }
                    when (item.kind) {
                        Kind.TEXT -> paintText(g2, item)
                        Kind.EMOJI -> item.icon?.paintIcon(this, g2, item.x.toInt(), item.y.toInt())
                        Kind.IMAGE -> paintImage(g2, item)
                    }
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private fun paintText(g2: Graphics2D, item: Placed) {
        val fm = item.fm ?: return
        g2.font = item.font ?: normalFont
        g2.color = when (item.style) {
            1 -> mentionColor
            2 -> mentionMeColor
            else -> baseTextColor
        }
        val baseline = item.y + fm.ascent
        g2.drawString(item.text, item.x, baseline)
        if (item.style != 0) {
            val stroke = BasicStroke(if (item.style == 2) 1.6f else 1f)
            g2.stroke = stroke
            g2.drawLine(item.x.toInt(), (baseline + 2).toInt(), (item.x + item.w).toInt(), (baseline + 2).toInt())
        }
    }

    private fun paintSelection(g2: Graphics2D, item: Placed, selLo: Int, selHi: Int) {
        if (item.kind == Kind.TEXT) {
            val fm = item.fm ?: return
            val text = item.text
            val localStart = (selLo - item.start).coerceIn(0, text.length)
            val localEnd = (selHi - item.start).coerceIn(0, text.length)
            if (localEnd <= localStart) return
            val x1 = item.x + fm.stringWidth(text.substring(0, localStart))
            val x2 = item.x + fm.stringWidth(text.substring(0, localEnd))
            g2.color = selectionColor
            g2.fill(Rectangle(x1.toInt(), (item.y - 1).toInt(), (x2 - x1).toInt().coerceAtLeast(1), (item.h + 2).toInt()))
        } else {
            g2.color = selectionColor
            g2.fill(RoundRectangle2D.Float(item.x, item.y, item.w, item.h, radius, radius))
        }
    }

    private fun paintImage(g2: Graphics2D, item: Placed) {
        val x = item.x
        val y = item.y
        val w = item.w
        val h = item.h
        val shape = RoundRectangle2D.Float(x, y, w, h, radius, radius)
        val oldClip = g2.clip
        g2.clip(shape)
        val bmp = item.bitmap
        if (bmp != null) {
            g2.drawImage(bmp, x.toInt(), y.toInt(), w.toInt(), h.toInt(), null)
        } else {
            g2.color = if (mine) Color(255, 255, 255, 40) else PLACEHOLDER_BG
            g2.fill(shape)
            val msg = if (item.failed) L10n.chatImageFailed else L10n.chatImageLoading
            g2.font = smallFont
            g2.color = if (mine) Color(255, 255, 255, 220) else HINT_FG
            val fm = g2.fontMetrics
            val tw = fm.stringWidth(msg)
            val tx = (x + (w - tw) / 2f).toInt()
            val ty = (y + (h - fm.height) / 2f + fm.ascent).toInt()
            if (tw + 8 < w) {
                g2.drawString(msg, tx, ty)
            } else {
                // 占位框太窄时只画省略号
                g2.drawString("…", (x + (w - fm.stringWidth("…")) / 2f).toInt(), ty)
            }
        }
        g2.clip = oldClip
        g2.color = if (mine) Color(255, 255, 255, 50) else IMAGE_BORDER
        g2.stroke = BasicStroke(1f)
        g2.draw(RoundRectangle2D.Float(x + 0.5f, y + 0.5f, w - 1f, h - 1f, radius, radius))
    }

    // ── 选择与复制 ──

    private fun selectionStart(): Int {
        if (selAnchor < 0 || selFocus < 0) return -1
        return minOf(selAnchor, selFocus)
    }

    private fun selectionEnd(): Int {
        if (selAnchor < 0 || selFocus < 0) return -1
        return maxOf(selAnchor, selFocus)
    }

    private fun hasSelection(): Boolean = selAnchor >= 0 && selFocus >= 0 && selAnchor != selFocus

    private fun copySelectionOrAll() {
        val lo = selectionStart()
        val hi = selectionEnd()
        val text = if (lo >= 0 && hi > lo) content.substring(lo.coerceIn(0, content.length), hi.coerceIn(0, content.length))
                   else content
        copyToClipboard(text)
    }

    private fun copyAll() {
        copyToClipboard(content)
    }

    private fun copyToClipboard(text: String) {
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
            onCopied()
        }
    }

    private fun caretAt(p: Point): Int {
        if (lines.isEmpty()) return 0
        val line = lines.firstOrNull { p.y < it.top + it.height + 1f } ?: lines.last()
        if (p.y < line.top) return line.firstIndex
        var lastX = 0f
        for (item in line.items) {
            if (p.x <= item.x) return item.start
            if (p.x <= item.x + item.w) {
                if (item.kind == Kind.TEXT && item.fm != null) {
                    val fm = item.fm
                    val text = item.text
                    var idx = 0
                    while (idx < text.length) {
                        val cp = text.codePointAt(idx)
                        val next = idx + Character.charCount(cp)
                        val w1 = fm.stringWidth(text.substring(0, idx))
                        val w2 = fm.stringWidth(text.substring(0, next))
                        if (p.x - item.x < w2) {
                            val mid = item.x + (w1 + w2) / 2f
                            return item.start + if (p.x < mid) idx else next
                        }
                        idx = next
                    }
                    return item.end
                }
                return if (p.x < item.x + item.w / 2f) item.start else item.end
            }
            lastX = item.x + item.w
        }
        return if (p.x >= lastX && line.items.isEmpty()) line.firstIndex else line.endIndex
    }

    private fun imageAt(p: Point): Placed? {
        for (item in imageItems) {
            if (p.x >= item.x && p.x <= item.x + item.w &&
                p.y >= item.y && p.y <= item.y + item.h
            ) return item
        }
        return null
    }

    /** 可交互的图片：已加载（点击放大）或加载失败（点击重试） */
    private fun clickableImage(p: Point): Placed? =
        imageAt(p)?.takeIf { it.bitmap != null || it.failed }

    override fun mousePressed(e: MouseEvent) {
        requestFocusInWindow()
        if (e.isPopupTrigger) {
            showPopup(e)
            return
        }
        pressX = e.x
        pressY = e.y
        val hitImage = clickableImage(e.point) != null
        pressedOnImage = hitImage
        if (!hitImage) {
            val off = caretAt(e.point)
            selAnchor = off
            selFocus = off
            dragging = true
            repaint()
        }
    }

    override fun mouseReleased(e: MouseEvent) {
        if (e.isPopupTrigger) {
            showPopup(e)
            return
        }
        if (dragging) {
            dragging = false
            val moved = kotlin.math.abs(e.x - pressX) > 2 || kotlin.math.abs(e.y - pressY) > 2
            if (!moved) {
                selAnchor = -1
                selFocus = -1
            }
            repaint()
        }
        if (pressedOnImage) {
            pressedOnImage = false
            val moved = kotlin.math.abs(e.x - pressX) > 2 || kotlin.math.abs(e.y - pressY) > 2
            val item = clickableImage(e.point) ?: return
            val meta = item.meta ?: return
            val bmp = item.bitmap
            if (bmp == null || item.failed) {
                // 加载失败：点击重试
                ChatImageStore.retry(meta.id)
                requestedIds.remove(meta.id)
                relayoutAndNotify()
            } else if (!moved) {
                // 已加载：点击放大查看
                ChatImageViewer.show(this, bmp)
            }
        }
    }

    override fun mouseDragged(e: MouseEvent) {
        if (!dragging) return
        val off = caretAt(e.point)
        if (off != selFocus) {
            selFocus = off
            repaint()
        }
    }

    override fun mouseClicked(e: MouseEvent) {
        if (e.isPopupTrigger) showPopup(e)
    }

    override fun mouseEntered(e: MouseEvent) {}
    override fun mouseExited(e: MouseEvent) {}

    override fun mouseMoved(e: MouseEvent) {
        cursor = if (clickableImage(e.point) != null)
            Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        else
            Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
    }

    private fun showPopup(e: MouseEvent) {
        val menu = JPopupMenu()
        val recall = onRecall
        // 撤回仅在发送后 2 分钟内对自己消息展示；过期后菜单里不再出现
        if (recall != null && recallDeadline > System.currentTimeMillis()) {
            val recallItem = JMenuItem(L10n.chatRecall)
            recallItem.addActionListener { recall() }
            menu.add(recallItem)
            menu.addSeparator()
        }
        val copySel = JMenuItem(L10n.chatCopy)
        copySel.isEnabled = hasSelection()
        copySel.addActionListener { copySelectionOrAll() }
        val copyWhole = JMenuItem(L10n.chatCopyAll)
        copyWhole.addActionListener { copyAll() }
        menu.add(copySel)
        menu.add(copyWhole)
        menu.show(this, e.x, e.y)
    }

    companion object {
        const val IMAGE_MARK = "[图片]"

        private val MENTION_RE = Regex("@([\\p{L}\\p{N}_]{1,24})")
        private val TEXT_FG = JBColor(Color(0x1F2328), Color(0xE6EDF3))
        private val LINK_FG = JBColor(Color(0x2563EB), Color(0x6EA8FF))
        private val MENTION_ME_FG = JBColor(Color(0xD14343), Color(0xFF8A7A))
        private val HINT_FG = JBColor(Color(0x8A919C), Color(0x8B929C))
        private val PLACEHOLDER_BG = JBColor(Color(0xEEF0F4), Color(0x383B41))
        private val IMAGE_BORDER = JBColor(Color(0xE0E3E9), Color(0x4A4D54))
        private val SELECT_BG = JBColor(Color(0xBFD4FF), Color(0x3D5A8A))
    }
}
