package com.xayah.core.model.restic

import com.xayah.core.model.DataType
import kotlinx.serialization.Serializable

@Serializable
data class ResticBackupApp(
    val packageName: String,
    val userId: Int,
    val timestamp: Long,
    val dataType: DataType,
    val snapshotId: String,
    val snapshotTime: String,
    val tags: List<String>,
    val totalBytesProcessed: Long = 0,
    /**
     * 用户备注（来自同批次快照上的 `note:` tag）。
     *
     * 备注是**批次属性**：同一 timestamp 的多条 DataType 快照里，只要有一条带备注即可，
     * 分组后由 [com.xayah.feature.main.restore.ResticBackupGroup] 取首个非空值展示。
     * 默认 null，保证旧缓存 db 反序列化不失败。
     */
    val note: String? = null,
    /**
     * 备份时的应用版本号（来自同批次快照上的 `ver:` tag）。
     *
     * 与 [note] 同为**批次属性**，同样只写在 apk 快照上，分组后取首个非空值展示。
     * 历史备份没有该 tag，值为 null，UI 侧据此不显示；默认 null 亦保证旧缓存 db
     * 反序列化不失败。
     */
    val appVersion: String? = null,
) {
    /** 从自身 tags 解析备注，供解析器填充 [note] 用。 */
    fun noteFromTags(): String? = ResticNoteTag.fromTags(tags)

    /** 从自身 tags 解析版本号，供解析器填充 [appVersion] 用。 */
    fun versionFromTags(): String? = ResticVersionTag.fromTags(tags)
}