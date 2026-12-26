package com.stocklite.plugin.service

import com.stocklite.plugin.util.HttpUtil
import com.stocklite.plugin.util.ParsedStockToken
import com.stocklite.plugin.util.StockTextParser
import org.json.JSONArray
import org.json.JSONObject
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt

/** 整理后用于发送给视觉模型的图片（超长边已缩放，格式为接口支持的 PNG/JPEG/GIF/WebP） */
class PreparedImage(val bytes: ByteArray, val mime: String)

/** 截图识别出的一条持仓 */
data class RecognizedHolding(
    val code: String?,
    val name: String?,
    val quantity: Double?,
    val costPrice: Double?,
    val currentPrice: Double? = null
)

/** 截图识别结果：error 非空时可直接展示给用户 */
data class ScreenshotRecognitionResult(
    val holdings: List<RecognizedHolding> = emptyList(),
    val error: String? = null
)

/**
 * 券商持仓截图导入：调用 DeepSeek 视觉模型（deepseek-flash）识别截图中的股票代码、名称、持仓数量、现价与成本价，
 * 再转成 ParsedStockToken 交给现有批量导入校验流程（MarketDataService.resolveImportCandidates）。
 * 截图导入会优先匹配 A 股候选，并用识别出的现价结合行情价校正匹配结果。
 * deepseek-chat / deepseek-reasoner / deepseek-v4-pro 不支持图片输入，这里固定使用 deepseek-flash。
 */
object ScreenshotImportService {

    private const val API_URL = "https://api.deepseek.com/chat/completions"
    private const val VISION_MODEL = "deepseek-flash"
    private const val TIMEOUT_MS = 90_000
    private const val MAX_SIDE = 3000
    private const val MAX_RAW_BYTES = 20 * 1024 * 1024
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024

    private val PROMPT = """
        你是一名券商持仓截图识别助手。请识别截图中的股票持仓列表，提取每只股票的代码、名称、持仓数量、现价、成本价。
        只输出 json 对象，不要输出任何解释或 Markdown，格式如下：
        {"holdings":[{"code":"512480","name":"半导体E","quantity":10100,"currentPrice":0.912,"costPrice":0.911}]}

        规则：
        1. code：只填写截图中实际显示的代码：A股填 6 位数字代码，港股填 5 位数字代码，美股填大写字母代码；截图没有显示代码则填空字符串，不要根据名称猜测代码。
        2. name：股票名称严格按截图原文填写，保留券商简写（如“半导体E”），不要自行补全或替换成其他市场的股票名称；没有显示名称则填空字符串。
        3. quantity：当前持仓股数（不是可用股数、市值或盈亏），带逗号或万/亿等单位时换算为普通数字。
        4. currentPrice：截图中的现价/最新价（保留小数），不是成本价；截图没有显示则填 null。
        5. costPrice：持仓成本价（保留小数）；截图没有显示成本价则填 null。
        6. 忽略表头、合计行以及理财、现金等非证券条目；场内 ETF 属于需要识别的持仓，不要忽略；如果截图不是持仓页面或没有识别到股票，返回 {"holdings":[]}。
    """.trimIndent()

    // ── 图片准备 ─────────────────────────────────────────────────────────

    /** 读取本地图片：过大/超长边时缩放，BMP 等接口不支持的格式转 PNG；无法处理返回 null */
    fun prepareFromFile(file: File): PreparedImage? {
        if (!file.isFile) return null
        val length = file.length()
        if (length <= 0 || length > MAX_FILE_BYTES) return null
        val bytes = try { file.readBytes() } catch (_: Exception) { return null }
        val mime = detectMime(bytes)
        val decoded = try { ImageIO.read(ByteArrayInputStream(bytes)) } catch (_: Exception) { null }
        if (decoded == null) {
            // JDK 默认无法解码 WebP，但接口支持；原始字节满足限制时直接透传
            return if (mime != null && bytes.size <= MAX_RAW_BYTES) PreparedImage(bytes, mime) else null
        }
        val maxSide = max(decoded.width, decoded.height)
        val targetMaxSide = when {
            maxSide > MAX_SIDE -> MAX_SIDE
            bytes.size > MAX_RAW_BYTES -> 2000
            else -> 0
        }
        if (targetMaxSide == 0 && mime != null && bytes.size <= MAX_RAW_BYTES) {
            return PreparedImage(bytes, mime)
        }
        val img = if (targetMaxSide > 0) scaleToMaxSide(decoded, targetMaxSide) else decoded
        return encodePng(img)
    }

