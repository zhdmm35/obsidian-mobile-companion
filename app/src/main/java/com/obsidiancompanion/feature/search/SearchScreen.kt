package com.obsidiancompanion.feature.search

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.obsidiancompanion.AppGraph
import com.obsidiancompanion.R
import com.obsidiancompanion.core.design.AppColors
import com.obsidiancompanion.core.design.AppIcons
import com.obsidiancompanion.core.design.AppShapes
import com.obsidiancompanion.core.design.AppSpacing
import com.obsidiancompanion.core.design.AppTypography
import com.obsidiancompanion.core.design.AppTheme
import com.obsidiancompanion.core.ui.AppIconButton
import com.obsidiancompanion.core.ui.AppChip
import com.obsidiancompanion.core.ui.AppHorizontalDivider
import com.obsidiancompanion.core.ui.EmptyState
import com.obsidiancompanion.core.ui.SectionHeader
import com.obsidiancompanion.core.ui.SecondaryButton
import com.obsidiancompanion.data.metadata.entities.EntryKind
import com.obsidiancompanion.data.metadata.entities.RepoEntryEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** 正文搜索输入防抖：文件名过滤是内存即时，正文要读缓存文件，延迟合键。 */
private const val CONTENT_SEARCH_DEBOUNCE_MS = 250L

/**
 * 搜索（§27 扩展）：文件名即时过滤（Tree Cache 内存，434 篇规模即时）+ 正文匹配（已缓存笔记，防抖异步）。
 * 正文只覆盖 ContentCache 已缓存的笔记（即打开过的）：按需加载设计（§59/§62）下手机上没有未读笔记的正文。
 * 最近搜索 Room 持久化（§28）：提交搜索或点击结果时记录，同 query 更新时间。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModel : ViewModel() {

    var queryField by mutableStateOf(TextFieldValue(""))
        private set

    var results by mutableStateOf<List<RepoEntryEntity>>(emptyList())
        private set

    /** 正文匹配结果（含已缓存正文的笔记；展示时与文件名命中去重，见 SearchScreen） */
    var contentResults by mutableStateOf<List<ContentMatch>>(emptyList())
        private set

    var searchingContent by mutableStateOf(false)
        private set

    /** Room 里的最近搜索（最多 10 条，展示前 6） */
    var recentQueries by mutableStateOf<List<String>>(emptyList())
        private set

    var hasIndex by mutableStateOf(false)
        private set

    var cachedNoteCount by mutableStateOf<Int?>(null)
        private set
    var totalNoteCount by mutableStateOf(0)
        private set

    private var tree: List<RepoEntryEntity> = emptyList()
    private var contentJob: kotlinx.coroutines.Job? = null
    private var coverageJob: kotlinx.coroutines.Job? = null

    val query: String get() = queryField.text

    init {
        viewModelScope.launch {
            AppGraph.settings.flow.flatMapLatest { s ->
                val repoId = s.repoId
                kotlinx.coroutines.flow.combine(
                    if (repoId != null) AppGraph.indexRepository.observeTree(repoId) else flowOf(emptyList()),
                    if (repoId != null) {
                        AppGraph.database.recentSearchDao().observeRecent(repoId, 10)
                    } else {
                        flowOf(emptyList<com.obsidiancompanion.data.metadata.entities.RecentSearchEntity>())
                    },
                ) { t, recent -> t to recent }
            }.collect { (t, recent) ->
                val treeChanged = tree != t
                tree = t
                hasIndex = t.isNotEmpty()
                recentQueries = recent.map { it.query }
                if (treeChanged) {
                    recompute()
                    refreshCoverage()
                }
            }
        }
    }

    fun onQueryChange(value: TextFieldValue) {
        val changed = query != value.text
        queryField = value
        if (changed) onQueryChanged()
    }

    val isIdle: Boolean get() = query.isBlank()

    /** IME「搜索」动作 → 记录最近搜索。 */
    fun onSearchSubmitted() = recordRecent(query)

    /** 点击结果 → 记录最近搜索。 */
    fun onResultOpened() = recordRecent(query)

    fun applyRecent(recent: String) {
        queryField = TextFieldValue(recent, TextRange(recent.length))
        recordRecent(recent)
        onQueryChanged()
    }

    fun clear() {
        queryField = TextFieldValue("")
        onQueryChanged()
    }

    /** 返回搜索页或回到前台时重新核对缓存，并让当前查询覆盖新下载的正文；不触发下载。 */
    fun refreshCoverage() {
        coverageJob?.cancel()
        val shas = tree.filter { it.kind == EntryKind.MARKDOWN }.map { it.blobSha }
        totalNoteCount = shas.size
        cachedNoteCount = null
        scheduleContentSearch()
        coverageJob = viewModelScope.launch {
            cachedNoteCount = AppGraph.contentCache.stat(shas).count
        }
    }

    /** 查询或 tree 变化的统一入口：文件名即时重算 + 正文防抖重排。 */
    private fun onQueryChanged() {
        recompute()
        scheduleContentSearch()
    }

    private fun recompute() {
        val q = query.trim()
        results = if (q.isEmpty()) {
            emptyList()
        } else {
            tree.filter { it.kind == EntryKind.MARKDOWN && it.name.removeSuffix(".md").contains(q, ignoreCase = true) }
        }
    }

    /** 防抖后逐篇读取缓存；只保留结果摘要，旧查询可在文件之间及匹配计数时取消。 */
    private fun scheduleContentSearch() {
        contentJob?.cancel()
        contentResults = emptyList()
        val q = query.trim()
        searchingContent = q.isNotEmpty()
        if (q.isEmpty()) return
        val entries = tree
        contentJob = viewModelScope.launch {
            try {
                delay(CONTENT_SEARCH_DEBOUNCE_MS)
                contentResults = withContext(Dispatchers.Default) {
                    searchCachedContents(entries, q, onBatch = { batch ->
                        withContext(Dispatchers.Main) { contentResults = batch }
                    }) { entry ->
                        AppGraph.contentCache.get(entry.blobSha)?.toString(Charsets.UTF_8)
                    }
                }
            } finally {
                // 取消的旧任务不能收起新查询的加载提示；清空查询由上面的入口处理。
                if (isActive) searchingContent = false
            }
        }
    }

    private fun recordRecent(raw: String) {
        val q = raw.trim()
        if (q.isEmpty()) return
        viewModelScope.launch {
            val repoId = AppGraph.settings.flow.first().repoId ?: return@launch
            AppGraph.database.recentSearchDao().record(repoId, q, System.currentTimeMillis())
        }
    }
}

