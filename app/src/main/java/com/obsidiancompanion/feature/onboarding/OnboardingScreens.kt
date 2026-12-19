package com.obsidiancompanion.feature.onboarding

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.obsidiancompanion.AppGraph
import com.obsidiancompanion.R
import com.obsidiancompanion.core.design.AppColors
import com.obsidiancompanion.core.design.AppIcons
import com.obsidiancompanion.core.design.AppShapes
import com.obsidiancompanion.core.design.AppTypography
import com.obsidiancompanion.core.ui.AppIconButton
import com.obsidiancompanion.core.ui.DotsIndicator
import com.obsidiancompanion.core.ui.GhostButton
import com.obsidiancompanion.core.ui.PrimaryButton
import com.obsidiancompanion.core.ui.SecondaryButton
import com.obsidiancompanion.data.github.GithubRepo
import com.obsidiancompanion.model.DomainError
import kotlinx.coroutines.launch

/** Token 校验后的仓库列表状态（§12：Loading / Content / Error / Empty 全覆盖）。 */
sealed interface RepoListUiState {
    data object Loading : RepoListUiState
    data class Content(val repos: List<GithubRepo>) : RepoListUiState
    data object Empty : RepoListUiState
    data class Error(val message: String) : RepoListUiState
}

/**
 * Onboarding 共享 ViewModel（Activity 级，Token/Repo/Confirm 跨屏保留状态）：
 * Token 验证（真实 /user）→ 仓库列表（真实 /user/repos）→ 选择 → metadata（default_branch）。
 */
class OnboardingViewModel : ViewModel() {

    var tokenInput by mutableStateOf("")
    var tokenError by mutableStateOf<String?>(null)
        private set
    var validating by mutableStateOf(false)
        private set
    var hasSavedToken by mutableStateOf(false)
        private set

    var repoState by mutableStateOf<RepoListUiState?>(null)
        private set
    var selectedRepo by mutableStateOf<GithubRepo?>(null)
        private set

    /** 「粘贴仓库链接」入口：输入、校验中与分类错误（§连接测试）。 */
    var urlInput by mutableStateOf("")
    var urlError by mutableStateOf<String?>(null)
        private set
    var urlChecking by mutableStateOf(false)
        private set

    /** 选中仓库的 metadata（default_branch 来源，不假设 main —— Phase 1 修正 #3）。 */
    var repoDetail by mutableStateOf<GithubRepo?>(null)
        private set

    init {
        hasSavedToken = AppGraph.credentials.getToken() != null
    }

    fun onTokenChange(value: String) {
        tokenInput = value
        if (tokenError != null) tokenError = null
    }

    /**
     * 验证输入的 Token：GET /user 通过才正式替换已保存凭据并加载仓库列表。
     * 候选 Token 仅用于本次验证请求，不替换全局凭据；失败或验证中断时旧登录保持不变。
     */
    fun submitToken(onSuccess: () -> Unit) {
        val token = tokenInput.trim()
        if (token.isEmpty()) {
            tokenError = "请先输入 GitHub Token"
            return
        }
        if (validating) return // 验证进行中：忽略重复提交
        validating = true
        tokenError = null
        viewModelScope.launch {
            try {
                when (val r = AppGraph.githubRemote.validateToken(token)) {
                    is com.obsidiancompanion.data.github.GitHubResult.Ok -> {
                        AppGraph.credentials.saveToken(token)
                        hasSavedToken = true
                        loadRepos()
                        onSuccess()
                    }
                    is com.obsidiancompanion.data.github.GitHubResult.Fail -> {
                        hasSavedToken = AppGraph.credentials.getToken() != null
                        tokenError = r.error.tokenMessage()
                    }
                    is com.obsidiancompanion.data.github.GitHubResult.NotModified -> Unit
                }
            } finally {
                validating = false
            }
        }
    }

