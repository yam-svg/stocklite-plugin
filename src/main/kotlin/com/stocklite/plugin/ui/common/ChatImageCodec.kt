package com.stocklite.plugin.ui.common

import java.awt.Color
import java.awt.Graphics2D
import java.awt.Image
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** 待上传的聊天图片：已压缩为 PNG / JPEG 字节及实际尺寸 */
data class PreparedImage(
    val bytes: ByteArray,
    val mime: String,
    val width: Int,
    val height: Int
)

object ChatImageCodec {

    /** 服务端单张图片上限 512KB，这里留出余量控制在 480KB 以内 */
    const val MAX_UPLOAD_BYTES = 480 * 1024
    const val MAX_EDGE = 1600

    fun toBufferedImage(src: Image): BufferedImage {
        if (src is BufferedImage) return src
        val w = src.getWidth(null).coerceAtLeast(1)
        val h = src.getHeight(null).coerceAtLeast(1)
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        try {
            g.drawImage(src, 0, 0, null)
        } finally {
            g.dispose()
        }
        return out
    }

    /** 等比缩放，最长边不超过 [maxEdge]；原图已足够小则原样返回 */
    fun scaleDown(img: BufferedImage, maxEdge: Int): BufferedImage {
        val w = img.width.coerceAtLeast(1)
        val h = img.height.coerceAtLeast(1)
        val edge = maxOf(w, h)
        if (edge <= maxEdge) return img
        val scale = maxEdge.toDouble() / edge
        val nw = (w * scale).toInt().coerceAtLeast(1)
        val nh = (h * scale).toInt().coerceAtLeast(1)
        val type = if (img.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB
                   else BufferedImage.TYPE_INT_RGB
        val out = BufferedImage(nw, nh, type)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            if (type == BufferedImage.TYPE_INT_RGB) {
                g.color = Color.WHITE
                g.fillRect(0, 0, nw, nh)
            }
            g.drawImage(img, 0, 0, nw, nh, null)
        } finally {
            g.dispose()
        }
        return out
    }

    fun makeThumbnail(img: BufferedImage, maxEdge: Int): BufferedImage =
        scaleDown(img, maxEdge)

    /**
     * 把粘贴/选择的原图压到服务端可接受的体积：
     * - 含透明像素优先 PNG，体积超标则逐步缩小，仍超标则垫白底转 JPEG；
     * - 不透明图用 JPEG，先降质量再逐步缩小，直到 ≤ [maxBytes]。
     */
    fun prepare(img: BufferedImage, maxBytes: Int = MAX_UPLOAD_BYTES): PreparedImage {
        var cur = scaleDown(toBufferedImage(img), MAX_EDGE)
        val transparent = hasTransparency(cur)

        if (transparent) {
            var pngCur = cur
            while (true) {
                val png = encode(pngCur, "png", 1f)
                if (png.size <= maxBytes || maxOf(pngCur.width, pngCur.height) <= 320) {
                    if (png.size <= maxBytes) {
                        return PreparedImage(png, "image/png", pngCur.width, pngCur.height)
                    }
                    break
                }
                pngCur = scaleDown(pngCur, (maxOf(pngCur.width, pngCur.height) * 0.8).toInt().coerceAtLeast(320))
            }
            // PNG 实在压不下来：垫白底转 JPEG
            cur = flattenOnWhite(cur)
        }

        var quality = 0.86f
        while (true) {
            val out = encode(cur, "jpeg", quality)
            if (out.size <= maxBytes) {
                return PreparedImage(out, "image/jpeg", cur.width, cur.height)
            }
            if (quality > 0.55f) {
                quality -= 0.14f
            } else {
                val edge = maxOf(cur.width, cur.height)
                if (edge <= 320) {
                    return PreparedImage(out, "image/jpeg", cur.width, cur.height)
                }
                cur = scaleDown(cur, (edge * 0.82).toInt().coerceAtLeast(320))
                quality = 0.8f
            }
        }
    }

    private fun hasTransparency(img: BufferedImage): Boolean {
        if (!img.colorModel.hasAlpha()) return false
        val w = img.width
        val row = IntArray(w)
        for (y in 0 until img.height) {
            img.getRGB(0, y, w, 1, row, 0, w)
            for (x in 0 until w) {
                if ((row[x] ushr 24) and 0xFF != 0xFF) return true
            }
        }
        return false
    }

    private fun flattenOnWhite(img: BufferedImage): BufferedImage {
        val out = BufferedImage(img.width, img.height, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, out.width, out.height)
            g.drawImage(img, 0, 0, null)
        } finally {
            g.dispose()
        }
        return out
    }

    private fun encode(img: BufferedImage, format: String, quality: Float): ByteArray {
        val baos = ByteArrayOutputStream()
        if (format == "jpeg") {
            // JPEG 不接受带 alpha 的源图，必要时先垫白底
            val rgb = if (img.type == BufferedImage.TYPE_INT_RGB) img else flattenOnWhite(img)
            val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
            try {
                val param = writer.defaultWriteParam
                if (param.canWriteCompressed()) {
                    param.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    param.compressionQuality = quality.coerceIn(0.1f, 1f)
                }
                ImageIO.createImageOutputStream(baos).use { ios ->
                    writer.output = ios
                    writer.write(null, IIOImage(rgb, null, null), param)
                }
            } finally {
                writer.dispose()
            }
        } else {
            ImageIO.write(img, format, baos)
        }
        return baos.toByteArray()
    }
}
