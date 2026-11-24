package com.stocklite.plugin.state

import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 验证「多个 IDE 窗口同时打开时，修改某窗口的设置不被另一窗口覆盖」的修复。
 *
 * 同一 JVM 内构造两个 [StockliteDataStore] 指向同一个临时目录，模拟两个 IDE 进程：
 * 真实的跨进程互斥靠 OS 文件锁 + 原子写，同 JVM 双实例也走同一套代码路径。
 * 测试不调用 [StockliteDataStore.attach]（避免启动后台轮询线程），所有写入由显式
 * [StockliteDataStore.transaction] 驱动，从而精确控制交错时序、稳定复现竞态。
 */
class StockliteConcurrencyTest {

    private lateinit var tmpDir: Path
    private lateinit var storeA: StockliteDataStore
    private lateinit var stateA: StockliteState
    private lateinit var storeB: StockliteDataStore
    private lateinit var stateB: StockliteState

    @Before
    fun setUp() {
        tmpDir = Files.createTempDirectory("stocklite-concurrency-test")
        System.setProperty("stocklite.data.dir", tmpDir.toString())
        storeA = StockliteDataStore()
        stateA = StockliteState()
        storeB = StockliteDataStore()
        stateB = StockliteState()
    }

    @After
    fun tearDown() {
        System.clearProperty("stocklite.data.dir")
        storeA.dispose()
        storeB.dispose()
        tmpDir.toFile().deleteRecursively()
    }

    private fun fileText(): String =
        Files.readString(tmpDir.resolve("stocklite-state.xml"))

    /** 模拟「另一窗口此刻从共享文件读到的状态」 */
    private fun readDiskState(): StockliteState {
        val root = JDOMUtil.load(fileText())
        return XmlSerializer.deserialize(root, StockliteState::class.java)
    }

    /** 让 store 与磁盘同步（等价于后台轮询触发的 syncExternalChanges） */
    private fun sync(store: StockliteDataStore, s: StockliteState) {
        store.transaction(s) {}
    }

    // ── 核心回归：设置走 transaction 立即落盘，不被并发窗口覆盖 ──

    @Test
    fun settingsChangeIsNotOverwrittenByConcurrentWindowWrite() {
        // 两个窗口各自写一次默认值并互相拉齐
        sync(storeA, stateA)
        sync(storeB, stateB)
        sync(storeA, stateA)

        // B 窗口：后台行情刷新写入快照（落盘）
        storeB.transaction(stateB) { stateB.breadthSnapshotJson = "SNAPSHOT_B" }

        // A 窗口：用户改配色并 Apply —— 修复后在 transaction 内「先拉 B 的快照 → 再改自己 → 落盘」
        storeA.transaction(stateA) { stateA.colorScheme = "RED_DOWN" }

        // 磁盘上双方改动都必须保留：A 的配色 + B 的快照
        val disk = readDiskState()
        assertEquals("RED_DOWN", disk.colorScheme)
        assertEquals("SNAPSHOT_B", disk.breadthSnapshotJson)
        // A 自己的内存也不能被冲掉
        assertEquals("RED_DOWN", stateA.colorScheme)
    }

    // ── 核心回归：列宽 delta 在 syncLocked 之后重放，不被覆盖 ──
    //
    // 旧行为：setColumnWidth 只改内存 + markDirty，延迟落盘；落盘时 transaction 的
    // syncLocked 会先把磁盘旧列宽覆盖回内存，导致刚拖的列宽丢失。
    // 修复后：delta 入队，transaction 在 syncLocked 之后调 flushPendingMutations 重放。

    @Test
    fun pendingColumnWidthIsReplayedAfterSyncLocked() {
        sync(storeA, stateA)
        sync(storeB, stateB)
        sync(storeA, stateA)

        // A 窗口：拖动列宽 —— 仅改内存并入队，不立即落盘（高频拖动的真实行为）
        enqueueColumnWidth(stateA,"name", 200)
        assertEquals(200, stateA.getColumnWidth("name"))

        // B 窗口：并发写行情快照落盘。此刻磁盘有快照，但列宽仍是默认（A 没落盘）
        storeB.transaction(stateB) { stateB.breadthSnapshotJson = "SNAPSHOT_B" }

        // A 窗口：后台轮询触发落盘（空事务 = syncExternalChanges）
        sync(storeA, stateA)

        // 关键：A 的列宽没有被 syncLocked 覆盖回默认，且 B 的快照仍在
        val disk = readDiskState()
        assertEquals(200, disk.columnWidths.find { it.key == "name" }?.width)
        assertEquals("SNAPSHOT_B", disk.breadthSnapshotJson)
        assertEquals(200, stateA.getColumnWidth("name"))

        // 队列应已清空，重复落盘不会重复添加
        sync(storeA, stateA)
        assertEquals(1, readDiskState().columnWidths.count { it.key == "name" })
    }

    @Test
    fun multiplePendingColumnWidthsAreAllReplayed() {
        sync(storeA, stateA)

        // 连续拖动多列（只入队不落盘）
        enqueueColumnWidth(stateA,"name", 120)
        enqueueColumnWidth(stateA,"price", 100)
        enqueueColumnWidth(stateA,"changePercent", 90)

        // 期间另一窗口写盘
        sync(storeB, stateB)
        storeB.transaction(stateB) { stateB.language = "EN" }

        // A 落盘
        sync(storeA, stateA)

        val disk = readDiskState()
        assertEquals(120, disk.columnWidths.find { it.key == "name" }?.width)
        assertEquals(100, disk.columnWidths.find { it.key == "price" }?.width)
        assertEquals(90, disk.columnWidths.find { it.key == "changePercent" }?.width)
        assertEquals("EN", disk.language)
    }

