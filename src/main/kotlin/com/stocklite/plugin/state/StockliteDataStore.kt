package com.stocklite.plugin.state

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import org.jdom.Element
import java.beans.Introspector
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * StockLite 状态的跨进程共享存储。
 *
 * 平台自带的 [com.intellij.openapi.components.PersistentStateComponent] 只保证「进程内」一致：
 * 多个 IDE 进程（多套安装/产品、不同启动实例）各持一份内存快照，退出时整份覆盖 xml，
 * 表现为窗口间数据不互通、后退出者覆盖先退出者的新增数据。
 *
 * 本服务把完整状态额外落到用户目录的一份共享文件里，规则：
 * - 每次本地事务都在文件锁内「先合并磁盘最新内容 → 再修改 → 立即原子写回」，跨进程线性化；
 * - 后台轮询文件变化，其他进程写入后本进程重载并广播 UI 刷新；
 * - 非数据类改动（列宽、设置、缓存快照）由轮询检测脏标记后落盘；
 * - 首次运行或旧版本升级时，从平台持久化的 stocklite.xml 自动迁移一份。
 *
 * 文件位置：`~/.stocklite/stocklite-state.xml`，可用 `-Dstocklite.data.dir=<dir>` 覆盖（runIde 隔离测试用）。
 */
class StockliteDataStore : Disposable {

    companion object {
        private val LOG = Logger.getInstance(StockliteDataStore::class.java)

        private const val POLL_INTERVAL_MS = 1_500L
        /** 无脏标记时每 N 个轮询周期做一次全量比对，兜住未显式标记的写入（如后台缓存快照） */
        private const val FULL_CHECK_EVERY_TICKS = 8
        private const val FILE_NAME = "stocklite-state.xml"
        private const val LOCK_NAME = "stocklite-state.lock"

        /**
         * 仅这些字段变化时不广播 UI：均为后台缓存快照（行情/汇率/情绪），写入频繁，
         * 使用方各自按定时器读取；全量广播会重建表格结构，冲掉列顺序、选中行与排序。
         */
        private val SILENT_REMOTE_OPTIONS = setOf(
            "breadthSnapshotJson", "breadthSnapshotTime",
            "fxRatesJson", "fxRatesUpdatedAt",
            "sentimentJson", "sentimentDate",
            "turnoverHistoryJson",
            "forecastHistory",
            "columnWidths",
        )

        fun getInstance(): StockliteDataStore =
            ApplicationManager.getApplication().getService(StockliteDataStore::class.java)
    }

    private val dir: Path = run {
        val override = System.getProperty("stocklite.data.dir")
        if (override.isNullOrBlank()) Paths.get(System.getProperty("user.home"), ".stocklite")
        else Paths.get(override)
    }
    private val file: Path = dir.resolve(FILE_NAME)
    private val lockFile: Path = dir.resolve(LOCK_NAME)
    private val tmpFile: Path = dir.resolve("$FILE_NAME.tmp")

