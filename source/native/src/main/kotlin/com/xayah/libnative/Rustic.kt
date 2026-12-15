package com.xayah.libnative

object Rustic {
    fun initPlatformVerifier(context: android.content.Context) = nativeInitPlatformVerifier(context)

    fun initLogger() = nativeInitLogger()

    fun getVersion(): String = nativeGetVersion()

    fun initRepository(
        repositoryPath: String,
        password: String,
        options: Map<String, String> = emptyMap(),
    ) {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        nativeInitRepository(repositoryPath, password, optionKeys, optionValues)
    }

    /**
     * 对**既有**仓库热改 config 里的 extra_verify 标志（rustic_core 写入路径自验证）。
     *
     * rustic 默认 true：写每个 blob 前都会在内存里解密+解压+逐字节比对一遍，写端 CPU 接近翻倍。
     * 关掉后完整性仍由 SHA-256 内容寻址 + Poly1305 AEAD tag 在读路径兜底。
     *
     * 注意：apply_config 只落盘 config，不更新已打开的仓库句柄，
     * 新设置在**下一次 open** 时生效；本方法是独立调用，天然满足该约束。
     *
     * @return true = 配置确有变化并已写入；false = 无变化（幂等，可安全重复调用）
     */
    fun setExtraVerify(
        repositoryPath: String,
        password: String,
        options: Map<String, String> = emptyMap(),
        enabled: Boolean,
    ): Boolean {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        return nativeSetExtraVerify(repositoryPath, password, optionKeys, optionValues, enabled)
    }

    fun repositoryExists(
        repositoryPath: String,
        options: Map<String, String> = emptyMap(),
    ): Boolean {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        return nativeRepositoryExists(repositoryPath, optionKeys, optionValues)
    }

    fun repositoryConfigId(
        repositoryPath: String,
        options: Map<String, String> = emptyMap(),
    ): String? {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        return nativeRepositoryConfigId(repositoryPath, optionKeys, optionValues)
            .takeIf { it.isNotEmpty() }
    }

    fun validateRepository(
        repositoryPath: String,
        password: String,
        options: Map<String, String> = emptyMap(),
    ) {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        nativeValidateRepository(repositoryPath, password, optionKeys, optionValues)
    }

    fun createSnapshot(
        repositoryPath: String,
        password: String,
        sourcePaths: List<String>,
        tags: List<String> = emptyList(),
        options: Map<String, String> = emptyMap(),
        callback: Any? = null,
        cancelId: Long = 0L,
    ): String {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        return nativeCreateSnapshot(
            repositoryPath,
            password,
            optionKeys,
            optionValues,
            sourcePaths.toTypedArray(),
            tags.toTypedArray(),
            callback,
            cancelId,
        )
    }

    /**
     * 流式快照：rustic 直接从 fd（pipe 读端）读数据做 CDC 去重，tar 归档不落盘。
     * fd 所有权由 Rust 侧接管（成功/失败均会关闭），调用方不要再 close。
     * @param fd 管道读端文件描述符（tar -cpf - 的 stdout 对端）
     * @param filename 快照内的逻辑文件名，如 "user.tar"
     * @return JSON：{"snapshotId":"...","fedBytes":N}，fedBytes 用于和 tar --totals 对账
     */
    fun createSnapshotFromFd(
        repositoryPath: String,
        password: String,
        fd: Int,
        filename: String,
        tags: List<String> = emptyList(),
        options: Map<String, String> = emptyMap(),
        callback: Any? = null,
        cancelId: Long = 0L,
    ): String {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        return nativeCreateSnapshotFromFd(
            repositoryPath,
            password,
            optionKeys,
            optionValues,
            fd,
            filename,
            tags.toTypedArray(),
            callback,
            cancelId,
        )
    }

    fun cancelBackup(cancelId: Long) {
        android.util.Log.i("RusticCancel", "kt Rustic.cancelBackup id=$cancelId (about to call native)")
        nativeCancelBackup(cancelId)
    }

    fun restoreSnapshot(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        destinationPath: String,
        includeGlob: String = "",
        options: Map<String, String> = emptyMap(),
        callback: Any? = null,
    ) {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        nativeRestoreSnapshot(
            repositoryPath,
            password,
            optionKeys,
            optionValues,
            snapshotId,
            destinationPath,
            includeGlob,
            callback,
        )
    }

    /**
     * 批量解快照：只打开一次仓库，依次解 [snapshotIds] 对应的快照。
     *
     * 三个数组必须等长，按下标一一对应：
     * - [snapshotIds] 快照 ID（可带 `:subPath`）
     * - [destinationPaths] 每条的目标目录
     * - [includeGlobs] 每条只解匹配的路径，空串表示不过滤
     *
     * @return 与入参等长的结果列表，true 表示该条成功；单条失败不影响后续条目。
     */
    fun restoreSnapshotsBatch(
        repositoryPath: String,
        password: String,
        snapshotIds: List<String>,
        destinationPaths: List<String>,
        includeGlobs: List<String>,
        options: Map<String, String> = emptyMap(),
    ): List<Boolean> {
        require(snapshotIds.size == destinationPaths.size && snapshotIds.size == includeGlobs.size) {
            "restoreSnapshotsBatch: 数组长度不一致 ids=${snapshotIds.size} " +
                "dsts=${destinationPaths.size} globs=${includeGlobs.size}"
        }
        if (snapshotIds.isEmpty()) return emptyList()

        val (optionKeys, optionValues) = options.toKeyValueArrays()
        val json = nativeRestoreSnapshotsBatch(
            repositoryPath,
            password,
            optionKeys,
            optionValues,
            snapshotIds.toTypedArray(),
            destinationPaths.toTypedArray(),
            includeGlobs.toTypedArray(),
        )
        val body = json.trim().removePrefix("[").removeSuffix("]")
        return if (body.isEmpty()) emptyList() else body.split(",").map { it.trim().toBoolean() }
    }

