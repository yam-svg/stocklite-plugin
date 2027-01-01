package com.stocklite.plugin.service

import com.stocklite.plugin.state.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 云端备份 payload 编解码（当前 schemaVersion = 2）。
 *
 * 大项与设置页标题分区一一对应（另含持仓数据、市场研判与其他偏好），勾选即整块同步；
 * 只按白名单大项序列化字段：AI 密钥（deepseekApiKey / aiTavilyApiKey）、本机身份
 * （反馈/统计/聊天/备份设备号等）、行情缓存与本机一次性标志永不出现在备份中。
 * 恢复时只整块替换 payload 中包含的大项，其余本机数据保持不变。
 *
 * 同时兼容 schemaVersion = 1 的旧版 7 分区 payload：解码时按字段迁移到新的大项。
 *
 * [applyTo] 只直接修改状态字段（不落盘、不广播），调用方需包在 `state.mutation {}` 中，
 * 恢复 holdings / trade_fee 后再调用 `state.recalcAllFromTradeRecords()`。
 */
object BackupPayloadCodec {

    const val SCHEMA_VERSION = 2

    const val SECTION_HOLDINGS = "holdings"
    const val SECTION_LANGUAGE = "language"
    const val SECTION_COLORS = "colors"
    const val SECTION_REFRESH = "refresh"
    const val SECTION_FEATURES = "features"
    const val SECTION_CAROUSEL = "carousel"
    const val SECTION_AI = "ai"
    const val SECTION_AI_ENHANCE = "ai_enhance"
    const val SECTION_STOCK_COLUMNS = "stock_columns"
    const val SECTION_FUND_COLUMNS = "fund_columns"
    const val SECTION_FX = "fx"
    const val SECTION_COST_BASIS = "cost_basis"
    const val SECTION_TRADE_FEE = "trade_fee"
    const val SECTION_MARKET = "market"
    const val SECTION_OTHER = "other"

    /** 大项顺序即 UI 展示顺序（与设置页标题顺序一致） */
    val SECTION_KEYS: List<String> = listOf(
        SECTION_HOLDINGS,
        SECTION_LANGUAGE,
        SECTION_COLORS,
        SECTION_REFRESH,
        SECTION_FEATURES,
        SECTION_CAROUSEL,
        SECTION_AI,
        SECTION_AI_ENHANCE,
        SECTION_STOCK_COLUMNS,
        SECTION_FUND_COLUMNS,
        SECTION_FX,
        SECTION_COST_BASIS,
        SECTION_TRADE_FEE,
        SECTION_MARKET,
        SECTION_OTHER
    )

    /** 旧版（schemaVersion = 1）大项 key，仅用于旧备份解码迁移 */
    private val LEGACY_SECTION_KEYS = listOf("holdings", "alerts", "ui", "features", "ai", "market", "fx")

    private val CAROUSEL_KINDS = setOf(
        StatusBarCarouselData.KIND_STOCK,
        StatusBarCarouselData.KIND_FUTURE,
        StatusBarCarouselData.KIND_GLOBAL
    )

    enum class Reason { INVALID_FORMAT, UNSUPPORTED_VERSION }

    class BackupFormatException(val reason: Reason, message: String = "") : Exception(message)

    // ── 编码 ──

    fun encode(
        state: StockliteState,
        sections: Collection<String>,
        pluginVersion: String,
        exportedAt: Long = System.currentTimeMillis()
    ): JSONObject {
        val selected = SECTION_KEYS.filter { it in sections }
        val sec = JSONObject()
        for (key in selected) sec.put(key, encodeSection(state, key))
        return JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("pluginVersion", pluginVersion)
            .put("exportedAt", exportedAt)
            .put("sections", sec)
    }

    private fun encodeSection(s: StockliteState, key: String): JSONObject = when (key) {
        SECTION_HOLDINGS -> encodeHoldings(s)
        SECTION_LANGUAGE -> JSONObject().put("language", s.language)
        SECTION_COLORS -> JSONObject().apply {
            put("colorScheme", s.colorScheme)
            put("deviationFollowsColor", s.deviationFollowsColor)
            put("customUpColor", s.customUpColor)
            put("customDownColor", s.customDownColor)
        }
        SECTION_REFRESH -> JSONObject().apply {
            put("refreshIntervalStock", s.refreshIntervalStock)
            put("refreshIntervalFund", s.refreshIntervalFund)
            put("refreshIntervalGlobal", s.refreshIntervalGlobal)
            put("refreshIntervalCrypto", s.refreshIntervalCrypto)
            put("refreshIntervalBook", s.refreshIntervalBook)
        }
        SECTION_FEATURES -> encodeFeatures(s)
        SECTION_CAROUSEL -> JSONObject().apply {
            put("statusBarCarouselItems", carouselArray(s))
            put("statusBarCarouselIntervalSec", s.effectiveCarouselIntervalSec())
        }
        SECTION_AI -> JSONObject().put("deepseekModel", s.deepseekModel)
        SECTION_AI_ENHANCE -> JSONObject().apply {
            put("aiInjectRealTimeData", s.aiInjectRealTimeData)
            put("aiEnableWebSearch", s.aiEnableWebSearch)
            put("aiWebSearchMaxRounds", s.aiWebSearchMaxRounds)
            put("aiEnableDeepReasoning", s.aiEnableDeepReasoning)
        }
        SECTION_STOCK_COLUMNS -> JSONObject().apply {
            put("stockVisibleColumns", jsonArray(s.stockVisibleColumns))
            put("columnSelectionV2", s.columnSelectionV2)
            put("showStockCodeInName", s.showStockCodeInName)
            put("stockColumnOrder", jsonArray(s.stockColumnOrder))
            put("columnWidths", widthsArray(s) { it.startsWith("stock.") })
        }
        SECTION_FUND_COLUMNS -> JSONObject().apply {
            put("fundVisibleColumns", jsonArray(s.fundVisibleColumns))
            put("columnSelectionV2", s.columnSelectionV2)
            put("columnWidths", widthsArray(s) { it.startsWith("fund.") })
        }
        SECTION_FX -> encodeFx(s)
        SECTION_COST_BASIS -> JSONObject().put("costBasisMode", s.costBasisMode)
        SECTION_TRADE_FEE -> JSONObject().apply {
            put("tradeFeeEnabled", s.tradeFeeEnabled)
            put("tradeFeeProfiles", tradeFeeProfilesArray(s))
        }
        SECTION_MARKET -> encodeMarket(s)
        SECTION_OTHER -> JSONObject().apply {
            put("expandedBookIds", jsonArray(s.expandedBookIds))
            put("columnWidths", widthsArray(s) { !it.startsWith("stock.") && !it.startsWith("fund.") })
        }
        else -> JSONObject()
    }

