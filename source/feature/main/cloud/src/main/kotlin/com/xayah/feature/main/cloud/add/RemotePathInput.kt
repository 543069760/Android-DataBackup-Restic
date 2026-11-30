package com.xayah.feature.main.cloud.add

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.xayah.core.common.util.RemotePathUtil
import com.xayah.core.ui.component.BodyMediumText
import com.xayah.core.ui.component.IconButton
import com.xayah.core.ui.component.LocalSlotScope
import com.xayah.core.ui.component.paddingHorizontal
import com.xayah.core.ui.theme.ThemedColorSchemeKeyTokens
import com.xayah.core.ui.theme.value
import com.xayah.core.ui.token.SizeTokens
import com.xayah.feature.main.cloud.R

/**
 * 把用户手输归一化成 remote 的存储形态（`/backup/app/`，空串表示尚未选择）。
 *
 * 与 picker 侧共用 [RemotePathUtil.toStoredDirectoryPath]，因此「逐层点选」和「手动输入」
 * 对同一个目录产出完全相同的字符串，不会出现 `backup/app`、`/backup/app` 与
 * `backup/app/` 三份等价配置。
 *
 * 首尾分隔符都**保留**：首 `/` 声明「从存储根算起」，尾 `/` 声明「这是一个目录」。
 * 只有 restic 层在下发 `root` 前才按协议处理首 `/`（`formatOpenDALRoot` 交给 opendal
 * 归一化去掉，`formatSftpRoot` 保留为绝对路径）。
 */
internal fun normalizeRemoteInputPath(input: String): String = RemotePathUtil.toStoredDirectoryPath(input)

/**
 * 把已保存的 remote 回填到编辑器。
 *
 * 新数据本身就是 `/backup/app/`，原样返回；历史数据（picker 时代写入）缺结尾 `/` 时补上，
 * 否则用户点开编辑框直接确认会被结尾校验挡下来。
 *
 * **不补开头 `/`**：历史值在旧语义下是「家目录/登录目录相对」，补上 `/` 会把它变成
 * 从服务器根算起的绝对路径（`backup/app` → `/backup/app`），备份位置被静默改掉，
 * 用户还以为自己只是改了个密码。缺首 `/` 时校验会明确报错，由用户自己重选目录或补全，
 * 迁移必须显式发生。
 * 空 remote 表示尚未选择，保持空串让用户自己输入。
 */
internal fun asDirectoryInput(current: String): String {
    val raw = current.trim().replace('\\', '/')
    if (raw.isEmpty()) return ""
    return if (raw.endsWith("/")) raw else "$raw/"
}

/**
 * Small "edit" action rendered next to the remote path row.
 *
 * It lets the user type the remote path directly, without going through the directory
 * picker: some buckets only grant access to a single prefix, so the root (or an
 * intermediate directory) cannot be listed and the picker would be a dead end.
 */
@Composable
internal fun RemotePathEditAction(
    enabled: Boolean,
    current: String,
    onValueChange: (String) -> Unit,
) {
    val dialogState = LocalSlotScope.current!!.dialogSlot
    val title = stringResource(id = R.string.remote_path_input)
    val label = stringResource(id = R.string.remote_path)
    val desc = stringResource(id = R.string.remote_path_input_hint)
    val confirmText = stringResource(id = R.string.confirm)
    val dismissText = stringResource(id = com.xayah.core.ui.R.string.cancel)
    val invalidText = stringResource(id = R.string.remote_path_invalid)
    val noLeadingSlashText = stringResource(id = R.string.remote_path_must_start_with_slash)
    val noSlashText = stringResource(id = R.string.remote_path_must_end_with_slash)
    val emptySegmentText = stringResource(id = R.string.remote_path_empty_segment)
    val illegalSegmentText = stringResource(id = R.string.remote_path_illegal_segment)
    IconButton(
        enabled = enabled,
        icon = Icons.Rounded.Edit,
        onClick = {
            dialogState.open(
                title = title,
                // 编辑框的语义是「从根算起的目录」，回填统一成 `/backup/app/`：存量值两头
                // 都可能不合规，不补齐的话用户直接点确认就会被校验挡下来。
                defValue = asDirectoryInput(current),
                singleLine = true,
                label = label,
                desc = desc,
                icon = null,
                confirmText = { confirmText },
                dismissText = { dismissText },
                validator = { input ->
                    // 逐段严格校验：只做规范化会把 /a//b/、backup/*/ 洗成看似合法的路径，
                    // 用户打错分隔符或写了占位符时就无从察觉。首尾 "/" 都是显式声明：
                    // 首 "/" 声明「从存储根算起」（否则就是语义随协议漂移的相对路径），
                    // 尾 "/" 声明「这是一个目录」（S3 key 前缀和 WebDAV 目录在协议层都是普通
                    // 名字，不靠结尾分隔符无法与同名对象/文件区分）。
                    when (RemotePathUtil.invalidReasonOf(input)) {
                        null -> null
                        RemotePathUtil.InvalidReason.EMPTY -> invalidText
                        RemotePathUtil.InvalidReason.MISSING_LEADING_SLASH -> noLeadingSlashText
                        RemotePathUtil.InvalidReason.MISSING_TRAILING_SLASH -> noSlashText
                        RemotePathUtil.InvalidReason.EMPTY_SEGMENT -> emptySegmentText
                        RemotePathUtil.InvalidReason.ILLEGAL_SEGMENT -> illegalSegmentText
                    }
                },
                onConfirm = { input -> onValueChange(normalizeRemoteInputPath(input)) },
            )
        }
    )
}

/**
 * Blue hint card shown under the remote path row on every setup screen.
 *
 * Same visual recipe as the endpoint/preview cards (`BluePrimaryContainer` +
 * [BodyMediumText]) so the setup forms stay consistent with the rest of the M3E styling.
 * The text differs per backend family: object storages talk about a key prefix inside a
 * bucket, file services talk about a directory on the server.
 */
@Composable
internal fun RemotePathNoticeCard(text: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .paddingHorizontal(SizeTokens.Level24)
            .padding(top = SizeTokens.Level12),
        colors = CardDefaults.cardColors(
            containerColor = ThemedColorSchemeKeyTokens.BluePrimaryContainer.value
        ),
    ) {
        BodyMediumText(
            modifier = Modifier.padding(SizeTokens.Level16),
            text = text,
            color = ThemedColorSchemeKeyTokens.BlueOnPrimaryContainer.value
        )
    }
}