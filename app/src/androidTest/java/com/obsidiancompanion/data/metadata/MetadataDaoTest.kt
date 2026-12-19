package com.obsidiancompanion.data.metadata

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.obsidiancompanion.data.metadata.entities.NoteUserMetadataEntity
import com.obsidiancompanion.data.metadata.entities.RecentSearchEntity
import com.obsidiancompanion.data.metadata.entities.RepoEntryEntity
import com.obsidiancompanion.data.metadata.entities.EntryKind
import com.obsidiancompanion.data.metadata.entities.PendingEditEntity
import com.obsidiancompanion.data.metadata.entities.CaptureDraftEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith

/** §74：收藏持久 / 最近阅读持久 / 最近搜索持久 / repo 作用域隔离 / Tree 刷新不碰用户 metadata。 */
@RunWith(AndroidJUnit4::class)
class MetadataDaoTest {

    @get:Rule
    val migrationHelper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java)

    private lateinit var db: AppDatabase

    @Before
    fun createDb() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun closeDb() = db.close()

    /* ── 收藏 / 最近阅读（§41：identity = repoId + path，与 blobSha 无关）──── */

    @Test
    fun favoritePersistsAndMarkReadPreservesIt() = runTest {
        val dao = db.noteMetadataDao()
        dao.setFavorite("o/r", "Java/Spring Boot.md", true)
        dao.markRead("o/r", "Java/Spring Boot.md", readAt = 111L)

        val one = dao.observeOne("o/r", "Java/Spring Boot.md").first()!!
        assertTrue(one.isFavorite)
        assertEquals(111L, one.lastReadAt)
    }

    @Test
    fun setFavoritePreservesLastRead() = runTest {
        val dao = db.noteMetadataDao()
        dao.markRead("o/r", "A.md", readAt = 222L)
        dao.setFavorite("o/r", "A.md", true)
        val one = dao.observeOne("o/r", "A.md").first()!!
        assertTrue(one.isFavorite)
        assertEquals(222L, one.lastReadAt)
    }

    @Test
    fun readingPositionIsScopedAndPreservesFavoriteAndReadTime() = runTest {
        val dao = db.noteMetadataDao()
        dao.setFavorite("repoA", "A.md", true)
        dao.markRead("repoA", "A.md", 222L)
        dao.saveReadingPosition("repoA", "A.md", "sha1", 12, 48)
        dao.saveReadingPosition("repoB", "A.md", "sha2", 3, 10)
        assertEquals(12, dao.get("repoA", "A.md")!!.readingItemIndex)
        assertEquals(48, dao.get("repoA", "A.md")!!.readingScrollOffset)
        assertEquals(3, dao.get("repoB", "A.md")!!.readingItemIndex)
        dao.setFavorite("repoA", "A.md", false)
        dao.markRead("repoA", "A.md", 333L)
        assertEquals("sha1", dao.get("repoA", "A.md")!!.readingBlobSha)
        assertEquals(12, dao.get("repoA", "A.md")!!.readingItemIndex)
        assertEquals(333L, dao.get("repoA", "A.md")!!.lastReadAt)
        assertFalse(dao.get("repoA", "A.md")!!.isFavorite)
        assertNull(dao.get("repoA", "B.md"))
    }

    @Test
    fun recentReadOrderedDesc() = runTest {
        val dao = db.noteMetadataDao()
        dao.markRead("o/r", "A.md", 100L)
        dao.markRead("o/r", "B.md", 300L)
        dao.markRead("o/r", "C.md", 200L)
        val reads = dao.observeRecentRead("o/r", 10).first()
        assertEquals(listOf("B.md", "C.md", "A.md"), reads.map { it.path })
    }

    /* ── repo 作用域隔离（§68-70）────────────────────────────── */

    @Test
    fun repoScopeIsolation() = runTest {
        val dao = db.noteMetadataDao()
        dao.setFavorite("repoA", "Java.md", true)
        dao.setFavorite("repoB", "Java.md", false)

        assertTrue(dao.observeOne("repoA", "Java.md").first()!!.isFavorite)
        assertFalse(dao.observeOne("repoB", "Java.md").first()!!.isFavorite)
        assertEquals(0, dao.observeFavorites("repoB").first().size)
        assertEquals(1, dao.observeFavorites("repoA").first().size)
    }

    /* ── Tree 刷新不覆盖用户 metadata；远端删除不删 metadata（§43）──────── */

    @Test
    fun treeReplaceDoesNotTouchUserMetadata() = runTest {
        val entries = db.repoEntryDao()
        val dao = db.noteMetadataDao()

        entries.insertAll(listOf(entry("o/r", "A.md", "sha-old")))
        dao.setFavorite("o/r", "A.md", true)

        // 模拟 Tree refresh：整表替换
        db.withTransaction {
            entries.deleteByRepo("o/r")
            entries.insertAll(listOf(entry("o/r", "A.md", "sha-new")))
        }

        assertTrue(dao.observeOne("o/r", "A.md").first()!!.isFavorite)
        assertEquals("sha-new", entries.get("o/r", "A.md")!!.blobSha)
    }

    @Test
    fun deletedRemoteNoteKeepsMetadata() = runTest {
        val entries = db.repoEntryDao()
        val dao = db.noteMetadataDao()
        entries.insertAll(listOf(entry("o/r", "A.md", "sha1")))
        dao.setFavorite("o/r", "A.md", true)

        // 远端删除 → Tree 只是不再包含该 path；metadata 保留（UI 侧按当前 Tree 过滤）
        db.withTransaction {
            entries.deleteByRepo("o/r")
            entries.insertAll(emptyList())
        }
        assertTrue(dao.observeOne("o/r", "A.md").first()!!.isFavorite)
    }

    /* ── Tree 缓存观测 ──────────────────────────────────────── */

    @Test
    fun treeObserveAllAndState() = runTest {
        val entries = db.repoEntryDao()
        entries.insertAll(
            listOf(
                entry("o/r", "Java", "tree1", kind = EntryKind.DIRECTORY),
                entry("o/r", "Java/A.md", "blob1"),
            ),
        )
        val all = entries.observeAll("o/r").first()
        assertEquals(2, all.size)
        assertEquals(EntryKind.DIRECTORY, all.first { it.path == "Java" }.kind)
        assertEquals("Java", all.first { it.path == "Java/A.md" }.parentPath)
    }

    /* ── 最近搜索（§28）────────────────────────────────────── */

    @Test
    fun recentSearchUpsertDedupesAndReorders() = runTest {
        val dao = db.recentSearchDao()
        dao.record("o/r", "Spring", 100L)
        dao.record("o/r", "Git", 200L)
        dao.record("o/r", "Spring", 300L) // 重复 query → 只更新时间

        val recent = dao.observeRecent("o/r", 10).first()
        assertEquals(listOf("Spring", "Git"), recent.map { it.query })
    }

    @Test
    fun recentSearchScopedByRepo() = runTest {
        val dao = db.recentSearchDao()
        dao.record("repoA", "Spring", 100L)
        dao.record("repoB", "Spring", 100L)
        assertEquals(1, dao.observeRecent("repoA", 10).first().size)
    }

    @Test
    fun draftsObserveAllReposOrderedByTime_andDeleteOnlyExactSnapshot() = runTest {
        val dao = db.pendingEditDao()
        val older = PendingEditEntity("repoA", "A.md", "sha1", "old", 100L)
        val newer = PendingEditEntity("repoB", "A.md", "sha2", "other repo", 200L)
        dao.upsert(older)
        dao.upsert(newer)
        assertEquals(listOf(newer, older), dao.observeAll().first())
        val changed = older.copy(content = "modified", updatedAt = 300L)
        dao.upsert(changed)
        assertEquals(0, dao.deleteIfUnchanged(older.repoId, older.path, older.baseSha, older.content, older.updatedAt))
        assertEquals(changed, dao.get(older.repoId, older.path))
        assertEquals(1, dao.deleteIfUnchanged(changed.repoId, changed.path, changed.baseSha, changed.content, changed.updatedAt))
        assertEquals(listOf(newer), dao.observeAll().first())
    }

    @Test
    fun draftQueriesOnlyReturnShortPreviewsAndMetadataUpdatesKeepBody() = runTest {
        val captures = db.captureDraftDao()
        val body = "😀正文".repeat(10_000)
        val row = CaptureDraftEntity("one", body, "old", "", 100L)
        captures.insert(row)
        assertEquals(1, captures.observeCount().first())
        val preview = captures.observeSummaries().first().single().preview
        assertEquals(160, preview.codePointCount(0, preview.length))
        assertTrue(body.startsWith(preview))
        captures.update(row.id, "old", "", 200L)
        assertEquals(row, captures.get(row.id))
        captures.update(row.id, "new", "Inbox", 300L)
        assertEquals(body, captures.get(row.id)!!.text)
        assertEquals(0, captures.deleteIfUnchanged(row.id, row.text, row.name, row.folder, row.updatedAt))
        val changed = captures.get(row.id)!!
        assertEquals(1, captures.deleteIfUnchanged(changed.id, changed.text, changed.name, changed.folder, changed.updatedAt))
        assertEquals(0, captures.update(row.id, "new", "", 400L))
        db.pendingEditDao().upsert(PendingEditEntity("o/r", "A.md", "sha", body, 1L))
        assertEquals(1, db.pendingEditDao().observeCount().first())
        assertEquals(preview, db.pendingEditDao().observeSummaries().first().single().preview)
    }

    @Test
    fun migrationFromVersion2KeepsFavoritesSearchTreeAndPendingEdits() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-perf-test.db"
        context.deleteDatabase(name)
        try {
            seedHistoricalDatabase(name, 2)
            migrationHelper.runMigrationsAndValidate(name, 5, true, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5).close()
            Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addMigrations(AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5).build().let { upgraded ->
                    try {
                        assertEquals("sha", upgraded.repoEntryDao().get("o/r", "A.md")!!.blobSha)
                        assertTrue(upgraded.noteMetadataDao().observeOne("o/r", "A.md").first()!!.isFavorite)
                        assertEquals("keyword", upgraded.recentSearchDao().observeRecent("o/r", 10).first().single().query)
                        assertEquals("edited", upgraded.pendingEditDao().get("o/r", "A.md")!!.content)
                        assertEquals(0, upgraded.captureDraftDao().observeCount().first())
                        upgraded.captureDraftDao().insert(CaptureDraftEntity("one", "body", "name", "", 4L))
                        assertEquals(1, upgraded.captureDraftDao().observeCount().first())
                    } finally { upgraded.close() }
                }
        } finally { context.deleteDatabase(name) }
    }

    @Test
    fun migrationFromVersion1KeepsNotesAndCreatesDraftTables() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-v1-test.db"
        context.deleteDatabase(name)
        try {
            seedHistoricalDatabase(name, 1)
            migrationHelper.runMigrationsAndValidate(name, 5, true,
                AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5).close()
            Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addMigrations(AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5).build().let { upgraded ->
                    try {
                        assertEquals("sha", upgraded.repoEntryDao().get("o/r", "A.md")!!.blobSha)
                        assertTrue(upgraded.noteMetadataDao().observeOne("o/r", "A.md").first()!!.isFavorite)
                        upgraded.pendingEditDao().upsert(PendingEditEntity("o/r", "A.md", "sha", "body", 1L))
                        assertEquals("body", upgraded.pendingEditDao().get("o/r", "A.md")!!.content)
                        assertEquals(0, upgraded.captureDraftDao().observeCount().first())
                    } finally { upgraded.close() }
                }
        } finally { context.deleteDatabase(name) }
    }

    @Test
    fun migrationFromVersion3KeepsMetadataAndDraftsAndInitializesReadingPosition() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "migration-reading-position-test.db"
        context.deleteDatabase(name)
        try {
            seedHistoricalDatabase(name, 3)
            migrationHelper.runMigrationsAndValidate(name, 5, true, AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5).close()
            val upgraded = Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addMigrations(AppDatabase.MIGRATION_3_4, AppDatabase.MIGRATION_4_5).build()
            try {
                val metadata = upgraded.noteMetadataDao().get("o/r", "A.md")!!
                assertTrue(metadata.isFavorite)
                assertNull(metadata.readingBlobSha)
                assertEquals(0, metadata.readingItemIndex)
                assertEquals(0, metadata.readingScrollOffset)
                assertEquals("edited", upgraded.pendingEditDao().get("o/r", "A.md")!!.content)
                assertEquals("capture body", upgraded.captureDraftDao().get("capture")!!.text)
                upgraded.noteMetadataDao().saveReadingPosition("o/r", "A.md", "sha", 4, 20)
                assertTrue(upgraded.noteMetadataDao().get("o/r", "A.md")!!.isFavorite)
                assertEquals(4, upgraded.noteMetadataDao().get("o/r", "A.md")!!.readingItemIndex)
            } finally { upgraded.close() }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun migrationFromVersion4KeepsCaptureAndAllowsEditing() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val name = "capture-v4-test.db"
        context.deleteDatabase(name)
        try {
            migrationHelper.createDatabase(name, 4).use {
                it.execSQL("INSERT INTO capture_drafts VALUES ('old', 'text', 'name', '', 1)")
            }
            migrationHelper.runMigrationsAndValidate(name, 5, true, AppDatabase.MIGRATION_4_5).close()
            val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
            try {
                val dao = db.captureDraftDao()
                val old = dao.get("old")!!
                assertNull(old.repoId)
                assertEquals("text", old.text)
                val edited = old.copy(text = "新版", repoId = "o/r", inbox = true)
                assertEquals(1, dao.replace(edited))
                assertEquals(edited, dao.get("old"))
            } finally { db.close() }
        } finally { context.deleteDatabase(name) }
    }

    /** 从固定 JSON 建旧库，未来修改当前 Entity 也不会改写测试的历史结构。 */
    private fun seedHistoricalDatabase(name: String, version: Int) {
        migrationHelper.createDatabase(name, version).use { old ->
            old.execSQL("INSERT INTO repo_entries VALUES ('o/r', 'A.md', 'A.md', NULL, 'MARKDOWN', 'sha', 10, NULL)")
            old.execSQL("INSERT INTO note_user_metadata VALUES ('o/r', 'A.md', NULL, 1)")
            old.execSQL("INSERT INTO recent_searches VALUES ('o/r', 'keyword', 2)")
            if (version >= 2) old.execSQL("INSERT INTO pending_edits VALUES ('o/r', 'A.md', 'sha', 'edited', 3)")
            if (version >= 3) old.execSQL("INSERT INTO capture_drafts VALUES ('capture', 'capture body', 'name', '', 4)")
        }
    }

    private fun entry(repoId: String, path: String, sha: String, kind: EntryKind = EntryKind.MARKDOWN) =
        RepoEntryEntity(
            repoId = repoId,
            path = path,
            name = path.substringAfterLast('/'),
            parentPath = path.substringBeforeLast('/').ifEmpty { null },
            kind = kind,
            blobSha = sha,
            size = 10L,
            observedChangedAt = null,
        )
}
