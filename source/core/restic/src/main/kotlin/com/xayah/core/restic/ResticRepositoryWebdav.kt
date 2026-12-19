package com.xayah.core.restic

import android.util.Log
import com.xayah.core.model.restic.ResticBackupApp
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.WebDAVExtra
import com.xayah.core.model.restic.ResticBackupFiles
import com.xayah.core.datastore.readWebdavResticPassword
import com.xayah.core.datastore.readLegacyResticPassword
import com.xayah.core.rootservice.ICallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import java.io.File
import com.xayah.core.util.toFriendlyMessage
import javax.inject.Inject
import javax.inject.Singleton

/**
 * WebDAV 备份的 JNI 实现（纯 JNI，不依赖 restic 二进制），参照 ResticRepositoryFtp。
 * scheme 使用 opendal:webdav，options key 依据 opendal 0.57.0 opendal-service-webdav 的 WebdavConfig 字段：
 *   endpoint（完整 URL，含 http(s)://）/ root / username / password。
 * 说明：username/password（WebDAV 登录）放入 options map；restic 仓库密码单独作为 password 参数传 JNI。
 * 注意：opendal webdav 不支持跳过 TLS 校验，故不传任何 insecure/证书相关 key。
 */
@Singleton
class ResticRepositoryWebdav @Inject constructor(
    private val shared: ResticShared,
) : CloudResticBackend {

    // ==================== CloudResticBackend override（统一接口，委托到旧名方法） ====================

    override suspend fun initRepository(
        cloudEntity: CloudEntity, remotePath: String, password: String
    ): Result<String> = initWebdavRepository(cloudEntity, remotePath, password)

    override suspend fun resolveResticPassword(cloudEntity: CloudEntity): String {
        val extra = ResticShared.json.decodeFromString<WebDAVExtra>(cloudEntity.extra)
        if (extra.resticInitialized) return extra.resticPassword
        return extra.resticPassword.ifEmpty { shared.context.readWebdavResticPassword() ?: shared.context.readLegacyResticPassword() ?: "" }
    }

    override suspend fun isPasswordConfigured(cloudEntity: CloudEntity): Boolean {
        val extra = ResticShared.json.decodeFromString<WebDAVExtra>(cloudEntity.extra)
        if (extra.resticInitialized || extra.resticPassword.isNotEmpty()) return true
        return shared.context.readWebdavResticPassword() != null || shared.context.readLegacyResticPassword() != null
    }

    override suspend fun checkRepository(
        cloudEntity: CloudEntity, password: String, fullCheck: Boolean
    ): Result<Unit> = checkWebdavRepository(cloudEntity, password, fullCheck)

    override suspend fun backupFile(
        cloudEntity: CloudEntity, remotePath: String, filePath: String,
        tags: List<String>, password: String,
        progressCallback: ResticRepository.ResticProgressCallback?,
        cancelId: Long
    ): Pair<Int, String> = backupFileToWebdav(
        cloudEntity, remotePath, filePath, tags, password, progressCallback, cancelId
    )

    override suspend fun <T> withStreamBackupContext(
        cloudEntity: CloudEntity,
        remotePath: String,
        block: suspend (repoPath: String, options: Map<String, String>) -> T
    ): T = withContext(Dispatchers.IO) {
        val options = buildWebdavBackendOptions(cloudEntity, remotePath)
        Log.i("ResticWebdavRoot", "withStreamBackupContext remotePath=$remotePath root=${options["root"]}")
        // opendal:webdav 无 serve，直接把 repoPath/options 交给 block 执行
        block("opendal:webdav", options)
    }

    override suspend fun listSnapshots(
        cloudEntity: CloudEntity, password: String
    ): List<ResticSnapshot> = listSnapshotsFromWebdav(cloudEntity, password)

    override suspend fun restoreSnapshot(
        cloudEntity: CloudEntity, password: String, snapshotId: String,
        targetPath: String, snapshotSubPath: String?,
        includePath: String?,
        progressCallback: ResticRepository.ResticProgressCallback?
    ): Boolean = restoreSnapshotFromWebdav(
        cloudEntity, password, snapshotId, targetPath, snapshotSubPath, includePath, progressCallback
    )

    override suspend fun restoreSnapshotsBatch(
        cloudEntity: CloudEntity,
        password: String,
        items: List<RestoreBatchItem>,
    ): List<Boolean> = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)
            shared.rootService.restoreRusticSnapshotsBatch(
                repositoryPath = "opendal:webdav",
                password = password,
                snapshotIds = items.map { it.snapshotId },
                destinationPaths = items.map { it.destinationPath },
                includeGlobs = items.map { if (it.includeGlob.isEmpty()) "" else "!${it.includeGlob}" },
                options = options,
            )
        } catch (e: Exception) {
            Log.e(ResticShared.TAG, "restoreSnapshotsBatch(WebDAV) 异常", e)
            emptyList()
        }
    }

    override suspend fun forgetSnapshot(
        cloudEntity: CloudEntity, password: String, snapshotId: String
    ): Boolean = forgetSnapshotFromWebdav(cloudEntity, password, snapshotId)

    override suspend fun setSnapshotNote(
        cloudEntity: CloudEntity, password: String, snapshotId: String, note: String
    ): SnapshotNoteResult? = setSnapshotNoteFromWebdav(cloudEntity, password, snapshotId, note)

    override suspend fun pruneRepository(
        cloudEntity: CloudEntity, password: String
    ): Boolean = pruneWebdavRepository(cloudEntity, password)

    override suspend fun listBackedUpFiles(
        cloudEntity: CloudEntity, password: String
    ): List<ResticBackupFiles> = listBackedUpFilesFromWebdavWithSqlJni(cloudEntity, password)

    // ==================== 以下为原有方法，方法体一字不改 ====================

    // initWebdavRepository —— 对应 initFtpRepository
    suspend fun initWebdavRepository(
        cloudEntity: CloudEntity, remotePath: String, password: String
    ): Result<String> = withContext(Dispatchers.IO) {
        ResticPreflight.checkInit(shared.context, cloudEntity, remotePath)?.let { return@withContext it }
        try {
            val options = buildWebdavBackendOptions(cloudEntity, remotePath) + resticExtraVerifyOptions()
            Log.i("ResticWebdavRoot", "initWebdav options=$options root=${options["root"]} endpoint=${options["endpoint"]}")

            // 1) 建库
            val initResult = shared.rootService.initRusticRepository("opendal:webdav", password, options)
            if (initResult.isFailure) {
                return@withContext Result.failure(
                    Exception(initResult.exceptionOrNull()?.message ?: "Unknown error during rustic init")
                )
            }

            // 2) 复核：用相同 options 确认仓库 config 真的写进了 WebDAV
            val exists = shared.rootService.rusticRepositoryExists("opendal:webdav", options)
            if (!exists) {
                Log.e(ResticShared.TAG, "WebDAV init 报成功但 repositoryExists=false")
                return@withContext Result.failure(
                    Exception(ResticPreflight.configMissingMessage(shared.context))
                )
            }

            Log.d(ResticShared.TAG, "WebDAV repository initialized and verified")
            Result.success("WebDAV repository initialized")
        } catch (e: Exception) {
            Log.e(ResticShared.TAG, "initWebdavRepository 异常", e)
            Result.failure(e)
        }
    }

    suspend fun checkWebdavRepository(
        cloudEntity: CloudEntity, password: String, fullCheck: Boolean = true
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)

            val exists = shared.rootService.rusticRepositoryExists("opendal:webdav", options)
            Log.i(ResticShared.TAG, "checkWebdavRepository exists=$exists root=${options["root"]} endpoint=${options["endpoint"]}")
            if (!exists) return@withContext Result.failure(Exception("仓库不存在或不可访问"))

            val validate = shared.rootService.validateRusticRepository("opendal:webdav", password, options)
            if (validate.isFailure) return@withContext Result.failure(validate.exceptionOrNull() ?: Exception("仓库密码错误或无法打开"))

            // 全库 check 仅在手动维护 / 账户校验时执行；备份前置检查传 fullCheck=false 跳过
            if (fullCheck) {
                val check = shared.rootService.checkRusticRepository("opendal:webdav", password, options)
                if (check.isFailure) return@withContext Result.failure(check.exceptionOrNull() ?: Exception("仓库损坏"))
            }

            Result.success(Unit)
        } catch (e: Exception) { Log.e(ResticShared.TAG, "checkWebdavRepository 异常", e); Result.failure(e) }
    }

    // backupFileToWebdav —— 对应 backupFileToFtp，返回 Pair<Int,String>
    suspend fun backupFileToWebdav(
        cloudEntity: CloudEntity, remotePath: String, filePath: String,
        tags: List<String>, password: String,
        progressCallback: ResticRepository.ResticProgressCallback? = null,
        cancelId: Long = 0L
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, remotePath)

            Log.i("ResticWebdavRoot", "backupWebdav remotePath=$remotePath root=${options["root"]}")

            val callback: ICallback? = progressCallback?.let { cb ->
                object : ICallback.Stub() {
                    override fun onProgress(
                        readBytes: Long, readTotal: Long, readProgress: Float,
                        writtenBytes: Long, writtenSpeed: Long
                    ) {
                        cb.onBackupProgress(
                            percentDone = readProgress,
                            bytesDone   = writtenBytes,
                            bytesTotal  = readTotal,
                            filesDone   = readBytes,
                            filesTotal  = 0L,
                            speed       = writtenSpeed
                        )
                    }

                    override fun onRestorePlan(
                        filesTotal: Long, bytesTotal: Long,
                        filesSkipped: Long, bytesSkipped: Long
                    ) {}
                }
            }

            val snapshotId = shared.rootService.createRusticSnapshot(
                repositoryPath = "opendal:webdav",
                password = password,
                sourcePaths = listOf(filePath),
                tags = tags,
                options = options,
                callback = callback,
                cancelId = cancelId
            )

            if (snapshotId.isNotBlank()) {
                Log.d(ResticShared.TAG, "backupFileToWebdav 成功，snapshotId=$snapshotId")
                Pair(0, snapshotId)
            } else {
                Log.e(ResticShared.TAG, "backupFileToWebdav 返回空快照 ID")
                Pair(1, "Rustic returned an empty snapshot ID")
            }
        } catch (e: Exception) {
            val msg = e.message ?: "Unknown error"
            if (msg.contains("cancel", ignoreCase = true)) {
                Log.i("RusticCancel", "backupFileToWebdav cancelled by user, cancelId=$cancelId, msg=$msg")
                Pair(1, "用户取消")
            } else {
                Log.e("RusticCancel", "backupFileToWebdav failed, cancelId=$cancelId, msg=$msg")
                Pair(1, e.toFriendlyMessage(shared.context))
            }
        }
    }

    // restoreSnapshotFromWebdav —— 对应 restoreSnapshotFromFtp
    suspend fun restoreSnapshotFromWebdav(
        cloudEntity: CloudEntity, password: String, snapshotId: String,
        targetPath: String, snapshotSubPath: String? = null,
        includePath: String? = null,
        progressCallback: ResticRepository.ResticProgressCallback? = null
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)
            Log.i("ResticWebdavRoot", "restoreWebdav root=${options["root"]}")
            val fullSnapshotId = if (!snapshotSubPath.isNullOrEmpty()) "$snapshotId:$snapshotSubPath" else snapshotId
            val includeGlob = if (!includePath.isNullOrEmpty()) "!$includePath" else ""
            val callback: ICallback? = if (progressCallback != null) object : ICallback.Stub() {
                @Volatile var planFilesTotal = 0L; @Volatile var planBytesTotal = 0L
                @Volatile var planFilesSkipped = 0L; @Volatile var planBytesSkipped = 0L
                override fun onRestorePlan(filesTotal: Long, bytesTotal: Long, filesSkipped: Long, bytesSkipped: Long) {
                    planFilesTotal = filesTotal; planBytesTotal = bytesTotal
                    planFilesSkipped = filesSkipped; planBytesSkipped = bytesSkipped
                }
                override fun onProgress(
                    readBytes: Long, readTotal: Long, readProgress: Float,
                    writtenBytes: Long, writtenSpeed: Long
                ) {
                    progressCallback.onRestoreProgress(
                        0L, planFilesTotal, readBytes,
                        if (readTotal > 0) readTotal else planBytesTotal,
                        planFilesSkipped, planBytesSkipped
                    )
                }
            } else null
            val result = shared.rootService.restoreRusticSnapshot(
                repositoryPath = "opendal:webdav", password = password,
                snapshotId = fullSnapshotId, destinationPath = targetPath,
                options = options, includeGlob = includeGlob, callback = callback
            )
            result.isSuccess
        } catch (e: Exception) { false }
    }

    // forgetSnapshotFromWebdav —— 对应 forgetSnapshotFromFtp
    suspend fun forgetSnapshotFromWebdav(
        cloudEntity: CloudEntity, password: String, snapshotId: String
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)
            shared.rootService.forgetRusticSnapshot("opendal:webdav", password, snapshotId, options).isSuccess
        } catch (e: Exception) { false }
    }

    // setSnapshotNoteFromWebdav —— 备注为仓库内 tag，走同一后端 options
    suspend fun setSnapshotNoteFromWebdav(
        cloudEntity: CloudEntity, password: String, snapshotId: String, note: String
    ): SnapshotNoteResult? = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)
            val json = shared.rootService
                .setRusticSnapshotNote("opendal:webdav", password, snapshotId, note, options)
                .getOrElse { return@withContext null }
            SnapshotNoteResult(
                oldId = org.json.JSONObject(json).optString("oldId", snapshotId),
                newId = org.json.JSONObject(json).optString("newId", snapshotId),
                changed = org.json.JSONObject(json).optBoolean("changed", false),
            )
        } catch (e: Exception) {
            Log.e(ResticShared.TAG, "setSnapshotNoteFromWebdav 异常", e)
            null
        }
    }

    // pruneWebdavRepository —— 对应 pruneFtpRepository（--max-unused unlimited）
    suspend fun pruneWebdavRepository(
        cloudEntity: CloudEntity, password: String
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)
            shared.rootService.pruneRusticRepository("opendal:webdav", password, "unlimited", options, instantDelete = true).isSuccess
        } catch (e: Exception) { false }
    }

    // listBackedUpFilesFromWebdavWithSqlJni —— 对应 listBackedUpFilesFromFtpWithSqlJni
    suspend fun listBackedUpFilesFromWebdavWithSqlJni(
        cloudEntity: CloudEntity, password: String
    ): List<ResticBackupFiles> = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)
            val sqlDir = File(shared.context.cacheDir, "sql"); if (!sqlDir.exists()) sqlDir.mkdirs()
            val dbFile = File(sqlDir, "snapshots_files_webdav_${System.currentTimeMillis()}.db")
            val result = shared.rootService.listRusticSnapshotsDb("opendal:webdav", password, dbFile.absolutePath, options)
            if (result.isFailure || !dbFile.exists() || dbFile.length() == 0L) { dbFile.delete(); return@withContext emptyList() }
            val files = shared.parseFilesDb(dbFile); dbFile.delete(); files
        } catch (e: Exception) { emptyList() }
    }

    override suspend fun readCachedApps(cloudEntity: CloudEntity): List<ResticBackupApp> =
        shared.readCachedApps(cloudEntity.name)

    override suspend fun refreshAndListApps(
        cloudEntity: CloudEntity, password: String
    ): List<ResticBackupApp> = withContext(Dispatchers.IO) {
        try {
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)
            Log.d(ResticShared.TAG, "refreshAndListApps (WebDAV) root=${options["root"]}")
            shared.refreshAppsDb(
                accountId = cloudEntity.name,
                repoPath = "opendal:webdav",
                password = password,
                options = options,
            )
        } catch (e: Exception) {
            Log.e(ResticShared.TAG, "refreshAndListApps (WebDAV) 异常", e)
            emptyList()
        }
    }

    suspend fun listBackedUpAppsFromWebdavWithSqlJni(
        cloudEntity: CloudEntity, password: String
    ): List<ResticBackupApp> = refreshAndListApps(cloudEntity, password)

    // listSnapshotsFromWebdav —— 对应 listBackedUpAppsFromWebdavWithSqlJni，但用 parseSnapshotsDb（不按四段式过滤，保留 __icons__ 快照）
    suspend fun listSnapshotsFromWebdav(
        cloudEntity: CloudEntity,
        password: String
    ): List<ResticSnapshot> = withContext(Dispatchers.IO) {
        try {
            val repoPath = "opendal:webdav"
            val options = buildWebdavBackendOptions(cloudEntity, cloudEntity.remote)

            val sqlDir = File(shared.context.cacheDir, "sql")
            if (!sqlDir.exists()) sqlDir.mkdirs()

            val dbFile = File(sqlDir, "snapshots_webdav_${System.currentTimeMillis()}.db")

            Log.d(ResticShared.TAG, "执行 JNI listSnapshotsDb (WebDAV/snapshots)，repo=$repoPath，输出=${dbFile.absolutePath}")

            val result = shared.rootService.listRusticSnapshotsDb(
                repositoryPath = repoPath,
                password = password,
                dbPath = dbFile.absolutePath,
                options = options,
            )
            if (result.isFailure) {
                Log.e(ResticShared.TAG, "listRusticSnapshotsDb (WebDAV/snapshots) 失败", result.exceptionOrNull())
                return@withContext emptyList()
            }
            if (!dbFile.exists() || dbFile.length() == 0L) {
                Log.e(ResticShared.TAG, "DB 文件未生成或为空 (WebDAV/snapshots)")
                return@withContext emptyList()
            }

            val snapshots = shared.parseSnapshotsDb(dbFile)
            dbFile.delete()
            Log.d(ResticShared.TAG, "JNI 模式 (WebDAV) 成功提取 ${snapshots.size} 个快照")
            snapshots
        } catch (e: Exception) {
            Log.e(ResticShared.TAG, "listSnapshotsFromWebdav 异常", e)
            emptyList()
        }
    }

    /**
     * 把 CloudEntity(host/user/pass) 翻译成 opendal:webdav 后端 options map。
     * key 名对应 opendal 0.57.0 WebdavConfig 字段，原样透传给 opendal Operator::via_iter。
     * restic 仓库密码不放 map，单独作为 password 参数传给 JNI。
     * 不传任何 insecure/证书跳过 key（opendal webdav 不支持）。
     */
    private fun buildWebdavBackendOptions(cloudEntity: CloudEntity, remotePath: String): Map<String, String> {
        // 解析 extra 以校验 JSON 合法（webdav 的 endpoint/username/password 均来自 CloudEntity，本身不需要 extra 字段）
        val extra = ResticShared.json.decodeFromString<WebDAVExtra>(cloudEntity.extra)
        val options = mapOf(
            "endpoint" to shared.buildOpenDALWebdavEndpoint(cloudEntity.host),
            "root" to shared.formatOpenDALRoot(remotePath),
            "username" to cloudEntity.user,
            "password" to cloudEntity.pass,
        )
        Log.i("ResticWebdavRoot", "buildWebdavOptions remotePath=$remotePath root=${options["root"]} endpoint=${options["endpoint"]} protocol=${extra.protocol}")
        return options
    }
}