    /** 剪贴板 BufferedImage 转 PNG（超长边时缩放） */
    fun prepareFromBufferedImage(image: BufferedImage): PreparedImage? {
        val img = if (max(image.width, image.height) > MAX_SIDE) scaleToMaxSide(image, MAX_SIDE) else image
        return encodePng(img)
    }

    private fun encodePng(image: BufferedImage): PreparedImage? = try {
        val out = ByteArrayOutputStream()
        if (ImageIO.write(image, "png", out)) PreparedImage(out.toByteArray(), "image/png") else null
    } catch (_: Exception) { null }

    private fun scaleToMaxSide(src: BufferedImage, maxSide: Int): BufferedImage {
        val scale = maxSide.toDouble() / max(src.width, src.height)
        val nw = max(1, (src.width * scale).roundToInt())
        val nh = max(1, (src.height * scale).roundToInt())
        val type = if (src.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val dst = BufferedImage(nw, nh, type)
        val g = dst.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(src, 0, 0, nw, nh, null)
        g.dispose()
        return dst
    }

    /** 按文件实际内容判断格式（与接口一致，不信任扩展名） */
    private fun detectMime(b: ByteArray): String? = when {
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() -> "image/png"
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "image/jpeg"
        b.size >= 4 && String(b, 0, 4, Charsets.US_ASCII) == "GIF8" -> "image/gif"
        b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(b, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
        else -> null
    }

    // ── DeepSeek 视觉识别 ────────────────────────────────────────────────

    /** 调用 DeepSeek 视觉模型识别持仓截图；任何失败都返回 error 文案，不抛异常 */
    fun recognize(image: PreparedImage, apiKey: String): ScreenshotRecognitionResult {
        return try {
            val dataUrl = "data:${image.mime};base64," + Base64.getEncoder().encodeToString(image.bytes)
            val content = JSONArray()
                .put(JSONObject().apply { put("type", "text"); put("text", PROMPT) })
                .put(JSONObject().apply {
                    put("type", "image_url")
                    put("image_url", JSONObject().apply { put("url", dataUrl); put("detail", "high") })
                })
            val body = JSONObject().apply {
                put("model", VISION_MODEL)
                put("stream", false)
                put("max_tokens", 4096)
                put("temperature", 0.0)
                put("thinking", JSONObject().put("type", "disabled"))
                put("response_format", JSONObject().put("type", "json_object"))
                put("messages", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("content", content)
                }))
            }.toString()
            val (code, raw) = HttpUtil.post(API_URL, body, "Bearer $apiKey", TIMEOUT_MS, label = "DeepSeek 截图识别")
            when {
                code == -1   -> return ScreenshotRecognitionResult(error = "网络请求失败，请检查网络连接。")
                code == 401  -> return ScreenshotRecognitionResult(error = "API Key 无效或已过期，请在设置中更新。")
                code == 402  -> return ScreenshotRecognitionResult(error = "DeepSeek 账户余额不足，请充值后重试。")
                code == 429  -> return ScreenshotRecognitionResult(error = "请求过于频繁，请稍后再试。")
                code != 200 || raw == null -> {
                    val detail = try {
                        JSONObject(raw ?: "").optJSONObject("error")?.optString("message")
                    } catch (_: Exception) { null }
                    return ScreenshotRecognitionResult(
                        error = if (!detail.isNullOrBlank()) "识别失败（HTTP $code）：$detail" else "识别失败（HTTP $code）。"
                    )
                }
            }
            val text = try {
                JSONObject(raw).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content")
            } catch (_: Exception) {
                return ScreenshotRecognitionResult(error = "解析响应失败，请稍后重试。")
            }
            val holdings = parseHoldings(text)
                ?: return ScreenshotRecognitionResult(error = "未能解析识别结果，请重试或更换截图。")
            ScreenshotRecognitionResult(holdings = holdings)
        } catch (e: Exception) {
            ScreenshotRecognitionResult(error = "识别失败：${e.message ?: "未知错误"}")
        }
    }

