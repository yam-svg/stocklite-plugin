package com.stocklite.plugin.service

import com.stocklite.plugin.service.BackupPayloadCodec.BackupFormatException
import com.stocklite.plugin.service.BackupPayloadCodec.Reason
import com.stocklite.plugin.state.*
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 云端备份 payload 编解码回归测试：
 * 全量大项往返一致、敏感/本机字段永不外泄且恢复时不覆盖、版本与格式校验、
 * 部分大项恢复只覆盖对应大项、NaN 浮点存活、格式错误不产生半套修改。
 */
class BackupPayloadCodecTest {

    private val secrets = listOf(
        "sk-secret-deepseek-123",
        "tvly-secret-456",
        "fb-dev-1",
        "usage-dev-2",
        "chat-dev-3",
        "张三",
        "seed-9",
        "{\"USD\":7.1}"
    )

    private fun richState(): StockliteState = StockliteState().apply {
        // ── holdings ──
        stockGroups = mutableListOf(StockGroupData().apply {
            id = "g1"; name = "核心"; createdAt = 100L; memberOrder = arrayListOf("s1")
        })
        stocks = mutableListOf(StockData().apply {
            id = "s1"; symbol = "sh600519"; name = "贵州茅台"; alias = "茅台"
            groupId = "g1"; groupIds = arrayListOf("g1", "g2")
            costPrice = 1500.5; quantity = 200.0; sortOrder = 1
            createdAt = 11L; updatedAt = 22L
            snapshotQty = 100.0; snapshotCostPrice = 1400.0
        })
        tradeRecords = mutableListOf(TradeRecordData().apply {
            id = "t1"; stockId = "s1"; symbol = "sh600519"; stockName = "贵州茅台"
            tradeType = "BUY"; price = 1500.5; quantity = 200.0; note = "建仓"
            tradeAt = 1700000000000L; createdAt = 1700000000001L
            currency = "CNY"; inputPrice = 1500.5; fxRate = 1.0
        })
        fundGroups = mutableListOf(FundGroupData().apply { id = "fg1"; name = "稳健"; createdAt = 1L })
        funds = mutableListOf(FundData().apply {
            id = "f1"; code = "110011"; name = "易方达优质精选"; alias = "优质"
            groupId = "fg1"; costNav = 2.5; shares = 1000.0; sortOrder = 0; createdAt = 5L
        })
        futureGroups = mutableListOf(FutureGroupData().apply { id = "fug1"; name = "股指"; createdAt = 2L })
        futures = mutableListOf(FutureData().apply {
            id = "fu1"; symbol = "IF2601"; name = "沪深300"; alias = "IF"
            groupId = "fug1"; sortOrder = 0; createdAt = 6L
        })
        cryptoGroups = mutableListOf(CryptoGroupData().apply { id = "cg1"; name = "主流币"; createdAt = 3L })
        cryptos = mutableListOf(CryptoData().apply {
            id = "c1"; symbol = "BTC_USDT"; name = "比特币"; alias = "大饼"
            groupId = "cg1"; sortOrder = 0; createdAt = 7L
        })
        tradeFeeEnabled = true
        tradeFeeProfiles = mutableListOf(TradeFeeProfileData().apply {
            market = "CN"; commissionPercent = 0.025; minCommission = 5.0
            stampDutyPercent = 0.05; transferPercent = 0.001; regulatoryPercent = 0.003
        })
        costBasisMode = "DILUTED"
        stocksDefaultsSeeded = true; fundsDefaultsSeeded = true
        futuresDefaultsSeeded = true; cryptoDefaultsSeeded = true

        // ── alerts ──
        priceAlerts = mutableListOf(PriceAlertData().apply {
            id = "pa1"; symbol = "sh600519"; name = "贵州茅台"; targetPrice = 1800.0
            alertType = "ABOVE"; enabled = true; triggered = false; createdAt = 8L
        })
        enablePriceAlerts = false; enableFundNavAlert = false
        enableSealLots = false; enableSealShrinkAlert = false; sealAlertHoldingOnly = true

        // ── ui ──
        language = "EN"; colorScheme = "CUSTOM"
        customUpColor = "#123456"; customDownColor = "#654321"
        stealthMode = "ABBREV"; stealthUiText = true; stealthRenameEnabled = true
        stealthDisplayName = "日报"; showStockCodeInName = true
        stockVisibleColumns = arrayListOf("name", "price")
        fundVisibleColumns = arrayListOf("name", "nav")
        columnSelectionV2 = true
        columnWidths = mutableListOf(ColumnWidthEntry().apply { key = "stock.name"; width = 180 })
        stockColumnOrder = arrayListOf("name", "price")
        expandedBookIds = arrayListOf("s1")
        refreshIntervalStock = 10; refreshIntervalFund = 60
        refreshIntervalGlobal = 15; refreshIntervalCrypto = 20; refreshIntervalBook = 9

        // ── features ──
        enablePortfolioStatusBar = false; enableFundPanel = false
        statusBarCarouselItems = mutableListOf(
            StatusBarCarouselData().apply {
                kind = StatusBarCarouselData.KIND_STOCK; symbol = "sh600519"; createdAt = 901L
            },
            StatusBarCarouselData().apply {
                kind = StatusBarCarouselData.KIND_FUTURE; symbol = "IF2601"; createdAt = 902L
            },
            StatusBarCarouselData().apply {
                kind = StatusBarCarouselData.KIND_GLOBAL; symbol = "sh000001"; createdAt = 903L
            }
        )
        enableFuturePanel = false; enableGlobalPanel = false
        enableUsMarketPanel = true; enableApiLogPanel = true
        enableIpoPanel = true; enableCryptoPanel = true
        enableSectorPanel = true; enableShortTermPanel = true
        enableShortTermAi = false; enableChartMA = true
        enableChartVolume = false; enableChartZeroLine = false
        enableChartIntradayAvg = false; showTradeMarkers = false
        enableChatPanel = true; enableUpdateNotify = false

        // ── ai（不含密钥） ──
        deepseekModel = "deepseek-reasoner"
        aiInjectRealTimeData = false; aiEnableWebSearch = true
        aiWebSearchMaxRounds = 12; aiEnableDeepReasoning = true
        aiMaxTokens = 2048; enableAiAnalysisBar = false; enableAiDeepAnalysis = false

        // ── market ──
        globalIndexOrder = arrayListOf("sh000001", "usDJI")
        hiddenGlobalIndexes = arrayListOf("usIXIC")
        enabledOptionalIndexes = arrayListOf("sh000300")
        globalIndexAliases = hashMapOf("sh000001" to "上证")
        ipoAppliedCodes = arrayListOf("301234")
        ipoNotifiedDates = hashMapOf("301234" to "2026-12-01")
        forecastHistory = mutableListOf(
            ForecastRecordData().apply {
                date = "2026-12-18"; score = 35.0; direction = "BULL"; generatedAt = "08:40"
                actualPct = 0.82; settled = true; correct = true; kind = "PRE"
                gapPct = 0.25; openPct = 0.31; openHit = true
                factorsJson = "[{\"name\":\"a\"}]"; finalized = true
            },
            ForecastRecordData().apply {
                date = "2026-12-19"; score = -12.5; direction = "BEAR"; generatedAt = "09:12"; kind = "PRE"
            }
        )

        // ── fx ──
        fxEnabled = false; fxMode = "MANUAL"; fxRateBasis = "OFFSHORE"
        fxManualUsdCny = 7.25; fxManualHkdCny = 0.93

        // ── 以下字段永不进入备份 ──
        deepseekApiKey = "sk-secret-deepseek-123"
        aiTavilyApiKey = "tvly-secret-456"
        feedbackDeviceId = "fb-dev-1"
        feedbackReplyNotifiedIds = arrayListOf("r1")
        usageStatsDeviceId = "usage-dev-2"
        usageStatsFirstPingDone = true
        enableUsageStats = false
        chatDeviceId = "chat-dev-3"
        chatUsername = "张三"
        chatAvatarSeed = "seed-9"
        chatNoticeAcceptedVersion = "v3"
        chatRemoteChecked = true
        chatRemoteEnabled = false
        chatLastSentAt = 123L
        backupDeviceId = "backup-dev-4"
        hadPersistedConfig = true
        onboardingHintShown = true
        lastNotifiedUpdateVersion = "9.9.9"
        fxRatesJson = "{\"USD\":7.1}"
        fxRatesUpdatedAt = 987L
        breadthSnapshotJson = "{}"
        breadthSnapshotTime = 111L
        sentimentJson = "{}"
        sentimentDate = "2026-12-18"
        turnoverHistoryJson = "[]"
    }

