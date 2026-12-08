package com.xayah.core.util

import android.annotation.SuppressLint
import android.content.Context
import com.xayah.core.datastore.readBackupSavePath
import com.xayah.core.util.command.SELinux
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import javax.inject.Inject

const val LogRelativeDir = "log"
const val IconRelativeDir = "icon"
const val BinRelativeDir = "bin"
const val TmpRelativeDir = "tmp"
const val ApksRelativeDir = "apks"
const val AppsRelativeDir = "apps"
const val FilesRelativeDir = "files"
const val ConfigsRelativeDir = "configs"
const val ConfigsPackageRestoreName = "package_restore_config.json"
const val ConfigsMediaRestoreName = "media_restore_config.json"
const val ConfigsConfigurationsName = "configurations.json"
const val BinArchiveName = "bin.zip"
const val CloudTmpRelativeDir = "DataBackupTmpDir"

fun Context.filesDir(): String = filesDir.path
fun Context.logDir(): String = "${filesDir()}/$LogRelativeDir"
fun Context.binDir(): String = "${filesDir()}/$BinRelativeDir"
fun Context.binArchivePath(): String = "${filesDir()}/$BinArchiveName"
fun Context.iconDir(): String = "${filesDir()}/$IconRelativeDir"
fun Context.iconDir(accountId: String): String = "${filesDir()}/$IconRelativeDir/$accountId"
fun Context.tmpApksDir(): String = "${filesDir()}/$TmpRelativeDir/$ApksRelativeDir"
fun Context.localBackupSaveDir(): String = runBlocking { readBackupSavePath().first() }
fun Context.cloudTmpAbsoluteDir(): String = "${filesDir()}/$CloudTmpRelativeDir"

fun encodeAccountId(raw: String): String =
    if (raw.isEmpty()) ""
    else java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(raw.toByteArray(Charsets.UTF_8))