    /** 使用已保存 Token 继续（重连场景，§67）。 */
    fun continueWithSavedToken(onSuccess: () -> Unit, onInvalid: (String) -> Unit) {
        if (validating) return
        validating = true
        tokenError = null
        viewModelScope.launch {
            try {
                when (val r = AppGraph.githubRemote.validateToken()) {
                    is com.obsidiancompanion.data.github.GitHubResult.Ok -> {
                        loadRepos()
                        onSuccess()
                    }
                    is com.obsidiancompanion.data.github.GitHubResult.Fail -> {
                        val message = r.error.tokenMessage()
                        tokenError = message
                        onInvalid(message)
                    }
                    is com.obsidiancompanion.data.github.GitHubResult.NotModified -> Unit
                }
            } finally {
                validating = false
            }
        }
    }

    fun loadRepos() {
        repoState = RepoListUiState.Loading
        viewModelScope.launch {
            when (val r = AppGraph.githubRemote.listRepositories()) {
                is com.obsidiancompanion.data.github.GitHubResult.Ok ->
                    repoState = if (r.value.isEmpty()) RepoListUiState.Empty else RepoListUiState.Content(r.value)
                is com.obsidiancompanion.data.github.GitHubResult.Fail ->
                    repoState = RepoListUiState.Error(r.error.tokenMessage())
                is com.obsidiancompanion.data.github.GitHubResult.NotModified -> Unit
            }
        }
    }

    fun selectRepo(repo: GithubRepo) {
        urlInput = ""
        urlError = null
        selectedRepo = repo
        repoDetail = null
        viewModelScope.launch {
            // metadata 读取（default_branch）；失败不阻塞 —— Download 阶段会重试
            when (val r = AppGraph.githubRemote.getRepository(repo.owner, repo.name)) {
                is com.obsidiancompanion.data.github.GitHubResult.Ok -> if (selectedRepo === repo) repoDetail = r.value
                else -> Unit
            }
        }
    }

    fun retryRepos() = loadRepos()

    fun onScan(value: String?) {
        val config = value?.let(::parsePhoneConfig)
        if (config == null) {
            urlError = "无法读取手机配置，请扫描 VaultSync 二维码或粘贴配置。"
            return
        }
        onUrlChange(value)
    }

    fun onUrlChange(value: String) {
        if (value != urlInput) {
            selectedRepo = null
            repoDetail = null
        }
        urlInput = value
        if (urlError != null) urlError = null
    }

    /**
     * 粘贴链接添加仓库：解析 → GET repos/{owner}/{repo} 实测连通与权限（连接测试）。
     * 成功等价于从列表选中（metadata 一并就位），由调用方导航到确认页；
     * 失败给出分类原因，测不出原因就如实说未知，不误报。
     */
    fun addRepoByUrl(onAdded: () -> Unit) {
        if (urlChecking) return
        val input = urlInput
        val phone = parsePhoneConfig(input)
        val parsed = if (phone != null) phone.owner to phone.repo else parseRepoInput(input)
        if (parsed == null) {
            urlError = "无法识别这个地址，示例：https://github.com/owner/repo"
            return
        }
        val (owner, repo) = parsed
        urlChecking = true
        urlError = null
        viewModelScope.launch {
            val r = AppGraph.githubRemote.getRepository(owner, repo)
            urlChecking = false
            if (input != urlInput) return@launch
            when (r) {
                is com.obsidiancompanion.data.github.GitHubResult.Ok -> {
                    if (phone != null && phone.branch != r.value.defaultBranch) {
                        urlError = "电脑使用 " + phone.branch + "，手机只支持默认分支 " + r.value.defaultBranch + "。请先核对电脑分支。"
                        return@launch
                    }
                    selectedRepo = r.value
                    repoDetail = r.value
                    onAdded()
                }
                is com.obsidiancompanion.data.github.GitHubResult.Fail -> {
                    urlError = r.error.repoAccessMessage()
                }
                is com.obsidiancompanion.data.github.GitHubResult.NotModified -> Unit
            }
        }
    }
}