    @Test
    fun fullRoundTripRestoresAllSections() {
        val src = richState()
        val encoded = BackupPayloadCodec.encode(src, BackupPayloadCodec.SECTION_KEYS, "1.27.1", 123456789L)
        val parsed = JSONObject(encoded.toString())
        assertEquals(BackupPayloadCodec.SECTION_KEYS, BackupPayloadCodec.presentSections(parsed))

        val target = StockliteState().apply {
            backupDeviceId = "target-backup-dev"
            deepseekApiKey = "target-key"
            chatUsername = "target-user"
        }
        val applied = BackupPayloadCodec.applyTo(target, parsed)
        assertEquals(BackupPayloadCodec.SECTION_KEYS.toSet(), applied)

        // 关键字段逐项核对
        assertEquals("EN", target.language)
        assertEquals("CUSTOM", target.colorScheme)
        assertEquals("#123456", target.customUpColor)
        assertEquals("ABBREV", target.stealthMode)
        assertEquals(180, target.columnWidths.single().width)
        assertEquals(10, target.refreshIntervalStock)
        assertEquals("贵州茅台", target.stocks.single().name)
        assertEquals("茅台", target.stocks.single().alias)
        assertEquals(listOf("g1", "g2"), target.stocks.single().groupIds)
        assertEquals(1500.5, target.stocks.single().costPrice, 0.0)
        assertEquals(100.0, target.stocks.single().snapshotQty, 0.0)
        assertEquals("核心", target.stockGroups.single().name)
        assertEquals(listOf("s1"), target.stockGroups.single().memberOrder)
        assertEquals("建仓", target.tradeRecords.single().note)
        assertEquals("110011", target.funds.single().code)
        assertEquals("IF2601", target.futures.single().symbol)
        assertEquals("BTC_USDT", target.cryptos.single().symbol)
        assertEquals("DILUTED", target.costBasisMode)
        assertEquals(0.025, target.tradeFeeProfiles.single().commissionPercent, 0.0)
        assertEquals("ABOVE", target.priceAlerts.single().alertType)
        assertEquals(
            listOf(
                StatusBarCarouselData.KIND_STOCK to "sh600519",
                StatusBarCarouselData.KIND_FUTURE to "IF2601",
                StatusBarCarouselData.KIND_GLOBAL to "sh000001"
            ),
            target.statusBarCarouselItems.map { it.kind to it.symbol }
        )
        assertEquals(listOf(901L, 902L, 903L), target.statusBarCarouselItems.map { it.createdAt })
        assertEquals(true, target.sealAlertHoldingOnly)
        assertEquals(true, target.enableChatPanel)
        assertEquals("deepseek-reasoner", target.deepseekModel)
        assertEquals(2048, target.aiMaxTokens)
        assertEquals(listOf("sh000001", "usDJI"), target.globalIndexOrder)
        assertEquals("上证", target.globalIndexAliases["sh000001"])
        assertEquals("2026-12-01", target.ipoNotifiedDates["301234"])
        assertEquals(0.82, target.forecastHistory[0].actualPct, 0.0)
        assertTrue(target.forecastHistory[0].settled)
        assertEquals("MANUAL", target.fxMode)
        assertEquals(7.25, target.fxManualUsdCny, 0.0)
        assertFalse(target.fxEnabled)

        // 再编码一次应与原始 payload 完全等价（证明所有映射字段都恢复到位）
        val reencoded = BackupPayloadCodec.encode(target, BackupPayloadCodec.SECTION_KEYS, "1.27.1", 123456789L)
        assertTrue("re-encoded payload differs from original", encoded.similar(reencoded))
    }

