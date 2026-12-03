package com.stocklite.plugin.service

import com.stocklite.plugin.service.MarketDataService.SectorSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 板块解析单测：腾讯板块排行备源字段映射（样例来自 2026-12-03 实盘响应）。
 */
class SectorParserTest {

    private fun foodBeverageRow() = JSONObject(
        """{"code":"pt01801120","hsl":"1.90","lb":"0.91","ltsz":"39220.87",
           "lzg":{"code":"sh600381","name":"青海春天","zd":"0.31","zdf":"6.47","zxj":"5.10"},
           "name":"食品饮料","speed":"0.09","stock_type":"BK-HY-1","turnover":"2804220",
           "volume":"17637905.00","zd":"12.12","zdf":"0.08","zgb":"55/122",
           "zljlr":"-16152.22","zxj":"15001.46"}"""
    )

    @Test
    fun `parseTencentSector maps board fields`() {
        val s = MarketDataService.parseTencentSector(foodBeverageRow())!!
        assertEquals("pt01801120", s.code)
        assertEquals("食品饮料", s.name)
        assertEquals(15001.46, s.price, 1e-9)
        assertEquals(0.08, s.changePct, 1e-9)
        assertEquals(1.90, s.turnoverRate, 1e-9)
        // 主力净流入接口单位为万元，统一换算成元
        assertEquals(-161_522_200.0, s.mainInflow, 1e-6)
        // zgb = 上涨家数/总家数，下跌家数 = 总家数 - 上涨家数
        assertEquals(55, s.upCount)
        assertEquals(67, s.downCount)
        assertEquals("青海春天", s.leaderName)
        assertEquals("600381", s.leaderCode)
        assertEquals(1, s.leaderMarket)
        assertEquals(6.47, s.leaderPct, 1e-9)
        assertEquals(SectorSource.TX, s.source)
    }

    @Test
    fun `parseTencentSector strips industry roman suffix and maps shenzhen leader`() {
        val s = MarketDataService.parseTencentSector(JSONObject(
            """{"code":"pt01801125","name":"白酒Ⅱ","zdf":"0.82","zgb":"20/40",
               "lzg":{"code":"sz002304","name":"洋河股份","zdf":"1.05"}}"""
        ))!!
        assertEquals("白酒", s.name)
        assertEquals("002304", s.leaderCode)
        assertEquals(0, s.leaderMarket)
        assertEquals(20, s.upCount)
        assertEquals(20, s.downCount)
    }

    @Test
    fun `parseTencentSector rejects rows without code or name`() {
        assertNull(MarketDataService.parseTencentSector(JSONObject("""{"name":"食品饮料"}""")))
        assertNull(MarketDataService.parseTencentSector(JSONObject("""{"code":"pt01801120"}""")))
    }

    @Test
    fun `detailUrl depends on source`() {
        val em = MarketDataService.parseTencentSector(foodBeverageRow())!!
            .copy(source = SectorSource.EM, code = "BK0475")
        assertTrue(em.detailUrl == "https://quote.eastmoney.com/bk/90.BK0475.html")
        val tx = MarketDataService.parseTencentSector(foodBeverageRow())!!
        assertTrue(tx.detailUrl.startsWith("https://stockapp.finance.qq.com/mstats/"))
    }
}