    private val ioMutex = ReentrantLock()
    private val poller: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "StockliteStateSync").apply { isDaemon = true }
    }
    private val started = AtomicBoolean(false)

    @Volatile private var state: StockliteState? = null
    @Volatile private var lastContent: String? = null
    /** 本进程当前内存状态最后被认可时的序列化文本：与它相同说明本地没有新改动，不需要回写 */
    @Volatile private var lastLocalText: String? = null
    /** 最近一次读到的远端文档：回写时把本版本不认识的 option 原样带上，避免跨版本互相抹字段 */
    @Volatile private var remoteRoot: Element? = null
    @Volatile private var lastMeta: Pair<Long, Long>? = null
    @Volatile private var dirty = false
    @Volatile private var ticks = 0

    /** 首次访问状态时调用：载入共享文件（或从旧 xml 迁移），并启动跨进程轮询。 */
    fun attach(s: StockliteState) {
        if (!started.compareAndSet(false, true)) return
        state = s
        try {
            withFileLock {
                val text = readFileText()
                if (text == null) {
                    // 首次运行或从只写 stocklite.xml 的旧版本升级：把当前内存状态迁移到共享文件
                    writeLocked(s)
                } else {
                    val remote = deserialize(text)
                    if (remote == null) {
                        LOG.warn("共享状态文件无法解析，已备份并改用当前内存状态")
                        backupUnreadable(text)
                        writeLocked(s)
                    } else {
                        applyBeanProps(remote, s)
                        s.hadPersistedConfig = true
                        lastContent = text
                        lastLocalText = runCatching { serialize(s) }.getOrNull()
                        lastMeta = readMeta()
                    }
                }
            }
        } catch (t: Throwable) {
            LOG.warn("初始化共享状态存储失败，退化为仅进程内保存", t)
        }
        poller.scheduleWithFixedDelay({ poll() }, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS)
    }

    /** 数据类改动必须走 [StockliteState.mutation]，这里只用于非事务写入（列宽/设置/缓存）。 */
    fun markDirty() {
        dirty = true
    }

    /** 共享数据目录：本机附属文件（如恢复前撤销快照）的落点 */
    fun dataDirPath(): Path = dir

    /**
     * 在跨进程文件锁内执行一次「同步远端 → 修改 → 立即写回」。
     * @return 结果 + 是否应用了其他进程的更新（调用方据此刷新 UI）
     */
    fun <T> transaction(s: StockliteState, block: () -> T): Pair<T, Boolean> = withFileLock {
        val remoteApplied = syncLocked(s)
        // 合并远端之后、写入之前重放本进程未落盘的 delta（列宽等高频写入），
        // 否则 syncLocked 会把刚改到内存、尚未落盘的本地值覆盖回磁盘旧值。
        s.flushPendingMutations()
        var result: T? = null
        var failure: Throwable? = null
        try {
            result = block()
        } catch (t: Throwable) {
            failure = t
        }
        writeLocked(s)
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        (result as T) to remoteApplied
    }

    /** 平台在运行期再次回调 loadState 时，仍以共享文件为准，避免旧 xml 快照覆盖新数据。 */
    fun reloadFromShared(s: StockliteState) {
        try {
            withFileLock {
                if (syncLocked(s)) s.notifyAllChanged()
            }
        } catch (t: Throwable) {
            LOG.warn("reloadFromShared 失败", t)
        }
    }

    private fun poll() {
        val current = state ?: return
        try {
            val meta = readMeta()
            val diskChanged = meta != null && meta != lastMeta
            ticks++
            val shouldWrite = dirty || ticks % FULL_CHECK_EVERY_TICKS == 0
            if (!diskChanged && !shouldWrite) return
            // 应用到内存与 UI 广播必须在 EDT 上执行
            ApplicationManager.getApplication().invokeLater {
                try {
                    current.syncExternalChanges()
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            LOG.warn("轮询共享状态失败", t)
        }
    }

    private fun syncLocked(s: StockliteState): Boolean {
        val text = readFileText()
        lastMeta = readMeta()
        if (text == null || text == lastContent) return false
        val remote = deserialize(text)
        if (remote == null) {
            // 无法解析：保留当前内存状态，下次本地写入会覆盖；避免每轮重复解析
            LOG.warn("共享状态文件内容无法解析，保留当前内存状态")
            lastContent = text
            lastLocalText = null   // 强制下次 writeLocked 用可解析的内容覆盖坏文件
            return false
        }
        val before = serializeRoot(s)
        applyBeanProps(remote, s)
        lastContent = text
        val after = serializeRoot(s)
        // 序列化只含本进程认识的字段：另一版本写了不认识的 option 不算远端更新，
        // 否则双方会互相视为"有变化"并无限回写，UI 也会被广播反复重建
        if (before == null || after == null) return true
        val changed = changedOptionNames(before, after)
        if (changed.isEmpty()) return false
        // 后台缓存类字段的高频写入不触发 UI 广播（面板各自按定时器读取最新值）
        return !SILENT_REMOTE_OPTIONS.containsAll(changed)
    }

    private fun writeLocked(s: StockliteState) {
        val text = try {
            serialize(s)
        } catch (t: Throwable) {
            LOG.warn("序列化状态失败", t)
            dirty = true
            return
        }
        // 本地状态与上次已认可的内容一致且文件仍在：不回写。远端文本只多/少本版本不认识的字段时，
        // 回写会把对方版本的字段再抹掉，形成每秒级的跨版本乒乓
        if (text == lastLocalText && Files.isRegularFile(file)) {
            dirty = false
            return
        }
        if (text == lastContent && Files.isRegularFile(file)) {
            lastLocalText = text
            dirty = false
            return
        }
        try {
            ensureDir()
            Files.writeString(
                tmpFile, text, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE
            )
            try {
                Files.move(tmpFile, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpFile, file, StandardCopyOption.REPLACE_EXISTING)
            }
            lastContent = text
            lastLocalText = text
            lastMeta = readMeta()
            dirty = false
        } catch (t: Throwable) {
            LOG.warn("写入共享状态失败", t)
            dirty = true
        }
    }

    private fun <T> withFileLock(block: () -> T): T = ioMutex.withLock {
        ensureDir()
        var channel: FileChannel? = null
        var lock: FileLock? = null
        try {
            channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            lock = try {
                channel.lock()
            } catch (e: OverlappingFileLockException) {
                LOG.warn("文件锁重叠，跳过跨进程互斥", e)
                null
            } catch (e: Throwable) {
                LOG.warn("获取文件锁失败，继续执行（仍使用原子替换写）", e)
                null
            }
            block()
        } finally {
            try {
                lock?.release()
            } catch (_: Throwable) {
            }
            try {
                channel?.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun serialize(s: StockliteState): String {
        val root = XmlSerializer.serialize(s)
        mergeUnknownOptions(root, remoteRoot)
        return JDOMUtil.write(root)
    }

    private fun serializeRoot(s: StockliteState): Element? =
        try { XmlSerializer.serialize(s) } catch (t: Throwable) { LOG.warn("序列化状态失败", t); null }

    /** 比较前后两份已知字段文档，返回发生变化的 option 名集合 */
    private fun changedOptionNames(before: Element, after: Element): Set<String> {
        val beforeMap = HashMap<String, String>()
        before.children.forEach { child ->
            val el = child as? Element ?: return@forEach
            el.getAttributeValue("name")?.let { beforeMap[it] = JDOMUtil.write(el) }
        }
        val changed = HashSet<String>()
        val seen = HashSet<String>()
        after.children.forEach { child ->
            val el = child as? Element ?: return@forEach
            val name = el.getAttributeValue("name") ?: return@forEach
            seen.add(name)
            if (beforeMap[name] != JDOMUtil.write(el)) changed.add(name)
        }
        beforeMap.keys.filterTo(changed) { it !in seen }
        return changed
    }

    /**
     * 把远端文档里本版本不认识的 option 原样并入待写入文档：
     * 两个版本共用一个状态文件时，旧版本不会因为"不认识新字段"而把它们抹掉。
     */
    private fun mergeUnknownOptions(localRoot: Element, remote: Element?) {
        remote ?: return
        val known = localRoot.children.mapNotNullTo(HashSet()) { (it as? Element)?.getAttributeValue("name") }
        for (child in remote.children) {
            val option = child as? Element ?: continue
            val name = option.getAttributeValue("name") ?: continue
            if (name !in known) localRoot.addContent(option.clone() as Element)
        }
    }

    private fun deserialize(text: String): StockliteState? = try {
        val root = JDOMUtil.load(text)
        remoteRoot = root
        XmlSerializer.deserialize(root, StockliteState::class.java)
    } catch (t: Throwable) {
        LOG.warn("解析共享状态失败", t)
        null
    }

    /**
     * 把远端 Bean 的全部可读写属性覆盖到当前实例。
     * 集合直接换引用（写时复制），避免后台行情线程正在遍历时被 clear() 打断。
     */
    private fun applyBeanProps(src: StockliteState, dst: StockliteState) {
        val props = try {
            Introspector.getBeanInfo(StockliteState::class.java, Any::class.java).propertyDescriptors
        } catch (t: Throwable) {
            LOG.warn("读取状态属性失败", t)
            return
        }
        for (p in props) {
            // 进程本地标志：只由 loadState 置位，不能被共享文件里的值回写
            if (p.name == "hadPersistedConfig") continue
            val read = p.readMethod ?: continue
            val write = p.writeMethod ?: continue
            val value = try {
                read.invoke(src)
            } catch (_: Throwable) {
                continue
            } ?: continue
            try {
                write.invoke(dst, value)
            } catch (_: Throwable) {
            }
        }
    }

    private fun ensureDir() {
        if (!Files.isDirectory(dir)) Files.createDirectories(dir)
    }

    private fun readFileText(): String? = try {
        if (Files.isRegularFile(file)) Files.readString(file, StandardCharsets.UTF_8) else null
    } catch (t: Throwable) {
        LOG.warn("读取共享状态失败", t)
        null
    }

    private fun readMeta(): Pair<Long, Long>? = try {
        if (!Files.isRegularFile(file)) null
        else Files.readAttributes(file, BasicFileAttributes::class.java).let {
            it.lastModifiedTime().toMillis() to it.size()
        }
    } catch (_: Throwable) {
        null
    }

    private fun backupUnreadable(text: String) {
        try {
            Files.writeString(
                dir.resolve("$FILE_NAME.corrupt-${System.currentTimeMillis()}"),
                text, StandardCharsets.UTF_8
            )
        } catch (_: Throwable) {
        }
        lastContent = null
    }

    override fun dispose() {
        poller.shutdownNow()
        val s = state ?: return
        try {
            withFileLock {
                // 退出前先合并其他进程的最新写入，再重放本地未落盘 delta，最后落盘；
                // 避免后退出的进程用自己可能过时的内存整份覆盖磁盘。
                syncLocked(s)
                s.flushPendingMutations()
                writeLocked(s)
            }
        } catch (_: Throwable) {
        }
    }
}