    @Test
    fun sensitiveAndLocalFieldsNeverLeaveDeviceOrGetOverwritten() {
        val src = richState()
        val encoded = BackupPayloadCodec.encode(src, BackupPayloadCodec.SECTION_KEYS, "1.27.1", 1L)
        val text = encoded.toString()
        for (secret in secrets) {
            assertFalse("backup must not contain '$secret'", text.contains(secret))
        }
        val sections = encoded.getJSONObject("sections")
        assertFalse(sections.getJSONObject("ai").has("deepseekApiKey"))
        assertFalse(sections.getJSONObject("ai").has("aiTavilyApiKey"))
        for (sec in BackupPayloadCodec.SECTION_KEYS) {
            val o = sections.getJSONObject(sec)
            assertFalse(o.has("backupDeviceId"))
            assertFalse(o.has("feedbackDeviceId"))
            assertFalse(o.has("usageStatsDeviceId"))
            assertFalse(o.has("chatDeviceId"))
            assertFalse(o.has("fxRatesJson"))
            assertFalse(o.has("breadthSnapshotJson"))
            assertFalse(o.has("sentimentJson"))
            assertFalse(o.has("turnoverHistoryJson"))
        }

        val target = StockliteState().apply {
            deepseekApiKey = "target-key"
            aiTavilyApiKey = "target-tavily"
            backupDeviceId = "target-backup-dev"
            feedbackDeviceId = "target-fb-dev"
            usageStatsDeviceId = "target-usage-dev"
            chatDeviceId = "target-chat-dev"
            chatUsername = "target-user"
            chatAvatarSeed = "target-seed"
            chatLastSentAt = 42L
            hadPersistedConfig = true
            onboardingHintShown = true
            lastNotifiedUpdateVersion = "1.0.0"
            enableUsageStats = true
            fxRatesJson = "TARGET_FX"
            fxRatesUpdatedAt = 1L
            breadthSnapshotJson = "TARGET_BREADTH"
            breadthSnapshotTime = 2L
            sentimentJson = "TARGET_SENTIMENT"
            sentimentDate = "2026-01-01"
            turnoverHistoryJson = "TARGET_TURNOVER"
        }
        BackupPayloadCodec.applyTo(target, JSONObject(text))
        assertEquals("target-key", target.deepseekApiKey)
        assertEquals("target-tavily", target.aiTavilyApiKey)
        assertEquals("target-backup-dev", target.backupDeviceId)
        assertEquals("target-fb-dev", target.feedbackDeviceId)
        assertEquals("target-usage-dev", target.usageStatsDeviceId)
        assertEquals("target-chat-dev", target.chatDeviceId)
        assertEquals("target-user", target.chatUsername)
        assertEquals("target-seed", target.chatAvatarSeed)
        assertEquals(42L, target.chatLastSentAt)
        assertEquals("1.0.0", target.lastNotifiedUpdateVersion)
        assertTrue(target.enableUsageStats)
        assertEquals("TARGET_FX", target.fxRatesJson)
        assertEquals("TARGET_BREADTH", target.breadthSnapshotJson)
        assertEquals("TARGET_SENTIMENT", target.sentimentJson)
        assertEquals("TARGET_TURNOVER", target.turnoverHistoryJson)
    }

