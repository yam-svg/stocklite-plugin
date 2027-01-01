package com.stocklite.plugin.ui.common

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO

/**
 * 从系统剪贴板读取图片。
 *
 * Windows 截图工具（截图工具 / Win+Shift+S）只写入 CF_DIBV5 格式，JDK 的
 * `image/x-java-image` 虽然报告可用，真正读取时却抛
 * `IOException: system clipboard data unavailable`，导致截图粘贴不到输入框。
 * 这里在标准 AWT 读取失败后，直接用 Win32 剪贴板 API 读原始 DIB 并手动解码。
 * JNA 由 IntelliJ 平台自带（com.sun.jna），无需额外打包。
 */
object ClipboardImage {

    private const val CF_DIB = 8
    private const val CF_DIBV5 = 17
    private const val MAX_DIB_BYTES = 48 * 1024 * 1024

    /** 读取剪贴板中的图片；没有图片或读取失败返回 null */
    fun read(): BufferedImage? {
        val cb = try {
            Toolkit.getDefaultToolkit().systemClipboard
        } catch (_: Exception) {
            null
        } ?: return null

        // 1) 标准 AWT 图片 flavor（多数应用复制的图片走这条）
        try {
            if (cb.isDataFlavorAvailable(DataFlavor.imageFlavor)) {
                val img = cb.getData(DataFlavor.imageFlavor) as? Image
                if (img != null) {
                    val buffered = ChatImageCodec.toBufferedImage(img)
                    if (buffered.width > 0 && buffered.height > 0) return buffered
                }
            }
        } catch (_: Exception) {
            // 截图工具写入的 CF_DIBV5 会走到这里，继续尝试兜底路径
        }

        // 2) 剪贴板直接提供图片字节（image/png 等自定义格式）
        try {
            for (flavor in cb.availableDataFlavors) {
                val mime = flavor.mimeType.orEmpty().lowercase()
                if (!mime.startsWith("image/") || flavor == DataFlavor.imageFlavor) continue
                val data = try { cb.getData(flavor) } catch (_: Exception) { null } ?: continue
                val img = decodeFlavorData(data) ?: continue
                if (img.width > 0 && img.height > 0) return img
            }
        } catch (_: Exception) {
        }

        // 3) Windows 原生 DIB / DIBV5 兜底（截图工具）
        if (isWindows()) {
            try {
                readWindowsDib()?.let { return it }
            } catch (_: Throwable) {
                // JNA 不可用或剪贴板被占用时静默失败
            }
        }
        return null
    }

    private fun decodeFlavorData(data: Any): BufferedImage? = when (data) {
        is InputStream -> try {
            data.use { ImageIO.read(it) }
        } catch (_: Exception) {
            null
        }
        is ByteArray -> try {
            ImageIO.read(ByteArrayInputStream(data))
        } catch (_: Exception) {
            null
        }
        is ByteBuffer -> try {
            val buf = data.duplicate()
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            ImageIO.read(ByteArrayInputStream(bytes))
        } catch (_: Exception) {
            null
        }
        is Image -> ChatImageCodec.toBufferedImage(data)
        else -> null
    }

    // ── Windows 原生剪贴板 ──

    private fun isWindows(): Boolean =
        System.getProperty("os.name").orEmpty().lowercase().startsWith("windows")

    private interface User32 : Library {
        fun OpenClipboard(hWndNewOwner: Pointer?): Boolean
        fun CloseClipboard(): Boolean
        fun IsClipboardFormatAvailable(format: Int): Boolean
        fun GetClipboardData(format: Int): Pointer?
    }

    private interface Kernel32 : Library {
        fun GlobalLock(hMem: Pointer): Pointer?
        fun GlobalUnlock(hMem: Pointer): Boolean
        /** 返回 SIZE_T；用 Pointer 承接以匹配指针宽度（IDE 仅 64 位，32 位也兼容） */
        fun GlobalSize(hMem: Pointer): Pointer?
    }

    private val user32: User32? by lazy { loadNative("user32", User32::class.java) }
    private val kernel32: Kernel32? by lazy { loadNative("kernel32", Kernel32::class.java) }

    private fun <T : Library> loadNative(name: String, type: Class<T>): T? = try {
        Native.load(name, type)
    } catch (_: Throwable) {
        null
    }

    private fun readWindowsDib(): BufferedImage? {
        val u = user32 ?: return null
        val k = kernel32 ?: return null
        val format = when {
            u.IsClipboardFormatAvailable(CF_DIBV5) -> CF_DIBV5
            u.IsClipboardFormatAvailable(CF_DIB) -> CF_DIB
            else -> return null
        }
        if (!u.OpenClipboard(null)) return null
        try {
            val handle = u.GetClipboardData(format) ?: return null
            val size = Pointer.nativeValue(k.GlobalSize(handle) ?: return null)
            if (size < 40 || size > MAX_DIB_BYTES) return null
            val locked = k.GlobalLock(handle) ?: return null
            val bytes = try {
                locked.getByteArray(0, size.toInt())
            } finally {
                k.GlobalUnlock(handle)
            }
            return decodeDib(bytes)
        } finally {
            u.CloseClipboard()
        }
    }