    private fun encodeHoldings(s: StockliteState): JSONObject = JSONObject().apply {
        put("stockGroups", JSONArray().also { arr ->
            s.stockGroups.forEach { g ->
                arr.put(JSONObject().apply {
                    put("id", g.id); put("name", g.name); put("createdAt", g.createdAt)
                    put("memberOrder", jsonArray(g.memberOrder))
                })
            }
        })
        put("stocks", JSONArray().also { arr ->
            s.stocks.forEach { x ->
                arr.put(JSONObject().apply {
                    put("id", x.id); put("symbol", x.symbol); put("name", x.name); put("alias", x.alias)
                    put("groupId", x.groupId); put("groupIds", jsonArray(x.memberGroupIds()))
                    put("costPrice", x.costPrice); put("quantity", x.quantity)
                    put("sortOrder", x.sortOrder); put("createdAt", x.createdAt)
                    put("updatedAt", x.updatedAt); put("snapshotQty", x.snapshotQty)
                    put("snapshotCostPrice", x.snapshotCostPrice)
                })
            }
        })
        put("tradeRecords", JSONArray().also { arr ->
            s.tradeRecords.forEach { r ->
                arr.put(JSONObject().apply {
                    put("id", r.id); put("stockId", r.stockId)
                    put("symbol", r.symbol); put("stockName", r.stockName)
                    put("tradeType", r.tradeType); put("price", r.price); put("quantity", r.quantity)
                    put("note", r.note); put("tradeAt", r.tradeAt); put("createdAt", r.createdAt)
                    put("currency", r.currency); put("inputPrice", r.inputPrice); put("fxRate", r.fxRate)
                })
            }
        })
        put("fundGroups", JSONArray().also { arr ->
            s.fundGroups.forEach { g ->
                arr.put(JSONObject().apply { put("id", g.id); put("name", g.name); put("createdAt", g.createdAt) })
            }
        })
        put("funds", JSONArray().also { arr ->
            s.funds.forEach { f ->
                arr.put(JSONObject().apply {
                    put("id", f.id); put("code", f.code); put("name", f.name); put("alias", f.alias)
                    put("groupId", f.groupId); put("costNav", f.costNav); put("shares", f.shares)
                    put("sortOrder", f.sortOrder); put("createdAt", f.createdAt)
                })
            }
        })
        put("futureGroups", JSONArray().also { arr ->
            s.futureGroups.forEach { g ->
                arr.put(JSONObject().apply { put("id", g.id); put("name", g.name); put("createdAt", g.createdAt) })
            }
        })
        put("futures", JSONArray().also { arr ->
            s.futures.forEach { f ->
                arr.put(JSONObject().apply {
                    put("id", f.id); put("symbol", f.symbol); put("name", f.name); put("alias", f.alias)
                    put("groupId", f.groupId); put("sortOrder", f.sortOrder); put("createdAt", f.createdAt)
                })
            }
        })
        put("cryptoGroups", JSONArray().also { arr ->
            s.cryptoGroups.forEach { g ->
                arr.put(JSONObject().apply { put("id", g.id); put("name", g.name); put("createdAt", g.createdAt) })
            }
        })
        put("cryptos", JSONArray().also { arr ->
            s.cryptos.forEach { c ->
                arr.put(JSONObject().apply {
                    put("id", c.id); put("symbol", c.symbol); put("name", c.name); put("alias", c.alias)
                    put("groupId", c.groupId); put("sortOrder", c.sortOrder); put("createdAt", c.createdAt)
                })
            }
        })
        put("stocksDefaultsSeeded", s.stocksDefaultsSeeded)
        put("fundsDefaultsSeeded", s.fundsDefaultsSeeded)
        put("futuresDefaultsSeeded", s.futuresDefaultsSeeded)
        put("cryptoDefaultsSeeded", s.cryptoDefaultsSeeded)
    }

