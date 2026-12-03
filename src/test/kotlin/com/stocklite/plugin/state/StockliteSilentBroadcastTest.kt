package com.stocklite.plugin.state

import com.intellij.openapi.util.JDOMUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.jdom.Element
import java.nio.file.Files
import java.nio.file.Path

/**
 * 后台缓存字段写入不广播 UI 的回归测试（见 StockliteDataStore.SILENT_REMOTE_OPTIONS）。
 *
 * transaction 的第二个返回值即「是否应广播 UI」：远端只改了行情/汇率/情绪等缓存快照时
 * 返回 false（避免重建表格冲掉列序/选中/排序），涉及设置或数据字段时仍返回 true。
 * 与 StockliteConcurrencyTest 相同，用两个 store 指向同一临时目录模拟双窗口。
 */
class StockliteSilentBroadcastTest {

    private lateinit var tmpDir: Path
    private lateinit var storeA: StockliteDataStore
    private lateinit var stateA: StockliteState
    private lateinit var storeB: StockliteDataStore
    private lateinit var stateB: StockliteState

    @Before
    fun setUp() {
        tmpDir = Files.createTempDirectory("stocklite-silent-broadcast-test")
        System.setProperty("stocklite.data.dir", tmpDir.toString())
        storeA = StockliteDataStore()
        stateA = StockliteState()
        storeB = StockliteDataStore()
        stateB = StockliteState()
        // 建立基线：双方各写一次并互相拉齐
        sync(storeA, stateA)
        sync(storeB, stateB)
        sync(storeA, stateA)
    }

    @After
    fun tearDown() {
        System.clearProperty("stocklite.data.dir")
        storeA.dispose()
        storeB.dispose()
        tmpDir.toFile().deleteRecursively()
    }

    /** 让 store 与共享文件同步，返回「是否应广播 UI」 */
    private fun sync(store: StockliteDataStore, s: StockliteState): Boolean =
        store.transaction(s) {}.second

    private fun fileText(): String = Files.readString(tmpDir.resolve("stocklite-state.xml"))

    // ── 后台缓存字段：应用数据但不广播 ──

    @Test
    fun silentCacheWriteAppliesDataButDoesNotBroadcast() {
        storeB.transaction(stateB) { stateB.breadthSnapshotJson = "SNAPSHOT_B" }
        storeB.transaction(stateB) { stateB.fxRatesJson = """{"USD":7.2}""" }
        storeB.transaction(stateB) { stateB.sentimentJson = """{"score":61}""" }

        assertFalse("纯缓存快照写入不应广播 UI", sync(storeA, stateA))
        // 数据仍必须同步到内存与后续落盘
        assertEquals("SNAPSHOT_B", stateA.breadthSnapshotJson)
        assertEquals("""{"USD":7.2}""", stateA.fxRatesJson)
        assertEquals("""{"score":61}""", stateA.sentimentJson)
        assertEquals("SNAPSHOT_B", stateB.breadthSnapshotJson)
    }

    @Test
    fun columnWidthsOnlyWriteDoesNotBroadcast() {
        storeB.transaction(stateB) {
            stateB.columnWidths = mutableListOf(ColumnWidthEntry().apply { key = "name"; width = 210 })
        }
        assertFalse(sync(storeA, stateA))
        assertEquals(210, stateA.getColumnWidth("name"))
    }

    // ── 设置/数据字段：仍必须广播 ──

    @Test
    fun settingsChangeStillBroadcasts() {
        storeB.transaction(stateB) { stateB.language = "EN" }
        assertTrue("语言设置变化必须广播 UI", sync(storeA, stateA))
        assertEquals("EN", stateA.language)
    }

    @Test
    fun mixedCacheAndSettingsChangeBroadcasts() {
        storeB.transaction(stateB) {
            stateB.breadthSnapshotJson = "SNAPSHOT_B"
            stateB.language = "EN"
        }
        assertTrue("含非缓存字段的变更必须广播", sync(storeA, stateA))
        assertEquals("EN", stateA.language)
        assertEquals("SNAPSHOT_B", stateA.breadthSnapshotJson)
    }

    @Test
    fun newStockColumnOrderFieldBroadcastsAndSyncs() {
        storeB.transaction(stateB) { stateB.stockColumnOrder = mutableListOf("price", "name") }
        assertTrue("列顺序属于界面设置，需要广播让其他窗口重排", sync(storeA, stateA))
        assertEquals(listOf("price", "name"), stateA.stockColumnOrder)
    }

    @Test
    fun optionRemovalBroadcasts() {
        storeB.transaction(stateB) { stateB.language = "EN" }
        assertTrue(sync(storeA, stateA))
        // 远端回到默认值：序列化中该 option 消失，同样视为变化
        storeB.transaction(stateB) { stateB.language = "" }
        assertTrue(sync(storeA, stateA))
        assertEquals("", stateA.language)
    }

    // ── 跨版本字段：不认识的不算变化，不广播也不回写 ──

    @Test
    fun unknownRemoteOptionDoesNotBroadcastNorGetErased() {
        val root = JDOMUtil.load(fileText())
        root.addContent(Element("option").apply {
            setAttribute("name", "futureOnlyField")
            setAttribute("value", "keep-me")
        })
        Files.writeString(tmpDir.resolve("stocklite-state.xml"), JDOMUtil.write(root))

        assertFalse("未知字段（另一版本写入）不应触发 UI 重建", sync(storeA, stateA))
        assertFalse(sync(storeB, stateB))
        // 双方回写不能把对方版本的字段抹掉
        assertTrue(fileText().contains("futureOnlyField"))
    }
}