/** 仓库访问失败分类文案：凭据 / 权限 / 不存在 / 网络 / 限流，其余如实标注未知原因。 */
private fun DomainError.repoAccessMessage(): String = when (this) {
    DomainError.Unauthorized -> "Token 无效或已过期，请返回上一步重新输入"
    DomainError.Forbidden -> "Token 无权访问该仓库，请确认已授权它"
    DomainError.NotFound -> "找不到该仓库：请检查地址，或确认 Token 已授权它"
    DomainError.NetworkUnavailable -> "网络不可用，请检查网络后重试"
    DomainError.RateLimited -> "GitHub 接口限流，请稍后再试"
    else -> "无法确认该仓库（原因未知：${this.name}），请稍后重试"
}

/** Token 阶段错误文案（§65：无效 Token 明确提示，不进入仓库选择）。 */
private fun DomainError.tokenMessage(): String = when (this) {
    DomainError.Unauthorized -> "Token 无效或已过期，请检查后重新输入"
    DomainError.Forbidden -> "Token 没有访问权限，请确认已授权该仓库"
    DomainError.RateLimited -> "GitHub 接口限流，请稍后再试"
    DomainError.NetworkUnavailable -> "网络不可用，请检查网络后重试"
    else -> "无法连接 GitHub，请稍后再试"
}

