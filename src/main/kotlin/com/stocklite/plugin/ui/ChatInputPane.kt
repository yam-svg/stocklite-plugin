package com.stocklite.plugin.ui

import com.intellij.ide.KeyboardAwareFocusOwner
import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import com.stocklite.plugin.service.ChatService
import com.stocklite.plugin.ui.common.ChatEmoji
import com.stocklite.plugin.ui.common.ChatImageCodec
import com.stocklite.plugin.ui.common.ChatMessageView
import com.stocklite.plugin.ui.common.ClipboardImage
import com.stocklite.plugin.ui.common.MentionSupport
import com.stocklite.plugin.util.L10n
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Image
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.event.InputEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.Icon
import javax.swing.ImageIcon
import javax.swing.JList
import javax.swing.JPopupMenu
import javax.swing.JScrollPane
import javax.swing.JTextPane
import javax.swing.Scrollable
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.event.CaretEvent
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener
import javax.swing.text.AbstractDocument
import javax.swing.text.AttributeSet
import javax.swing.text.BadLocationException
import javax.swing.text.DefaultStyledDocument
import javax.swing.text.Document
import javax.swing.text.DocumentFilter
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import javax.swing.text.StyledDocument

/** 输入框中尚未发送的图片（保留原图，发送时再压缩上传） */
class PendingImage(val image: BufferedImage, var uploaded: ChatService.ChatImage? = null)

data class ComposedInput(
    val content: String,
    val images: List<PendingImage>,
    val textLength: Int
)

/**
 * 富文本聊天输入框：文字、内置表情图标与图片缩略图可以混排在同一个输入框里。
 *
 * - 图片支持直接 Ctrl+V 粘贴（剪贴板图片或复制的图片文件），也可由外部调用 [insertImage]；
 * - 表情由表情面板调用 [insertEmoji] 插入，内部以「图标 + Unicode 字符」形式存储，
 *   发送时还原为 Unicode 字符；
 * - 输入 @ 时在光标附近弹出成员候选，↑↓ 选择、Enter/Tab 确认、Esc 关闭；
 * - 正文长度上限按实际文字/表情计数，图片占位不占字数。
 */