    @Test
    fun versionAndFormatValidation() {
        assertReason(Reason.INVALID_FORMAT) { BackupPayloadCodec.validate(JSONObject("""{"sections":{"ui":{}}}""")) }
        assertReason(Reason.INVALID_FORMAT) { BackupPayloadCodec.validate(JSONObject("""{"schemaVersion":0,"sections":{"ui":{}}}""")) }
        assertReason(Reason.UNSUPPORTED_VERSION) { BackupPayloadCodec.validate(JSONObject("""{"schemaVersion":2,"sections":{"ui":{}}}""")) }
        assertReason(Reason.INVALID_FORMAT) { BackupPayloadCodec.validate(JSONObject("""{"schemaVersion":1}""")) }
        assertReason(Reason.INVALID_FORMAT) { BackupPayloadCodec.validate(JSONObject("""{"schemaVersion":1,"sections":{"bogus":{}}}""")) }
    }

    @Test
    fun partialRestoreOnlyOverwritesPresentSections() {
        val src = richState()
        val payload = JSONObject(BackupPayloadCodec.encode(
            src, listOf(BackupPayloadCodec.SECTION_UI, BackupPayloadCodec.SECTION_FX), "1.27.1", 1L
        ).toString())
        val target = StockliteState().apply {
            language = "ZH"
            enablePriceAlerts = true
            fxEnabled = true
            stocks = mutableListOf(StockData().apply { id = "keep"; symbol = "sz000001"; name = "平安银行" })
            priceAlerts = mutableListOf(PriceAlertData().apply { id = "keep-alert" })
        }
        val applied = BackupPayloadCodec.applyTo(target, payload)
        assertEquals(setOf(BackupPayloadCodec.SECTION_UI, BackupPayloadCodec.SECTION_FX), applied)
        assertEquals("EN", target.language)
        assertFalse(target.fxEnabled)
        // 未包含的大项保持原样
        assertEquals("平安银行", target.stocks.single().name)
        assertTrue(target.enablePriceAlerts)
        assertEquals("keep-alert", target.priceAlerts.single().id)
    }

