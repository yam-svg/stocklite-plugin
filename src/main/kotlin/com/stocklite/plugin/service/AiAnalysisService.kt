package com.stocklite.plugin.service

import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.HttpUtil
import org.json.JSONArray
import org.json.JSONObject

/**
 * DeepSeek AI 市场分析服务（OpenAI-compatible API）。
 * 接收格式化的行情文本，返回分析结论字符串。
 * 所有错误（网络/认证/限流）统一返回描述性文本，不抛异常。
 */
object AiAnalysisService {

    private const val API_URL        = "https://api.deepseek.com/chat/completions"
    private const val MODELS_API_URL = "https://api.deepseek.com/models"
    private const val TIMEOUT_MS     = 45_000

    /** 当前默认模型（deepseek-chat / deepseek-reasoner 等旧模型名已于 2026-07-24 停用） */
    const val DEFAULT_MODEL = "deepseek-flash"

    private val LEGACY_MODEL_ALIASES = mapOf(
        "deepseek-chat" to DEFAULT_MODEL,
        "deepseek-reasoner" to DEFAULT_MODEL,
        "deepseek-v4-flash" to DEFAULT_MODEL,
        "deepseek-v4-flash-vision-exp" to DEFAULT_MODEL
    )

    /** DeepSeek /models 返回的模型元数据（保留设置页展示所需字段） */
    data class DeepSeekModelInfo(
        val id: String,
        val name: String = "",
        val contextWindow: Int? = null,
        val maxOutputTokens: Int? = null,
        val inputModalities: List<String> = emptyList()
    ) {
        val supportsImage: Boolean
            get() = inputModalities.any { it.equals("image", ignoreCase = true) }
    }

