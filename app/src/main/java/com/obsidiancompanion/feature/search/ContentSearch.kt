package com.obsidiancompanion.feature.search

import com.obsidiancompanion.data.metadata.entities.RepoEntryEntity
import com.obsidiancompanion.data.metadata.entities.EntryKind
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 正文命中：所属 Tree 条目 + 首个命中处摘要 + 总命中次数。 */
data class ContentMatch(
    val entry: RepoEntryEntity,
    val snippet: String,
    val count: Int,
)

private val WS_RUN = Regex("\\s+")

// 只构建一次字符表，沿用当前平台 Regex 的空白定义；避免 Android 逐个匹配替换的开销。
private val whitespaceChars = BooleanArray(65_536).also { chars ->
    val bmp = CharArray(chars.size) { it.toChar() }.concatToString()
    WS_RUN.findAll(bmp).forEach { match -> match.range.forEach { chars[it] = true } }
}

internal fun collapseContentWhitespace(content: String, checkActive: () -> Unit = {}): String {
    val flat = StringBuilder(content.length)
    var inWhitespace = false
    content.forEachIndexed { index, char ->
        if (index % 4096 == 0) checkActive()
        if (whitespaceChars[char.code]) {
            if (!inWhitespace) flat.append(' ')
            inWhitespace = true
        } else {
            flat.append(char)
            inWhitespace = false
        }
    }
    return flat.toString()
}

/** query 规范化：去首尾空白 + 连续空白折叠为单空格（与正文折叠同规则，对称匹配）。 */
internal fun normalizeContentQuery(query: String): String = collapseContentWhitespace(query.trim())

/**
 * 正文搜索（§27 扩展）：大小写不敏感子串命中（与文件名同规则，CJK 天然支持），
 * 直接搜原始 markdown —— frontmatter / tag 一起可搜。按命中次数降序、path 升序。
 * snapshot 只含已缓存进 ContentCache 的条目，未缓存的笔记不参与（覆盖范围语义见 SearchViewModel）。
 *
 * 计数与摘要都在同一段空白折叠文本上计算（换行/连续空格视为单空格）：
 * 单一事实源，短语跨行也能命中；一篇只扫一遍。
 */
private val matchOrder = compareByDescending<ContentMatch> { it.count }.thenBy { it.entry.path }

fun searchContents(snapshot: List<Pair<RepoEntryEntity, String>>, query: String): List<ContentMatch> {
    val q = normalizeContentQuery(query)
    if (q.isEmpty()) return emptyList()
    return snapshot.mapNotNull { (entry, content) -> matchContent(entry, content, q) }.sortedWith(matchOrder)
}

/** 逐篇读缓存并匹配；只保留短摘要，查询取消后停止加载下一篇。调用方负责选择后台 dispatcher。 */
suspend fun searchCachedContents(
    entries: List<RepoEntryEntity>,
    query: String,
    onBatch: suspend (List<ContentMatch>) -> Unit = {},
    loadContent: suspend (RepoEntryEntity) -> String?,
): List<ContentMatch> {
    val q = normalizeContentQuery(query)
    if (q.isEmpty()) return emptyList()
    val context = currentCoroutineContext()
    val matches = mutableListOf<ContentMatch>()
    var nextBatch = 1
    for (entry in entries) {
        context.ensureActive()
        if (entry.kind != EntryKind.MARKDOWN) continue
        val content = loadContent(entry) ?: continue
        context.ensureActive()
        matchContent(entry, content, q) { context.ensureActive() }?.let { match ->
            matches.add(match)
            if (matches.size == nextBatch) {
                onBatch(matches.toList())
                nextBatch = (nextBatch * 2).coerceAtMost(nextBatch + 128)
            }
        }
    }
    context.ensureActive()
    return matches.sortedWith(matchOrder)
}

private fun matchContent(entry: RepoEntryEntity, content: String, q: String,
    checkActive: () -> Unit = {}): ContentMatch? {
    // 折叠空白不会改变首个非空白词。未命中时跳过整篇复制和逐字符归一化。
    if (!content.contains(q.substringBefore(' '), ignoreCase = true)) return null
    val flat = collapseContentWhitespace(content, checkActive)
    var first = -1
    var count = 0
    var idx = flat.indexOf(q, ignoreCase = true)
    while (idx >= 0) {
        if (count % 256 == 0) checkActive()
        if (first < 0) first = idx
        count++
        idx = flat.indexOf(q, idx + q.length, ignoreCase = true)
    }
    return if (count == 0) null else ContentMatch(entry, snippetWindow(flat, first, q.length), count)
}

/** 摘要取窗（输入为已折叠文本）：[hitIndex, hitIndex+hitLength) 命中处前后各取窗，截断边加省略号。 */
fun snippetWindow(flat: String, hitIndex: Int, hitLength: Int, before: Int = 30, after: Int = 60): String {
    val start = maxOf(0, hitIndex - before)
    val end = minOf(flat.length, hitIndex + hitLength + after)
    val body = flat.substring(start, end).trim()
    return (if (start > 0) "…" else "") + body + (if (end < flat.length) "…" else "")
}