/** 极淡品牌纸纹背景（artwork/bg-welcome.jpg）；纸纹是浅色图，深色主题下换 palette 底色保文字对比。 */
@Composable
internal fun PaperBackground() {
    if (isSystemInDarkTheme()) {
        Box(Modifier.fillMaxSize().background(AppColors.background))
    } else {
        Image(
            painter = painterResource(R.drawable.bg_welcome),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/** Onboarding 1/6 —— 欢迎（文案按在线优先语义更新）；极淡的品牌纸纹背景（artwork/bg-welcome.jpg） */
@Composable
fun OnboardingWelcomeScreen(
    onStart: () -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        PaperBackground()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.weight(1f))
            // 品牌主视觉（artwork/hero-welcome.jpg 同款）：书 ↔ 手机同步插画，圆角卡片呈现
            Image(
                painter = painterResource(R.drawable.hero_welcome),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(190.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .border(1.dp, AppColors.borderStrong, RoundedCornerShape(28.dp)),
            )
            Spacer(Modifier.height(24.dp))
            Text("欢迎", style = AppTypography.displayLarge)
            Spacer(Modifier.height(10.dp))
            Text(
                "在手机上阅读你的 Obsidian Vault。\n笔记保存在 GitHub 仓库里，打开过的内容会缓存到手机，没有网络也能翻阅。",
                style = AppTypography.bodyBase,
                color = AppColors.textTertiary,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            Spacer(Modifier.height(28.dp))
            PrimaryButton(text = "连接 GitHub", onClick = onStart, block = true)
            Spacer(Modifier.height(28.dp))
            DotsIndicator(count = 5, current = 0)
            Spacer(Modifier.weight(1f))
        }
    }
}

/** Onboarding 2/6 —— GitHub Token（真实验证；可显隐 Token、直达创建页 + 权限示例，降低上手门槛） */
@Composable
fun OnboardingTokenScreen(
    onNext: () -> Unit,
    onOpenTokenPage: () -> Unit,
) {
    // Onboarding 三屏（Token/Repo/Confirm）共享 Activity 级 ViewModel，跨屏保留输入与选择
    val viewModel: OnboardingViewModel = androidx.lifecycle.viewmodel.compose.viewModel(
        viewModelStoreOwner = androidx.compose.ui.platform.LocalContext.current as androidx.lifecycle.ViewModelStoreOwner,
    )
    var showToken by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 30.dp, end = 30.dp, top = 76.dp),
    ) {
        Text("GitHub Token", style = AppTypography.displayLarge)
        Spacer(Modifier.height(10.dp))
        Text(
            "Token 只用于访问你的私人 Vault 仓库，不会用于其他用途。",
            style = AppTypography.bodyBase,
            color = AppColors.textTertiary,
        )
        Spacer(Modifier.height(20.dp))
        BasicTextField(
            value = viewModel.tokenInput,
            onValueChange = viewModel::onTokenChange,
            enabled = !viewModel.validating,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            visualTransformation = if (showToken) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            textStyle = AppTypography.codeInline.copy(color = AppColors.textPrimary),
            cursorBrush = SolidColor(AppColors.accent),
            singleLine = true,
            decorationBox = { inner ->
                Row(
                    modifier = Modifier
                        .height(48.dp)
                        .clip(AppShapes.medium)
                        .background(AppColors.surface)
                        .border(1.dp, if (viewModel.tokenError == null) AppColors.borderStrong else AppColors.danger, AppShapes.medium),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f).padding(start = 14.dp)) {
                        if (viewModel.tokenInput.isEmpty()) {
                            Text("github_pat_••••••••••••", style = AppTypography.codeInline, color = AppColors.textMeta)
                        }
                        inner()
                    }
                    AppIconButton(
                        icon = AppIcons.Eye,
                        contentDescription = if (showToken) "隐藏 Token" else "显示 Token",
                        onClick = { showToken = !showToken },
                        tint = if (showToken) AppColors.accent else AppColors.textMeta,
                        iconSize = 18.dp,
                    )
                }
            },
        )
        if (viewModel.tokenError != null) {
            Text(
                viewModel.tokenError!!,
                style = AppTypography.caption,
                color = AppColors.danger,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
            )
        } else {
            Spacer(Modifier.height(12.dp))
        }
        PrimaryButton(
            text = if (viewModel.validating) "正在验证……" else "下一步",
            onClick = { viewModel.submitToken(onNext) },
            enabled = !viewModel.validating, // 验证期间防重复提交
            block = true,
        )
        if (viewModel.hasSavedToken) {
            Spacer(Modifier.height(10.dp))
            GhostButton(
                text = "使用已保存的 Token 继续",
                onClick = { viewModel.continueWithSavedToken(onNext) { } },
                enabled = !viewModel.validating,
                small = true,
            )
            Spacer(Modifier.height(6.dp))
        } else {
            Spacer(Modifier.height(14.dp))
        }
        Text(
            "创建方法（最短路径）：",
            style = AppTypography.caption,
            color = AppColors.textTertiary,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            "1. 点下方按钮打开 GitHub，登录后填写 Token name 和 Expiration\n" +
                "2. Resource owner 选择你的 Vault 所属账号或组织\n" +
                "3. Repository access 选 Only select repositories，再选你的 Vault 仓库\n" +
                "4. Permissions 中把 Contents 设为 Read and write\n" +
                "5. 点 Generate token，复制生成的 Token，回到这里粘贴并点「下一步」",
            style = AppTypography.caption,
            color = AppColors.textTertiary,
        )
        Spacer(Modifier.height(10.dp))
        // 权限配置示例：照着这两项勾选即可（页面默认可能未配置 Contents 写权限）
        Text(
            buildString {
                appendLine("Repository access（仓库访问）")
                appendLine("Only select repositories → 选择你的 Vault")
                appendLine()
                appendLine("Repository permissions（仓库权限）")
                append("Contents → Read and write")
            },
            style = AppTypography.bodySmall,
            color = AppColors.textTertiary,
            modifier = Modifier
                .fillMaxWidth()
                .clip(AppShapes.medium)
                .background(AppColors.surface)
                .border(1.dp, AppColors.border, AppShapes.medium)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        )
        Spacer(Modifier.height(12.dp))
        SecondaryButton(
            text = "打开 GitHub Token 创建页面",
            onClick = onOpenTokenPage,
            block = true,
            small = true,
        )
        Spacer(Modifier.height(28.dp))
        DotsIndicator(count = 5, current = 1)
    }
}
