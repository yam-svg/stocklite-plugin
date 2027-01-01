package com.stocklite.plugin.ui.common

import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import javax.swing.Icon

/**
 * 聊天室内置表情。
 *
 * 表情以 Unicode 字符形式存进消息正文（旧版客户端也能直接用系统字体显示），
 * 新版客户端识别后绘制内置的彩色小图标，保证跨系统与主题下显示一致。
 * 图标资源来自 Twemoji（CC-BY 4.0，https://github.com/jdecked/twemoji），
 * 已裁剪为 72x72 PNG 放在 resources/stocklite/emoji/ 下。
 */
object ChatEmoji {

    const val ALL: String =
        "😀😂😊😍😘😎😭😅😡😱🤔😴😉😋🙄😳🤗😇😢😤😏😜🥳🤩😬😐🙃😌🤣😝🥺🤪🤯😈🙈🥶🥵🤡😷🤢" +
        "👍👎👏🙏🤝💪👌✌🤞👋🤙🫡💯✨🔥🎉💰📈📉🚀💡✅❌🎂🌹🍺☕🐶🐱🌙☀☔🎁🍉🍎💩🐷🐸💤👀🧠💵🍗🥂💖💔💙🚨"

    val list: List<String> = ALL.codePoints().toArray().map { String(Character.toChars(it)) }

    private val byFirstChar: Map<Char, List<String>> = list
        .groupBy { it[0] }
        .mapValues { (_, v) -> v.sortedByDescending { it.length } }

    private val iconCache = ConcurrentHashMap<String, Icon>()
    private val imageCache = ConcurrentHashMap<String, BufferedImage>()

    fun isEmoji(s: String): Boolean = imageCache.containsKey(s) || list.contains(s)

    /** 在 [index] 处匹配一个内置表情（支持代理对），未命中返回 null */
    fun matchAt(text: String, index: Int): String? {
        if (index < 0 || index >= text.length) return null
        val keys = byFirstChar[text[index]] ?: return null
        for (key in keys) {
            if (text.startsWith(key, index)) return key
        }
        return null
    }

    fun icon(emoji: String, size: Int): Icon {
        val key = "$emoji@$size"
        return iconCache.getOrPut(key) {
            val img = loadImage(emoji)
            if (img != null) ScaledImageIcon(img, size) else TextEmojiIcon(emoji, size)
        }
    }

    private fun loadImage(emoji: String): BufferedImage? {
        imageCache[emoji]?.let { return it }
        val name = emoji.codePoints().toArray()
            .joinToString("-") { Integer.toHexString(it) }
        val stream = ChatEmoji::class.java.getResourceAsStream("/stocklite/emoji/$name.png")
            ?: return null
        return try {
            stream.use { ImageIO.read(it) }?.also { imageCache[emoji] = it }
        } catch (_: Exception) {
            null
        }
    }

    private class ScaledImageIcon(private val image: BufferedImage, private val size: Int) : Icon {
        override fun getIconWidth(): Int = size
        override fun getIconHeight(): Int = size
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.drawImage(image, x, y, size, size, null)
            } finally {
                g2.dispose()
            }
        }
    }

    /** 资源缺失时的兜底：直接用系统字体画字符（部分系统上为单色） */
    private class TextEmojiIcon(private val emoji: String, private val size: Int) : Icon {
        override fun getIconWidth(): Int = size
        override fun getIconHeight(): Int = size
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = Color(0x444444)
                g2.font = Font("Segoe UI Emoji", Font.PLAIN, (size * 0.82f).toInt())
                val fm = g2.fontMetrics
                g2.drawString(emoji, x + (size - fm.stringWidth(emoji)) / 2, y + (size + fm.ascent - fm.descent) / 2)
            } finally {
                g2.dispose()
            }
        }
    }
}
