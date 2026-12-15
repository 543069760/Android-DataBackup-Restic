package com.xayah.feature.main.restore

import com.xayah.core.model.DataType
import com.xayah.core.model.restic.ResticBackupApp
import com.xayah.core.model.restic.ResticNoteTag
import com.xayah.core.model.restic.ResticVersionTag
import kotlinx.serialization.Serializable

@Serializable
data class ResticBackupGroup(
    val packageName: String,
    val userId: Int,
    val timestamp: Long,
    val backups: List<ResticBackupApp>,
    val appLabel: String
) {
    val snapshotCount: Int get() = backups.size

    /**
     * 本批次的用户备注。
     *
     * 备注只写在同批次的一条快照（apk）上，因此这里从整组 tags 里找第一个 `note:`，
     * 任意一条存活即可还原；批次已被整体删除时自然为 null。
     */
    val note: String?
        get() = backups.asSequence()
            .mapNotNull { ResticNoteTag.fromTags(it.tags) }
            .firstOrNull()

    /** 备注实际挂载的那条快照（没有 apk 时退回第一条，兼容历史批次）。 */
    fun noteHost(): ResticBackupApp? =
        backups.firstOrNull { it.dataType == DataType.PACKAGE_APK } ?: backups.firstOrNull()

    /**
     * 本批次备份时的应用版本号。
     *
     * 与 [note] 同构：只写在 apk 快照的 `ver:` tag 上，扫描整组取首个非空值。
     * 历史备份没有该 tag，返回 null —— UI 侧据此不显示，无需迁移任何旧数据。
     *
     * 直接由 tags 派生而非存字段，因此 [withNote] 改写 tags 后仍能正确反映
     * （改写只替换 `note:` 前缀的 tag，`ver:` 原样保留）。
     */
    val appVersion: String?
        get() = backups.asSequence()
            .mapNotNull { ResticVersionTag.fromTags(it.tags) }
            .firstOrNull()

    /** 是否同一批次（跨刷新定位用：id 会随备注改动变化，包名/用户/时间不会）。 */
    fun sameGroupAs(other: ResticBackupGroup): Boolean =
        packageName == other.packageName && userId == other.userId && timestamp == other.timestamp

    /**
     * 批次的稳定标识，用于跨页面/跨 ViewModel 追踪同一次备注写入。
     *
     * 只用包名/用户/时间，不含 snapshot id —— 改完备注 id 就变了，含 id 会导致
     * 写入前后的 key 不一致，无法把结果对应回原批次。
     */
    val noteKey: String get() = "$userId/$packageName/$timestamp"

    /**
     * 备注改动后的本地视图，用于详情页「原地刷新」。
     *
     * 改动备注时仓库侧是「新建快照 + 删旧快照」，所以 host 的 id 会变；同时 tags 里
     * 的 `note:` 需要整体替换。这里只重写 host 这一条，其余 DataType 快照原样保留，
     * 避免为一次改名再走一遍联网/重建缓存。
     *
     * @param newHostSnapshotId 仓库返回的新快照 id；未变化时传 null 即可。
     */
    fun withNote(note: String?, newHostSnapshotId: String?): ResticBackupGroup {
        val host = noteHost() ?: return this
        val noteTag = ResticNoteTag.toTag(note)
        val sanitized = noteTag?.removePrefix(ResticNoteTag.PREFIX)
        val updated = backups.map { backup ->
            if (backup !== host) {
                backup
            } else {
                backup.copy(
                    snapshotId = newHostSnapshotId ?: backup.snapshotId,
                    tags = backup.tags.filterNot { ResticNoteTag.isNoteTag(it) } +
                            listOfNotNull(noteTag),
                    note = sanitized,
                )
            }
        }
        return copy(backups = updated)
    }
}

/**
 * 一次备注写入的结果，供详情页做「原地刷新」。
 *
 * [group] 已按仓库返回的新 snapshot id 与 note tag 更新完毕，UI 直接替换即可；
 * [changed] 为 false 表示内容与原来一致（仓库未新建快照），此时 [group] 与入参等价。
 */
data class GroupNoteUpdate(
    val group: ResticBackupGroup,
    val changed: Boolean,
)