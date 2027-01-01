package com.stocklite.plugin.ui.common

/**
 * @ 提及的纯逻辑：从光标前的正文里识别当前有效的 @ 查询，并从候选成员里筛出可展示的名字。
 *
 * 抽成不依赖 Swing / IDE 容器的对象，方便单测覆盖边界（连打 @、空白中断、超长关键词等）。
 */
object MentionSupport {

    /** 关键词最长长度，超过认为用户不是在 @ 人（避免正文里搜到很早的 @） */
    const val MAX_QUERY_LEN = 24

    /** 默认一轮最多展示的候选人数 */
    const val DEFAULT_LIMIT = 8

    /** [atIndex] 是 @ 在正文中的下标，[keyword] 是 @ 之后已经输入的内容 */
    data class Query(val atIndex: Int, val keyword: String)

    /**
     * 解析光标前的正文：
     * - 取最后一个 @；
     * - 后面出现空白、超过长度上限、或连打两个 @（@@ 视为转义）都判定为不在 @ 输入状态。
     */
    fun queryAt(beforeCaret: String): Query? {
        val at = beforeCaret.lastIndexOf('@')
        if (at < 0) return null
        val keyword = beforeCaret.substring(at + 1)
        if (keyword.length > MAX_QUERY_LEN) return null
        if (keyword.any { it.isWhitespace() }) return null
        if (at > 0 && beforeCaret[at - 1] == '@') return null
        return Query(at, keyword)
    }

    /**
     * 过滤候选成员：
     * - 去掉空白名与本人；
     * - [keyword] 为空时全部保留，否则按包含匹配（忽略大小写）；
     * - 去重（保留原顺序）后最多 [limit] 个。
     */
    fun filter(
        candidates: Iterable<String>,
        keyword: String,
        me: String,
        limit: Int = DEFAULT_LIMIT
    ): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in candidates) {
            val name = raw.trim()
            if (name.isEmpty() || name == me) continue
            if (keyword.isNotEmpty() && !name.contains(keyword, ignoreCase = true)) continue
            out.add(name)
            if (out.size >= limit) break
        }
        return out.toList()
    }
}