    private fun encodeFeatures(s: StockliteState): JSONObject = JSONObject().apply {
        put("priceAlerts", JSONArray().also { arr ->
            s.priceAlerts.forEach { a ->
                arr.put(JSONObject().apply {
                    put("id", a.id); put("symbol", a.symbol); put("name", a.name)
                    put("targetPrice", a.targetPrice); put("alertType", a.alertType)
                    put("enabled", a.enabled); put("triggered", a.triggered); put("createdAt", a.createdAt)
                })
            }
        })
        // 提醒通知
        put("enablePriceAlerts", s.enablePriceAlerts)
        put("enableFundNavAlert", s.enableFundNavAlert)
        put("enableSealLots", s.enableSealLots)
        put("enableSealShrinkAlert", s.enableSealShrinkAlert)
        put("sealAlertHoldingOnly", s.sealAlertHoldingOnly)
        put("enableUpdateNotify", s.enableUpdateNotify)
        // 行情显示
        put("enablePortfolioStatusBar", s.enablePortfolioStatusBar)
        put("enableChartMA", s.enableChartMA)
        put("enableChartVolume", s.enableChartVolume)
        put("enableChartZeroLine", s.enableChartZeroLine)
        put("enableChartIntradayAvg", s.enableChartIntradayAvg)
        put("showTradeMarkers", s.showTradeMarkers)
        // 行情面板
        put("enableFundPanel", s.enableFundPanel)
        put("enableFuturePanel", s.enableFuturePanel)
        put("enableGlobalPanel", s.enableGlobalPanel)
        put("enableUsMarketPanel", s.enableUsMarketPanel)
        put("enableApiLogPanel", s.enableApiLogPanel)
        put("enableIpoPanel", s.enableIpoPanel)
        put("enableCryptoPanel", s.enableCryptoPanel)
        put("enableSectorPanel", s.enableSectorPanel)
        put("enableShortTermPanel", s.enableShortTermPanel)
        put("enableShortTermAi", s.enableShortTermAi)
        put("enableChatPanel", s.enableChatPanel)
        put("enableChatMessageNotify", s.enableChatMessageNotify)
        // 隐秘模式
        put("stealthMode", s.stealthMode)
        put("stealthUiText", s.stealthUiText)
        put("stealthRenameEnabled", s.stealthRenameEnabled)
        put("stealthDisplayName", s.stealthDisplayName)
        // AI 分析入口
        put("enableAiAnalysisBar", s.enableAiAnalysisBar)
        put("enableAiDeepAnalysis", s.enableAiDeepAnalysis)
    }

    private fun encodeMarket(s: StockliteState): JSONObject = JSONObject().apply {
        put("globalIndexOrder", jsonArray(s.globalIndexOrder))
        put("hiddenGlobalIndexes", jsonArray(s.hiddenGlobalIndexes))
        put("enabledOptionalIndexes", jsonArray(s.enabledOptionalIndexes))
        put("globalIndexAliases", jsonObject(s.globalIndexAliases))
        put("ipoAppliedCodes", jsonArray(s.ipoAppliedCodes))
        put("ipoNotifiedDates", jsonObject(s.ipoNotifiedDates))
        put("forecastHistory", JSONArray().also { arr ->
            s.forecastHistory.forEach { r ->
                arr.put(JSONObject().apply {
                    put("date", r.date); putFinite("score", r.score); put("direction", r.direction)
                    put("generatedAt", r.generatedAt)
                    putFinite("actualPct", r.actualPct)
                    put("settled", r.settled); put("correct", r.correct); put("kind", r.kind)
                    putFinite("gapPct", r.gapPct); putFinite("openPct", r.openPct)
                    put("openHit", r.openHit); put("factorsJson", r.factorsJson); put("finalized", r.finalized)
                })
            }
        })
    }

    private fun encodeFx(s: StockliteState): JSONObject = JSONObject().apply {
        put("fxEnabled", s.fxEnabled)
        put("fxMode", s.fxMode)
        put("fxRateBasis", s.fxRateBasis)
        put("fxManualUsdCny", s.fxManualUsdCny)
        put("fxManualHkdCny", s.fxManualHkdCny)
    }

    private fun carouselArray(s: StockliteState): JSONArray = JSONArray().also { arr ->
        s.statusBarCarouselItems.forEach { c ->
            arr.put(JSONObject().apply {
                put("kind", c.kind); put("symbol", c.symbol); put("createdAt", c.createdAt)
            })
        }
    }

    private fun widthsArray(s: StockliteState, predicate: (String) -> Boolean): JSONArray =
        JSONArray().also { arr ->
            s.columnWidths.forEach { w ->
                if (predicate(w.key)) {
                    arr.put(JSONObject().apply { put("key", w.key); put("width", w.width) })
                }
            }
        }

    private fun tradeFeeProfilesArray(s: StockliteState): JSONArray = JSONArray().also { arr ->
        s.tradeFeeProfiles.forEach { p ->
            arr.put(JSONObject().apply {
                put("market", p.market)
                put("commissionPercent", p.commissionPercent)
                put("minCommission", p.minCommission)
                put("stampDutyPercent", p.stampDutyPercent)
                put("transferPercent", p.transferPercent)
                put("regulatoryPercent", p.regulatoryPercent)
            })
        }
    }

    // ── 校验与恢复 ──

    fun validate(root: JSONObject) {
        val version = root.optInt("schemaVersion", -1)
        if (version < 1) throw BackupFormatException(Reason.INVALID_FORMAT, "missing schemaVersion")
        if (version > SCHEMA_VERSION) {
            throw BackupFormatException(Reason.UNSUPPORTED_VERSION, "schemaVersion=$version")
        }
        if (root.optJSONObject("sections") == null) {
            throw BackupFormatException(Reason.INVALID_FORMAT, "missing sections")
        }
        val sections = effectiveSections(root)
        if (SECTION_KEYS.none { sections.optJSONObject(it) != null }) {
            throw BackupFormatException(Reason.INVALID_FORMAT, "no known sections")
        }
        // 在临时状态上完整解析一遍，畸形内容在用户确认前即判为格式无效
        try {
            applySections(StockliteState(), root)
        } catch (e: BackupFormatException) {
            throw e
        } catch (e: Exception) {
            throw BackupFormatException(Reason.INVALID_FORMAT, e.message ?: "invalid payload")
        }
    }