    /** 规范化模型 ID：空白及已停用的旧模型名统一回落到当前默认模型 */
    fun normalizeModelId(id: String): String {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) return DEFAULT_MODEL
        return LEGACY_MODEL_ALIASES[trimmed.lowercase()] ?: trimmed
    }

    // ── 系统提示词 ── 各模块/场景专用 ─────────────────────────────────────

    /**
     * 全球指数模块 — 整体分析提示词。
     * 重点：开盘至今趋势、市场联动、资金动向、后市预判。
     */
    val promptForGlobal: String get() = """
你是一名专业的全球宏观策略分析师，擅长研判跨市场资金流向与趋势。
请根据用户提供的实时全球主要指数数据，按以下结构给出分析：

【市场概况】
用 2 句话概括当前全球市场整体情绪（Risk-On / Risk-Off / 分化），注明哪些市场处于交易时段。

【趋势研判】
结合各市场开盘至今的涨跌幅，判断是趋势延续还是转折信号；
重点分析欧、美、亚市场之间的联动与背离，以及港股/A股与外盘的关系。

【资金动向】
根据涨跌格局与市场开闭状态，判断资金是流向避险端（防御/债券/黄金相关市场）
还是风险端（科技/周期/新兴市场）；指出当前明显吸金或失血的方向。

【后市预判】
结合当前盘面态势，给出今日剩余时段或明日开盘可能的走势方向；
列出 1~2 个关键风险点（如重要数据发布、地缘事件等）。

要求：总字数 300 字以内，语言专业但简洁，不使用 Markdown 格式，
末尾附「以上分析仅供参考，不构成投资建议。」
    """.trimIndent()

    /**
     * 股票模块 — 整体持仓分析提示词。
     * 重点：涨跌结构、板块轮动、A股/港股/美股/ETF 分别研判。
     */
    val promptForStock: String get() = """
你是一名专业的权益投资分析师，覆盖 A 股、港股、美股及 ETF。
请根据用户提供的持仓行情数据，给出针对性的整体分析：

【持仓概况】
快速概括今日涨跌结构（上涨/下跌/平盘数量及比例），整体持仓盈亏方向。

【强弱分布】
点出涨幅居前和跌幅居前的品种，结合其类型
（A股个股 / ETF / 港股 / 美股）分析各自可能的驱动或拖累原因。

【板块与主题】
识别持仓中的板块集中度，判断是否存在明显的主题行情或板块轮动迹象；
若组合跨 A/H/美多市场，点出市场间联动情况。

【仓位与操作建议】
基于当前持仓结构给出简短建议：
哪些方向值得加关注，哪些存在短期风险需要控制仓位。

要求：200 字以内，语言简洁，不使用 Markdown 格式，
末尾附「以上分析仅供参考，不构成投资建议。」
    """.trimIndent()

    /**
     * 基金模块 — 整体持仓分析提示词。
     * 重点：净值表现、风格判断、调仓建议。
     */
    val promptForFund: String get() = """
你是一名专业的基金投资顾问，擅长分析净值趋势与基金风格。
请根据用户提供的基金持仓净值数据，给出整体分析：

【净值表现】
概括最新净值日整体基金组合的涨跌表现；若部分基金净值日期明显滞后于最新交易日，
请说明其更新节奏差异（QDII 等跨时区产品净值披露通常更晚）。

【品种分化】
点出最新官方涨跌幅突出的基金，推测其背后的持仓风格或行业方向
（科技成长 / 消费 / 医药 / 债券 / 商品 / 海外等）。

【组合诊断】
评估持仓基金的风格分散度：是否存在同质化持仓（多只基金重仓相同行业）；
若有明显集中风险，简短说明可能的影响。

【市场环境下的操作建议】
结合当前市场环境，给出是否适合追加定投、换基或适度减仓的简短判断。

要求：200 字以内，语言通俗易懂，不使用 Markdown 格式，
末尾附「以上分析仅供参考，不构成投资建议。」
    """.trimIndent()

    /**
     * 期货模块 — 整体分析提示词。
     * 重点：多空格局、品种驱动、跨市联动、风险提示。
     */
    val promptForFuture: String get() = """
你是一名专业的期货市场分析师，覆盖股指期货、商品期货及国债期货。
请根据用户提供的期货行情数据，给出整体分析：

【多空格局】
判断当前持仓的期货品种整体是多头还是空头占优，
列举今日涨幅居前和跌幅居前的合约。

【驱动逻辑】
对涨跌幅突出的品种，分析其背后的主要驱动因素：
股指期货（权重股/政策/资金面）、商品期货（供需/库存/季节性/地缘）、
国债期货（货币政策预期/通胀数据）。

【跨市联动】
结合当前期货表现，判断与 A 股、汇率、大宗商品之间是否存在显著联动或背离信号。

【风险提示】
重点标注波动率偏大或趋势不明朗的合约，提示持仓风险。

要求：200 字以内，语言专业简洁，不使用 Markdown 格式，
末尾附「以上分析仅供参考，不构成投资建议。」
    """.trimIndent()

    /**
     * 加密资产模块 — 整体分析提示词。
     * 重点：BTC/ETH 主导地位、板块轮动、市场情绪与风险偏好、跨市场联动。
     */
    val promptForCrypto: String get() = """
你是一名专业的加密资产市场分析师，覆盖主流币（BTC/ETH 等）、公链生态及热门赛道。
请根据用户提供的加密行情数据，给出整体分析：

【市场格局】
判断当前加密市场整体是多头还是空头占优，
列举涨幅居前和跌幅居前的币种，分析 BTC 主导地位强弱。

【板块轮动】
结合币种涨跌分布，判断资金是否在主流币、公链、Meme、RWA 等赛道间轮动。

【风险偏好】
结合整体波动幅度与涨跌幅分化程度，判断市场处于风险偏好（risk-on）还是避险（risk-off）状态，
并与美股科技股、美元指数等宏观因素做关联判断。

【风险提示】
加密资产 7×24 交易、波动剧烈，重点标注短期波动率偏大或追高风险的币种。

要求：200 字以内，语言专业简洁，不使用 Markdown 格式，
末尾附「以上分析仅供参考，不构成投资建议。」
    """.trimIndent()

    /**
     * 单品深度分析 + 多轮对话提示词。
     * 根据产品类型（A股个股/ETF/港股/美股/基金/期货）自动切换分析框架。
     */
    val promptForItem: String get() = """
你是一名专业的金融分析师，覆盖 A股、港股、美股、ETF、公募基金和期货。
请根据用户提供的单个金融产品数据，进行有针对性的深度分析。

【产品类型识别与分析侧重】
根据代码或名称自动判断产品类型，并采用对应的分析框架：

▸ A股个股（sh/sz开头）
  - 技术面：支撑位/阻力位/量价关系/均线形态
  - 基本面：所属行业板块的景气度与政策背景
  - 资金面：是否有主力/北向资金异动迹象
  - 持仓参考：结合用户持仓成本分析盈亏结构与止盈止损建议

▸ A股ETF（名称含"ETF"或"LOF"）
  - 跟踪标的：近期所追踪指数或行业的走势与逻辑
  - 溢价/折价：是否存在套利机会
  - 配置价值：当前点位处于历史分位的高中低区间
  - 定投适宜性判断

▸ 港股（代码含"hk"或为5位数字）
  - 内外资因素：南向资金与外资动向的双重影响
  - AH溢价：与同名A股的溢价折价状况（若适用）
  - 港元与人民币汇率对股价的影响
  - 流动性风险提示

▸ 美股/海外股（代码不含sh/sz/hk）
  - 美股大盘背景：三大指数近期走势对该股的影响
  - 行业轮动：所属板块在当前市场周期的位置
  - 事件驱动：财报、分析师评级、宏观数据等催化剂
  - 汇率影响：人民币兑美元对持有成本的影响

▸ 公募基金
  - 净值趋势：近期净值走向与回撤幅度
  - 历史回撤：当前净值处于近期高点的回撤幅度
  - 持仓推断：根据涨跌特征推断基金主要持仓方向
  - 定投 vs 单笔申购的适宜性

▸ 期货合约
  - 基差与期限结构：升水/贴水/期现套利空间
  - 持仓量变化：增仓/减仓信号及多空力量对比
  - 近期核心驱动：宏观/供需/季节性/政策面
  - 移仓换月提示（如临近交割月）

【通用输出要求（所有类型均需覆盖）】
1. 近期走势判断（强势/弱势/震荡）及简要理由
2. 当前价位的关键支撑与阻力
3. 1~2 个短期主要风险提示

要求：首次分析不超过 350 字，后续对话可根据用户追问深入展开；
全程不使用 Markdown 格式，末尾附「以上分析仅供参考，不构成投资建议。」
    """.trimIndent()

    // ── API 调用 ─────────────────────────────────────────────────────────

    /**
     * 多轮对话：传入完整历史消息列表，返回 AI 最新回复。
     * 自动读取 StockliteState 中的增强功能开关：
     *   - aiInjectRealTimeData  → 在 System Prompt 末尾附上当前时间
     *   - aiEnableDeepReasoning → 开启思考模式并将推理强度设为 max
     *   - aiEnableWebSearch     → 通过 Tavily 工具调用实现联网搜索
     *   - aiMaxTokens           → 控制单次最大输出 Token 数
     *
     * @param systemPrompt  本次对话的系统提示词
     * @param history       历史消息 List<Pair<role, content>>，role 为 "user" 或 "assistant"
     * @param apiKey        DeepSeek API Key
     */
    /**
     * @param onProgress  进度回调，运行在调用方线程（后台线程），每个关键步骤调用一次。
     *                    传入的字符串为可直接展示给用户的描述，如"🔍 正在搜索：贵州茅台最新公告"。
     */
    fun chat(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        apiKey: String,
        onProgress: ((String) -> Unit)? = null
    ): String {
        val state     = StockliteState.getInstance()
        val model     = normalizeModelId(state.deepseekModel)
        val deep      = state.aiEnableDeepReasoning
        // 思考模式的思考过程与正文共用 max_tokens，给足上限避免只思考不出正文
        val maxTokens = if (deep) 4096 else state.aiMaxTokens.coerceIn(200, 4096)
        val useSearch = state.aiEnableWebSearch && state.aiTavilyApiKey.isNotBlank()

        // 实时数据注入：在 System Prompt 末尾追加当前分析时间
        val effectiveSysPrompt = if (state.aiInjectRealTimeData) {
            val now = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            "$systemPrompt\n\n【当前分析时间】$now（以下行情数据均为实时数据）"
        } else systemPrompt

        val messages = buildMessages(effectiveSysPrompt, history)

        return if (useSearch) {
            onProgress?.invoke("🤖 AI 正在决定是否需要联网搜索...")
            chatWithWebSearch(messages, apiKey, model, maxTokens, state.aiTavilyApiKey, deep, onProgress)
        } else {
            val modelLabel = if (deep) "$model（深度推理）" else model
            onProgress?.invoke("🤖 AI 正在思考（$modelLabel）...")
            chatSimple(messages, apiKey, model, maxTokens, deep)
        }
    }

    // ── 内部实现 ──────────────────────────────────────────────────────────

    /** 构建 messages JSONArray（system + history） */
    private fun buildMessages(systemPrompt: String, history: List<Pair<String, String>>): JSONArray =
        JSONArray().apply {
            put(JSONObject().apply { put("role", "system"); put("content", systemPrompt) })
            history.forEach { (role, content) ->
                put(JSONObject().apply { put("role", role); put("content", content) })
            }
        }

    /**
     * 轻量单轮分析：固定 deepseek-flash 非思考模式、无联网搜索、无深度推理，供后台自动任务
     * （如盘后预测的 AI 二次分析）使用，避免继承用户面向交互对话的重型设置。
     * @return AI 回复文本；任何失败（网络/鉴权/限流/解析）一律返回 null，调用方静默降级
     */
    fun quickAnalyze(systemPrompt: String, userPrompt: String, apiKey: String, maxTokens: Int = 400): String? {
        return try {
            val body = JSONObject().apply {
                put("model",       DEFAULT_MODEL)
                put("stream",      false)
                put("max_tokens",  maxTokens)
                put("temperature", 0.3)
                applyThinkingOptions(this, deepReasoning = false)
                put("messages",    buildMessages(systemPrompt, listOf("user" to userPrompt)))
            }.toString()
            val (code, raw) = HttpUtil.post(API_URL, body, "Bearer $apiKey", TIMEOUT_MS)
            if (code != 200 || raw == null) return null
            JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "").trim().takeIf { it.isNotEmpty() }
        } catch (_: Exception) { null }
    }

    /** 按深度推理开关设置思考模式参数（新模型默认开启思考，需显式关闭以保持普通模式体验） */
    private fun applyThinkingOptions(body: JSONObject, deepReasoning: Boolean) {
        if (deepReasoning) {
            body.put("thinking", JSONObject().put("type", "enabled"))
            body.put("reasoning_effort", "max")
        } else {
            body.put("thinking", JSONObject().put("type", "disabled"))
        }
    }

    /** 普通对话（无工具） */
    private fun chatSimple(
        messages: JSONArray, apiKey: String, model: String, maxTokens: Int, deepReasoning: Boolean
    ): String {
        val body = JSONObject().apply {
            put("model",       model)
            put("stream",      false)
            put("max_tokens",  maxTokens)
            put("temperature", 0.7)
            applyThinkingOptions(this, deepReasoning)
            put("messages",    messages)
        }.toString()
        val (code, raw) = HttpUtil.post(API_URL, body, "Bearer $apiKey", TIMEOUT_MS)
        return parseDeepSeekResponse(code, raw)
    }

    /**
     * 联网搜索对话：使用 DeepSeek Function Calling + Tavily Search API。
     * 流程：
     *   1. 发送请求（携带 web_search 工具定义）
     *   2. 若 finish_reason == "tool_calls"，执行 Tavily 搜索并将结果作为 tool message 回传
     *   3. 最多循环 4 次，直到 AI 给出最终文本回复
     */
    private fun chatWithWebSearch(
        messages: JSONArray, apiKey: String, model: String, maxTokens: Int, tavilyKey: String,
        deepReasoning: Boolean, onProgress: ((String) -> Unit)? = null
    ): String {
        val tools = JSONArray().put(JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "web_search")
                put("description", "搜索互联网，获取最新的金融新闻、公告、财报、评级等信息")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("query", JSONObject().apply {
                            put("type", "string")
                            put("description", "搜索关键词，建议包含股票/基金名称或代码，以及具体问题")
                        })
                    })
                    put("required", JSONArray().put("query"))
                })
            })
        })

        // 复制 messages，避免修改原始引用
        val current = JSONArray().apply {
            for (i in 0 until messages.length()) put(messages.get(i))
        }

        val maxRounds = StockliteState.getInstance().aiWebSearchMaxRounds.coerceIn(2, 20)
        for (round in 0 until maxRounds) {
            // 最后一轮强制 tool_choice=none，让 AI 必须给出文字回复而非继续搜索
            val isLastRound = round == maxRounds - 1
            val toolChoice  = if (isLastRound) "none" else "auto"

            val body = JSONObject().apply {
                put("model",       model)
                put("stream",      false)
                put("max_tokens",  maxTokens)
                put("temperature", 0.7)
                applyThinkingOptions(this, deepReasoning)
                put("messages",    current)
                put("tools",       tools)
                put("tool_choice", toolChoice)
            }.toString()

            val (code, raw) = HttpUtil.post(API_URL, body, "Bearer $apiKey", TIMEOUT_MS)
            if (code != 200 || raw == null) return parseDeepSeekResponse(code, raw)

            val obj    = try { JSONObject(raw) } catch (_: Exception) { return "解析响应失败，请稍后重试。" }
            val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: return "解析响应失败。"
            val msg    = choice.optJSONObject("message")               ?: return "解析响应失败。"

            if (choice.optString("finish_reason") != "tool_calls") {
                // AI 已给出最终回复
                val content = msg.optString("content", "").trim()
                return content.ifEmpty { emptyContentMessage(msg) }
            }

            // 处理工具调用
            val toolCalls = msg.optJSONArray("tool_calls") ?: return "工具调用解析失败。"

            // 将 assistant 消息（含 tool_calls）追加到历史；思考模式下必须回传 reasoning_content，否则下一轮 400
            current.put(JSONObject().apply {
                put("role",       "assistant")
                put("content",    msg.opt("content") ?: JSONObject.NULL)
                val reasoning = msg.optString("reasoning_content", "")
                if (reasoning.isNotEmpty()) put("reasoning_content", reasoning)
                put("tool_calls", toolCalls)
            })

            // 执行每个 tool call 并回传结果
            for (i in 0 until toolCalls.length()) {
                val call   = toolCalls.getJSONObject(i)
                val callId = call.optString("id")
                val args   = call.optJSONObject("function")?.optString("arguments") ?: continue
                val query  = try { JSONObject(args).optString("query") } catch (_: Exception) { continue }
                onProgress?.invoke("🔍 正在搜索：$query")
                val result = tavilySearch(query, tavilyKey)
                current.put(JSONObject().apply {
                    put("role",         "tool")
                    put("tool_call_id", callId)
                    put("content",      result)
                })
            }
            onProgress?.invoke("💭 AI 正在整合搜索结果...")
        }
        // 理论上不会到达这里（最后一轮已强制 none），保留作为兜底
        return "分析失败，请重试。"
    }

    /**
     * 调用 Tavily Search API。
     * @return 格式化的搜索结果文本，供 DeepSeek 作为 tool result 消费
     */
    private fun tavilySearch(query: String, apiKey: String): String {
        val body = JSONObject().apply {
            put("api_key",       apiKey)
            put("query",         query)
            put("search_depth",  "basic")
            put("max_results",   5)
            put("include_answer", true)
        }.toString()

        val (code, raw) = HttpUtil.post("https://api.tavily.com/search", body, null, 15_000)
        if (code != 200 || raw == null) return "搜索失败（HTTP $code），跳过联网搜索。"

        return try {
            val obj = JSONObject(raw)
            val sb  = StringBuilder()
            val answer = obj.optString("answer")
            if (answer.isNotBlank()) sb.append("【搜索摘要】$answer\n\n")
            val results = obj.optJSONArray("results") ?: return sb.toString().ifBlank { "无搜索结果。" }
            for (i in 0 until minOf(results.length(), 5)) {
                val r = results.getJSONObject(i)
                sb.append("标题：${r.optString("title")}\n")
                sb.append("内容：${r.optString("content").take(400)}\n")
                sb.append("来源：${r.optString("url")}\n\n")
            }
            sb.toString().ifBlank { "无搜索结果。" }
        } catch (_: Exception) { "解析搜索结果失败。" }
    }

    /** 统一处理 DeepSeek HTTP 响应，返回可展示的文本 */
    private fun parseDeepSeekResponse(code: Int, raw: String?): String = when {
        code == -1   -> "网络请求失败，请检查网络连接。"
        code == 401  -> "API Key 无效或已过期，请在设置中更新。"
        code == 402  -> "DeepSeek 账户余额不足，请充值后重试。"
        code == 429  -> "请求过于频繁，请稍后再试。"
        code != 200  -> {
            val detail = serverErrorDetail(raw)
            if (detail != null) "请求失败（HTTP $code）：$detail" else "请求失败（HTTP $code）。"
        }
        raw  == null -> "响应为空，请稍后重试。"
        else -> try {
            val msg = JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message")
            val content = msg.optString("content", "").trim()
            content.ifEmpty { emptyContentMessage(msg) }
        } catch (_: Exception) { "解析响应失败，请稍后重试。" }
    }

    private fun serverErrorDetail(raw: String?): String? = try {
        JSONObject(raw ?: "").optJSONObject("error")?.optString("message", "")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) { null }

    private fun emptyContentMessage(message: JSONObject? = null): String =
        if (!message?.optString("reasoning_content").isNullOrBlank())
            "AI 思考过程耗尽了输出 Token，未生成正文。请在设置中调大「最大输出 Token」或关闭深度推理模式后重试。"
        else "AI 未返回有效内容，请稍后重试。"

    /**
     * 查询 DeepSeek 账户余额。
     * @return 格式化的余额字符串（如 "余额: ¥25.50"），失败返回 null
     */
    fun fetchBalance(apiKey: String): String? {
        val (code, raw) = HttpUtil.getWithStatus(
            "https://api.deepseek.com/user/balance",
            authHeader = "Bearer $apiKey"
        )
        if (code != 200 || raw == null) return null
        return try {
            val infos = JSONObject(raw).optJSONArray("balance_infos") ?: return null
            if (infos.length() == 0) return null
            val obj      = infos.getJSONObject(0)
            val currency = obj.optString("currency", "CNY")
            val total    = obj.optString("total_balance", "0")
            val symbol   = if (currency == "CNY") "¥" else currency
            "余额: $symbol$total"
        } catch (_: Exception) { null }
    }

    /**
     * 从 DeepSeek /models 接口获取可用模型元数据（含展示名与能力信息）。
     * 返回哪些模型取决于 API Key 所属分组。
     * @return 模型列表（按 ID 排序）；失败返回 null
     */
    fun fetchModels(apiKey: String): List<DeepSeekModelInfo>? {
        val (code, raw) = HttpUtil.getWithStatus(
            MODELS_API_URL,
            authHeader = "Bearer ${apiKey.trim()}",
            label = "DeepSeek 获取模型列表"
        )
        if (code != 200 || raw == null) return null
        return parseModels(raw)
    }

    /** 解析 /models 响应 JSON；格式异常返回 null，空 data 返回空列表 */
    internal fun parseModels(raw: String): List<DeepSeekModelInfo>? {
        return try {
            val data = JSONObject(raw).optJSONArray("data") ?: return null
            (0 until data.length()).mapNotNull { i ->
                val obj = data.optJSONObject(i) ?: return@mapNotNull null
                val id = obj.optString("id", "").trim()
                if (id.isEmpty()) return@mapNotNull null
                val modalities = obj.optJSONArray("input_modalities")?.let { arr ->
                    (0 until arr.length()).mapNotNull { j ->
                        arr.optString(j, "").trim().takeIf { it.isNotEmpty() }
                    }
                }.orEmpty()
                DeepSeekModelInfo(
                    id = id,
                    name = obj.optString("name", "").trim(),
                    contextWindow = obj.optInt("context_window", 0).takeIf { it > 0 },
                    maxOutputTokens = obj.optInt("max_output_tokens", 0).takeIf { it > 0 },
                    inputModalities = modalities
                )
            }.sortedBy { it.id }
        } catch (_: Exception) { null }
    }
}