    // ── 退出时合并远端：后退出者不覆盖先退出者 ──

    @Test
    fun disposeFlushesPendingAndMergesRemote() {
        // dispose 依赖 store.state 字段；测试不 attach，手动注入
        injectState(storeB, stateB)
        injectState(storeA, stateA)

        sync(storeA, stateA)
        sync(storeB, stateB)
        sync(storeA, stateA)

        // A 改设置落盘
        storeA.transaction(stateA) { stateA.colorScheme = "RED_DOWN" }

        // B 拖了列宽（pending，未落盘）后退出：dispose 应先合并 A 的改动，再重放列宽，最后落盘
        enqueueColumnWidth(stateB, "name", 180)
        storeB.dispose()

        val disk = readDiskState()
        assertEquals("RED_DOWN", disk.colorScheme)             // A 的改动保留
        assertEquals(180, disk.columnWidths.find { it.key == "name" }?.width) // B 的列宽落盘
    }

    // ── 双窗口交替写不同字段：线性化，不丢数据 ──

    @Test
    fun alternatingWritesFromTwoWindowsAreAllPreserved() {
        sync(storeA, stateA)
        sync(storeB, stateB)

        // 每写一轮先让对方 sync 拉取，模拟两窗口各自操作、靠轮询互相同步
        storeA.transaction(stateA) { stateA.colorScheme = "BLACK_UP" }
        sync(storeB, stateB)
        storeB.transaction(stateB) { stateB.language = "EN" }
        sync(storeA, stateA)
        storeA.transaction(stateA) { stateA.stealthMode = "FULL" }
        sync(storeB, stateB)
        storeB.transaction(stateB) { stateB.breadthSnapshotJson = "S1" }
        sync(storeA, stateA)

        val disk = readDiskState()
        assertEquals("BLACK_UP", disk.colorScheme)
        assertEquals("EN", disk.language)
        assertEquals("FULL", disk.stealthMode)
        assertEquals("S1", disk.breadthSnapshotJson)

        // 最终双方内存也应一致
        sync(storeA, stateA)
        sync(storeB, stateB)
        assertEquals("BLACK_UP", stateA.colorScheme)
        assertEquals("BLACK_UP", stateB.colorScheme)
        assertEquals("EN", stateA.language)
        assertEquals("EN", stateB.language)
        assertEquals("FULL", stateA.stealthMode)
        assertEquals("FULL", stateB.stealthMode)
    }

    // ── 旧 bug 的精确复现对照（验证修复前会失败的场景）──

    /**
     * 模拟修复前的失败路径：A 直接改内存（不进 transaction）+ markDirty，B 并发写盘，
     * 然后 A 触发空事务落盘 —— syncLocked 会把 A 内存覆盖回磁盘旧值。
     * 修复后离散设置已不走这条路，但此处用列宽的「不入队直写内存」对照证明
     * flushPendingMutations 是必须的：只有走 delta 队列的改动才不会丢。
     */
    @Test
    fun directInMemoryWriteWithoutPendingQueueGetsOverwrittenBySyncLocked() {
        sync(storeA, stateA)
        sync(storeB, stateB)
        sync(storeA, stateA)

        // A 直接改内存、不入队（对照：列宽修复前的行为等价于此）
        val entry = ColumnWidthEntry().apply { key = "name"; width = 200 }
        stateA.columnWidths.add(entry)
        storeA.markDirty()

        // B 写盘
        storeB.transaction(stateB) { stateB.breadthSnapshotJson = "SNAPSHOT_B" }

        // A 空事务落盘：syncLocked 把磁盘旧列宽（无 name 列）覆盖回 A 内存 → A 直改的丢失
        sync(storeA, stateA)

        assertNull("未入队的直写内存改动应被 syncLocked 覆盖（对照用例）",
            readDiskState().columnWidths.find { it.key == "name" })
    }

    // ── 工具 ──

    /**
     * 模拟 [StockliteState.setColumnWidth] 的「改内存 + delta 入队」，但绕过其内部的
     * `StockliteDataStore.getInstance().markDirty()`（测试不启动 IDE 容器，getInstance 会 NPE；
     * 落盘由测试显式 [sync] 驱动，等价于生产里后台 poller 消费 markDirty）。
     */
    private fun enqueueColumnWidth(s: StockliteState, key: String, width: Int) {
        val existing = s.columnWidths.find { it.key == key }
        if (existing != null) existing.width = width
        else s.columnWidths.add(ColumnWidthEntry().apply { this.key = key; this.width = width })
        val f = StockliteState::class.java.getDeclaredField("pendingColumnWidths")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (f.get(s) as MutableMap<String, Int>)[key] = width
    }

    /** 反射注入 store.state，供不 attach 时测 dispose */
    private fun injectState(store: StockliteDataStore, s: StockliteState) {
        val f = StockliteDataStore::class.java.getDeclaredField("state")
        f.isAccessible = true
        f.set(store, s)
    }

    @Suppress("unused")
    private fun ensureImportsResolve() {
        // 仅用于让 IDE/编译器确认 JDOMUtil / XmlSerializer 在测试 classpath 可用
        assertNotNull(JDOMUtil::class.java)
        assertNotNull(XmlSerializer::class.java)
    }
}