    /** payload 中包含且本版本认识的大项 key（按固定顺序）；旧版 payload 按迁移后的新大项返回 */
    fun presentSections(root: JSONObject): List<String> {
        val effective = try {
            effectiveSections(root)
        } catch (_: Exception) {
            return emptyList()
        }
        return SECTION_KEYS.filter { effective.optJSONObject(it) != null }
    }

    /**
     * 把 payload 中包含的大项应用到 [state]（仅直接改字段，不落盘、不广播）。
     * 先在临时状态上完整解析一遍，任何格式异常都在触碰真实状态前抛出。
     * @return 实际应用的大项集合
     */
    fun applyTo(state: StockliteState, root: JSONObject): Set<String> {
        validate(root)
        return applySections(state, root)
    }

    private fun applySections(s: StockliteState, root: JSONObject): Set<String> {
        val sections = effectiveSections(root)
        val applied = LinkedHashSet<String>()
        for (key in SECTION_KEYS) {
            val sec = sections.optJSONObject(key) ?: continue
            when (key) {
                SECTION_HOLDINGS -> applyHoldings(s, sec)
                SECTION_LANGUAGE -> applyLanguage(s, sec)
                SECTION_COLORS -> applyColors(s, sec)
                SECTION_REFRESH -> applyRefresh(s, sec)
                SECTION_FEATURES -> applyFeatures(s, sec)
                SECTION_CAROUSEL -> applyCarousel(s, sec)
                SECTION_AI -> applyAi(s, sec)
                SECTION_AI_ENHANCE -> applyAiEnhance(s, sec)
                SECTION_STOCK_COLUMNS -> applyStockColumns(s, sec)
                SECTION_FUND_COLUMNS -> applyFundColumns(s, sec)
                SECTION_FX -> applyFx(s, sec)
                SECTION_COST_BASIS -> applyCostBasis(s, sec)
                SECTION_TRADE_FEE -> applyTradeFee(s, sec)
                SECTION_MARKET -> applyMarket(s, sec)
                SECTION_OTHER -> applyOther(s, sec)
                else -> continue
            }
            applied.add(key)
        }
        return applied
    }

    /** 返回按新大项整理后的 sections 对象；旧版 payload 在这里完成字段迁移 */
    private fun effectiveSections(root: JSONObject): JSONObject {
        val sections = root.optJSONObject("sections")
            ?: throw BackupFormatException(Reason.INVALID_FORMAT, "missing sections")
        if (root.optInt("schemaVersion", -1) > 1) return sections
        return try {
            migrateV1Sections(sections)
        } catch (e: BackupFormatException) {
            throw e
        } catch (e: Exception) {
            throw BackupFormatException(Reason.INVALID_FORMAT, e.message ?: "invalid legacy payload")
        }
    }

    // ── 旧版 v1 字段迁移 ──

    private fun migrateV1Sections(sections: JSONObject): JSONObject {
        val out = JSONObject()
        for (legacyKey in LEGACY_SECTION_KEYS) {
            val sec = sections.optJSONObject(legacyKey) ?: continue
            when (legacyKey) {
                "holdings" -> {
                    copyFields(sec, out, SECTION_HOLDINGS,
                        skip = setOf("tradeFeeEnabled", "tradeFeeProfiles", "costBasisMode"))
                    if (sec.has("tradeFeeEnabled")) sectionOut(out, SECTION_TRADE_FEE).put("tradeFeeEnabled", sec.opt("tradeFeeEnabled"))
                    if (sec.has("tradeFeeProfiles")) sectionOut(out, SECTION_TRADE_FEE).put("tradeFeeProfiles", sec.opt("tradeFeeProfiles"))
                    if (sec.has("costBasisMode")) sectionOut(out, SECTION_COST_BASIS).put("costBasisMode", sec.opt("costBasisMode"))
                }
                "alerts" -> copyFields(sec, out, SECTION_FEATURES)
                "ui" -> migrateV1Ui(sec, out)
                "features" -> {
                    copyFields(sec, out, SECTION_FEATURES, skip = setOf("statusBarCarouselItems"))
                    if (sec.has("statusBarCarouselItems")) {
                        sectionOut(out, SECTION_CAROUSEL).put("statusBarCarouselItems", sec.opt("statusBarCarouselItems"))
                    }
                }
                "ai" -> {
                    if (sec.has("deepseekModel")) sectionOut(out, SECTION_AI).put("deepseekModel", sec.opt("deepseekModel"))
                    for (f in listOf("aiInjectRealTimeData", "aiEnableWebSearch", "aiWebSearchMaxRounds",
                        "aiEnableDeepReasoning")) {
                        if (sec.has(f)) sectionOut(out, SECTION_AI_ENHANCE).put(f, sec.opt(f))
                    }
                    for (f in listOf("enableAiAnalysisBar", "enableAiDeepAnalysis")) {
                        if (sec.has(f)) sectionOut(out, SECTION_FEATURES).put(f, sec.opt(f))
                    }
                }
                "market" -> copyFields(sec, out, SECTION_MARKET)
                "fx" -> copyFields(sec, out, SECTION_FX)
            }
        }
        return out
    }