    // ── DIB 解码 ──

    private fun decodeDib(data: ByteArray): BufferedImage? {
        if (data.size < 40) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val headerSize = buf.getInt(0)
        if (headerSize < 40 || headerSize > data.size) return null
        val width = buf.getInt(4)
        val heightRaw = buf.getInt(8)
        val planes = buf.getShort(12).toInt() and 0xFFFF
        val bitCount = buf.getShort(14).toInt() and 0xFFFF
        val compression = buf.getInt(16)
        if (planes != 1) return null

        val topDown = heightRaw < 0
        val height = kotlin.math.abs(heightRaw)
        if (width <= 0 || height <= 0 || width > 16384 || height > 16384) return null
        if (bitCount != 16 && bitCount != 24 && bitCount != 32) return null

        val biRgb = 0
        val biBitfields = 3
        val biAlphabitfields = 6
        if (compression != biRgb && compression != biBitfields && compression != biAlphabitfields) return null

        var pixelOffset = headerSize
        var rMask = 0
        var gMask = 0
        var bMask = 0
        var aMask = 0
        when (compression) {
            biRgb -> when (bitCount) {
                32 -> {
                    rMask = 0x00FF0000; gMask = 0x0000FF00; bMask = 0x000000FF
                }
                16 -> {
                    rMask = 0x7C00; gMask = 0x03E0; bMask = 0x001F
                }
            }
            biBitfields, biAlphabitfields -> {
                // V4/V5 头里的掩码在偏移 40 处，与 40 字节头后紧跟掩码的位置一致
                val maskOffset = if (headerSize >= 52) 40 else headerSize
                if (maskOffset + 12 > data.size) return null
                rMask = buf.getInt(maskOffset)
                gMask = buf.getInt(maskOffset + 4)
                bMask = buf.getInt(maskOffset + 8)
                if (maskOffset == headerSize) {
                    pixelOffset += if (compression == biAlphabitfields) 16 else 12
                }
                if (headerSize >= 56) aMask = buf.getInt(52)
                if (rMask == 0 && gMask == 0 && bMask == 0) {
                    when (bitCount) {
                        32 -> {
                            rMask = 0x00FF0000; gMask = 0x0000FF00; bMask = 0x000000FF
                        }
                        16 -> {
                            rMask = 0x7C00; gMask = 0x03E0; bMask = 0x001F
                        }
                    }
                }
            }
        }

        val stride = ((width * bitCount + 31) / 32) * 4
        val pixelBytes = stride.toLong() * height
        if (pixelOffset.toLong() + pixelBytes > data.size) return null

        val rShift = shiftOf(rMask)
        val gShift = shiftOf(gMask)
        val bShift = shiftOf(bMask)
        val aShift = shiftOf(aMask)

        val pixels = IntArray(width * height)
        var anyAlphaNonZero = false
        for (y in 0 until height) {
            val srcY = if (topDown) y else height - 1 - y
            var off = pixelOffset + srcY * stride
            val dst = y * width
            for (x in 0 until width) {
                if (bitCount == 24) {
                    val b = data[off].toInt() and 0xFF
                    val g = data[off + 1].toInt() and 0xFF
                    val r = data[off + 2].toInt() and 0xFF
                    off += 3
                    pixels[dst + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                } else {
                    val v = if (bitCount == 32) {
                        (data[off].toInt() and 0xFF) or
                            ((data[off + 1].toInt() and 0xFF) shl 8) or
                            ((data[off + 2].toInt() and 0xFF) shl 16) or
                            ((data[off + 3].toInt() and 0xFF) shl 24)
                    } else {
                        (data[off].toInt() and 0xFF) or
                            ((data[off + 1].toInt() and 0xFF) shl 8)
                    }
                    off += bitCount / 8
                    val r = channel(v, rMask, rShift)
                    val g = channel(v, gMask, gShift)
                    val b = channel(v, bMask, bShift)
                    val a = if (aMask != 0) channel(v, aMask, aShift) else 255
                    if (aMask != 0 && a != 0) anyAlphaNonZero = true
                    pixels[dst + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        // 部分工具写入的 DIBV5 带 alpha 掩码但全为 0，按不透明处理以免整张图透明
        if (aMask != 0 && !anyAlphaNonZero) {
            for (i in pixels.indices) pixels[i] = pixels[i] or (0xFF shl 24)
        }

        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        img.setRGB(0, 0, width, height, pixels, 0, width)
        return img
    }

    private fun shiftOf(mask: Int): Int =
        if (mask == 0) 0 else Integer.numberOfTrailingZeros(mask)

    private fun channel(v: Int, mask: Int, shift: Int): Int {
        if (mask == 0) return 0
        val max = mask ushr shift
        if (max == 0) return 0
        val c = (v and mask) ushr shift
        return if (max == 255) c else (c * 255 + max / 2) / max
    }
}