    fun checkRepository(
        repositoryPath: String,
        password: String,
        options: Map<String, String> = emptyMap(),
    ) {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        nativeCheckRepository(repositoryPath, password, optionKeys, optionValues)
    }

    fun forgetSnapshot(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        options: Map<String, String> = emptyMap(),
    ) {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        nativeForgetSnapshot(repositoryPath, password, optionKeys, optionValues, snapshotId)
    }

    /**
     * 设置/修改/删除某快照的用户备注（`note:` tag）。
     *
     * restic 快照是内容寻址的，改 tag 必然产生新 snapshot id，因此本方法是
     * **新建 + 删旧** 的覆盖语义：只改 `note:` 前缀的 tag，业务 tag 与其它 tag 全部保留。
     *
     * @param note 新备注；空串表示删除备注
     * @return JSON `{"oldId":"...","newId":"...","changed":bool}`；
     *   `changed=false` 表示备注未变化、仓库未被改动（旧 id 依旧有效）
     */
    fun setSnapshotNote(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        note: String,
        options: Map<String, String> = emptyMap(),
    ): String {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        return nativeSetSnapshotNote(repositoryPath, password, optionKeys, optionValues, snapshotId, note)
    }

    fun pruneRepository(
        repositoryPath: String,
        password: String,
        maxUnused: String,
        options: Map<String, String> = emptyMap(),
        instantDelete: Boolean = false,
    ) {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        nativePruneRepository(repositoryPath, password, optionKeys, optionValues, maxUnused, instantDelete)
    }

    fun listSnapshotsDb(
        repositoryPath: String,
        password: String,
        dbPath: String,
        options: Map<String, String> = emptyMap(),
    ) {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        nativeListSnapshotsDb(repositoryPath, password, optionKeys, optionValues, dbPath)
    }

    fun opendalList(
        scheme: String,
        path: String,
        options: Map<String, String> = emptyMap(),
    ): String {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        return nativeOpendalList(scheme, path, optionKeys, optionValues)
    }

    fun opendalCreateDir(
        scheme: String,
        path: String,
        options: Map<String, String> = emptyMap(),
    ) {
        val (optionKeys, optionValues) = options.toKeyValueArrays()
        nativeOpendalCreateDir(scheme, path, optionKeys, optionValues)
    }

    private external fun nativeInitPlatformVerifier(context: android.content.Context)

    // keys 与 values 来自同一个 entry 迭代，保证按位一一对应，
    // 与 jni_bridge.rs 的 string_arrays_to_map(zip) 配对方式一致
    private fun Map<String, String>.toKeyValueArrays(): Pair<Array<String>, Array<String>> {
        val entries = entries.toList()
        val keys = Array(entries.size) { entries[it].key }
        val values = Array(entries.size) { entries[it].value }
        return keys to values
    }

    private external fun nativeInitLogger()

    private external fun nativeGetVersion(): String

    private external fun nativeInitRepository(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
    )

    private external fun nativeSetExtraVerify(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        enabled: Boolean,
    ): Boolean

    private external fun nativeRepositoryConfigId(
        repositoryPath: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
    ): String

    private external fun nativeRepositoryExists(
        repositoryPath: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
    ): Boolean

    private external fun nativeValidateRepository(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
    )

    private external fun nativeCreateSnapshot(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        sourcePaths: Array<String>,
        tags: Array<String>,
        callback: Any?,
        cancelId: Long,
    ): String

    private external fun nativeCreateSnapshotFromFd(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        fd: Int,
        filename: String,
        tags: Array<String>,
        callback: Any?,
        cancelId: Long,
    ): String

    private external fun nativeCancelBackup(cancelId: Long)

    private external fun nativeRestoreSnapshot(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        snapshotId: String,
        destinationPath: String,
        includeGlob: String,
        callback: Any?,
    )

    private external fun nativeRestoreSnapshotsBatch(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        snapshotIds: Array<String>,
        destinationPaths: Array<String>,
        includeGlobs: Array<String>,
    ): String

    private external fun nativeCheckRepository(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
    )

    private external fun nativeForgetSnapshot(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        snapshotId: String,
    )

    private external fun nativePruneRepository(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        maxUnused: String,
        instantDelete: Boolean,
    )

    private external fun nativeSetSnapshotNote(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        snapshotId: String,
        note: String,
    ): String

    private external fun nativeListSnapshotsDb(
        repositoryPath: String,
        password: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
        dbPath: String,
    )

    private external fun nativeOpendalList(
        scheme: String,
        path: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
    ): String

    private external fun nativeOpendalCreateDir(
        scheme: String,
        path: String,
        optionKeys: Array<String>,
        optionValues: Array<String>,
    )
}