    private fun migrateV1Ui(sec: JSONObject, out: JSONObject) {
        val targets = mapOf(
            "language" to SECTION_LANGUAGE,
            "colorScheme" to SECTION_COLORS,
            "customUpColor" to SECTION_COLORS,
            "customDownColor" to SECTION_COLORS,
            "refreshIntervalStock" to SECTION_REFRESH,
            "refreshIntervalFund" to SECTION_REFRESH,
            "refreshIntervalGlobal" to SECTION_REFRESH,
            "refreshIntervalCrypto" to SECTION_REFRESH,
            "refreshIntervalBook" to SECTION_REFRESH,
            "stealthMode" to SECTION_FEATURES,
            "stealthUiText" to SECTION_FEATURES,
            "stealthRenameEnabled" to SECTION_FEATURES,
            "stealthDisplayName" to SECTION_FEATURES,
            "stockVisibleColumns" to SECTION_STOCK_COLUMNS,
            "showStockCodeInName" to SECTION_STOCK_COLUMNS,
            "stockColumnOrder" to SECTION_STOCK_COLUMNS,
            "fundVisibleColumns" to SECTION_FUND_COLUMNS,
            "expandedBookIds" to SECTION_OTHER
        )
        for ((field, target) in targets) {
            if (sec.has(field)) sectionOut(out, target).put(field, sec.opt(field))
        }
        if (sec.has("columnSelectionV2")) {
            val v = sec.opt("columnSelectionV2")
            sectionOut(out, SECTION_STOCK_COLUMNS).put("columnSelectionV2", v)
            sectionOut(out, SECTION_FUND_COLUMNS).put("columnSelectionV2", v)
        }
        val widths = sec.optJSONArray("columnWidths") ?: return
        if (widths.length() == 0) {
            val empty = JSONArray()
            sectionOut(out, SECTION_STOCK_COLUMNS).put("columnWidths", empty)
            sectionOut(out, SECTION_FUND_COLUMNS).put("columnWidths", JSONArray())
            sectionOut(out, SECTION_OTHER).put("columnWidths", JSONArray())
            return
        }
        val stockWidths = JSONArray()
        val fundWidths = JSONArray()
        val otherWidths = JSONArray()
        for (i in 0 until widths.length()) {
            val item = widths.getJSONObject(i)
            val key = item.optString("key", "")
            when {
                key.startsWith("stock.") -> stockWidths.put(item)
                key.startsWith("fund.") -> fundWidths.put(item)
                else -> otherWidths.put(item)
            }
        }
        sectionOut(out, SECTION_STOCK_COLUMNS).put("columnWidths", stockWidths)
        sectionOut(out, SECTION_FUND_COLUMNS).put("columnWidths", fundWidths)
        sectionOut(out, SECTION_OTHER).put("columnWidths", otherWidths)
    }

    private fun sectionOut(out: JSONObject, key: String): JSONObject =
        out.optJSONObject(key) ?: JSONObject().also { out.put(key, it) }

    private fun copyFields(
        from: JSONObject,
        out: JSONObject,
        targetKey: String,
        skip: Set<String> = emptySet()
    ) {
        val keys = from.keys()
        while (keys.hasNext()) {
            val field = keys.next()
            if (field in skip) continue
            sectionOut(out, targetKey).put(field, from.opt(field))
        }
    }

    // ── 各新大项应用 ──