    /** 解析模型返回的 JSON 文本（容忍 ```json 代码块包裹）；格式异常返回 null */
    fun parseHoldings(content: String): List<RecognizedHolding>? {
        val trimmed = content.trim()
        val start = trimmed.indexOfFirst { it == '{' || it == '[' }
        val end = trimmed.indexOfLast { it == '}' || it == ']' }
        if (start < 0 || end < start) return null
        val jsonText = trimmed.substring(start, end + 1)
        return try {
            val arr = if (jsonText.startsWith("[")) JSONArray(jsonText)
                      else JSONObject(jsonText).optJSONArray("holdings") ?: return null
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                RecognizedHolding(
                    code = o.optString("code").trim().takeIf { it.isNotEmpty() && !it.equals("null", true) },
                    name = o.optString("name").trim().takeIf { it.isNotEmpty() && !it.equals("null", true) },
                    quantity = parseNumber(o.opt("quantity")),
                    costPrice = parseNumber(o.opt("costPrice")),
                    currentPrice = parseNumber(o.opt("currentPrice")) ?: parseNumber(o.opt("price"))
                )
            }.filter { !it.code.isNullOrBlank() || !it.name.isNullOrBlank() }
        } catch (_: Exception) { null }
    }

    /** 数字字段兼容数字、带千分位/单位的字符串（如 "1,200"、"1.2万股"、"12.34元"） */
    private fun parseNumber(value: Any?): Double? {
        if (value == null || value == JSONObject.NULL) return null
        if (value is Number) return value.toDouble().takeIf { it.isFinite() }
        var s = value.toString().trim().replace(",", "").replace(" ", "")
        if (s.isEmpty() || s.equals("null", true) || s == "-" || s == "--") return null
        var mult = 1.0
        s = s.removeSuffix("股").removeSuffix("元").trim()
        when {
            s.endsWith("万") -> { mult = 10_000.0; s = s.dropLast(1) }
            s.endsWith("亿") -> { mult = 100_000_000.0; s = s.dropLast(1) }
        }
        s = s.removeSuffix("股").removeSuffix("元").trim()
        s = s.trimStart { !it.isDigit() && it != '-' && it != '.' }
        return s.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { it * mult }
    }

    // ── 识别结果 → 批量导入 token ─────────────────────────────────────────

    /** 识别结果转校验 token：规范代码、去重，保留识别出的数量、成本与现价 */
    fun toTokens(holdings: List<RecognizedHolding>): List<ParsedStockToken> {
        val result = ArrayList<ParsedStockToken>()
        val seen = HashSet<String>()
        for (h in holdings) {
            val code = StockTextParser.normalizeAnyCode(h.code)
            val name = h.name?.trim()?.takeIf { it.isNotEmpty() }
            if (code == null && name == null) continue
            val key = code?.lowercase() ?: "name:$name"
            if (!seen.add(key)) continue
            val raw = listOfNotNull(code ?: h.code?.trim()?.takeIf { it.isNotEmpty() }, name)
                .joinToString(" ").ifBlank { h.code ?: "" }
            result.add(ParsedStockToken(raw, code, name, h.quantity, h.costPrice, h.currentPrice, fromScreenshot = true))
            if (result.size >= StockTextParser.MAX_ENTRIES) break
        }
        return result
    }
}
