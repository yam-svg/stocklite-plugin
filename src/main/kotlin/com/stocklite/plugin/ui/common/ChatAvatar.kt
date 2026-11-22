package com.stocklite.plugin.ui.common

import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.swing.Icon

/**
 * 聊天室头像：由种子（服务端下发的 avatar_seed）确定性生成的 identicon。
 *
 * 不依赖图片资源、外链或网络：同一用户在任何机器/主题下都得到相同头像，
 * 满足“随机一次后固定不变”，也避免图片托管与大陆访问问题。
 */
object ChatAvatar {

    private val palette = arrayOf(
        Color(0x3B82F6), Color(0x8B5CF6), Color(0xEC4899), Color(0xF59E0B),
        Color(0x10B981), Color(0x06B6D4), Color(0xEF4444), Color(0x6366F1),
        Color(0x14B8A6), Color(0xF97316), Color(0x84CC16), Color(0xA855F7)
    )

    private val cache = ConcurrentHashMap<String, Icon>()

    fun icon(seed: String, size: Int = 26): Icon {
        val key = "${seed.ifBlank { "anon" }}@$size"
        return cache.getOrPut(key) { IdenticonIcon(digest(seed.ifBlank { "anon" }), size) }
    }

    private fun digest(seed: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))

    private class IdenticonIcon(private val bytes: ByteArray, private val size: Int) : Icon {

        private val bg: Color = palette[(bytes[0].toInt() and 0xFF) % palette.size]

        override fun getIconWidth(): Int = size
        override fun getIconHeight(): Int = size

        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = bg
                val arc = size * 0.34f
                g2.fill(RoundRectangle2D.Float(x.toFloat(), y.toFloat(),
                    size.toFloat(), size.toFloat(), arc, arc))

                val pad = size * 0.18f
                val cell = (size - pad * 2f) / 5f
                g2.color = Color(255, 255, 255, 232)
                // 5x5 左右对称图案：只取左侧 3 列，镜像到右侧
                for (col in 0..2) {
                    for (row in 0..4) {
                        val idx = col * 5 + row
                        val bit = (bytes[(1 + idx / 8) % bytes.size].toInt() shr (idx % 8)) and 1
                        if (bit == 1) {
                            fill(g2, x + pad + col * cell, y + pad + row * cell, cell)
                            fill(g2, x + pad + (4 - col) * cell, y + pad + row * cell, cell)
                        }
                    }
                }
            } finally {
                g2.dispose()
            }
        }

        private fun fill(g2: Graphics2D, x: Float, y: Float, cell: Float) {
            val d = cell * 0.86f
            val arc = d * 0.24f
            g2.fill(RoundRectangle2D.Float(x, y, d, d, arc, arc))
        }
    }
}
