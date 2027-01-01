package com.stocklite.plugin.ui.common

import com.intellij.util.concurrency.AppExecutorUtil
import com.stocklite.plugin.service.ChatService
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

/**
 * 聊天图片内存缓存与异步下载。
 *
 * - 下载完成在 EDT 回调各等待视图，由视图重新排版（占位框换成实际图片）。
 * - 只保留缩到 ≤800px 的预览图并做 LRU（最多 60 张），避免大图常驻内存。
 * - 失败记录用于绘制「加载失败」占位，用户点击可 [retry] 重新拉取。
 */
object ChatImageStore {

    private const val MAX_CACHE = 40
    private const val PREVIEW_EDGE = 640

    private val lock = Any()
    private val cache = object : LinkedHashMap<String, BufferedImage>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BufferedImage>?): Boolean =
            size > MAX_CACHE
    }
    private val failed = HashMap<String, Long>()
    private val inFlight = HashSet<String>()
    private val waiters = HashMap<String, MutableList<(BufferedImage?) -> Unit>>()

    fun peek(id: String): BufferedImage? = synchronized(lock) { cache[id] }

    fun isFailed(id: String): Boolean = synchronized(lock) { failed.containsKey(id) }

    fun put(id: String, image: BufferedImage) {
        val preview = ChatImageCodec.scaleDown(image, PREVIEW_EDGE)
        synchronized(lock) {
            cache[id] = preview
            failed.remove(id)
        }
    }

    /** 清除失败状态，下一次请求重新下载 */
    fun retry(id: String) {
        synchronized(lock) { failed.remove(id) }
    }

    /**
     * 请求图片：已有缓存同步回调；失败同步回调 null（避免在排版过程中无限重试）；
     * 其余情况合并并发请求，下载完成后在 EDT 统一回调。
     */
    fun request(id: String, callback: (BufferedImage?) -> Unit) {
        val cached: BufferedImage?
        var start = false
        var alreadyFailed = false
        synchronized(lock) {
            cached = cache[id]
            if (cached == null) {
                if (failed.containsKey(id)) {
                    alreadyFailed = true
                } else {
                    val list = waiters.getOrPut(id) { ArrayList() }
                    list.add(callback)
                    if (inFlight.add(id)) start = true
                }
            }
        }
        if (cached != null) {
            callback(cached)
            return
        }
        if (alreadyFailed) {
            callback(null)
            return
        }
        if (!start) return

        AppExecutorUtil.getAppExecutorService().execute {
            val bytes = runCatching { ChatService.fetchImageBytes(id) }.getOrNull()
            val decoded = bytes?.let { b ->
                runCatching { ImageIO.read(ByteArrayInputStream(b)) }.getOrNull()
            }
            val preview = decoded?.let { ChatImageCodec.scaleDown(it, PREVIEW_EDGE) }
            SwingUtilities.invokeLater {
                val listeners: List<(BufferedImage?) -> Unit>
                synchronized(lock) {
                    inFlight.remove(id)
                    if (preview != null) {
                        cache[id] = preview
                        failed.remove(id)
                    } else {
                        failed[id] = System.currentTimeMillis()
                    }
                    listeners = waiters.remove(id) ?: emptyList()
                }
                for (cb in listeners) runCatching { cb(preview) }
            }
        }
    }
}
