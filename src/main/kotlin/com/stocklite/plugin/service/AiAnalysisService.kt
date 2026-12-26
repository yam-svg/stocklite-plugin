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
    /** 流式读取超时：SSE 每段推送都会重置，需覆盖两段之间的最大间隔（深度推理首字可能较慢） */
    private const val STREAM_TIMEOUT_MS = 120_000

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

    // ── 系统提示词 ── 仅保留免责声明 ─────────────────────────────────────

    /**
     * 系统提示词：只要求回答末尾附免责声明。
     * 原先各模块的结构化模板（【市场概况】【趋势研判】…）、角色设定与字数/格式约束已全部移除，
     * 由模型按首轮消息里的实时数据自行组织回答（聊天区已支持 Markdown 渲染）。
     * 各模块共用同一份提示词，属性名保留只为调用点语义清晰。
     */
    private val disclaimerPrompt: String
        get() = "回答末尾请附「以上分析仅供参考，不构成投资建议。」"

    /** 全球指数模块 */
    val promptForGlobal: String get() = disclaimerPrompt

    /** 股票模块 */
    val promptForStock: String get() = disclaimerPrompt

    /** 基金模块 */
    val promptForFund: String get() = disclaimerPrompt

    /** 期货模块 */
    val promptForFuture: String get() = disclaimerPrompt

    /** 加密资产模块 */
    val promptForCrypto: String get() = disclaimerPrompt

    /** 单品深度分析 + 多轮对话 */
    val promptForItem: String get() = disclaimerPrompt

    // ── API 调用 ─────────────────────────────────────────────────────────

    /**
     * 流式输出回调。全部在 SSE 读取线程（后台线程）中调用，UI 侧需自行切回 EDT。
     *
     * @param onReasoning 思考增量（深度推理模式下才有内容），可直接拼接展示
     * @param onContent   正文增量
     * @param onStep      工具/状态步骤，如"🔍 正在搜索：贵州茅台最新公告"
     */
    class StreamSink(
        val onReasoning: ((String) -> Unit)? = null,
        val onContent: ((String) -> Unit)? = null,
        val onStep: ((String) -> Unit)? = null
    )

    /**
     * 多轮流式对话：逐段回调思考与正文，最终返回完整回复文本。
     * 自动读取 StockliteState 中的增强功能开关：
     *   - aiInjectRealTimeData  → 在 System Prompt 末尾附上当前时间
     *   - aiEnableDeepReasoning → 开启思考模式并将推理强度设为 max（未开启则无思考增量）
     *   - aiEnableWebSearch     → 通过 Tavily 工具调用实现联网搜索
     *
     * 输出长度不做限制（不传 max_tokens），由模型自身输出上限决定，避免深度思考把正文额度耗尽。
     * @param systemPrompt 本次对话的系统提示词
     * @param history      历史消息 List<Pair<role, content>>，role 为 "user" 或 "assistant"
     * @param apiKey       DeepSeek API Key
     * @param sink         增量回调
     * @param isCancelled  返回 true 时立即中止读取，返回已生成的部分正文
     * @return AI 回复文本；失败或空正文时返回可直接展示的错误描述
     */
    fun chatStream(
        systemPrompt: String,
        history: List<Pair<String, String>>,
        apiKey: String,
        sink: StreamSink,
        isCancelled: () -> Boolean = { false }
    ): String {
        val state     = StockliteState.getInstance()
        val model     = normalizeModelId(state.deepseekModel)
        val deep      = state.aiEnableDeepReasoning
        val useSearch = state.aiEnableWebSearch && state.aiTavilyApiKey.isNotBlank()

        // 实时数据注入：在 System Prompt 末尾追加当前分析时间
        val effectiveSysPrompt = if (state.aiInjectRealTimeData) {
            val now = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
            "$systemPrompt\n\n【当前分析时间】$now（以下行情数据均为实时数据）"
        } else systemPrompt

        val messages = buildMessages(effectiveSysPrompt, history)

        return if (useSearch) {
            sink.onStep?.invoke("🤖 AI 正在决定是否需要联网搜索…")
            chatWithWebSearch(
                messages, apiKey, model, state.aiTavilyApiKey, deep,
                sink.onStep, sink.onReasoning, isCancelled
            )
        } else {
            chatSimpleStream(messages, apiKey, model, deep, sink, isCancelled)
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

    /**
     * 普通流式对话（无工具）：解析 SSE 增量，思考与正文分别回调。
     * 中断（isCancelled）时返回已生成的部分正文，由 UI 决定如何展示。
     */
    private fun chatSimpleStream(
        messages: JSONArray, apiKey: String, model: String,
        deepReasoning: Boolean, sink: StreamSink, isCancelled: () -> Boolean
    ): String {
        val body = JSONObject().apply {
            put("model",       model)
            put("stream",      true)
            put("temperature", 0.7)
            applyThinkingOptions(this, deepReasoning)
            put("messages",    messages)
        }.toString()

        val content      = StringBuilder()
        var hasReasoning = false
        var errorMessage: String? = null

        val (code, errBody) = HttpUtil.postSse(
            API_URL, body, "Bearer $apiKey", STREAM_TIMEOUT_MS
        ) { line ->
            if (isCancelled()) return@postSse false
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return@postSse true
            val payload = trimmed.substring(5).trim()
            if (payload == "[DONE]") return@postSse false
            try {
                val obj = JSONObject(payload)
                obj.optJSONObject("error")?.let {
                    errorMessage = it.optString("message", "").trim().ifEmpty { "AI 返回错误。" }
                    return@postSse false
                }
                val delta = obj.optJSONArray("choices")
                    ?.optJSONObject(0)?.optJSONObject("delta") ?: return@postSse true
                val reasoning = delta.optString("reasoning_content", "")
                if (reasoning.isNotEmpty()) {
                    hasReasoning = true
                    sink.onReasoning?.invoke(reasoning)
                }
                val chunk = delta.optString("content", "")
                if (chunk.isNotEmpty()) {
                    content.append(chunk)
                    sink.onContent?.invoke(chunk)
                }
                true
            } catch (_: Exception) { true }
        }

        errorMessage?.let { return it }
        if (code != 200) return parseDeepSeekResponse(code, errBody)
        if (isCancelled()) return content.toString()
        return content.toString().trim().ifEmpty {
            if (hasReasoning)
                "AI 思考过程未产出正文（推理占满了模型的输出上限）。请重试，或关闭深度思考模式后再试。"
            else "AI 未返回有效内容，请稍后重试。"
        }
    }

    /**
     * 联网搜索对话：使用 DeepSeek Function Calling + Tavily Search API。
     * 流程：
     *   1. 发送请求（携带 web_search 工具定义）
     *   2. 若 finish_reason == "tool_calls"，执行 Tavily 搜索并将结果作为 tool message 回传
     *   3. 最多循环 4 次，直到 AI 给出最终文本回复
     */
    private fun chatWithWebSearch(
        messages: JSONArray, apiKey: String, model: String, tavilyKey: String,
        deepReasoning: Boolean, onProgress: ((String) -> Unit)? = null,
        onReasoning: ((String) -> Unit)? = null,
        isCancelled: () -> Boolean = { false }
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
            if (isCancelled()) return ""
            // 最后一轮强制 tool_choice=none，让 AI 必须给出文字回复而非继续搜索
            val isLastRound = round == maxRounds - 1
            val toolChoice  = if (isLastRound) "none" else "auto"

            val body = JSONObject().apply {
                put("model",       model)
                put("stream",      false)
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

            // 联网搜索链路为非流式，思考内容一次性回传，UI 仍可展示推理过程
            msg.optString("reasoning_content", "").takeIf { it.isNotBlank() }?.let { onReasoning?.invoke(it) }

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
            "AI 思考过程未产出正文（推理占满了模型的输出上限）。请重试，或关闭深度推理模式后再试。"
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
