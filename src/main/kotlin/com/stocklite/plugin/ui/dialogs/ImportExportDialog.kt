package com.stocklite.plugin.ui.dialogs

import com.intellij.openapi.ui.DialogWrapper
import com.stocklite.plugin.state.*
import com.stocklite.plugin.util.L10n
import org.json.JSONArray
import org.json.JSONObject
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.io.File
import javax.swing.*

class ImportExportDialog : DialogWrapper(true) {

    init {
        title = L10n.dlgExportTitle
        init()
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout(8, 8))
        panel.border = BorderFactory.createEmptyBorder(12, 12, 12, 12)

        val btnPanel = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4))
        val exportBtn = JButton(L10n.btnExportData)
        val importBtn = JButton(L10n.btnImportData)
        val statusLbl = JLabel("")

        exportBtn.addActionListener {
            val chooser = JFileChooser()
            chooser.selectedFile = File("stocklite_backup.json")
            if (chooser.showSaveDialog(contentPanel) == JFileChooser.APPROVE_OPTION) {
                try {
                    chooser.selectedFile.writeText(exportToJson())
                    statusLbl.text = "${L10n.dlgExportSuccess} ${chooser.selectedFile.absolutePath}"
                } catch (e: Exception) {
                    statusLbl.text = "Error: ${e.message}"
                }
            }
        }

        importBtn.addActionListener {
            val chooser = JFileChooser()
            if (chooser.showOpenDialog(contentPanel) == JFileChooser.APPROVE_OPTION) {
                try {
                    importFromJson(chooser.selectedFile.readText())
                    statusLbl.text = L10n.dlgImportSuccess
                } catch (e: Exception) {
                    statusLbl.text = L10n.dlgImportFailed
                }
            }
        }

        btnPanel.add(exportBtn); btnPanel.add(importBtn)
        panel.add(btnPanel, BorderLayout.NORTH)
        panel.add(statusLbl, BorderLayout.CENTER)
        return panel
    }

    override fun createActions() = arrayOf(okAction)

    // ── 导出 ───────────────────────────────────────────────────────────────

    private fun exportToJson(): String {
        val state = StockliteState.getInstance()
        val root  = JSONObject()

        root.put("version", "1.3.0")

        // ── 股票 ──
        root.put("stockGroups", JSONArray().also { arr ->
            state.stockGroups.forEach { g ->
                arr.put(JSONObject().apply {
                    put("id", g.id); put("name", g.name)
                    put("memberOrder", JSONArray().also { order -> g.memberOrder.forEach { order.put(it) } })
                })
            }
        })
        root.put("stocks", JSONArray().also { arr ->
            state.stocks.forEach { s ->
                arr.put(JSONObject().apply {
                    put("id", s.id)   // 保留原始 ID，交易记录的 stockId 引用依赖于此
                    put("symbol", s.symbol); put("name", s.name); put("alias", s.alias)
                    put("groupId", s.groupId); put("costPrice", s.costPrice)
                    put("groupIds", JSONArray().also { ids -> s.memberGroupIds().forEach { ids.put(it) } })
                    put("quantity", s.quantity); put("sortOrder", s.sortOrder)
                    put("createdAt", s.createdAt); put("updatedAt", s.updatedAt)
                    put("snapshotQty", s.snapshotQty)
                    put("snapshotCostPrice", s.snapshotCostPrice)
                })
            }
        })
        root.put("tradeRecords", JSONArray().also { arr ->
            state.tradeRecords.forEach { r ->
                arr.put(JSONObject().apply {
                    put("id", r.id); put("stockId", r.stockId)
                    put("symbol", r.symbol); put("stockName", r.stockName)
                    put("tradeType", r.tradeType); put("price", r.price)
                    put("quantity", r.quantity); put("note", r.note)
                    put("tradeAt", r.tradeAt); put("createdAt", r.createdAt)
                    put("currency", r.currency)   // 录入币种；旧备份无此字段按原币处理
                    put("inputPrice", r.inputPrice)
                    put("fxRate", r.fxRate)
                })
            }
        })

        // ── 基金 ──
        root.put("fundGroups", JSONArray().also { arr ->
            state.fundGroups.forEach { g ->
                arr.put(JSONObject().apply { put("id", g.id); put("name", g.name) })
            }
        })
        root.put("funds", JSONArray().also { arr ->
            state.funds.forEach { f ->
                arr.put(JSONObject().apply {
                    put("id", f.id)
                    put("code", f.code); put("name", f.name); put("alias", f.alias)
                    put("groupId", f.groupId); put("costNav", f.costNav)
                    put("shares", f.shares); put("sortOrder", f.sortOrder)
                    put("createdAt", f.createdAt)
                })
            }
        })

        // ── 期货 ──
        root.put("futureGroups", JSONArray().also { arr ->
            state.futureGroups.forEach { g ->
                arr.put(JSONObject().apply { put("id", g.id); put("name", g.name) })
            }
        })
        root.put("futures", JSONArray().also { arr ->
            state.futures.forEach { f ->
                arr.put(JSONObject().apply {
                    put("id", f.id)
                    put("symbol", f.symbol); put("name", f.name); put("alias", f.alias)
                    put("groupId", f.groupId); put("sortOrder", f.sortOrder)
                    put("createdAt", f.createdAt)
                })
            }
        })

        // ── 价格提醒 ──
        root.put("priceAlerts", JSONArray().also { arr ->
            state.priceAlerts.forEach { a ->
                arr.put(JSONObject().apply {
                    put("id", a.id); put("symbol", a.symbol); put("name", a.name)
                    put("targetPrice", a.targetPrice); put("alertType", a.alertType)
                    put("enabled", a.enabled); put("triggered", a.triggered)
                    put("createdAt", a.createdAt)
                })
            }
        })

        // ── 全球指数 ──
        root.put("globalIndexOrder", JSONArray().also { arr ->
            state.globalIndexOrder.forEach { arr.put(it) }
        })
        root.put("globalIndexAliases", JSONObject().apply {
            state.globalIndexAliases.forEach { (k, v) -> put(k, v) }
        })

        // ── 设置（不含 API Key 等敏感字段）──
        root.put("settings", JSONObject().apply {
            put("colorScheme",            state.colorScheme)
            put("deviationFollowsColor",  state.deviationFollowsColor)
            put("customUpColor",          state.customUpColor)
            put("customDownColor",        state.customDownColor)
            put("language",               state.language)
            put("refreshIntervalStock",   state.refreshIntervalStock)
            put("refreshIntervalFund",    state.refreshIntervalFund)
            put("refreshIntervalGlobal",  state.refreshIntervalGlobal)
            put("enablePriceAlerts",      state.enablePriceAlerts)
            put("enableFundNavAlert",     state.enableFundNavAlert)
            put("enablePortfolioStatusBar", state.enablePortfolioStatusBar)
            put("statusBarCarouselIntervalSec", state.effectiveCarouselIntervalSec())
            put("statusBarCarouselItems", JSONArray().also { arr ->
                state.statusBarCarouselItems.forEach { c ->
                    arr.put(JSONObject().apply {
                        put("kind", c.kind); put("symbol", c.symbol); put("createdAt", c.createdAt)
                    })
                }
            })
            put("enableFundPanel",        state.enableFundPanel)
            put("enableFuturePanel",      state.enableFuturePanel)
            put("enableGlobalPanel",      state.enableGlobalPanel)
            put("enableCryptoPanel",      state.enableCryptoPanel)
            put("enableSectorPanel",      state.enableSectorPanel)
            put("enableIpoPanel",         state.enableIpoPanel)
            put("enableUsMarketPanel",    state.enableUsMarketPanel)
            put("enableApiLogPanel",      state.enableApiLogPanel)
            put("enableAiAnalysisBar",    state.enableAiAnalysisBar)
            put("enableAiDeepAnalysis",   state.enableAiDeepAnalysis)
            put("stockVisibleColumns",    JSONArray().also { arr ->
                state.stockVisibleColumns.forEach { arr.put(it) }
            })
            put("fundVisibleColumns",     JSONArray().also { arr ->
                state.fundVisibleColumns.forEach { arr.put(it) }
            })
            put("columnSelectionV2",      state.columnSelectionV2)
            // 交易费用方案（费用为动态计算，随配置一起迁移）
            put("tradeFeeEnabled",        state.tradeFeeEnabled)
            put("tradeFeeProfiles", JSONArray().also { arr ->
                state.tradeFeeProfiles.forEach { p ->
                    arr.put(JSONObject().apply {
                        put("market",            p.market)
                        put("commissionPercent", p.commissionPercent)
                        put("minCommission",     p.minCommission)
                        put("stampDutyPercent",  p.stampDutyPercent)
                        put("transferPercent",   p.transferPercent)
                        put("regulatoryPercent", p.regulatoryPercent)
                    })
                }
            })
        })

        return root.toString(2)
    }

    // ── 导入 ───────────────────────────────────────────────────────────────

    private fun importFromJson(json: String) {
        val root  = JSONObject(json)
        val state = StockliteState.getInstance()
        state.mutation { applyImport(root, state) }
        state.notifyDataChanged()
        state.notifyCarouselChanged()
        state.notifyColumnSettingsChanged()
        state.notifyLanguageChanged()
        state.notifyRefreshIntervalChanged()
        state.notifyFeatureToggleChanged()
    }

    private fun applyImport(root: JSONObject, state: StockliteState) {
        fun newUuid() = java.util.UUID.randomUUID().toString()

        // ── 股票分组 ──
        root.optJSONArray("stockGroups")?.let { arr ->
            state.stockGroups.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                state.stockGroups.add(StockGroupData().apply {
                    id = o.optString("id", newUuid()); name = o.optString("name", "")
                    o.optJSONArray("memberOrder")?.let { order ->
                        memberOrder = (0 until order.length()).map { order.getString(it) }.toMutableList()
                    }
                })
            }
        }

        // ── 股票（保留原始 id，交易记录的 stockId 依赖此 id）──
        root.optJSONArray("stocks")?.let { arr ->
            state.stocks.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                state.stocks.add(StockData().apply {
                    id               = o.optString("id", newUuid())
                    symbol           = o.optString("symbol", "")
                    name             = o.optString("name", "")
                    alias            = o.optString("alias", "")
                    // 新备份带 groupIds；旧备份只有 groupId，按单分组回落
                    groupIds         = o.optJSONArray("groupIds")
                        ?.let { ids -> (0 until ids.length()).map { ids.getString(it) }.filter { it.isNotBlank() }.toMutableList() }
                        ?: ArrayList()
                    groupId          = groupIds.firstOrNull() ?: o.optString("groupId", "")
                    costPrice        = o.optDouble("costPrice", 0.0)
                    quantity         = o.optDouble("quantity", 0.0)
                    sortOrder        = o.optInt("sortOrder", i)
                    createdAt        = o.optLong("createdAt", 0L)
                    updatedAt        = o.optLong("updatedAt", 0L)
                    snapshotQty      = o.optDouble("snapshotQty", -1.0)
                    snapshotCostPrice = o.optDouble("snapshotCostPrice", 0.0)
                })
            }
        }

        // ── 交易记录 ──
        root.optJSONArray("tradeRecords")?.let { arr ->
            state.tradeRecords.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                state.tradeRecords.add(TradeRecordData().apply {
                    id        = o.optString("id", newUuid())
                    stockId   = o.optString("stockId", "")
                    symbol    = o.optString("symbol", "")
                    stockName = o.optString("stockName", "")
                    tradeType = o.optString("tradeType", "BUY")
                    price     = o.optDouble("price", 0.0)
                    quantity  = o.optDouble("quantity", 0.0)
                    note      = o.optString("note", "")
                    tradeAt   = o.optLong("tradeAt", 0L)
                    createdAt = o.optLong("createdAt", 0L)
                    currency  = o.optString("currency", "")
                    inputPrice = o.optDouble("inputPrice", 0.0)
                    fxRate    = o.optDouble("fxRate", 0.0)
                })
            }
        }

        // ── 基金分组 ──
        root.optJSONArray("fundGroups")?.let { arr ->
            state.fundGroups.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                state.fundGroups.add(FundGroupData().apply {
                    id = o.optString("id", newUuid()); name = o.optString("name", "")
                })
            }
        }

        // ── 基金 ──
        root.optJSONArray("funds")?.let { arr ->
            state.funds.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                state.funds.add(FundData().apply {
                    id        = o.optString("id", newUuid())
                    code      = o.optString("code", "")
                    name      = o.optString("name", "")
                    alias     = o.optString("alias", "")
                    groupId   = o.optString("groupId", "")
                    costNav   = o.optDouble("costNav", 0.0)
                    shares    = o.optDouble("shares", 0.0)
                    sortOrder = o.optInt("sortOrder", i)
                    createdAt = o.optLong("createdAt", 0L)
                })
            }
        }

        // ── 期货分组 ──
        root.optJSONArray("futureGroups")?.let { arr ->
            state.futureGroups.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                state.futureGroups.add(FutureGroupData().apply {
                    id = o.optString("id", newUuid()); name = o.optString("name", "")
                })
            }
        }

        // ── 期货 ──
        root.optJSONArray("futures")?.let { arr ->
            state.futures.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                state.futures.add(FutureData().apply {
                    id        = o.optString("id", newUuid())
                    symbol    = o.optString("symbol", "")
                    name      = o.optString("name", "")
                    alias     = o.optString("alias", "")
                    groupId   = o.optString("groupId", "")
                    sortOrder = o.optInt("sortOrder", i)
                    createdAt = o.optLong("createdAt", 0L)
                })
            }
        }

        // ── 价格提醒 ──
        root.optJSONArray("priceAlerts")?.let { arr ->
            state.priceAlerts.clear()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                state.priceAlerts.add(PriceAlertData().apply {
                    id          = o.optString("id", newUuid())
                    symbol      = o.optString("symbol", "")
                    name        = o.optString("name", "")
                    targetPrice = o.optDouble("targetPrice", 0.0)
                    alertType   = o.optString("alertType", "ABOVE")
                    enabled     = o.optBoolean("enabled", true)
                    triggered   = o.optBoolean("triggered", false)
                    createdAt   = o.optLong("createdAt", 0L)
                })
            }
        }

        // ── 全球指数 ──
        root.optJSONArray("globalIndexOrder")?.let { arr ->
            state.globalIndexOrder.clear()
            for (i in 0 until arr.length()) state.globalIndexOrder.add(arr.getString(i))
        }
        root.optJSONObject("globalIndexAliases")?.let { obj ->
            state.globalIndexAliases.clear()
            obj.keys().forEach { k -> state.globalIndexAliases[k] = obj.getString(k) }
        }

        // ── 设置 ──
        root.optJSONObject("settings")?.let { s ->
            if (s.has("colorScheme"))              state.colorScheme              = s.getString("colorScheme")
            if (s.has("deviationFollowsColor"))    state.deviationFollowsColor    = s.getBoolean("deviationFollowsColor")
            if (s.has("customUpColor"))            state.customUpColor            = s.getString("customUpColor")
            if (s.has("customDownColor"))          state.customDownColor          = s.getString("customDownColor")
            if (s.has("language"))                 state.language                 = s.getString("language")
            if (s.has("refreshIntervalStock"))     state.refreshIntervalStock     = s.getInt("refreshIntervalStock")
            if (s.has("refreshIntervalFund"))      state.refreshIntervalFund      = s.getInt("refreshIntervalFund")
            if (s.has("refreshIntervalGlobal"))    state.refreshIntervalGlobal    = s.getInt("refreshIntervalGlobal")
            if (s.has("enablePriceAlerts"))        state.enablePriceAlerts        = s.getBoolean("enablePriceAlerts")
            if (s.has("enableFundNavAlert"))       state.enableFundNavAlert       = s.getBoolean("enableFundNavAlert")
            if (s.has("enablePortfolioStatusBar")) state.enablePortfolioStatusBar = s.getBoolean("enablePortfolioStatusBar")
            if (s.has("statusBarCarouselIntervalSec"))
                state.statusBarCarouselIntervalSec = StockliteState.normalizeCarouselIntervalSec(
                    s.optInt("statusBarCarouselIntervalSec", state.statusBarCarouselIntervalSec)
                )
            s.optJSONArray("statusBarCarouselItems")?.let { arr ->
                val items = ArrayList<StatusBarCarouselData>()
                val validKinds = setOf(
                    StatusBarCarouselData.KIND_STOCK,
                    StatusBarCarouselData.KIND_FUTURE,
                    StatusBarCarouselData.KIND_GLOBAL
                )
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val kind = o.optString("kind", "")
                    val symbol = o.optString("symbol", "")
                    if (kind !in validKinds || symbol.isBlank()) continue
                    if (items.any { it.kind == kind && it.symbol == symbol }) continue
                    items.add(StatusBarCarouselData().apply {
                        this.kind = kind
                        this.symbol = symbol
                        createdAt = o.optLong("createdAt", 0L)
                    })
                }
                state.statusBarCarouselItems = items
            }
            if (s.has("enableFundPanel"))          state.enableFundPanel          = s.getBoolean("enableFundPanel")
            if (s.has("enableFuturePanel"))        state.enableFuturePanel        = s.getBoolean("enableFuturePanel")
            if (s.has("enableGlobalPanel"))        state.enableGlobalPanel        = s.getBoolean("enableGlobalPanel")
            if (s.has("enableCryptoPanel"))        state.enableCryptoPanel        = s.getBoolean("enableCryptoPanel")
            if (s.has("enableSectorPanel"))        state.enableSectorPanel        = s.getBoolean("enableSectorPanel")
            if (s.has("enableIpoPanel"))           state.enableIpoPanel           = s.getBoolean("enableIpoPanel")
            if (s.has("enableUsMarketPanel"))      state.enableUsMarketPanel      = s.getBoolean("enableUsMarketPanel")
            if (s.has("enableApiLogPanel"))        state.enableApiLogPanel        = s.getBoolean("enableApiLogPanel")
            if (s.has("enableAiAnalysisBar"))      state.enableAiAnalysisBar      = s.getBoolean("enableAiAnalysisBar")
            if (s.has("enableAiDeepAnalysis"))     state.enableAiDeepAnalysis     = s.getBoolean("enableAiDeepAnalysis")
            s.optJSONArray("stockVisibleColumns")?.let { arr ->
                state.stockVisibleColumns = (0 until arr.length()).map { arr.getString(it) }.toMutableList() as ArrayList
            }
            s.optJSONArray("fundVisibleColumns")?.let { arr ->
                state.fundVisibleColumns = (0 until arr.length()).map { arr.getString(it) }.toMutableList() as ArrayList
            }
            // 旧备份没有该字段：保持 false，导入后仍按旧版"固定列 + 可选列"合并
            if (s.has("columnSelectionV2")) state.columnSelectionV2 = s.getBoolean("columnSelectionV2")
            // 交易费用方案
            if (s.has("tradeFeeEnabled")) state.tradeFeeEnabled = s.getBoolean("tradeFeeEnabled")
            s.optJSONArray("tradeFeeProfiles")?.let { arr ->
                val profiles = ArrayList<TradeFeeProfileData>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    profiles.add(TradeFeeProfileData().apply {
                        market            = o.optString("market", "CN")
                        commissionPercent = o.optDouble("commissionPercent", 0.0)
                        minCommission     = o.optDouble("minCommission", 0.0)
                        stampDutyPercent  = o.optDouble("stampDutyPercent", 0.0)
                        transferPercent   = o.optDouble("transferPercent", 0.0)
                        regulatoryPercent = o.optDouble("regulatoryPercent", 0.0)
                    })
                }
                state.tradeFeeProfiles = profiles
            }
            // 费用方案随备份迁移后按新方案重算历史（嵌套事务直接执行，通知延迟到落盘后）
            if (s.has("tradeFeeEnabled") || s.has("tradeFeeProfiles")) {
                state.recalcAllFromTradeRecords()
            }
        }
    }
}
