package com.stocklite.plugin.util

/**
 * 批量导入的纯词法解析：把一大段粘贴文本拆成「代码 / 名称 / 代码+名称」候选条目。
 * 不发起任何网络请求；代码/名称是否真实存在由 MarketDataService.resolveImportCandidates 校验。
 *
 * 解析规则：
 * - 文本先按行切分，行内再按 ，、; ；/ | 等分隔符切成段；空格不作为段分隔符，
 *   以便「贵州茅台 600519」「中韩半导体ETF(513310)」留在同一段内配对。
 * - 先按位置提取代码（带前缀 → 后缀式(.SH/.HK/.THS) → 裸6位 → 裸5位），把命中的代码段从文本中抠掉
 *   （保留原位置，替换为空格），避免数字/字母互相误匹配。
 * - 再提取独立的美股 ticker：全大写、至少 2 位、不与中文紧邻、不是「-W/-R/-SW」等港股后缀，
 *   也不是 ETF/QDII/ADR 等描述词；带括号的「苹果(AAPL)」可正确拆出名称与代码。
 * - 剩余文本按空白切成名称片段，允许包含中英文、数字、连字符、括号、* 等
 *   （如「中韩半导体ETF华泰柏瑞」「小米集团-W」「TCL科技」「京东方A」「*ST易购」）。
 * - 段内代码与名称按出现顺序配对；多出的名称变成"仅名称"条目，多出的代码变成"仅代码"条目。
 * - 小写/混合大小写的字母文本不当作美股代码，留给搜索/简称匹配（如 aapl、txkg、zhbdt）。
 * - 相同代码或相同名称的条目只保留第一次出现（文本内部去重）。
 */

/** 一条解析结果：code 与 name 至少有一个非空；code 为补全前缀后的完整代码 */
data class ParsedStockToken(
    val raw: String,
    val code: String?,
    val name: String?,
    val quantity: Double? = null,     // 截图识别出的持仓数量
    val costPrice: Double? = null,    // 截图识别出的持仓成本
    val currentPrice: Double? = null, // 截图识别出的现价（截图导入用来校正候选）
    val fromScreenshot: Boolean = false
)

object StockTextParser {

    /** 单次导入条目上限，防止误粘贴超大文本导致海量网络校验 */
    const val MAX_ENTRIES = 300