@Composable
fun SearchScreen(
    onBack: () -> Unit,
    onOpenNote: (String) -> Unit,
    onManageOffline: () -> Unit,
    viewModel: SearchViewModel = viewModel(),
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshCoverage()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val results = viewModel.results
    // 正文命中与文件名命中同篇去重：文件名区已能到达的笔记不再重复展示；
    // HashSet 将去重降为线性扫描；remember 避免无关重组时重算。
    val contentMatches = remember(results, viewModel.contentResults) {
        val filenamePaths = results.mapTo(HashSet()) { it.path }
        viewModel.contentResults.filter { it.entry.path !in filenamePaths }
    }

    Column(Modifier.fillMaxSize()) {
        // 顶栏：返回 + 搜索输入框
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = AppSpacing.screenPaddingHorizontal, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AppIconButton(icon = AppIcons.Back, contentDescription = "返回", onClick = onBack)
            // 搜索输入框：48dp，容纳完整的清空按钮点击范围。
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(AppShapes.medium)
                    .background(AppColors.surface)
                    .border(1.dp, AppColors.borderStrong, AppShapes.medium)
                    .padding(start = 12.dp, end = if (viewModel.query.isEmpty()) 12.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(AppIcons.Search, contentDescription = null, tint = AppColors.textMeta, modifier = Modifier.size(16.dp))
                Box(Modifier.weight(1f)) {
                    BasicTextField(
                        value = viewModel.queryField,
                        onValueChange = viewModel::onQueryChange,
                        textStyle = AppTypography.bodyBase.copy(color = AppColors.textPrimary),
                        cursorBrush = SolidColor(AppColors.accent),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { viewModel.onSearchSubmitted() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                        decorationBox = { inner ->
                            Box {
                                if (viewModel.query.isEmpty()) {
                                    Text("搜索文件名或正文", style = AppTypography.bodyBase, color = AppColors.textMeta)
                                }
                                inner()
                            }
                        },
                    )
                }
                if (viewModel.query.isNotEmpty()) {
                    AppIconButton(
                        icon = AppIcons.Close,
                        contentDescription = "清空",
                        onClick = viewModel::clear,
                        modifier = Modifier.size(48.dp),
                        tint = AppColors.textMeta,
                        iconSize = 16.dp,
                    )
                }
            }
        }

        if (viewModel.totalNoteCount > 0) {
            Column(Modifier.fillMaxWidth().padding(horizontal = AppSpacing.screenPaddingHorizontal, vertical = 8.dp)) {
                Text(
                    viewModel.cachedNoteCount?.let { "正文可搜索 $it / ${viewModel.totalNoteCount} 篇" }
                        ?: "正在统计可搜索的正文…",
                    style = AppTypography.bodySmall,
                    color = AppColors.textSecondary,
                )
                Text("文件名覆盖全部已索引笔记；正文覆盖已打开或已下载的笔记。",
                    style = AppTypography.caption, color = AppColors.textTertiary)
                if (viewModel.cachedNoteCount?.let { it < viewModel.totalNoteCount } == true) {
                    SecondaryButton(text = "管理离线下载", onClick = onManageOffline)
                    Text("在文件夹菜单选择“下载供离线阅读”，下载后即可搜索正文。",
                        style = AppTypography.caption, color = AppColors.textTertiary)
                }
            }
        }

        when {
            viewModel.isIdle -> Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = AppSpacing.screenBottomPadding),
            ) {
                if (viewModel.recentQueries.isNotEmpty()) {
                    RecentSearches(queries = viewModel.recentQueries, onSelect = viewModel::applyRecent)
                }
                EmptyState(
                    icon = AppIcons.Search,
                    title = "按文件名与正文搜索",
                    subtitle = if (viewModel.hasIndex) "输入关键词，搜索文件名与已缓存正文" else "还没有仓库索引，联网刷新一次后即可搜索",
                )
            }
            results.isEmpty() && contentMatches.isEmpty() -> Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = AppSpacing.screenBottomPadding),
            ) {
                EmptyState(
                    illustration = R.drawable.bookmark_search_v2,
                    title = if (viewModel.searchingContent) "正在搜索已缓存正文…" else "没有找到「${viewModel.query.trim()}」相关的笔记",
                    subtitle = if (viewModel.searchingContent) "缓存内容较多时，请稍候" else "试试更短的关键词，或下载更多笔记后重试",
                )
            }
            else -> {
                // 结果数量不设上限，走 LazyColumn（只组合可见行；与文件列表同一形态）
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = AppSpacing.screenBottomPadding),
                ) {
                    if (viewModel.searchingContent) item {
                        Text("正在搜索已缓存正文…", style = AppTypography.caption, color = AppColors.textTertiary,
                            modifier = Modifier.padding(horizontal = AppSpacing.screenPaddingHorizontal, vertical = 8.dp))
                    }
                    if (results.isNotEmpty()) {
                        item { SectionHeader("文件名匹配 · ${results.size}") }
                        itemsIndexed(results, key = { _, entry -> "n:${entry.path}" }) { index, entry ->
                            if (index > 0) AppHorizontalDivider()
                            SearchResultRow(
                                title = entry.name.removeSuffix(".md"),
                                detail = entry.path,
                                query = viewModel.query,
                                contentMatch = false,
                                onClick = {
                                    viewModel.onResultOpened()
                                    onOpenNote(entry.path)
                                },
                            )
                        }
                    }
                    if (contentMatches.isNotEmpty()) {
                        item { SectionHeader("正文匹配 · ${contentMatches.size}") }
                        itemsIndexed(contentMatches, key = { _, match -> "c:${match.entry.path}" }) { index, match ->
                            if (index > 0) AppHorizontalDivider()
                            SearchResultRow(
                                title = match.entry.name.removeSuffix(".md"),
                                detail = match.snippet,
                                query = viewModel.query,
                                contentMatch = true,
                                onClick = {
                                    viewModel.onResultOpened()
                                    onOpenNote(match.entry.path)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RecentSearches(queries: List<String>, onSelect: (String) -> Unit) {
    SectionHeader("最近搜索")
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.screenPaddingHorizontal, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(AppSpacing.sm),
    ) {
        queries.take(6).forEach { query ->
            AppChip(text = query, onClick = { onSelect(query) })
        }
    }
}

/** 两类结果共用布局，高亮仅在文字、查询或主题颜色变化时重算。 */
@Composable
private fun SearchResultRow(
    title: String,
    detail: String,
    query: String,
    contentMatch: Boolean,
    onClick: () -> Unit,
) {
    val matchColor = AppColors.calloutNoteTitle
    val matchStyle = remember(matchColor) { SpanStyle(color = matchColor, fontWeight = FontWeight.SemiBold) }
    val titleText = remember(title, query, matchStyle) { highlightSearchMatches(title, query, matchStyle) }
    val detailText = remember(detail, query, contentMatch, matchStyle) {
        if (contentMatch) highlightSearchMatches(detail, normalizeContentQuery(query), matchStyle) else AnnotatedString(detail)
    }
    // LazyColumn 行回收时不重放入场动画。
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = AppSpacing.screenPaddingHorizontal, vertical = AppSpacing.listRowVertical),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.md),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(titleText, style = AppTypography.rowTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                detailText,
                style = AppTypography.caption,
                color = AppColors.textTertiary,
                maxLines = if (contentMatch) 2 else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(AppIcons.ChevronRight, contentDescription = null, tint = AppColors.textMeta, modifier = Modifier.size(16.dp))
    }
}

@Preview(name = "搜索结果 · 小屏", showBackground = true, widthDp = 320)
@Preview(name = "搜索结果 · 深色", showBackground = true, widthDp = 320, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SearchResultsPreview() {
    AppTheme {
        Column(Modifier.fillMaxSize().background(AppColors.background)) {
            RecentSearches(
                queries = listOf("同步", "知识库", "git rebase", "一条用于检查小屏幕换行和省略的较长搜索关键词", "TODO", "阅读笔记"),
                onSelect = {},
            )
            SectionHeader("文件名匹配")
            SearchResultRow("知识库同步方案与移动端离线阅读的长标题示例", "工作/知识管理/同步方案.md", "同步", false, {})
            SectionHeader("正文匹配")
            SearchResultRow("每周回顾", "先完成笔记同步，再检查离线内容；同步状态会显示在首页。", "同步", true, {})
        }
    }
}