class PathUtil @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        /**
         * Returns the parent path, or empty string if this path does not have a parent.
         */
        fun getParentPath(path: String): String {
            if (path.contains('/').not() || path == "/") return ""
            val child = path.substring(path.lastIndexOf('/'))
            return path.replace(child, "")
        }

        /**
         * Returns the name of the file or directory denoted by this path, or empty string if this path has zero elements.
         */
        fun getFileName(path: String): String {
            if (path.isEmpty()) return ""
            return path.substring(path.lastIndexOf('/') + 1)
        }

        // Paths for processing.
        @SuppressLint("SdCardPath")
        fun getPackageUserDir(userId: Int): String = "/data/user/${userId}"
        // /data/user/0 与 /data/data 是同一份 app 私有数据的两个挂载视图；
        // 个别设备上 root 守护进程的挂载视图里没有 /data/user（stat 直接 ENOENT），此时用它与 /data/data 互通。
        fun getDataDataDir(): String = "/data/data"
        fun getPackageUserDeDir(userId: Int): String = "/data/user_de/${userId}"
        fun getDataMediaDir(): String = "/data/media"
        fun getPackageDataDir(userId: Int): String = "${getDataMediaDir()}/${userId}/Android/data"
        fun getPackageObbDir(userId: Int): String = "${getDataMediaDir()}/${userId}/Android/obb"
        fun getPackageMediaDir(userId: Int): String = "${getDataMediaDir()}/${userId}/Android/media"

        /** 用户可见的内部存储根（FUSE 视图），也是 DB、配置与选择器里的唯一口径。 */
        private const val EMULATED_ROOT = "/storage/emulated"

        /**
         * 把 `/storage/emulated/<uid>/...` 映射到它的真实目录视图 `/data/media/<uid>/...`。
         *
         * 二者指向同一份数据：前者经 FUSE（MediaProvider）转发，后者是 `/data` 上的真实目录。
         * 实测 FUSE 会在 `close()`（release + flush）阶段把写回错误以 EIO 上报——`tarCode=2`、
         * `fedBytes == totals` 却整批判失败的那种故障。
         *
         * **只给读用**：备份时 tar 的 `-C` 与 `exists`/`calculateSize` 走这个视图以绕开 FUSE。
         * 恢复仍必须写 FUSE 视图，否则 MediaStore 不会收录新文件，相册/音乐里看不到。
         *
         * 边界（任一不满足即原样返回）：
         * - `/mnt/media_rw/XXXX-XXXX/...`（外置卡 / OTG）本就是 vfat/exfat 直读，没有 FUSE 这层；
         * - `/data/...`、`/proc/1/root/...` 等非 emulated 路径；
         * - 幂等：已经是 `/data/media/<uid>/...` 时不会二次替换；
         * - 只替换前缀，尾部原样保留，不做 `..` 规范化，不改动既有语义。
         */
        fun toDirectMediaPath(path: String): String {
            if (path.isEmpty()) return path
            val prefix = "$EMULATED_ROOT/"
            if (path.startsWith(prefix).not()) return path
            val rest = path.substring(prefix.length)
            val separator = rest.indexOf('/')
            // 只有 uid 段才映射（"/storage/emulated/0" 本身没有尾部子路径，保持原样）。
            if (separator <= 0) return path
            val uid = rest.substring(0, separator)
            if (uid.toIntOrNull() == null) return path
            return "${getDataMediaDir()}/$uid/${rest.substring(separator + 1)}"
        }

        fun getPackageIconRelativePath(packageName: String): String = "${packageName}.png"
        fun getPackageAdaptiveIconRelativePath(packageName: String): String = "adaptive@${getPackageIconRelativePath(packageName)}"
        fun getConfigsRelativeDir(): String = ConfigsRelativeDir

        fun getAppsRelativeDir(): String = AppsRelativeDir
        fun getFilesRelativeDir(): String = FilesRelativeDir


        fun getPackageRestoreConfigDst(dstDir: String): String = "${dstDir}/$ConfigsPackageRestoreName"
        fun getMediaRestoreConfigDst(dstDir: String): String = "${dstDir}/$ConfigsMediaRestoreName"

        /**
         * 对任意目录递归修 SELinux context + chown 到 App UID，
         * 使 App 进程（非 root）可 list/read 该目录及其下文件。
         * 用于 root 还原出来、属主为 root 的临时目录（如云端图标合并的 icon_remote_merge）。
         */
        suspend fun setDirSELinux(context: Context, path: String) = SELinux.getContext(path = context.filesDir()).also { result ->
            val pathContext = if (result.isSuccess) result.outString else ""
            SELinux.chcon(context = pathContext, path = path)
            val uidGid = context.applicationInfo.uid.toUInt()
            SELinux.chown(uid = uidGid, gid = uidGid, path = path)
        }

        suspend fun setFilesDirSELinux(context: Context) = setDirSELinux(context, context.filesDir())

        fun getSsaidPath(userId: Int) = "/data/system/users/$userId/settings_ssaid.xml"

        fun getPackageIconPath(context: Context, packageName: String, adaptive: Boolean): String = "${context.iconDir()}/${if (adaptive) getPackageAdaptiveIconRelativePath(packageName) else getPackageIconRelativePath(packageName)}"
        fun getPackageIconPath(context: Context, packageName: String, adaptive: Boolean, accountId: String): String = "${context.iconDir(accountId)}/${if (adaptive) getPackageAdaptiveIconRelativePath(packageName) else getPackageIconRelativePath(packageName)}"
    }

    fun getCloudTmpDir(): String = context.cloudTmpAbsoluteDir()
    fun getPackageIconPath(packageName: String, adaptive: Boolean): String = getPackageIconPath(context, packageName, adaptive)
    // remote 按目录语义保存（以 "/" 结尾），拼接子目录前先去掉结尾分隔符，
    // 避免产生 "backup/app//apps" 这类路径；本地路径（不带尾分隔）不受影响。
    private fun getConfigsDir(parent: String): String = "${parent.trimEnd('/')}/${getConfigsRelativeDir()}"
    fun getLocalBackupConfigsDir(): String = getConfigsDir(parent = context.localBackupSaveDir())
    fun getCloudTmpConfigsDir(): String = getConfigsDir(parent = context.cloudTmpAbsoluteDir())
    fun getCloudRemoteConfigsDir(remote: String): String = getConfigsDir(parent = remote)

    private fun getAppsDir(parent: String): String = "${parent.trimEnd('/')}/${getAppsRelativeDir()}"
    private fun getFilesDir(parent: String): String = "${parent.trimEnd('/')}/${getFilesRelativeDir()}"
    fun getLocalBackupAppsDir(): String = getAppsDir(parent = context.localBackupSaveDir())
    fun getCloudTmpAppsDir(): String = getAppsDir(parent = context.cloudTmpAbsoluteDir())
    fun getCloudRemoteAppsDir(remote: String): String = getAppsDir(parent = remote)
    fun getLocalBackupFilesDir(): String = getFilesDir(parent = context.localBackupSaveDir())
    fun getCloudTmpFilesDir(): String = getFilesDir(parent = context.cloudTmpAbsoluteDir())
    fun getCloudRemoteFilesDir(remote: String): String = getFilesDir(parent = remote)


    fun getTmpApkPath(packageName: String): String = "${context.tmpApksDir()}/$packageName"
}