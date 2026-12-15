package com.xayah.core.model.restic

import com.xayah.core.model.DataType
import kotlinx.serialization.Serializable

@Serializable
data class ResticBackupFiles(
    val mediaName: String,
    val fullPath: String,
    val timestamp: Long,
    val dataType: DataType,
    val snapshotId: String,
    val snapshotTime: String,
    val tags: List<String>,
    val totalBytesProcessed: Long = 0,
    /** 用户备注（来自同批次快照上的 `note:` tag）；语义同 [ResticBackupApp.note]。 */
    val note: String? = null,
) {
    fun noteFromTags(): String? = ResticNoteTag.fromTags(tags)
}