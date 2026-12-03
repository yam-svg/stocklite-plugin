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

    // ── 板块成分股 ──

    private fun membersSample() = """
        {"retcode":"0",
         "quote_statis":{"up_cnt":1,"down_cnt":2,"even_cnt":0,"limit_up":1,"limit_down":1},
         "stocks":{"total":3,"stocks_list":[
           {"stock_code":"600519.SH","stock_name":"贵州茅台","price":1688.0,"price_change":16.88,
            "change_percent":1.01,"turnover_ratio":0.35,"main_net_inflow":12345678,"liutong_cap":21200.5},
           {"stock_code":"002304.SZ","stock_name":"洋河股份","price":9.90,"price_change":0.90,
            "change_percent":10.0,"turnover_ratio":1.2,"main_net_inflow":-5000000,"liutong_cap":1500.0},
           {"stock_code":"830799.BJ","stock_name":"艾融软件","price":2.10,"price_change":-0.90,
            "change_percent":-30.0,"turnover_ratio":0.8,"main_net_inflow":0,"liutong_cap":30.0}
         ]}}
    """.trimIndent()

    @Test
    fun `parseTencentSectorMembers maps stocks and limit flags`() {
        val data = MarketDataService.parseTencentSectorMembers(membersSample())!!
        assertEquals(3, data.members.size)
        // 涨跌停家数取接口 quote_statis，不按涨跌幅近似
        assertEquals(1, data.limitUpCount)
        assertEquals(1, data.limitDownCount)

        val mt = data.members[0]
        assertEquals("600519", mt.code)
        assertEquals("sh600519", mt.symbol)
        assertEquals(2_120_050_000_000.0, mt.floatCap, 1e-3)  // 亿 → 元
        assertTrue(!mt.limitUp && !mt.limitDown)

        // 主板 10%：9.90 / 9.00 = 涨停
        val yh = data.members[1]
        assertEquals("sz002304", yh.symbol)
        assertTrue(yh.limitUp)
        assertEquals(-5_000_000.0, yh.mainInflow, 1e-9)

        // 北交所 30%：2.10 / 3.00 = 跌停
        val ar = data.members[2]
        assertEquals("bj830799", ar.symbol)
        assertTrue(ar.limitDown)
    }

    @Test
    fun `limit flags follow board ratio and half-up rounding`() {
        val members = MarketDataService.parseTencentSectorMembers(
            """{"retcode":"0","stocks":{"stocks_list":[
                 {"stock_code":"300750.SZ","stock_name":"创业板涨停","price":12.0,"price_change":2.0},
                 {"stock_code":"300751.SZ","stock_name":"创业板未封","price":11.99,"price_change":1.99},
                 {"stock_code":"688111.SH","stock_name":"科创板跌停","price":8.0,"price_change":-2.0},
                 {"stock_code":"689009.SH","stock_name":"CDR涨停","price":12.0,"price_change":2.0},
                 {"stock_code":"830799.BJ","stock_name":"北交所涨停","price":13.0,"price_change":3.0},
                 {"stock_code":"830800.BJ","stock_name":"北交所未封","price":12.5,"price_change":2.5},
                 {"stock_code":"600001.SH","stock_name":"*ST示例","price":10.5,"price_change":0.5},
                 {"stock_code":"600002.SH","stock_name":"四舍五入涨停","price":11.06,"price_change":1.01},
                 {"stock_code":"600003.SH","stock_name":"差一档未封","price":11.05,"price_change":1.00}
               ]}}"""
        )!!.members.associateBy { it.code }

        // 创业板/科创板/CDR 20%
        assertTrue(members.getValue("300750").limitUp)
        assertTrue(!members.getValue("300751").limitUp)
        assertTrue(members.getValue("688111").limitDown)
        assertTrue(members.getValue("689009").limitUp)
        // 北交所 30%：+25% 不算封板（若误按 20% 会错判涨停）
        assertTrue(members.getValue("830799").limitUp)
        assertTrue(!members.getValue("830800").limitUp)
        // 主板 ST 与普通股同为 10%：+5% 不算封板（2026-07-06 新规）
        assertTrue(!members.getValue("600001").limitUp && !members.getValue("600001").limitDown)
        // 四舍五入：昨收 10.05 → 涨停 10.05*1.1=11.055 → 11.06（floor+0.5）；
        // 若截断成 11.05，价格 11.05 会被误判涨停，这里必须为未封
        assertTrue(members.getValue("600002").limitUp)
        assertTrue(!members.getValue("600003").limitUp)
    }

    @Test
    fun `member with zero prev close has no limit flags`() {
        val data = MarketDataService.parseTencentSectorMembers(
            """{"retcode":"0","stocks":{"stocks_list":[
                 {"stock_code":"600519.SH","stock_name":"贵州茅台","price":1.0,"price_change":1.0}
               ]}}"""
        )!!
        assertEquals(1, data.members.size)
        assertTrue(!data.members[0].limitUp && !data.members[0].limitDown)
        assertEquals(0, data.limitUpCount)
        assertEquals(0, data.limitDownCount)
    }

    @Test
    fun `parseTencentSector tolerates missing optional fields`() {
        val s = MarketDataService.parseTencentSector(
            JSONObject("""{"code":"pt01801126","name":"房屋建设Ⅲ"}""")
        )!!
        assertEquals("房屋建设", s.name)
        assertEquals(0, s.upCount)
        assertEquals(0, s.downCount)
        assertEquals("", s.leaderName)
        assertEquals("", s.leaderCode)
        assertEquals(0.0, s.mainInflow, 0.0)
        assertTrue(s.leaderPct.isNaN())
    }

    @Test
    fun `parseTencentSectorMembers falls back to computed counts and rejects bad payloads`() {
        val noStat = membersSample().replace(
            """"quote_statis":{"up_cnt":1,"down_cnt":2,"even_cnt":0,"limit_up":1,"limit_down":1},""",
            ""
        )
        val data = MarketDataService.parseTencentSectorMembers(noStat)!!
        assertEquals(1, data.limitUpCount)
        assertEquals(1, data.limitDownCount)

        assertNull(MarketDataService.parseTencentSectorMembers("""{"retcode":"1"}"""))
        assertNull(MarketDataService.parseTencentSectorMembers("not json"))
        // 名称缺失或代码非 6 位的行被跳过
        val bad = MarketDataService.parseTencentSectorMembers(
            """{"retcode":"0","stocks":{"stocks_list":[
                 {"stock_code":"600519.SH","price":1.0},
                 {"stock_code":"ABC.SH","stock_name":"坏行","price":1.0},
                 {"stock_code":"000001.SZ","stock_name":"平安银行","price":10.0,"price_change":0.1}
               ]}}"""
        )!!
        assertEquals(1, bad.members.size)
        assertEquals("平安银行", bad.members[0].name)
    }
}