    @Test
    fun nanForecastFieldsSurviveJsonRoundTrip() {
        val src = richState()
        val encoded = BackupPayloadCodec.encode(src, listOf(BackupPayloadCodec.SECTION_MARKET), "1.27.1", 1L)
        val parsed = JSONObject(encoded.toString())
        val target = StockliteState()
        BackupPayloadCodec.applyTo(target, parsed)
        assertEquals(2, target.forecastHistory.size)
        val pending = target.forecastHistory[1]
        assertTrue(pending.actualPct.isNaN())
        assertTrue(pending.gapPct.isNaN())
        assertTrue(pending.openPct.isNaN())
        assertEquals("2026-12-19", pending.date)
        assertEquals("BEAR", pending.direction)
    }

    @Test
    fun malformedPayloadDoesNotPartiallyMutateTarget() {
        val target = StockliteState().apply {
            language = "ZH"
            stocks = mutableListOf(StockData().apply { id = "keep"; symbol = "sz000001"; name = "平安银行" })
            columnWidths = mutableListOf(ColumnWidthEntry().apply { key = "k"; width = 77 })
        }
        // holdings 合法但 ui.columnWidths 元素不是对象：整份应用必须在触碰真实状态前失败
        val bad = JSONObject(
            """{"schemaVersion":1,"sections":{""" +
                """"holdings":{"stocks":[{"id":"s9","symbol":"sh600000","name":"浦发银行"}]},""" +
                """"ui":{"language":"EN","columnWidths":["not-an-object"]}}}"""
        )
        try {
            BackupPayloadCodec.applyTo(target, bad)
            fail("expected parse failure")
        } catch (_: Exception) {
        }
        assertEquals("ZH", target.language)
        assertEquals("平安银行", target.stocks.single().name)
        assertEquals(77, target.columnWidths.single().width)
    }

    @Test
    fun legacyPayloadWithoutCarouselFieldKeepsExistingItems() {
        val target = StockliteState().apply {
            enablePortfolioStatusBar = false
            statusBarCarouselItems = mutableListOf(StatusBarCarouselData().apply {
                kind = StatusBarCarouselData.KIND_STOCK; symbol = "sz000001"; createdAt = 5L
            })
        }
        val payload = JSONObject(
            """{"schemaVersion":1,"sections":{"features":{"enablePortfolioStatusBar":true}}}"""
        )
        BackupPayloadCodec.applyTo(target, payload)
        assertTrue(target.enablePortfolioStatusBar)
        assertEquals(
            listOf(StatusBarCarouselData.KIND_STOCK to "sz000001"),
            target.statusBarCarouselItems.map { it.kind to it.symbol }
        )
        assertEquals(5L, target.statusBarCarouselItems.single().createdAt)
    }

    @Test
    fun blankCarouselEntriesAreSkippedWhenRestoring() {
        val payload = JSONObject(
            """{"schemaVersion":1,"sections":{"features":{"statusBarCarouselItems":[""" +
                """{"kind":"STOCK","symbol":"sh600519","createdAt":1},""" +
                """{"kind":"","symbol":"sh600000"},""" +
                """{"kind":"FUTURE","symbol":""}]}}}"""
        )
        val target = StockliteState()
        BackupPayloadCodec.applyTo(target, payload)
        assertEquals(
            listOf(StatusBarCarouselData.KIND_STOCK to "sh600519"),
            target.statusBarCarouselItems.map { it.kind to it.symbol }
        )
        assertEquals(1L, target.statusBarCarouselItems.single().createdAt)
    }

    @Test
    fun legacyStockGroupIdFallsBackWhenGroupIdsMissing() {
        val payload = JSONObject(
            """{"schemaVersion":1,"sections":{"holdings":{"stocks":[{"id":"s1","symbol":"sh600000","name":"浦发银行","groupId":"g1"}]}}}"""
        )
        val target = StockliteState()
        val applied = BackupPayloadCodec.applyTo(target, payload)
        assertEquals(setOf(BackupPayloadCodec.SECTION_HOLDINGS), applied)
        val stock = target.stocks.single()
        assertEquals("g1", stock.groupId)
        assertEquals(listOf("g1"), stock.groupIds)
    }

    private fun assertReason(expected: Reason, block: () -> Unit) {
        try {
            block()
            fail("expected BackupFormatException($expected)")
        } catch (e: BackupFormatException) {
            assertEquals(expected, e.reason)
        }
    }
}