    private fun applyHoldings(s: StockliteState, o: JSONObject) {
        o.optJSONArray("stockGroups")?.let { arr ->
            val list = ArrayList<StockGroupData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(StockGroupData().apply {
                    id = x.optString("id", newUuid())
                    name = x.optString("name", "")
                    createdAt = x.optLong("createdAt", 0L)
                    memberOrder = readStringList(x.optJSONArray("memberOrder"))
                })
            }
            s.stockGroups = list
        }
        o.optJSONArray("stocks")?.let { arr ->
            val list = ArrayList<StockData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(StockData().apply {
                    id = x.optString("id", newUuid())
                    symbol = x.optString("symbol", "")
                    name = x.optString("name", "")
                    alias = x.optString("alias", "")
                    val single = x.optString("groupId", "")
                    val gids = readStringList(x.optJSONArray("groupIds")).filter { it.isNotBlank() }
                    groupIds = (if (gids.isNotEmpty()) gids else listOf(single).filter { it.isNotBlank() }).toMutableList()
                    groupId = groupIds.firstOrNull() ?: single
                    costPrice = x.optDouble("costPrice", 0.0)
                    quantity = x.optDouble("quantity", 0.0)
                    sortOrder = x.optInt("sortOrder", i)
                    createdAt = x.optLong("createdAt", 0L)
                    updatedAt = x.optLong("updatedAt", 0L)
                    snapshotQty = x.optDouble("snapshotQty", -1.0)
                    snapshotCostPrice = x.optDouble("snapshotCostPrice", 0.0)
                })
            }
            s.stocks = list
        }
        o.optJSONArray("tradeRecords")?.let { arr ->
            val list = ArrayList<TradeRecordData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(TradeRecordData().apply {
                    id = x.optString("id", newUuid())
                    stockId = x.optString("stockId", "")
                    symbol = x.optString("symbol", "")
                    stockName = x.optString("stockName", "")
                    tradeType = x.optString("tradeType", "BUY")
                    price = x.optDouble("price", 0.0)
                    quantity = x.optDouble("quantity", 0.0)
                    note = x.optString("note", "")
                    tradeAt = x.optLong("tradeAt", 0L)
                    createdAt = x.optLong("createdAt", 0L)
                    currency = x.optString("currency", "")
                    inputPrice = x.optDouble("inputPrice", 0.0)
                    fxRate = x.optDouble("fxRate", 0.0)
                })
            }
            s.tradeRecords = list
        }
        o.optJSONArray("fundGroups")?.let { arr ->
            val list = ArrayList<FundGroupData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(FundGroupData().apply {
                    id = x.optString("id", newUuid())
                    name = x.optString("name", "")
                    createdAt = x.optLong("createdAt", 0L)
                })
            }
            s.fundGroups = list
        }
        o.optJSONArray("funds")?.let { arr ->
            val list = ArrayList<FundData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(FundData().apply {
                    id = x.optString("id", newUuid())
                    code = x.optString("code", "")
                    name = x.optString("name", "")
                    alias = x.optString("alias", "")
                    groupId = x.optString("groupId", "")
                    costNav = x.optDouble("costNav", 0.0)
                    shares = x.optDouble("shares", 0.0)
                    sortOrder = x.optInt("sortOrder", i)
                    createdAt = x.optLong("createdAt", 0L)
                })
            }
            s.funds = list
        }
        o.optJSONArray("futureGroups")?.let { arr ->
            val list = ArrayList<FutureGroupData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(FutureGroupData().apply {
                    id = x.optString("id", newUuid())
                    name = x.optString("name", "")
                    createdAt = x.optLong("createdAt", 0L)
                })
            }
            s.futureGroups = list
        }
        o.optJSONArray("futures")?.let { arr ->
            val list = ArrayList<FutureData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(FutureData().apply {
                    id = x.optString("id", newUuid())
                    symbol = x.optString("symbol", "")
                    name = x.optString("name", "")
                    alias = x.optString("alias", "")
                    groupId = x.optString("groupId", "")
                    sortOrder = x.optInt("sortOrder", i)
                    createdAt = x.optLong("createdAt", 0L)
                })
            }
            s.futures = list
        }
        o.optJSONArray("cryptoGroups")?.let { arr ->
            val list = ArrayList<CryptoGroupData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(CryptoGroupData().apply {
                    id = x.optString("id", newUuid())
                    name = x.optString("name", "")
                    createdAt = x.optLong("createdAt", 0L)
                })
            }
            s.cryptoGroups = list
        }
        o.optJSONArray("cryptos")?.let { arr ->
            val list = ArrayList<CryptoData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(CryptoData().apply {
                    id = x.optString("id", newUuid())
                    symbol = x.optString("symbol", "")
                    name = x.optString("name", "")
                    alias = x.optString("alias", "")
                    groupId = x.optString("groupId", "")
                    sortOrder = x.optInt("sortOrder", i)
                    createdAt = x.optLong("createdAt", 0L)
                })
            }
            s.cryptos = list
        }
        s.stocksDefaultsSeeded = o.boolOr("stocksDefaultsSeeded", s.stocksDefaultsSeeded)
        s.fundsDefaultsSeeded = o.boolOr("fundsDefaultsSeeded", s.fundsDefaultsSeeded)
        s.futuresDefaultsSeeded = o.boolOr("futuresDefaultsSeeded", s.futuresDefaultsSeeded)
        s.cryptoDefaultsSeeded = o.boolOr("cryptoDefaultsSeeded", s.cryptoDefaultsSeeded)
    }

    private fun applyLanguage(s: StockliteState, o: JSONObject) {
        s.language = o.stringOr("language", s.language)
    }

    private fun applyColors(s: StockliteState, o: JSONObject) {
        s.colorScheme = o.stringOr("colorScheme", s.colorScheme)
        s.deviationFollowsColor = o.boolOr("deviationFollowsColor", s.deviationFollowsColor)
        s.customUpColor = o.stringOr("customUpColor", s.customUpColor)
        s.customDownColor = o.stringOr("customDownColor", s.customDownColor)
    }

    private fun applyRefresh(s: StockliteState, o: JSONObject) {
        s.refreshIntervalStock = o.intOr("refreshIntervalStock", s.refreshIntervalStock)
        s.refreshIntervalFund = o.intOr("refreshIntervalFund", s.refreshIntervalFund)
        s.refreshIntervalGlobal = o.intOr("refreshIntervalGlobal", s.refreshIntervalGlobal)
        s.refreshIntervalCrypto = o.intOr("refreshIntervalCrypto", s.refreshIntervalCrypto)
        s.refreshIntervalBook = o.intOr("refreshIntervalBook", s.refreshIntervalBook)
    }

    private fun applyFeatures(s: StockliteState, o: JSONObject) {
        o.optJSONArray("priceAlerts")?.let { arr ->
            val list = ArrayList<PriceAlertData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(PriceAlertData().apply {
                    id = x.optString("id", newUuid())
                    symbol = x.optString("symbol", "")
                    name = x.optString("name", "")
                    targetPrice = x.optDouble("targetPrice", 0.0)
                    alertType = x.optString("alertType", "ABOVE")
                    enabled = x.optBoolean("enabled", true)
                    triggered = x.optBoolean("triggered", false)
                    createdAt = x.optLong("createdAt", 0L)
                })
            }
            s.priceAlerts = list
        }
        s.enablePriceAlerts = o.boolOr("enablePriceAlerts", s.enablePriceAlerts)
        s.enableFundNavAlert = o.boolOr("enableFundNavAlert", s.enableFundNavAlert)
        s.enableSealLots = o.boolOr("enableSealLots", s.enableSealLots)
        s.enableSealShrinkAlert = o.boolOr("enableSealShrinkAlert", s.enableSealShrinkAlert)
        s.sealAlertHoldingOnly = o.boolOr("sealAlertHoldingOnly", s.sealAlertHoldingOnly)
        s.enableUpdateNotify = o.boolOr("enableUpdateNotify", s.enableUpdateNotify)
        s.enablePortfolioStatusBar = o.boolOr("enablePortfolioStatusBar", s.enablePortfolioStatusBar)
        s.enableChartMA = o.boolOr("enableChartMA", s.enableChartMA)
        s.enableChartVolume = o.boolOr("enableChartVolume", s.enableChartVolume)
        s.enableChartZeroLine = o.boolOr("enableChartZeroLine", s.enableChartZeroLine)
        s.enableChartIntradayAvg = o.boolOr("enableChartIntradayAvg", s.enableChartIntradayAvg)
        s.showTradeMarkers = o.boolOr("showTradeMarkers", s.showTradeMarkers)
        s.enableFundPanel = o.boolOr("enableFundPanel", s.enableFundPanel)
        s.enableFuturePanel = o.boolOr("enableFuturePanel", s.enableFuturePanel)
        s.enableGlobalPanel = o.boolOr("enableGlobalPanel", s.enableGlobalPanel)
        s.enableUsMarketPanel = o.boolOr("enableUsMarketPanel", s.enableUsMarketPanel)
        s.enableApiLogPanel = o.boolOr("enableApiLogPanel", s.enableApiLogPanel)
        s.enableIpoPanel = o.boolOr("enableIpoPanel", s.enableIpoPanel)
        s.enableCryptoPanel = o.boolOr("enableCryptoPanel", s.enableCryptoPanel)
        s.enableSectorPanel = o.boolOr("enableSectorPanel", s.enableSectorPanel)
        s.enableShortTermPanel = o.boolOr("enableShortTermPanel", s.enableShortTermPanel)
        s.enableShortTermAi = o.boolOr("enableShortTermAi", s.enableShortTermAi)
        s.enableChatPanel = o.boolOr("enableChatPanel", s.enableChatPanel)
        s.enableChatMessageNotify = o.boolOr("enableChatMessageNotify", s.enableChatMessageNotify)
        s.stealthMode = o.stringOr("stealthMode", s.stealthMode)
        s.stealthUiText = o.boolOr("stealthUiText", s.stealthUiText)
        s.stealthRenameEnabled = o.boolOr("stealthRenameEnabled", s.stealthRenameEnabled)
        s.stealthDisplayName = o.stringOr("stealthDisplayName", s.stealthDisplayName)
        s.enableAiAnalysisBar = o.boolOr("enableAiAnalysisBar", s.enableAiAnalysisBar)
        s.enableAiDeepAnalysis = o.boolOr("enableAiDeepAnalysis", s.enableAiDeepAnalysis)
    }

    private fun applyCarousel(s: StockliteState, o: JSONObject) {
        o.optJSONArray("statusBarCarouselItems")?.let { arr ->
            val list = ArrayList<StatusBarCarouselData>()
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                val kind = x.optString("kind", "")
                val symbol = x.optString("symbol", "")
                if (kind !in CAROUSEL_KINDS || symbol.isBlank()) continue
                if (!seen.add("$kind:$symbol")) continue
                list.add(StatusBarCarouselData().apply {
                    this.kind = kind
                    this.symbol = symbol
                    createdAt = x.optLong("createdAt", 0L)
                })
            }
            s.statusBarCarouselItems = list
        }
        s.statusBarCarouselIntervalSec = StockliteState.normalizeCarouselIntervalSec(
            o.intOr("statusBarCarouselIntervalSec", s.statusBarCarouselIntervalSec)
        )
    }

    private fun applyAi(s: StockliteState, o: JSONObject) {
        s.deepseekModel = o.stringOr("deepseekModel", s.deepseekModel)
    }

    private fun applyAiEnhance(s: StockliteState, o: JSONObject) {
        s.aiInjectRealTimeData = o.boolOr("aiInjectRealTimeData", s.aiInjectRealTimeData)
        s.aiEnableWebSearch = o.boolOr("aiEnableWebSearch", s.aiEnableWebSearch)
        s.aiWebSearchMaxRounds = o.intOr("aiWebSearchMaxRounds", s.aiWebSearchMaxRounds)
        s.aiEnableDeepReasoning = o.boolOr("aiEnableDeepReasoning", s.aiEnableDeepReasoning)
    }

    private fun applyStockColumns(s: StockliteState, o: JSONObject) {
        o.optJSONArray("stockVisibleColumns")?.let { s.stockVisibleColumns = readStringList(it) }
        s.columnSelectionV2 = o.boolOr("columnSelectionV2", s.columnSelectionV2)
        s.showStockCodeInName = o.boolOr("showStockCodeInName", s.showStockCodeInName)
        o.optJSONArray("stockColumnOrder")?.let { s.stockColumnOrder = readStringList(it) }
        replaceWidths(s, o) { it.startsWith("stock.") }
    }

    private fun applyFundColumns(s: StockliteState, o: JSONObject) {
        o.optJSONArray("fundVisibleColumns")?.let { s.fundVisibleColumns = readStringList(it) }
        s.columnSelectionV2 = o.boolOr("columnSelectionV2", s.columnSelectionV2)
        replaceWidths(s, o) { it.startsWith("fund.") }
    }

    private fun applyFx(s: StockliteState, o: JSONObject) {
        s.fxEnabled = o.boolOr("fxEnabled", s.fxEnabled)
        s.fxMode = o.stringOr("fxMode", s.fxMode)
        s.fxRateBasis = o.stringOr("fxRateBasis", s.fxRateBasis)
        s.fxManualUsdCny = o.doubleOr("fxManualUsdCny", s.fxManualUsdCny)
        s.fxManualHkdCny = o.doubleOr("fxManualHkdCny", s.fxManualHkdCny)
    }

    private fun applyCostBasis(s: StockliteState, o: JSONObject) {
        s.costBasisMode = o.stringOr("costBasisMode", s.costBasisMode)
    }

    private fun applyTradeFee(s: StockliteState, o: JSONObject) {
        s.tradeFeeEnabled = o.boolOr("tradeFeeEnabled", s.tradeFeeEnabled)
        o.optJSONArray("tradeFeeProfiles")?.let { arr ->
            val list = ArrayList<TradeFeeProfileData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(TradeFeeProfileData().apply {
                    market = x.optString("market", "CN")
                    commissionPercent = x.optDouble("commissionPercent", 0.0)
                    minCommission = x.optDouble("minCommission", 0.0)
                    stampDutyPercent = x.optDouble("stampDutyPercent", 0.0)
                    transferPercent = x.optDouble("transferPercent", 0.0)
                    regulatoryPercent = x.optDouble("regulatoryPercent", 0.0)
                })
            }
            s.tradeFeeProfiles = list
        }
    }

    private fun applyMarket(s: StockliteState, o: JSONObject) {
        o.optJSONArray("globalIndexOrder")?.let { s.globalIndexOrder = readStringList(it) }
        o.optJSONArray("hiddenGlobalIndexes")?.let { s.hiddenGlobalIndexes = readStringList(it) }
        o.optJSONArray("enabledOptionalIndexes")?.let { s.enabledOptionalIndexes = readStringList(it) }
        o.optJSONObject("globalIndexAliases")?.let { s.globalIndexAliases = readStringMap(it) }
        o.optJSONArray("ipoAppliedCodes")?.let { s.ipoAppliedCodes = readStringList(it) }
        o.optJSONObject("ipoNotifiedDates")?.let { s.ipoNotifiedDates = readStringMap(it) }
        o.optJSONArray("forecastHistory")?.let { arr ->
            val list = ArrayList<ForecastRecordData>()
            for (i in 0 until arr.length()) {
                val x = arr.getJSONObject(i)
                list.add(ForecastRecordData().apply {
                    date = x.optString("date", "")
                    score = x.optDouble("score", 0.0)
                    direction = x.optString("direction", "")
                    generatedAt = x.optString("generatedAt", "")
                    actualPct = x.optDouble("actualPct", Double.NaN)
                    settled = x.optBoolean("settled", false)
                    correct = x.optBoolean("correct", false)
                    kind = x.optString("kind", "")
                    gapPct = x.optDouble("gapPct", Double.NaN)
                    openPct = x.optDouble("openPct", Double.NaN)
                    openHit = x.optBoolean("openHit", false)
                    factorsJson = x.optString("factorsJson", "")
                    finalized = x.optBoolean("finalized", false)
                })
            }
            s.forecastHistory = list
        }
    }

    private fun applyOther(s: StockliteState, o: JSONObject) {
        o.optJSONArray("expandedBookIds")?.let { s.expandedBookIds = readStringList(it) }
        replaceWidths(s, o) { !it.startsWith("stock.") && !it.startsWith("fund.") }
    }

    private fun replaceWidths(s: StockliteState, o: JSONObject, predicate: (String) -> Boolean) {
        val arr = o.optJSONArray("columnWidths") ?: return
        val incoming = ArrayList<ColumnWidthEntry>()
        for (i in 0 until arr.length()) {
            val x = arr.getJSONObject(i)
            incoming.add(ColumnWidthEntry().apply {
                key = x.optString("key", "")
                width = x.optInt("width", 80)
            })
        }
        val kept = ArrayList<ColumnWidthEntry>()
        for (w in s.columnWidths) if (!predicate(w.key)) kept.add(w)
        kept.addAll(incoming)
        s.columnWidths = kept
    }

    // ── 辅助 ──

    private fun newUuid(): String = UUID.randomUUID().toString()

    private fun jsonArray(values: Collection<String>): JSONArray =
        JSONArray().also { arr -> values.forEach { arr.put(it) } }

    private fun jsonObject(map: Map<String, String>): JSONObject =
        JSONObject().also { obj -> map.forEach { (k, v) -> obj.put(k, v) } }

    /** JSON 不允许 NaN/Infinity：非有限数写为 null，读取时回落到 NaN */
    private fun JSONObject.putFinite(key: String, value: Double) {
        if (value.isFinite()) put(key, value) else put(key, JSONObject.NULL)
    }

    private fun readStringList(arr: JSONArray?): ArrayList<String> {
        val out = ArrayList<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (!arr.isNull(i)) out.add(arr.optString(i, ""))
            }
        }
        return out
    }

    private fun readStringMap(obj: JSONObject): HashMap<String, String> {
        val out = HashMap<String, String>()
        obj.keys().forEach { k -> if (!obj.isNull(k)) out[k] = obj.optString(k, "") }
        return out
    }

    private fun JSONObject.boolOr(key: String, fallback: Boolean): Boolean =
        if (has(key)) optBoolean(key, fallback) else fallback

    private fun JSONObject.intOr(key: String, fallback: Int): Int =
        if (has(key)) optInt(key, fallback) else fallback

    private fun JSONObject.doubleOr(key: String, fallback: Double): Double =
        if (has(key)) optDouble(key, fallback) else fallback

    private fun JSONObject.stringOr(key: String, fallback: String): String =
        if (has(key)) optString(key, fallback) else fallback
}
