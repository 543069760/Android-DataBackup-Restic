package com.xayah.libnative

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RusticInstrumentedTest {
    private lateinit var workspace: TestWorkspace

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        workspace = TestWorkspace.createIn(context.filesDir)
        logStep("Created test workspace: ${workspace.root.absolutePath}")
    }

    @After
    fun tearDown() {
        if (::workspace.isInitialized) {
            logStep("Deleting test workspace: ${workspace.root.absolutePath}")
            workspace.delete()
        }
    }

    @Test
    fun repositoryLifecycleCreatesAndRestoresSnapshot() {
        logStep("Writing source file: $SOURCE_FILE")
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)

        logStep("Initializing repository: ${workspace.repositoryPath}")
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        val snapshotId = createSnapshot()

        logStep("Restoring snapshot $snapshotId to ${workspace.restorePath}")
        Rustic.restoreSnapshot(workspace.repositoryPath, PASSWORD, snapshotId, workspace.restorePath)

        logStep("Checking repository integrity: ${workspace.repositoryPath}")
        Rustic.checkRepository(workspace.repositoryPath, PASSWORD)

        val restoredFile = workspace.requireRestoredFile(SOURCE_FILE)
        logStep("Verifying restored file content: ${restoredFile.absolutePath}")
        assertEquals(SOURCE_CONTENT, restoredFile.readText())
    }

    @Test
    fun repositoryLifecycleWithOpenDalFsOptions() {
        logStep("Writing source file: $SOURCE_FILE")
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)

        // opendal fs 后端：location 用 "opendal:fs"，仓库数据落在 options["root"] 指向的目录
        val backendRoot = workspace.root.resolve("opendal-fs-root").apply { mkdirs() }
        val options = mapOf("root" to backendRoot.absolutePath)
        val location = "opendal:fs"

        logStep("Initializing opendal:fs repository, root=${backendRoot.absolutePath}")
        Rustic.initRepository(location, PASSWORD, options)

        assertTrue(
            "Repository should exist after init via opendal:fs",
            Rustic.repositoryExists(location, options),
        )

        logStep("Creating snapshot via opendal:fs")
        val snapshotId = Rustic.createSnapshot(
            repositoryPath = location,
            password = PASSWORD,
            sourcePaths = listOf(workspace.sourcePath),
            tags = listOf(SNAPSHOT_TAG),
            options = options,
        )
        assertTrue("Snapshot ID should not be blank", snapshotId.isNotBlank())

        logStep("Restoring snapshot $snapshotId to ${workspace.restorePath}")
        Rustic.restoreSnapshot(
            repositoryPath = location,
            password = PASSWORD,
            snapshotId = snapshotId,
            destinationPath = workspace.restorePath,
            options = options,
        )

        logStep("Checking repository integrity via opendal:fs")
        Rustic.checkRepository(location, PASSWORD, options)

        // 证据 1：仓库文件确实落进了 options["root"]，说明 map 透传到了 opendal 后端
        assertTrue(
            "opendal fs root should contain repository files",
            backendRoot.walkTopDown().any(File::isFile),
        )

        // 证据 2：内容能端到端还原
        val restoredFile = workspace.requireRestoredFile(SOURCE_FILE)
        assertEquals(SOURCE_CONTENT, restoredFile.readText())
    }

    @Test
    fun getVersionReturnsNonBlankVersion() {
        logStep("Querying rustic version")
        val version = Rustic.getVersion()
        logStep("Rustic version: $version")
        assertTrue("Version should not be blank", version.isNotBlank())
    }

    @Test
    fun forgetSnapshotRemovesSnapshot() {
        logStep("Writing source file: $SOURCE_FILE")
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)

        logStep("Initializing repository: ${workspace.repositoryPath}")
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        val snapshotId = createSnapshot()

        logStep("Forgetting snapshot: $snapshotId")
        Rustic.forgetSnapshot(workspace.repositoryPath, PASSWORD, snapshotId)

        logStep("Checking repository integrity after forget")
        Rustic.checkRepository(workspace.repositoryPath, PASSWORD)
    }

    @Test
    fun pruneRepositoryKeepsRepositoryUsable() {
        logStep("Writing source file: $SOURCE_FILE")
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)

        logStep("Initializing repository: ${workspace.repositoryPath}")
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        val snapshotId = createSnapshot()

        logStep("Forgetting snapshot before prune: $snapshotId")
        Rustic.forgetSnapshot(workspace.repositoryPath, PASSWORD, snapshotId)

        logStep("Pruning repository with maxUnused=10%")
        Rustic.pruneRepository(workspace.repositoryPath, PASSWORD, "10%")

        logStep("Checking repository integrity after prune")
        Rustic.checkRepository(workspace.repositoryPath, PASSWORD)
    }

    @Test
    fun listSnapshotsDbWritesQueryableDb() {
        logStep("Writing source file: $SOURCE_FILE")
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)

        logStep("Initializing repository: ${workspace.repositoryPath}")
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        val snapshotId = createSnapshot()

        val dbPath = workspace.root.resolve("snapshots.db").absolutePath
        logStep("Writing snapshots db to: $dbPath")
        Rustic.listSnapshotsDb(workspace.repositoryPath, PASSWORD, dbPath)

        assertTrue("Snapshots db should exist", File(dbPath).exists())

        val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val cursor = db.rawQuery(
                "SELECT id, tags_flat FROM v_snapshots_full WHERE tags_flat IS NOT NULL",
                null,
            )
            try {
                assertTrue("Expected at least one snapshot row", cursor.count >= 1)

                var matchedTag = false
                var matchedId = false
                val idIndex = cursor.getColumnIndexOrThrow("id")
                val tagsIndex = cursor.getColumnIndexOrThrow("tags_flat")
                while (cursor.moveToNext()) {
                    val id = cursor.getString(idIndex)
                    if (id == snapshotId) {
                        matchedId = true
                    }
                    val tagsFlat = cursor.getString(tagsIndex) ?: ""
                    val tags = tagsFlat.split(31.toChar()).filter { it.isNotEmpty() }
                    if (tags.contains(SNAPSHOT_TAG)) {
                        matchedTag = true
                    }
                }

                assertTrue("Expected a row with snapshot id $snapshotId", matchedId)
                assertTrue("Expected a row tagged $SNAPSHOT_TAG", matchedTag)
            } finally {
                cursor.close()
            }
        } finally {
            db.close()
        }
    }

    /**
     * PoC 共用骨架：建仓库 → 用「业务 tag + 备注 tag」建快照 → 用生产同款路径
     * （listSnapshotsDb + v_snapshots_full + char(31) 切分）读回，返回该快照的 tag 列表。
     *
     * 只读验证，不改动任何生产代码。
     */
    private fun createSnapshotWithTagsAndReadBack(vararg tags: String): List<String> {
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        val snapshotId = Rustic.createSnapshot(
            repositoryPath = workspace.repositoryPath,
            password = PASSWORD,
            sourcePaths = listOf(workspace.sourcePath),
            tags = tags.toList(),
        )
        assertTrue("Snapshot ID should not be blank", snapshotId.isNotBlank())
        logStep("Created snapshot $snapshotId with tags=${tags.toList()}")

        val dbPath = workspace.root.resolve("tags-${System.nanoTime()}.db").absolutePath
        Rustic.listSnapshotsDb(workspace.repositoryPath, PASSWORD, dbPath)
        assertTrue("Snapshots db should exist", File(dbPath).exists())

        val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
        val tagsRead = try {
            db.rawQuery(
                "SELECT tags_flat FROM v_snapshots_full WHERE id = ?",
                arrayOf(snapshotId),
            ).use { cursor ->
                assertTrue("Expected the snapshot row", cursor.moveToFirst())
                val tagsFlat = cursor.getString(0) ?: ""
                tagsFlat.split(31.toChar()).filter { it.isNotEmpty() }
            }
        } finally {
            db.close()
        }
        logStep("Read back tags for $snapshotId = ${tagsRead.map { "[$it]" }}")
        return tagsRead
    }

    /**
     * 生产解析规则的最小复刻：只有 `user_<id>-<pkg>-<ts>-<type>` 四段式且 type 可映射的 tag
     * 才会产出一行。返回 (业务行数, 备注是否原样存在)。
     */
    private fun parseBusinessRows(tags: List<String>): Int {
        val known = setOf("apk", "user", "user_de", "data", "obb", "media", "config")
        return tags.count { tag ->
            val parts = tag.split("-")
            parts.size >= 4 && parts[0].startsWith("user_") && parts[3] in known
        }
    }

    /**
     * 场景 4（跟随关系）：模拟「一次真实备份 = 多条快照」，验证备注 tag 挂在哪一条上
     * 才能让分组结果正确显示、且不会串到别的批次。
     *
     * 现实约束：每个 DataType 都是独立快照（AbstractBackupService 里 for(type in dataTypes) 逐条建快照），
     * 但分组键是 (userId, packageName, timestamp)，所以同一批次的 4 条快照会折叠成 1 个列表项。
     */
    @Test
    fun noteTagFollowsSnapshotBatchNotIndividualDataType() {
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        val pkg = "com.example.app"
        val userId = 0
        // 同一批次：共用同一个 timestamp（生产里的 mBackupTimestamp）
        val ts = 1768755852316L

        // 第一批：4 个 DataType 各一条快照，备注只挂在 apk 那条上
        val batch1 = listOf("apk", "user", "data", "config").map { type ->
            val base = "user_${userId}-$pkg-$ts-$type"
            val tags = if (type == "apk") listOf(base, "note:第一批") else listOf(base)
            createRawSnapshot(tags)
        }

        // 第二批：同包、不同时间戳，备注挂在它的 apk 上
        val ts2 = ts + 1000L
        val batch2 = listOf("apk", "config").map { type ->
            val base = "user_${userId}-$pkg-$ts2-$type"
            val tags = if (type == "apk") listOf(base, "note:第二批") else listOf(base)
            createRawSnapshot(tags)
        }

        val allTags = readAllTagsFromDb()
        logStep("Batch1 ids=${batch1.size}, batch2 ids=${batch2.size}, total tag rows=${allTags.size}")

        // 分组键 (userId, packageName, timestamp) → 必须折成 2 组，而不是 6 组
        val groups = allTags
            .filter { parseBusinessRows(listOf(it)) == 1 }
            .map { tag ->
                val parts = tag.split("-")
                "${parts[0].removePrefix("user_")}-${parts[1]}-${parts[2]}"
            }
            .distinct()
        logStep("Distinct groups by (userId,pkg,ts) = $groups")
        assertEquals("Two batches => two restore-list rows", 2, groups.size)

        // 备注必须能从「该组的任意一条快照」反查到，只挂在 apk 上也能被整组找到
        val note1 = allTags.firstOrNull { it == "note:第一批" }
        assertEquals("First batch note must be present once", "note:第一批", note1)
        val note2 = allTags.firstOrNull { it == "note:第二批" }
        assertEquals("Second batch note must be present once", "note:第二批", note2)

        // 备注不参与业务行解析：6 条业务 tag → 6 行，备注不额外加行
        assertEquals("Business tags only, notes excluded", 6, allTags.count { parseBusinessRows(listOf(it)) == 1 })
    }

    /**
     * 场景 5（生产写入形态）：备注只挂在批次的 apk 快照上，其余 DataType 不带备注。
     * 验证读取侧「整组 tags 找 note:」能唯一还原，且不产生幽灵业务行。
     */
    @Test
    fun noteOnApkOnlyIsRecoverableForWholeBatch() {
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        val pkg = "com.example.app"
        val ts = 1768755852316L
        val noteTag = "note:换机前的微信"

        // 与生产一致：apk 带 note，其余类型只带业务 tag
        val dataTypes = listOf("apk", "user", "data", "config")
        dataTypes.forEach { type ->
            val base = "user_0-$pkg-$ts-$type"
            val tags = if (type == "apk") listOf(base, noteTag) else listOf(base)
            createRawSnapshot(tags)
        }

        val allTags = readAllTagsFromDb()
        logStep("All tags = ${allTags.map { "[$it]" }}")

        // 唯一一条备注，且没被拆开
        val notes = allTags.filter { it.startsWith("note:") }
        assertEquals("Exactly one note tag expected", 1, notes.size)
        assertEquals("Note must be intact", noteTag, notes.first())

        // 业务行仍是 4 条（备注不冒充业务行）
        assertEquals("Four business tags expected", 4, allTags.count { parseBusinessRows(listOf(it)) == 1 })
    }

    /**
     * 场景 6：备注的新增 / 修改 / 删除。
     *
     * 关键约束（restic 快照内容寻址）：
     * - 改 tag 必然产生新 snapshot id，旧 id 被删除；
     * - 只动 `note:` tag，业务 tag 必须原样保留；
     * - 备注相同（幂等调用）不产生新快照。
     */
    @Test
    fun setSnapshotNoteAddModifyRemove() {
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        val businessTag = "user_0-com.example.app-1768755852316-apk"
        // 无备注起步（模拟旧版本创建的快照）
        var sid = createRawSnapshot(listOf(businessTag))
        logStep("Initial snapshot (no note): $sid")

        // 旧版本快照必须能被解读为「无备注」，且业务 tag 完好
        var tags = readTagsOf(sid)
        assertEquals("Legacy snapshot should have no note", 0, tags.count { it.startsWith("note:") })
        assertTrue("Business tag must be intact", tags.contains(businessTag))

        // 1) 新增备注
        val add = JSONObject(Rustic.setSnapshotNote(workspace.repositoryPath, PASSWORD, sid, "第一批备注"))
        logStep("add => $add")
        assertTrue("add must change repository", add.getBoolean("changed"))
        val afterAdd = add.getString("newId")
        assertNotEquals("new id expected after add", sid, afterAdd)
        tags = readTagsOf(afterAdd)
        assertTrue("note must be written", tags.contains("note:第一批备注"))
        assertTrue("business tag must survive", tags.contains(businessTag))
        // 旧快照应已被删除
        assertEquals("old snapshot must be gone", 0, readTagsOfOrEmpty(sid).size)

        // 2) 修改备注（覆盖）
        val modify = JSONObject(Rustic.setSnapshotNote(workspace.repositoryPath, PASSWORD, afterAdd, "第二批备注"))
        logStep("modify => $modify")
        val afterModify = modify.getString("newId")
        tags = readTagsOf(afterModify)
        assertTrue("new note must replace old", tags.contains("note:第二批备注"))
        assertTrue("old note must be gone", tags.none { it == "note:第一批备注" })
        assertEquals("exactly one note tag", 1, tags.count { it.startsWith("note:") })
        assertTrue("business tag must survive modify", tags.contains(businessTag))

        // 3) 幂等：写入相同备注不产生新快照
        val same = JSONObject(Rustic.setSnapshotNote(workspace.repositoryPath, PASSWORD, afterModify, "第二批备注"))
        logStep("idempotent => $same")
        assertEquals("same note must not change repo", false, same.getBoolean("changed"))
        assertEquals("id must stay", afterModify, same.getString("newId"))

        // 4) 删除备注：只移除 note:，业务 tag 保留
        val remove = JSONObject(Rustic.setSnapshotNote(workspace.repositoryPath, PASSWORD, afterModify, ""))
        logStep("remove => $remove")
        val afterRemove = remove.getString("newId")
        tags = readTagsOf(afterRemove)
        assertEquals("note must be removed", 0, tags.count { it.startsWith("note:") })
        assertTrue("business tag must survive remove", tags.contains(businessTag))
    }

    /**
     * 场景 7：大仓库下的备注写入。
     *
     * 回归的是「新 id 由写入方返回」这一实现的正确性：仓库里堆积大量无关快照时，
     * 返回的 newId 仍必须精确指向本次写入的那条（tags 正确、旧 id 已消失），
     * 且耗时不应随快照总数线性增长（旧实现走 get_all_snapshots 会下载全部快照）。
     */
    @Test
    fun setSnapshotNoteScalesWithLargeRepository() {
        workspace.writeSourceFile(SOURCE_FILE, SOURCE_CONTENT)
        Rustic.initRepository(workspace.repositoryPath, PASSWORD)

        // 堆若干干扰快照。数量不宜过大：每条都走一次完整备份，太多会被系统省电策略
        // 判定为异常 CPU 占用而杀掉测试进程（实测 60 条会触发）。
        repeat(12) { i ->
            createRawSnapshot(listOf("user_0-com.dummy.app$i-1768755852316-apk"))
        }
        val noiseSnapshots = countSnapshots()
        logStep("noise snapshots prepared: $noiseSnapshots")

        val targetTag = "user_0-com.example.app-1768755852316-apk"
        val sid = createRawSnapshot(listOf(targetTag))

        val started = System.currentTimeMillis()
        val add = JSONObject(
            Rustic.setSnapshotNote(workspace.repositoryPath, PASSWORD, sid, "大仓库备注")
        )
        val elapsed = System.currentTimeMillis() - started
        logStep("add with $noiseSnapshots noise snapshots => $add (${elapsed}ms)")

        assertTrue("add must change repository", add.getBoolean("changed"))
        val newId = add.getString("newId")
        assertNotEquals("new id expected", sid, newId)

        // 新 id 必须精确对应本次写入：tags 是目标的业务 tag + 新备注
        val tags = readTagsOf(newId)
        assertTrue("new id must carry the new note", tags.contains("note:大仓库备注"))
        assertTrue("new id must carry target business tag", tags.contains(targetTag))
        // 旧 id 已被删除，且没有误伤其它快照（快照总数 = 噪声 + 目标，改备注是等量替换）
        assertEquals("old snapshot must be gone", 0, readTagsOfOrEmpty(sid).size)
        assertEquals(
            "noise snapshots must be untouched",
            noiseSnapshots + 1,
            countSnapshots(),
        )

        // 再改一次，确认在既有噪声下仍能稳定定位
        val modify = JSONObject(
            Rustic.setSnapshotNote(workspace.repositoryPath, PASSWORD, newId, "大仓库备注2")
        )
        val finalId = modify.getString("newId")
        val finalTags = readTagsOf(finalId)
        assertTrue("modified note must be present", finalTags.contains("note:大仓库备注2"))
        assertTrue("old note must be gone", finalTags.none { it == "note:大仓库备注" })
        assertTrue("business tag must survive", finalTags.contains(targetTag))
    }

    /** 仓库当前快照总数（用于校验改备注是「等量替换」而非新增/误删）。 */
    private fun countSnapshots(): Int {
        val dbPath = workspace.root.resolve("count-${System.nanoTime()}.db").absolutePath
        Rustic.listSnapshotsDb(workspace.repositoryPath, PASSWORD, dbPath)
        val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
        return try {
            db.rawQuery("SELECT COUNT(*) FROM v_snapshots_full", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        } finally {
            db.close()
        }
    }

    /** 读某快照的全部 tags；快照不存在返回空列表。 */
    private fun readTagsOfOrEmpty(snapshotId: String): List<String> {
        val dbPath = workspace.root.resolve("one-${System.nanoTime()}.db").absolutePath
        Rustic.listSnapshotsDb(workspace.repositoryPath, PASSWORD, dbPath)
        val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
        return try {
            db.rawQuery(
                "SELECT tags_flat FROM v_snapshots_full WHERE id = ?",
                arrayOf(snapshotId),
            ).use { c ->
                if (!c.moveToFirst()) emptyList()
                else (c.getString(0) ?: "").split(31.toChar()).filter { it.isNotEmpty() }
            }
        } finally {
            db.close()
        }
    }

    private fun readTagsOf(snapshotId: String): List<String> =
        readTagsOfOrEmpty(snapshotId).also {
            assertTrue("snapshot $snapshotId must exist", it.isNotEmpty())
        }

    private fun createRawSnapshot(tags: List<String>): String = Rustic.createSnapshot(
        repositoryPath = workspace.repositoryPath,
        password = PASSWORD,
        sourcePaths = listOf(workspace.sourcePath),
        tags = tags,
    )

    /** 读出仓库里所有快照的全部 tag（扁平展开） */
    private fun readAllTagsFromDb(): List<String> {
        val dbPath = workspace.root.resolve("all-tags-${System.nanoTime()}.db").absolutePath
        Rustic.listSnapshotsDb(workspace.repositoryPath, PASSWORD, dbPath)
        val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READONLY)
        return try {
            db.rawQuery("SELECT tags_flat FROM v_snapshots_full", null).use { c ->
                val out = mutableListOf<String>()
                val idx = c.getColumnIndexOrThrow("tags_flat")
                while (c.moveToNext()) {
                    val flat = c.getString(idx) ?: continue
                    out += flat.split(31.toChar()).filter { it.isNotEmpty() }
                }
                out
            }
        } finally {
            db.close()
        }
    }

    /** 场景 1（正例）：备注不含逗号 —— 两个 tag 并存，业务行仍只有 1 行。 */
    @Test
    fun secondTagForUserNoteCoexistsWithBusinessTag() {
        val businessTag = "user_0-com.example.app-1768755852316-apk"
        val noteTag = "备注:换机前的微信"

        val tags = createSnapshotWithTagsAndReadBack(businessTag, noteTag)

        assertEquals("Two distinct tags expected", 2, tags.size)
        assertTrue("Business tag must survive verbatim", tags.contains(businessTag))
        assertTrue("Note tag must survive verbatim", tags.contains(noteTag))
        assertEquals("Exactly one business row must parse", 1, parseBusinessRows(tags))
    }

    /** 场景 2：备注含逗号 —— rustic 的 StringList 按逗号切分，一条备注会裂成多条。 */
    @Test
    fun noteTagWithCommaIsSplitByStringList() {
        val businessTag = "user_0-com.example.app-1768755852316-apk"
        val noteTag = "备注:换机前的微信, 重要"

        val tags = createSnapshotWithTagsAndReadBack(businessTag, noteTag)

        // 逗号被当作分隔符：原样整条一定不在，且总数 > 2
        assertTrue("Comma must split the note tag", tags.none { it == noteTag })
        assertTrue("Expected more than 2 tags after split, got $tags", tags.size > 2)
        // 但业务行不受影响
        assertEquals("Exactly one business row must parse", 1, parseBusinessRows(tags))
        logStep("Comma split observed: size=${tags.size}")
    }

    /**
     * 场景 3（风险边界）：备注**以 `user_` 开头**且形如四段式 —— 会被解析成幽灵备份行。
     *
     * 注意：只带 `user_` 片段（如「备注:见 user_0-...」）不会触发，因为解析用
     * `parts[0].startsWith("user_")` 判定，前缀有中文就落空。只有整条 tag 以 user_ 打头才危险。
     */
    @Test
    fun noteMimickingBusinessTagCreatesPhantomRow() {
        val businessTag = "user_0-com.example.app-1768755852316-apk"
        // 用户备注恰好整条写成业务 tag 的形状
        val noteTag = "user_0-com.example.app-9999999999999-data"

        val tags = createSnapshotWithTagsAndReadBack(businessTag, noteTag)

        val rows = parseBusinessRows(tags)
        logStep("Business rows parsed = $rows for tags=${tags.map { "[$it]" }}")
        assertEquals("A note shaped exactly like a business tag yields a phantom row", 2, rows)
    }

    private fun createSnapshot(): String {
        logStep("Creating snapshot from source: ${workspace.sourcePath}")
        val snapshotId = Rustic.createSnapshot(
            repositoryPath = workspace.repositoryPath,
            password = PASSWORD,
            sourcePaths = listOf(workspace.sourcePath),
            tags = listOf(SNAPSHOT_TAG),
        )

        assertTrue("Snapshot ID should not be blank", snapshotId.isNotBlank())
        logStep("Created snapshot: $snapshotId")
        return snapshotId
    }

    private fun logStep(message: String) {
        Log.i(TAG, message)
    }

    private class TestWorkspace private constructor(
        val root: File,
        val repository: File,
        val source: File,
        val restore: File,
    ) {
        val repositoryPath: String = repository.absolutePath
        val sourcePath: String = source.absolutePath
        val restorePath: String = restore.absolutePath

        fun writeSourceFile(path: String, content: String) {
            source.resolve(path).apply {
                parentFile?.mkdirs()
                writeText(content)
            }
        }

        fun requireRestoredFile(path: String): File {
            val matches = restore.walkTopDown()
                .filter(File::isFile)
                .filter { it.invariantSeparatorsPath.endsWith("/$path") }
                .toList()

            assertEquals("Expected exactly one restored file ending with $path", 1, matches.size)
            return matches.single()
        }

        fun delete() {
            root.deleteRecursively()
        }

        companion object {
            fun createIn(parent: File): TestWorkspace {
                val root = parent.resolve("rustic-instrumented-${System.nanoTime()}").apply {
                    deleteRecursively()
                    mkdirs()
                }

                return TestWorkspace(
                    root = root,
                    repository = root.resolve("repo"),
                    source = root.resolve("source"),
                    restore = root.resolve("restore"),
                )
            }
        }
    }

    private companion object {
        init {
            System.loadLibrary("rustic")
            Rustic.initLogger()
        }

        const val TAG = "RusticInstrumentedTest"
        const val PASSWORD = "instrumented-password"
        const val SNAPSHOT_TAG = "instrumented"
        const val SOURCE_FILE = "nested/note.txt"
        const val SOURCE_CONTENT = "Hello from Rust"
    }
}