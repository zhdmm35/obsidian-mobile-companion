package com.obsidiancompanion.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** App 设置快照。repoId = "owner/repo"，是所有缓存与用户 metadata 的作用域键（§69/§70）。 */
data class AppSettings(
    val owner: String? = null,
    val repo: String? = null,
    val defaultBranch: String? = null,
    val isOnboarded: Boolean = false,
    val autoRefresh: Boolean = true,
    /** 连接时记录的写权限（permissions.push）；null = 未知，编辑入口不拦截，由保存时的错误提示兜底。 */
    val canWrite: Boolean? = null,
    /** 当前仓库最近使用的收集目录；仅给新分享预填，不修改已有草稿。 */
    val captureFolder: String = "",
    val captureInbox: Boolean = false,
    val dailyNoteFolder: String = "",
    val dailyNoteTemplate: String = "daily",
    val readingAppearance: ReadingAppearance = ReadingAppearance(),
) {
    val repoId: String? get() = if (owner != null && repo != null) "$owner/$repo" else null
}

private val Context.settingsDataStore by preferencesDataStore(name = "settings")

/**
 * App 设置（DataStore，§14）：仓库选择（owner/repo/defaultBranch，branch 来自 GitHub metadata，不假设 main）
 * 与 onboarding 标记、自动刷新开关。Token 不在这里 —— 见 CredentialStore。
 */
class SettingsRepository(private val context: Context) {

    val flow: Flow<AppSettings> = context.settingsDataStore.data.map { p ->
        val repoId = p[OWNER]?.let { owner -> p[REPO]?.let { "$owner/$it" } }
        AppSettings(
            owner = p[OWNER],
            repo = p[REPO],
            defaultBranch = p[BRANCH],
            isOnboarded = p[ONBOARDED] ?: false,
            autoRefresh = p[AUTO_REFRESH] ?: true,
            canWrite = p[CAN_WRITE],
            captureInbox = repoId?.let { p[booleanPreferencesKey("capture_inbox:$it")] } ?: false,
            captureFolder = repoId?.let { p[captureFolderKey(it)] } ?: "",
            dailyNoteFolder = repoId?.let { p[dailyFolderKey(it)] } ?: "",
            dailyNoteTemplate = repoId?.let { p[dailyTemplateKey(it)] } ?: "daily",
            readingAppearance = ReadingAppearance(p[READER_FONT_SIZE] ?: 17, p[READER_LINE_SPACING] ?: 100).normalized(),
        )
    }

    suspend fun setRepository(owner: String, repo: String, defaultBranch: String, canWrite: Boolean? = null) {
        context.settingsDataStore.edit { p ->
            p[OWNER] = owner
            p[REPO] = repo
            p[BRANCH] = defaultBranch
            if (canWrite != null) p[CAN_WRITE] = canWrite else p.remove(CAN_WRITE)
        }
    }

    suspend fun setOnboarded(value: Boolean) {
        context.settingsDataStore.edit { it[ONBOARDED] = value }
    }

    suspend fun setAutoRefresh(value: Boolean) {
        context.settingsDataStore.edit { it[AUTO_REFRESH] = value }
    }

    suspend fun setReadingAppearance(value: ReadingAppearance) {
        val next = value.normalized()
        context.settingsDataStore.edit {
            it[READER_FONT_SIZE] = next.fontSize
            it[READER_LINE_SPACING] = next.lineSpacing
        }
    }

    suspend fun setCaptureInbox(repoId: String, inbox: Boolean) {
        context.settingsDataStore.edit { it[booleanPreferencesKey("capture_inbox:$repoId")] = inbox }
    }

    suspend fun setCaptureFolder(repoId: String, folder: String) {
        context.settingsDataStore.edit { it[captureFolderKey(repoId)] = folder }
    }

    suspend fun setDailyNotePreferences(repoId: String, folder: String, templateId: String) {
        context.settingsDataStore.edit {
            it[dailyFolderKey(repoId)] = folder
            it[dailyTemplateKey(repoId)] = templateId
        }
    }

    /** 重连/重置 onboarding：清仓库选择与完成标记（保留 Token 与用户 metadata）。 */
    suspend fun clearRepository() {
        context.settingsDataStore.edit { p ->
            p.remove(OWNER)
            p.remove(REPO)
            p.remove(BRANCH)
            p.remove(CAN_WRITE)
            p[ONBOARDED] = false
        }
    }

    private companion object {
        fun captureFolderKey(repoId: String) = stringPreferencesKey("capture_folder:$repoId")
        fun dailyFolderKey(repoId: String) = stringPreferencesKey("daily_note_folder:$repoId")
        fun dailyTemplateKey(repoId: String) = stringPreferencesKey("daily_note_template:$repoId")
        val OWNER = stringPreferencesKey("owner")
        val REPO = stringPreferencesKey("repo")
        val BRANCH = stringPreferencesKey("default_branch")
        val ONBOARDED = booleanPreferencesKey("is_onboarded")
        val AUTO_REFRESH = booleanPreferencesKey("auto_refresh")
        val CAN_WRITE = booleanPreferencesKey("can_write")
        val READER_FONT_SIZE = intPreferencesKey("reader_font_size")
        val READER_LINE_SPACING = intPreferencesKey("reader_line_spacing")
    }
}