    // 带前缀：sh600519 / SZ 000001 / HK00700 / hk700 / bj920002
    private val RE_PREFIXED = Regex("""(?<![A-Za-z0-9])(sh|sz|bj|hk)\s?(\d{1,6})(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    // 后缀式：600519.SH / 00700.HK / 700.HK / 883910.THS
    private val RE_SUFFIX   = Regex("""(?<![\d.])(\d{1,6})\.(sh|sz|bj|hk|ths)(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    // 裸代码：6 位 A 股（88xxxx 为同花顺指数）、5 位港股；(?<![\d.]) 防止命中金额/日期里的一串数字
    private val RE_BARE6    = Regex("""(?<![\d.])(\d{6})(?![\d.])""")
    private val RE_BARE5    = Regex("""(?<![\d.])(\d{5})(?![\d.])""")
    // 美股 ticker：全大写、至少 2 位、可带一个 .X 后缀（BRK.B）
    private val RE_US       = Regex("""(?<![A-Za-z0-9])([A-Z][A-Z0-9]{1,5}(?:\.[A-Z])?)(?![A-Za-z0-9])""")
    // 常见描述词，不当作美股代码/名称
    private val US_STOPWORDS = setOf(
        "ETF", "LOF", "QDII", "REIT", "ADR", "ADS", "ST",
        "USD", "HKD", "CNY", "RMB", "US", "HK", "SH", "SZ", "BJ",
        "SW", "WR", "SR", "WS", "RW"
    )
    private val EMPTY_PARENS = Regex("""[（(]\s*[)）]|[\[【]\s*[\]】]""")
    private val WHITESPACE   = Regex("""[\s\u3000]+""")
    /** 行内段分隔符（不含空格） */
    private val SEGMENT_SPLIT = Regex("""[，,、;；/|]+""")

    private data class CodeSpan(val range: IntRange, val code: String)

    fun parse(text: String): List<ParsedStockToken> {
        val result = LinkedHashMap<String, ParsedStockToken>()  // key 去重，保持输入顺序
        text.lineSequence().forEach { line ->
            line.split(SEGMENT_SPLIT).forEach { seg ->
                parseSegment(seg).forEach { token ->
                    if (result.size >= MAX_ENTRIES) return@forEach
                    val key = token.code?.lowercase() ?: "name:" + (token.name ?: "").lowercase()
                    if (!result.containsKey(key)) result[key] = token
                }
            }
        }
        return result.values.toList()
    }

    private fun parseSegment(segment: String): List<ParsedStockToken> {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return emptyList()

        // 1. 数字代码（带前缀 / 后缀 / 裸 6 位 / 裸 5 位），记录位置用于保持先后顺序与防止重叠
        val spans = mutableListOf<CodeSpan>()
        fun collect(regex: Regex, resolver: (MatchResult) -> String?) {
            regex.findAll(trimmed).forEach { m ->
                val code = resolver(m) ?: return@forEach
                if (spans.none { overlaps(it.range, m.range) }) spans.add(CodeSpan(m.range, code))
            }
        }
        collect(RE_PREFIXED) { m -> normalizeCode(m.groupValues[1].lowercase(), m.groupValues[2]) }
        collect(RE_SUFFIX) { m -> normalizeCode(m.groupValues[2].lowercase(), m.groupValues[1]) }
        collect(RE_BARE6) { m -> normalizeCode(null, m.value) }
        collect(RE_BARE5) { m -> normalizeCode(null, m.value) }

        // 用等长空格替换已识别的数字代码，保留原始索引
        val sb = StringBuilder(trimmed)
        spans.forEach { s -> for (i in s.range) sb.setCharAt(i, ' ') }
        val afterNumeric = sb.toString()

        // 2. 美股 ticker（独立全大写，避开中文名内字母、港股后缀与描述词）
        RE_US.findAll(afterNumeric).forEach { m ->
            if (!isStandaloneUsTicker(afterNumeric, m)) return@forEach
            if (spans.none { overlaps(it.range, m.range) }) {
                spans.add(CodeSpan(m.range, m.value.uppercase()))
            }
        }

        // 3. 剩余文本切成名称片段
        val usRanges = spans.filter { it.code.any { ch -> ch in 'A'..'Z' } && !it.code.startsWith("sh") &&
            !it.code.startsWith("sz") && !it.code.startsWith("bj") && !it.code.startsWith("hk") &&
            !it.code.uppercase().endsWith(".THS") }
        val nameSb = StringBuilder(afterNumeric)
        usRanges.forEach { s -> for (i in s.range) nameSb.setCharAt(i, ' ') }
        val work = EMPTY_PARENS.replace(nameSb.toString(), " ")
        val names = work.split(WHITESPACE).mapNotNull { rawChunk ->
            val chunk = rawChunk.trim { it.isWhitespace() || it in ":：,，、;；|" }
            if (chunk.isEmpty()) return@mapNotNull null
            if (chunk.all { it.isDigit() }) return@mapNotNull null
            if (chunk.uppercase() in US_STOPWORDS) return@mapNotNull null
            if (chunk.none { it.isLetter() || isCjk(it) }) return@mapNotNull null
            chunk
        }

        // 4. 代码与名称按出现顺序配对，多余部分各自独立
        val codes = spans.sortedBy { it.range.first }.map { it.code }
        val tokens = mutableListOf<ParsedStockToken>()
        val pairCount = minOf(codes.size, names.size)
        for (i in 0 until pairCount) tokens.add(ParsedStockToken(trimmed, codes[i], names[i]))
        for (i in pairCount until codes.size) tokens.add(ParsedStockToken(trimmed, codes[i], null))
        for (i in pairCount until names.size) tokens.add(ParsedStockToken(trimmed, null, names[i]))
        return tokens
    }

    private fun isStandaloneUsTicker(text: String, m: MatchResult): Boolean {
        val start = m.range.first
        val end = m.range.last
        val prev = text.getOrNull(start - 1)
        val next = text.getOrNull(end + 1)
        if (prev != null && isCjk(prev)) return false
        if (next != null && isCjk(next)) return false
        if (prev == '-' || prev == '－' || prev == '—' || prev == '–') {
            val beforeHyphen = text.getOrNull(start - 2)
            if (beforeHyphen != null && isCjk(beforeHyphen)) return false
        }
        return m.value !in US_STOPWORDS
    }

    private fun isCjk(ch: Char): Boolean = ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF

    private fun overlaps(a: IntRange, b: IntRange): Boolean = a.first <= b.last && b.first <= a.last

    /**
     * 兼容截图导入：把任意常见写法的代码归一化为系统 symbol。
     * 无法识别返回 null。
     */
    fun normalizeAnyCode(raw: String?): String? {
        val s = raw?.trim()?.uppercase()?.replace(" ", "") ?: return null
        if (s.isEmpty()) return null
        Regex("""^(SH|SZ|BJ)\.?(\d{6})$""").matchEntire(s)?.let { m ->
            return normalizeCode(m.groupValues[1].lowercase(), m.groupValues[2])
        }
        Regex("""^(\d{6})\.(SH|SZ|BJ|SS)$""").matchEntire(s)?.let { m ->
            val prefix = if (m.groupValues[2] == "SS") "sh" else m.groupValues[2].lowercase()
            return normalizeCode(prefix, m.groupValues[1])
        }
        Regex("""^HK\.?(\d{1,6})$""").matchEntire(s)?.let { m ->
            return normalizeCode("hk", m.groupValues[1])
        }
        Regex("""^(\d{1,6})\.HK$""").matchEntire(s)?.let { m ->
            return normalizeCode("hk", m.groupValues[1])
        }
        Regex("""^(\d{6})\.THS$""").matchEntire(s)?.let { m ->
            return normalizeCode("ths", m.groupValues[1])
        }
        Regex("""^THS\.?(\d{6})$""").matchEntire(s)?.let { m ->
            return normalizeCode("ths", m.groupValues[1])
        }
        if (s.matches(Regex("""\d{1,6}"""))) return normalizeCode(null, s)
        Regex("""^US\.([A-Z][A-Z0-9]{0,5}(?:\.[A-Z])?)$""").matchEntire(s)?.let { return it.groupValues[1] }
        Regex("""^([A-Z][A-Z0-9]{0,5}(?:\.[A-Z])?)\.US$""").matchEntire(s)?.let { return it.groupValues[1] }
        if (s.matches(Regex("""[A-Z][A-Z0-9]{0,5}(?:\.[A-Z])?"""))) return s
        return null
    }

    /**
     * 补全代码前缀：
     * - hk + 1~6 位 → 取后 5 位补足 5 位
     * - sh/sz/bj 必须 6 位
     * - ths 必须 88 开头的 6 位 → "xxxxxx.THS"
     * - 裸 6 位：6/5 开头→sh；88 开头→同花顺指数；43/83/87/92→北交所 bj；其余→sz
     * - 裸 5 位→港股
     */
    private fun normalizeCode(prefix: String?, digits: String): String? {
        return when (prefix) {
            "hk" -> if (digits.length in 1..6) "hk" + digits.takeLast(5).padStart(5, '0') else null
            "sh", "sz", "bj" -> if (digits.length == 6) prefix + digits else null
            "ths" -> if (digits.length == 6 && digits.startsWith("88")) "$digits.THS" else null
            null -> when {
                digits.length == 6 -> when {
                    digits.startsWith("6") || digits.startsWith("5") -> "sh$digits"
                    digits.startsWith("88") -> "$digits.THS"
                    digits.startsWith("43") || digits.startsWith("83") ||
                        digits.startsWith("87") || digits.startsWith("92") -> "bj$digits"
                    else -> "sz$digits"
                }
                digits.length == 5 -> "hk" + digits
                else -> null
            }
            else -> null
        }
    }
}