class ChatInputPane(
    private val onSendRequest: () -> Unit,
    private val onContentChanged: () -> Unit,
    private val mentionCandidates: () -> List<String>,
    private val onMentionQuery: () -> Unit,
    private val onNotice: (String) -> Unit
) : JTextPane(), Scrollable, KeyboardAwareFocusOwner {

    private companion object {
        val HINT_FG = JBColor(Color(0x8A919C), Color(0x8B929C))
        val TEXT_FG = JBColor(Color(0x1F2328), Color(0xE6EDF3))
        val CARD_BG = JBColor(Color(0xFFFFFF), Color(0x26282C))
        val SEL_BG = JBColor(Color(0xBFD4FF), Color(0x3D5A8A))
        val IMG_ATTR = Any()
        val EMOJI_ATTR = Any()
        const val MAX_IMAGES = 9
        const val ICON_CHAR = "\uFFFC"
    }

    var placeholder: String = ""
        set(value) {
            if (field == value) return
            field = value
            repaint()
        }

    var maxLen: Int = 300

    var myUsername: String = ""

    private var suppressMentionCheck = false
    private var mentionCheckScheduled = false

    private var mentionPopup: JPopupMenu? = null
    private var mentionList: JList<String>? = null
    private var mentionNames: List<String> = emptyList()
    private var mentionDocStart = -1

    init {
        font = (UIManager.getFont("Label.font") ?: Font("SansSerif", Font.PLAIN, 13))
            .deriveFont(Font.PLAIN, (UIManager.getFont("Label.font")?.size ?: 13) + 1f)
        foreground = TEXT_FG
        caretColor = TEXT_FG
        background = CARD_BG
        isOpaque = false
        selectionColor = SEL_BG
        selectedTextColor = TEXT_FG
        border = BorderFactory.createEmptyBorder(
            JBUI.scale(2), JBUI.scale(2), JBUI.scale(2), JBUI.scale(2))

        val doc = document as StyledDocument
        (doc as AbstractDocument).documentFilter = object : DocumentFilter() {
            override fun insertString(fb: FilterBypass, offset: Int, string: String?, attrs: AttributeSet?) {
                val s = string ?: return
                val weight = weightOf(attrs, s)
                if (weight == 0) {
                    super.insertString(fb, offset, s, attrs)
                    return
                }
                val room = maxLen - documentWeight(fb.document)
                if (room <= 0) return
                val out = if (weight <= room) s else truncateCodePoints(s, room)
                if (out.isEmpty()) return
                super.insertString(fb, offset, out, attrs)
            }

            override fun replace(fb: FilterBypass, offset: Int, length: Int, string: String?, attrs: AttributeSet?) {
                val s = string ?: ""
                val oldWeight = rangeWeight(fb.document, offset, length)
                val newWeight = weightOf(attrs, s)
                val room = maxLen - (documentWeight(fb.document) - oldWeight)
                if (newWeight == 0) {
                    super.replace(fb, offset, length, s, attrs)
                    return
                }
                if (room <= 0) {
                    if (length > 0) super.replace(fb, offset, length, "", attrs)
                    return
                }
                val out = if (newWeight <= room) s else truncateCodePoints(s, room)
                if (out.isEmpty()) {
                    if (length > 0) super.replace(fb, offset, length, "", attrs)
                    return
                }
                super.replace(fb, offset, length, out, attrs)
            }
        }

        doc.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = onDocChanged()
            override fun removeUpdate(e: DocumentEvent) = onDocChanged()
            override fun changedUpdate(e: DocumentEvent) = onDocChanged()
        })
        addCaretListener(object : javax.swing.event.CaretListener {
            override fun caretUpdate(e: CaretEvent) = scheduleMentionCheck()
        })
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (mentionPopup?.isVisible == true) {
                    when (e.keyCode) {
                        KeyEvent.VK_DOWN -> {
                            moveMentionSelection(1); e.consume(); return
                        }
                        KeyEvent.VK_UP -> {
                            moveMentionSelection(-1); e.consume(); return
                        }
                        KeyEvent.VK_ENTER, KeyEvent.VK_TAB -> {
                            acceptMentionSelection(); e.consume(); return
                        }
                        KeyEvent.VK_ESCAPE -> {
                            hideMentionPopup(); e.consume(); return
                        }
                    }
                }
                if (e.keyCode == KeyEvent.VK_ESCAPE) {
                    hideMentionPopup()
                    return
                }
                if (e.keyCode == KeyEvent.VK_ENTER && !e.isShiftDown) {
                    e.consume()
                    hideMentionPopup()
                    onSendRequest()
                }
            }
        })
    }

    // ── 对外接口 ──

    fun insertEmoji(emoji: String) {
        if (!isEditable) return
        if (documentWeight(document) >= maxLen) {
            onNotice(L10n.chatTooLong)
            return
        }
        val attrs = SimpleAttributeSet()
        StyleConstants.setIcon(attrs, ChatEmoji.icon(emoji, JBUI.scale(20)))
        attrs.addAttribute(EMOJI_ATTR, emoji)
        insertObject(ICON_CHAR, attrs)
    }

    fun insertImage(img: BufferedImage) {
        if (!isEditable) return
        if (imageCount() >= MAX_IMAGES) {
            onNotice(L10n.chatTooManyImages)
            return
        }
        val thumbMax = JBUI.scale(70)
        val thumb = ChatImageCodec.makeThumbnail(ChatImageCodec.toBufferedImage(img), thumbMax)
        val pending = PendingImage(ChatImageCodec.toBufferedImage(img))
        val attrs = SimpleAttributeSet()
        StyleConstants.setIcon(attrs, ImageIcon(thumb))
        attrs.addAttribute(IMG_ATTR, pending)
        insertObject(ICON_CHAR, attrs)
    }

    fun compose(): ComposedInput {
        val ex = extract(document.length, true)
        val raw = ex.content
        val content = raw.trim()
        val removed = raw.length - raw.trimStart().length + raw.length - raw.trimEnd().length
        val textLen = (ex.visibleLen - removed).coerceAtLeast(0)
        return ComposedInput(content, ex.images, textLen)
    }

    fun visibleLength(): Int = textWeight()

    fun hasContent(): Boolean {
        if (document.length == 0) return false
        val ex = extract(document.length, false)
        return ex.content.isNotBlank() || ex.images.isNotEmpty() || ex.hasImageMarker
    }

    fun imageCount(): Int {
        val doc = document as? StyledDocument ?: return 0
        var count = 0
        var pos = 0
        while (pos < doc.length) {
            val el = doc.getCharacterElement(pos)
            if (el.endOffset <= pos) break
            if (iconKind(el.attributes) == 0) count++
            pos = el.endOffset
        }
        return count
    }

    fun clearAll() {
        hideMentionPopup()
        val doc = document
        if (doc.length > 0) doc.remove(0, doc.length)
        caretPosition = 0
        requestFocusInWindow()
    }

    /**
     * 外部入口（点击消息里的昵称）：把 `@用户名` 直接插到光标处，并保持可以继续输入。
     *
     * 插入前会在需要的位置补一个空格，避免和前面的文字粘连；插入后不弹候选，
     * 因为名称已经确定，用户接着打字即可。
     */
    fun insertMention(name: String) {
        if (!isEditable || !isEnabled) return
        val clean = name.trim()
        if (clean.isEmpty()) return
        val at = caretPosition.coerceIn(0, document.length)
        val prevChar = try {
            if (at > 0) document.getText(at - 1, 1) else ""
        } catch (_: Exception) {
            ""
        }
        val lead = if (at > 0 && prevChar.isNotBlank()) " " else ""
        val text = "$lead@$clean "
        suppressMentionCheck = true
        try {
            document.insertString(at, text, null)
            caretPosition = (at + text.length).coerceAtMost(document.length)
        } catch (_: Exception) {
        } finally {
            suppressMentionCheck = false
        }
        requestFocusInWindow()
        onContentChanged()
    }

    /**
     * 成员候选异步到达后由面板回调：光标仍停在 @ 输入状态时立即重算候选并补弹。
     *
     * 敲下 @ 的当下成员列表可能还没拉回来（首次进聊天室、或服务端慢），
     * 只靠输入事件触发会表现为「打 @ 没反应」，所以拉到后要再补一次。
     */
    fun refreshMentionCandidates() {
        if (SwingUtilities.isEventDispatchThread()) updateMentionPopup()
        else SwingUtilities.invokeLater { updateMentionPopup() }
    }

    // ── 对象插入 ──

    private fun insertObject(ch: String, attrs: AttributeSet) {
        val doc = document
        val start = selectionStart
        val end = selectionEnd
        val at = if (end > start) {
            doc.remove(start, end - start)
            start
        } else caretPosition.coerceIn(0, doc.length)
        val before = doc.length
        doc.insertString(at, ch, attrs)
        val inserted = doc.length - before
        if (inserted > 0) caretPosition = at + inserted
        requestFocusInWindow()
    }

    // ── 粘贴图片 ──

    /**
     * 跳过 IDE 对粘贴快捷键的全局分发。
     *
     * IntelliJ 的 `$Paste` 动作会先把焦点里的 JTextComponent 包装成
     * TextComponentEditorImpl 再走纯文本粘贴，剪贴板里只有图片时会直接忽略，
     * 根本不会调用 [JTextPane.paste]。这里放行后由 Swing 自己的键绑定调用 [paste]。
     */
    override fun skipKeyEventDispatcher(e: KeyEvent): Boolean {
        if (e.id != KeyEvent.KEY_PRESSED || e.keyCode != KeyEvent.VK_V) return false
        val shortcutMask = menuShortcutMask()
        val mods = e.modifiersEx
        if ((mods and shortcutMask) != shortcutMask) return false
        val others = InputEvent.SHIFT_DOWN_MASK or InputEvent.ALT_DOWN_MASK or InputEvent.ALT_GRAPH_DOWN_MASK
        return (mods and others) == 0
    }

    private fun menuShortcutMask(): Int = try {
        Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx().takeIf { it != 0 }
            ?: InputEvent.CTRL_DOWN_MASK
    } catch (_: Throwable) {
        InputEvent.CTRL_DOWN_MASK
    }

    /** 覆盖默认粘贴：剪贴板里有图片（或图片文件）时插入图片缩略图，否则走普通文本粘贴 */
    override fun paste() {
        if (isEditable && pasteImageFromClipboard()) return
        super.paste()
    }

    private fun pasteImageFromClipboard(): Boolean {
        // 优先走统一图片读取（含 Windows 截图工具 CF_DIBV5 兜底），失败再试复制的图片文件
        val pasted = try { ClipboardImage.read() } catch (_: Throwable) { null }
        if (pasted != null) {
            insertImage(pasted)
            return true
        }
        try {
            val cb = Toolkit.getDefaultToolkit().systemClipboard
            if (cb.isDataFlavorAvailable(DataFlavor.javaFileListFlavor)) {
                @Suppress("UNCHECKED_CAST")
                val files = cb.getData(DataFlavor.javaFileListFlavor) as? List<File> ?: emptyList()
                val file = files.firstOrNull { isImageFile(it) }
                if (file != null) {
                    val img = ImageIO.read(file)
                    if (img != null) {
                        insertImage(img)
                        return true
                    }
                }
            }
        } catch (_: Exception) {
        }
        return false
    }

    private fun isImageFile(file: File): Boolean {
        if (!file.isFile) return false
        val ext = file.extension.lowercase()
        return ext in setOf("png", "jpg", "jpeg", "gif", "bmp", "webp")
    }

    // ── 文档解析 ──

    private data class Seg(
        val cStart: Int,
        val cEnd: Int,
        val dStart: Int,
        val dEnd: Int,
        val kind: Int // 0 文本 1 图片 2 表情
    )

    private class Extract(
        val content: String,
        val images: List<PendingImage>,
        val segs: List<Seg>,
        val visibleLen: Int,
        val hasImageMarker: Boolean
    )

    /** 元素类别：0=图片 1=表情 -1=普通文字。
     *  必须同时要求 IconAttribute：光标停在图标旁时 StyledEditorKit 会把图标元素的
     *  自定义属性（IMG_ATTR/EMOJI_ATTR）复制进 inputAttributes，之后输入的文字会带上
     *  这些属性（IconAttribute 会被排除），只看 IMG_ATTR 会把普通文字误判成图片。 */
    private fun iconKind(attrs: AttributeSet): Int {
        if (attrs.getAttribute(StyleConstants.IconAttribute) == null) return -1
        if (attrs.getAttribute(IMG_ATTR) != null) return 0
        if (attrs.getAttribute(EMOJI_ATTR) != null) return 1
        return -1
    }

    private fun extract(docLimit: Int, collectImages: Boolean): Extract {
        val doc = document as? StyledDocument
        val sb = StringBuilder()
        val imgs = ArrayList<PendingImage>()
        val segs = ArrayList<Seg>()
        var visibleLen = 0
        var hasMarker = false
        if (doc != null) {
            var pos = 0
            val limit = docLimit.coerceIn(0, doc.length)
            while (pos < limit) {
                val el = doc.getCharacterElement(pos)
                val start = maxOf(pos, el.startOffset)
                val end = minOf(limit, el.endOffset)
                if (end <= start) break
                val attrs = el.attributes
                val cStart = sb.length
                when (iconKind(attrs)) {
                    0 -> {
                        sb.append(ChatMessageView.IMAGE_MARK)
                        if (collectImages) (attrs.getAttribute(IMG_ATTR) as? PendingImage)?.let { imgs.add(it) }
                        hasMarker = true
                        segs.add(Seg(cStart, sb.length, start, end, 1))
                    }
                    1 -> {
                        val emoji = attrs.getAttribute(EMOJI_ATTR) as? String ?: ""
                        sb.append(emoji)
                        visibleLen += emoji.codePointCount(0, emoji.length)
                        segs.add(Seg(cStart, sb.length, start, end, 2))
                    }
                    else -> {
                        var text = doc.getText(start, end - start)
                        if (attrs.getAttribute(StyleConstants.IconAttribute) != null) {
                            text = text.replace(ICON_CHAR, "")
                        }
                        if (text.isNotEmpty()) {
                            sb.append(text)
                            visibleLen += text.codePointCount(0, text.length)
                            segs.add(Seg(cStart, sb.length, start, end, 0))
                        }
                    }
                }
                pos = end
            }
        }
        return Extract(sb.toString(), imgs, segs, visibleLen, hasMarker)
    }

    private fun contentIndexToDocOffset(segs: List<Seg>, target: Int): Int {
        for (seg in segs) {
            if (target in seg.cStart..seg.cEnd) {
                return when (seg.kind) {
                    0 -> seg.dStart + (target - seg.cStart).coerceIn(0, seg.dEnd - seg.dStart)
                    1 -> seg.dStart
                    else -> seg.dStart + if (target - seg.cStart <= 0) 0 else 1
                }.coerceIn(0, document.length)
            }
        }
        return -1
    }

    // ── 字数权重 ──

    private fun weightOf(attrs: AttributeSet?, s: String): Int {
        if (attrs != null) {
            when (iconKind(attrs)) {
                0 -> return 0
                1 -> return 1
            }
        }
        if (s == ICON_CHAR) return 1
        return s.codePointCount(0, s.length)
    }

    private fun documentWeight(doc: Document): Int {
        if (doc !is StyledDocument) return doc.length
        var pos = 0
        var weight = 0
        while (pos < doc.length) {
            val el = doc.getCharacterElement(pos)
            val end = el.endOffset
            if (end <= pos) break
            val attrs = el.attributes
            weight += when (iconKind(attrs)) {
                0 -> 0
                1 -> 1
                else -> {
                    val text = doc.getText(pos, end - pos)
                    text.replace(ICON_CHAR, "").codePointCount(0, text.replace(ICON_CHAR, "").length)
                }
            }
            pos = end
        }
        return weight
    }

    private fun rangeWeight(doc: Document, offset: Int, length: Int): Int {
        if (doc !is StyledDocument || length <= 0) return 0
        val endAll = minOf(offset + length, doc.length)
        var pos = offset.coerceAtLeast(0)
        var weight = 0
        while (pos < endAll) {
            val el = doc.getCharacterElement(pos)
            val end = minOf(el.endOffset, endAll)
            if (end <= pos) break
            val attrs = el.attributes
            weight += when (iconKind(attrs)) {
                0 -> 0
                1 -> 1
                else -> {
                    val text = doc.getText(pos, end - pos)
                    text.replace(ICON_CHAR, "").codePointCount(0, text.replace(ICON_CHAR, "").length)
                }
            }
            pos = end
        }
        return weight
    }

    private fun textWeight(): Int = documentWeight(document)

    private fun truncateCodePoints(s: String, maxCp: Int): String {
        if (maxCp <= 0) return ""
        val cpCount = s.codePointCount(0, s.length)
        if (cpCount <= maxCp) return s
        val end = s.offsetByCodePoints(0, maxCp)
        return s.substring(0, end)
    }

    // ── @ 提及弹窗 ──

    private fun onDocChanged() {
        onContentChanged()
        scheduleMentionCheck()
    }

    private fun scheduleMentionCheck() {
        if (mentionCheckScheduled || suppressMentionCheck) return
        mentionCheckScheduled = true
        SwingUtilities.invokeLater {
            mentionCheckScheduled = false
            if (!suppressMentionCheck) updateMentionPopup()
        }
    }

    private fun updateMentionPopup() {
        if (!isEditable || !isEnabled || !isFocusOwner) {
            hideMentionPopup()
            return
        }
        val caret = caretPosition.coerceIn(0, document.length)
        val ex = extract(caret, false)
        val before = ex.content
        val query = MentionSupport.queryAt(before)
        if (query == null || query.keyword.contains(ChatMessageView.IMAGE_MARK)) {
            hideMentionPopup()
            return
        }
        val docAt = contentIndexToDocOffset(ex.segs, query.atIndex)
        if (docAt < 0) {
            hideMentionPopup()
            return
        }
        // 候选可能还没拉到（首次 @ 时成员列表还在路上），这里只发起请求；
        // 拉到后由 ChatPanel 回调 refreshMentionCandidates() 补弹，见下方同名方法
        onMentionQuery()
        val names = MentionSupport.filter(mentionCandidates(), query.keyword, myUsername)
        if (names.isEmpty()) {
            hideMentionPopup()
            return
        }
        mentionDocStart = docAt
        showMentionPopup(names, caret)
    }

    private fun ensureMentionUi() {
        if (mentionPopup != null) return
        val list = JList<String>().apply {
            selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
            visibleRowCount = 8
            font = this@ChatInputPane.font
            foreground = TEXT_FG
            background = JBColor(Color(0xFFFFFF), Color(0x2B2D31))
            selectionBackground = JBColor(Color(0xDCE8FF), Color(0x2F4468))
            selectionForeground = TEXT_FG
            border = BorderFactory.createEmptyBorder(JBUI.scale(4), JBUI.scale(6), JBUI.scale(4), JBUI.scale(6))
            addMouseListener(object : MouseAdapter() {
                private fun pick(e: MouseEvent) {
                    if (mentionPopup?.isVisible != true) return
                    val idx = locationToIndex(e.point)
                    if (idx in mentionNames.indices) {
                        e.consume()
                        acceptMention(mentionNames[idx])
                    }
                }
                override fun mousePressed(e: MouseEvent) = pick(e)
                override fun mouseClicked(e: MouseEvent) = pick(e)
            })
        }
        val scroll = JScrollPane(list).apply {
            border = BorderFactory.createEmptyBorder()
            horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }
        val popup = JPopupMenu().apply {
            isFocusable = false
            border = BorderFactory.createLineBorder(JBColor(Color(0xD8DDE6), Color(0x3F4248)), 1)
            add(scroll)
            addPopupMenuListener(object : PopupMenuListener {
                override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) {}
                override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {}
                override fun popupMenuCanceled(e: PopupMenuEvent) {
                    mentionDocStart = -1
                }
            })
        }
        mentionPopup = popup
        mentionList = list
    }

    private fun showMentionPopup(names: List<String>, caret: Int) {
        ensureMentionUi()
        val popup = mentionPopup ?: return
        val list = mentionList ?: return
        if (names != mentionNames) {
            mentionNames = names
            list.setListData(names.toTypedArray())
            list.selectedIndex = 0
        } else if (list.selectedIndex < 0) {
            list.selectedIndex = 0
        }
        val rows = minOf(names.size, 8)
        list.visibleRowCount = rows
        list.setFixedCellHeight(JBUI.scale(24))
        val scroll = popup.getComponent(0) as? JScrollPane
        scroll?.preferredSize = Dimension(JBUI.scale(200), JBUI.scale(rows * 24 + 10))
        popup.pack()
        if (!popup.isVisible) {
            val bounds = try { modelToView2D(caret)?.bounds } catch (_: Exception) { null }
            if (bounds != null) {
                popup.show(this, bounds.x.toInt().coerceAtLeast(0), bounds.y.toInt() + bounds.height + JBUI.scale(2))
            }
        }
    }

    private fun hideMentionPopup() {
        mentionPopup?.let { if (it.isVisible) it.isVisible = false }
        mentionDocStart = -1
    }

    private fun moveMentionSelection(delta: Int) {
        val list = mentionList ?: return
        if (mentionNames.isEmpty()) return
        val cur = list.selectedIndex.coerceAtLeast(0)
        val next = (cur + delta + mentionNames.size) % mentionNames.size
        list.selectedIndex = next
        list.ensureIndexIsVisible(next)
    }

    private fun acceptMentionSelection() {
        val list = mentionList ?: return
        val idx = list.selectedIndex
        if (idx in mentionNames.indices) acceptMention(mentionNames[idx]) else hideMentionPopup()
    }

    private fun acceptMention(name: String) {
        val docAt = mentionDocStart
        hideMentionPopup()
        if (docAt < 0 || docAt > document.length) return
        val end = caretPosition.coerceIn(0, document.length)
        suppressMentionCheck = true
        try {
            if (end > docAt) document.remove(docAt, end - docAt)
            val text = "@$name "
            val before = document.length
            document.insertString(docAt, text, null)
            caretPosition = docAt + (document.length - before)
        } catch (_: Exception) {
        } finally {
            suppressMentionCheck = false
        }
        requestFocusInWindow()
        onContentChanged()
    }

    // ── 占位与滚动 ──

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        if (document.length == 0 && placeholder.isNotEmpty()) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = HINT_FG
                g2.font = font
                val fm = g2.fontMetrics
                g2.drawString(placeholder, insets.left + JBUI.scale(4), insets.top + fm.ascent + JBUI.scale(2))
            } finally {
                g2.dispose()
            }
        }
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        JBUI.scale(16)

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        (visibleRect.height - JBUI.scale(16)).coerceAtLeast(JBUI.scale(16))

    override fun getScrollableTracksViewportWidth(): Boolean =
        parent is javax.swing.JViewport && parent.width > 0

    // 内容不足一屏时撑满视口：点击输入框下方空白也能聚焦光标；
    // 内容超过视口高度后不再跟踪，保证正常滚动。
    // 注意：不能在这里调 getPreferredSize()——JEditorPane.getPreferredSize 会反过来
    // 调用本方法，形成无限递归（StackOverflowError 导致整个输入区无法布局）；
    // 必须绕过它直接向 TextUI 查询自然尺寸。
    override fun getScrollableTracksViewportHeight(): Boolean {
        val vp = parent as? javax.swing.JViewport ?: return false
        val natural = ui.getPreferredSize(this)
        return natural.height < vp.height
    }
}
