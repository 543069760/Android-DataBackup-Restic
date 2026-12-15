package com.xayah.core.restic

import android.content.Context
import android.util.Log
import com.xayah.core.model.DataType
import com.xayah.core.model.restic.ResticBackupApp
import com.xayah.core.model.restic.ResticBackupFiles
import com.xayah.core.model.restic.ResticNoteTag
import com.xayah.core.model.restic.ResticVersionTag
import com.xayah.core.model.database.S3Extra
import com.xayah.core.model.database.S3Protocol
import com.xayah.core.util.encodeAccountId
import com.xayah.core.rootservice.service.RemoteRootService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 本地备份与 COS/S3 备份共用的底层能力集合。
 * 由 ResticRepositoryLocal / ResticRepositoryCos 通过构造注入组合使用。
 */
@Singleton
class ResticShared @Inject constructor(
    @ApplicationContext val context: Context,
    val logger: ResticLogger,
    val resticNative: ResticNative,
    val rootService: RemoteRootService,
) {
    companion object {
        const val TAG = "ResticRepository"
        val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }
    }

    /**
     * OpenDAL root：应用统一要求 remote 从存储根写起（`/backup/app/`），这里补成以 `/`
     * 开头且以 `/` 结尾。OpenDAL 的 `normalize_root` 会把 root 按 `/` 拆段后重组，因此
     * 前导 `/` 与重复 `/` 都会被**丢掉**——也就是说「类 S3 内部去掉第一个 `/`」这一步
     * 由 opendal 完成，Kotlin 侧不需要也不应自己删（WebDAV 同样依赖这个归一化来拼
     * endpoint 下的绝对路径）。对历史值（无前导的 `backup/app/`）同样幂等。
     *
     * 单独一个 `/` 表示后端根；正常配置不会走到这里（界面校验要求至少一级目录）。
     */
    fun formatOpenDALRoot(remotePath: String): String {
        val trimmed = remotePath.trim()
        if (trimmed.isEmpty() || trimmed == "/") {
            return "/"
        }
        val withLeading = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return if (withLeading.endsWith("/")) withLeading else "$withLeading/"
    }

    /**
     * 传统文件系统（SFTP/FTP/SMB）的 rclone root：**保留前导 "/"**。
     *
     * 应用统一要求 remote 从存储根目录写起（`/backup/app/`），因此这里不能再把前导 "/"
     * 吃掉：
     * - SFTP/FTP：前导 "/" = 文件系统（服务器）根，无前导 = 家目录/登录目录相对。保留它
     *   才能让「用户看到的路径」与「实际访问的路径」一致（选择器也把 fs root 设为 "/"）。
     * - SMB：路径区第一段是 share 名，rclone smb backend 会 `strings.Trim(root, "/")`，
     *   前导 "/" 被安全丢弃，等价于不带。
     *
     * 只做两种清理：去掉选择器可能带的 "./" 前缀、去掉尾部 "/"（rclone 不需要）。
     * 历史账户的 remote 不带前导（`backup/app/`），转换后仍是无前导，语义保持不变。
     * 空路径返回 ""（= root 本身）。
     */
    fun formatSftpRoot(remotePath: String): String {
        var s = remotePath.trim()
        // 去掉选择器可能带的 "./" 前缀
        while (s.startsWith("./")) s = s.removePrefix("./")
        // 去掉尾部 "/"
        s = s.trimEnd('/')
        return s
    }

    /** 构建 OpenDAL FTP Endpoint，格式: ftp://host:port（opendal FtpConfig.endpoint 需带 scheme 前缀） */
    fun buildOpenDALFtpEndpoint(host: String, port: Int): String {
        val cleanHost = host.trim()
            .removePrefix("ftp://")
            .removePrefix("ftps://")
            .removeSuffix("/")
        return "ftp://$cleanHost:$port"
    }

    /** 构建 OpenDAL WebDAV Endpoint：host 本身即完整 URL（含 http(s)://），仅做 trim + 去尾部斜杠，不改 scheme。 */
    fun buildOpenDALWebdavEndpoint(host: String): String {
        return host.trim().removeSuffix("/")
    }

    /** 构建 OpenDAL Endpoint,格式: protocol://endpoint (不含 bucket) */
    fun buildOpenDALEndpoint(extra: S3Extra): String {
        val protocol = when (extra.protocol) {
            S3Protocol.HTTP -> "http"
            S3Protocol.HTTPS -> "https"
        }
        return "$protocol://${extra.endpoint.trim().removeSuffix("/")}"
    }

    /** 从 rustic 生成的 .db 解析应用备份信息(v_snapshots_full 视图) */
    fun parseAppsDb(dbFile: File): List<ResticBackupApp> {
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            dbFile.absolutePath, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY
        )
        try {
            val query = """  
            SELECT id, time, tags_flat, total_bytes_processed  
            FROM v_snapshots_full  
            WHERE tags_flat IS NOT NULL  
        """
            val cursor = db.rawQuery(query, null)
            val apps = mutableListOf<ResticBackupApp>()
            while (cursor.moveToNext()) {
                val snapshotId = cursor.getString(0)
                val snapshotTime = cursor.getString(1)
                val tagsFlat = cursor.getString(2) ?: continue
                val totalBytesProcessed = cursor.getLong(3)
                val tags = tagsFlat.split(31.toChar()).filter { it.isNotEmpty() }
                val note = ResticNoteTag.fromTags(tags)
                val appVersion = ResticVersionTag.fromTags(tags)
                tags.filterNot { ResticNoteTag.isNoteTag(it) || ResticVersionTag.isVersionTag(it) }
                    .forEach { tag ->
                    val parts = tag.split("-")
                    if (parts.size >= 4 && parts[0].startsWith("user_")) {
                        try {
                            val userId = parts[0].split("_").lastOrNull()?.toIntOrNull() ?: 0
                            val packageName = parts[1]
                            val timestamp = parts[2].toLongOrNull() ?: 0L
                            val dataType = when (parts[3]) {
                                "apk" -> DataType.PACKAGE_APK
                                "user" -> DataType.PACKAGE_USER
                                "user_de" -> DataType.PACKAGE_USER_DE
                                "data" -> DataType.PACKAGE_DATA
                                "obb" -> DataType.PACKAGE_OBB
                                "media" -> DataType.PACKAGE_MEDIA
                                "config" -> DataType.PACKAGE_CONFIG
                                else -> null
                            }
                            if (dataType != null) {
                                apps.add(ResticBackupApp(
                                    packageName = packageName, userId = userId,
                                    timestamp = timestamp, dataType = dataType,
                                    snapshotId = snapshotId, snapshotTime = snapshotTime,
                                    tags = tags, totalBytesProcessed = totalBytesProcessed,
                                    note = note, appVersion = appVersion,
                                ))
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "解析标签出错: $tag", e)
                        }
                    }
                }
            }
            cursor.close()
            return apps
        } finally {
            db.close()
        }
    }

    /** sanitize 规则与图标账号目录一致 */
    fun sanitizeAccountId(raw: String): String = encodeAccountId(raw)

    /** 持久化 db 缓存目录：filesDir/db_cache（不会被系统低存储时清理，cacheDir 会） */
    private fun dbCacheDir(): File = File(context.filesDir, "db_cache").apply { if (!exists()) mkdirs() }

    /** 按账号命名的持久 apps 缓存 db */
    fun appsDbFile(accountId: String): File = File(dbCacheDir(), "apps_${sanitizeAccountId(accountId)}.db")

    /** 只读：持久 db 存在且非空则直接解析返回；否则 emptyList。绝不触发任何 JNI/网络重建。 */
    fun readCachedApps(accountId: String): List<ResticBackupApp> {
        val f = appsDbFile(accountId)
        if (!f.exists() || f.length() == 0L) return emptyList()
        return try {
            parseAppsDb(f)
        } catch (e: Exception) {
            Log.e(TAG, "readCachedApps 解析失败 accountId=$accountId", e)
            emptyList()
        }
    }

    /**
     * 重建：JNI listRusticSnapshotsDb 先写临时文件，成功后原子 rename 覆盖持久 db，再解析返回。
     * 失败不破坏既有缓存，回退返回既有缓存内容（不再 delete 持久 db）。
     */
    suspend fun refreshAppsDb(
        accountId: String, repoPath: String, password: String, options: Map<String, String>
    ): List<ResticBackupApp> = withContext(Dispatchers.IO) {
        val target = appsDbFile(accountId)
        val tmp = File(target.parentFile, "${target.name}.tmp_${System.currentTimeMillis()}")
        try {
            val result = rootService.listRusticSnapshotsDb(repoPath, password, tmp.absolutePath, options)
            if (result.isFailure || !tmp.exists() || tmp.length() == 0L) {
                Log.e(TAG, "refreshAppsDb 重建失败 accountId=$accountId，回退旧缓存")
                tmp.delete()
                return@withContext readCachedApps(accountId)
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true); tmp.delete()
            }
            parseAppsDb(target)
        } catch (e: Exception) {
            Log.e(TAG, "refreshAppsDb 异常 accountId=$accountId", e)
            tmp.delete()
            readCachedApps(accountId)
        }
    }

    /** 从 .db 解析快照信息 */
    fun parseSnapshotsDb(dbFile: File): List<ResticSnapshot> {
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            dbFile.absolutePath, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY
        )
        try {
            val query = """  
            SELECT id, time, hostname, paths_flat, tags_flat  
            FROM v_snapshots_full  
        """
            val cursor = db.rawQuery(query, null)
            val snapshots = mutableListOf<ResticSnapshot>()
            while (cursor.moveToNext()) {
                val pathsFlat = cursor.getString(3) ?: ""
                val tagsFlat = cursor.getString(4) ?: ""
                snapshots.add(
                    ResticSnapshot(
                        id = cursor.getString(0),
                        time = cursor.getString(1),
                        hostname = cursor.getString(2),
                        paths = pathsFlat.split(31.toChar()).filter { it.isNotEmpty() },
                        tags = tagsFlat.split(31.toChar()).filter { it.isNotEmpty() },
                    )
                )
            }
            cursor.close()
            return snapshots
        } finally {
            db.close()
        }
    }

    /** 从 .db 解析文件备份信息(v_snapshots_full 视图) */
    fun parseFilesDb(dbFile: File): List<ResticBackupFiles> {
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            dbFile.absolutePath, null,
            android.database.sqlite.SQLiteDatabase.OPEN_READONLY
        )
        try {
            val query = """  
            SELECT id, time, paths_flat, tags_flat, total_bytes_processed  
            FROM v_snapshots_full  
            WHERE tags_flat IS NOT NULL  
        """
            val cursor = db.rawQuery(query, null)
            val files = mutableListOf<ResticBackupFiles>()
            while (cursor.moveToNext()) {
                val snapshotId = cursor.getString(0)
                val snapshotTime = cursor.getString(1)
                val pathsFlat = cursor.getString(2) ?: ""
                val tagsFlat = cursor.getString(3) ?: continue
                val totalBytesProcessed = cursor.getLong(4)
                val paths = pathsFlat.split(31.toChar()).filter { it.isNotEmpty() }
                val tags = tagsFlat.split(31.toChar()).filter { it.isNotEmpty() }
                val note = ResticNoteTag.fromTags(tags)
                tags.filterNot { ResticNoteTag.isNoteTag(it) || ResticVersionTag.isVersionTag(it) }
                    .forEach { tag ->
                    val parts = tag.split("-")
                    if (parts.size >= 3) {
                        try {
                            val mediaName = parts.dropLast(2).joinToString("-")
                            val timestamp = parts[parts.size - 2].toLongOrNull() ?: 0L
                            val dataType = when (parts.last()) {
                                "filesbackup" -> DataType.PACKAGE_MEDIA
                                "filesconfig" -> DataType.PACKAGE_CONFIG
                                else -> null
                            }
                            if (dataType != null) {
                                val fullPath = paths.firstOrNull() ?: ""
                                files.add(ResticBackupFiles(
                                    mediaName = mediaName, fullPath = fullPath,
                                    timestamp = timestamp, dataType = dataType,
                                    snapshotId = snapshotId, snapshotTime = snapshotTime,
                                    tags = tags, totalBytesProcessed = totalBytesProcessed,
                                    note = note,
                                ))
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "解析文件标签出错: $tag", e)
                        }
                    }
                }
            }
            cursor.close()
            return files
        } finally {
            db.close()
        }
    }
}