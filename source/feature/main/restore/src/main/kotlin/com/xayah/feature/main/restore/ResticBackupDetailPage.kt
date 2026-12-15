package com.xayah.feature.main.restore

import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.rememberCoroutineScope
import com.xayah.core.ui.component.LocalSlotScope
import com.xayah.core.ui.component.confirm
import com.xayah.core.ui.component.edit
import com.xayah.core.ui.component.Clickable
import com.xayah.core.ui.component.BodyMediumText
import com.xayah.core.ui.component.PackageIconImage
import com.xayah.core.ui.component.ProgressButton
import com.xayah.core.ui.component.Title
import com.xayah.core.ui.component.TitleLargeText
import com.xayah.core.ui.theme.ThemedColorSchemeKeyTokens
import com.xayah.core.ui.theme.value
import com.xayah.core.ui.token.SizeTokens
import com.xayah.core.util.DateUtil
import com.xayah.core.model.DataType
import com.xayah.feature.main.restore.R
import com.xayah.feature.main.restore.ResticBackupGroup
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, ExperimentalAnimationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ResticBackupDetailPage(
    navController: NavController,
    group: ResticBackupGroup,
    viewModel: ResticRestoreViewModel = hiltViewModel()
) {
    // 详情页数据：初始取导航参数；备注写入完成后协调器保存了最新分组（含新 snapshot id），
    // 这里优先取它，实现「原地刷新」且横竖屏/来回导航都不回退。
    // 删除备份仍走强制刷新（popBackStack + restic_needs_refresh）。
    val noteGroups by viewModel.noteGroups.collectAsStateWithLifecycle()
    val currentGroup = noteGroups[group.noteKey]
        ?.takeIf { it.sameGroupAs(group) }
        ?: group
    // 该批次的备注写入是否进行中：跨页面共享，返回列表再进来也仍然为 true
    val noteRunningSet by viewModel.noteRunning.collectAsStateWithLifecycle()
    val noteWriting = noteRunningSet.contains(group.noteKey)
    val resticProgress by viewModel.resticProgress.collectAsStateWithLifecycle()
    // 备份时写入的版本号 tag；历史备份没有则为 null（不显示、不占位）
    val appVersion = currentGroup.appVersion
    val dialogState = LocalSlotScope.current!!.dialogSlot
    val coroutineScope = rememberCoroutineScope()
    val noticeText = stringResource(R.string.restore_dialog_notice)
    val confirmDeleteText = stringResource(R.string.restore_confirm_delete_local_app, currentGroup.backups.size)
    // 备注编辑相关文案（放在 Composable 作用域内取，避免在 lambda 里调用 stringResource）
    val noteEditTitle = stringResource(R.string.backup_note)
    val noteHint = stringResource(R.string.backup_note_hint)
    val noteEditDesc = stringResource(R.string.backup_note_edit_desc)
    val noteFailedText = stringResource(R.string.backup_note_save_failed)

    // 写入失败提示：协调器记失败标记，这里消费一次（页面销毁时也不会丢失，下次进入仍会提示）
    LaunchedEffect(noteWriting) {
        if (!noteWriting && viewModel.consumeNoteFailure(group.noteKey)) {
            dialogState.confirm(title = noteFailedText, text = "")
        }
    }
    // 删除状态
    val isDeleting = resticProgress.isDeleting
    val deleteButtonEnabled = !isDeleting

    // 删除进度相关变量
    val totalSnapshots = currentGroup.backups.size
    val totalSteps = totalSnapshots + 1
    val currentStep = if (isDeleting) {
        resticProgress.currentDataTypeIndex + 1
    } else {
        0
    }
    val currentIndex = resticProgress.currentDataTypeIndex

    // 保留原有的 getCurrentDataTypeName 函数
    fun getCurrentDataTypeName(group: ResticBackupGroup, index: Int): String {
        val sortedBackups = group.backups.sortedBy { backup ->
            when (backup.dataType) {
                DataType.PACKAGE_APK -> 0
                DataType.PACKAGE_USER -> 1
                DataType.PACKAGE_USER_DE -> 2
                DataType.PACKAGE_DATA -> 3
                DataType.PACKAGE_OBB -> 4
                DataType.PACKAGE_MEDIA -> 5
                DataType.PACKAGE_CONFIG -> 6
                else -> 7
            }
        }
        return if (index < sortedBackups.size) {
            sortedBackups[index].dataType.type.uppercase()
        } else ""
    }

    RestoreScaffold(
        scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(
            rememberTopAppBarState()
        ),
        title = stringResource(R.string.restore_backup_detail_title),
        actions = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(SizeTokens.Level8)
            ) {
                // 删除按钮
                ProgressButton(
                    modifier = Modifier.fillMaxWidth(),
                    progress = 0f,
                    currentIndex = if (isDeleting) currentStep else 0,
                    totalCount = if (isDeleting) totalSteps else 0,
                    speed = "",
                    progressSize = "",
                    enabled = deleteButtonEnabled,
                    text = if (isDeleting) {
                        if (currentStep <= totalSnapshots) {
                            val currentDataType = getCurrentDataTypeName(currentGroup, currentIndex)
                            stringResource(R.string.restore_deleting_snapshot, currentDataType, currentStep, totalSteps)
                        } else {
                            stringResource(R.string.restore_cleaning_storage, totalSteps, totalSteps)
                        }
                    } else {
                        stringResource(R.string.restore_delete_local_snapshot)
                    },
                    onClick = {
                        if (!isDeleting) {
                            coroutineScope.launch {
                                if (dialogState.confirm(
                                        title = noticeText,
                                        text = confirmDeleteText
                                    )) {
                                    val success = viewModel.deleteLocalSnapshots(currentGroup)
                                    if (success) {
                                        // 通知上一级列表页：需要强制刷新（绕过 hasLoaded 守卫）
                                        navController.previousBackStackEntry
                                            ?.savedStateHandle
                                            ?.set("restic_needs_refresh", true)
                                        navController.popBackStack()
                                    }
                                }
                            }
                        }
                    }
                )
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(SizeTokens.Level16)
                .verticalScroll(rememberScrollState())
        ) {
            // APP图标和基本信息
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level16)
            ) {
                PackageIconImage(
                    packageName = currentGroup.packageName,
                    size = SizeTokens.Level64,
                    accountId = "local"
                )

                Column {
                    TitleLargeText(text = currentGroup.appLabel)
                    val hasConfigSnapshot = currentGroup.backups.any { it.dataType == DataType.PACKAGE_CONFIG }
                    if (currentGroup.userId != 0 || !hasConfigSnapshot) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            if (currentGroup.userId != 0) {
                                Surface(
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    shape = RoundedCornerShape(50)
                                ) {
                                    Text(
                                        text = stringResource(R.string.restore_clone_app),
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                                val (chipBg, chipFg) = userChipColors(currentGroup.userId)
                                Surface(
                                    color = chipBg,
                                    shape = RoundedCornerShape(50)
                                ) {
                                    Text(
                                        text = stringResource(R.string.restore_user_id, currentGroup.userId),
                                        color = chipFg,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            if (!hasConfigSnapshot) {
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(50)
                                ) {
                                    Text(
                                        text = stringResource(R.string.restore_backup_incomplete),
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }
                    }
                    BodyMediumText(
                        text = currentGroup.packageName,
                        color = ThemedColorSchemeKeyTokens.Outline.value
                    )
                    // 备份时的应用版本，紧跟在包名下方（版本是整批次属性，放信息区更符合习惯）。
                    // 历史备份没有该 tag 则不占位；超长由右向左自动滚动，避免溢出。
                    appVersion?.let { version ->
                        BodyMediumText(
                            text = stringResource(R.string.backup_app_version, version),
                            color = ThemedColorSchemeKeyTokens.Outline.value,
                            maxLines = 1,
                            modifier = Modifier.basicMarquee()
                        )
                    }
                    BodyMediumText(
                        text = DateUtil.formatTimestamp(
                            currentGroup.timestamp,
                            DateUtil.PATTERN_YMD_HMS
                        ),
                        color = ThemedColorSchemeKeyTokens.Outline.value
                    )
                }
            }

            Spacer(modifier = Modifier.height(SizeTokens.Level24))

            // 备注：可新增 / 修改 / 删除。改动只动 note: tag，不影响业务 tag
            Title(
                title = stringResource(R.string.backup_note),
                horizontalPadding = 0.dp,
            ) {
                Clickable(
                    title = stringResource(R.string.backup_note),
                    value = when {
                        noteWriting -> stringResource(R.string.backup_note_saving)
                        else -> currentGroup.note ?: stringResource(R.string.backup_note_empty)
                    },
                    desc = stringResource(R.string.backup_note_edit_desc),
                    leadingContent = { Icon(imageVector = Icons.Rounded.Edit, contentDescription = null) },
                    // 写入期间禁用，避免重复点击产生多条快照
                    enabled = !isDeleting && !noteWriting,
                    // 与页面内容（图标/标题）左边缘对齐，而不是多缩进 24dp
                    horizontalPadding = 0.dp,
                    trailingContent = if (noteWriting) {
                        {
                            CircularProgressIndicator(
                                modifier = Modifier.size(SizeTokens.Level20),
                                strokeWidth = 2.dp,
                            )
                        }
                    } else null,
                ) {
                    coroutineScope.launch {
                        val (dismiss, text) = dialogState.edit(
                            title = noteEditTitle,
                            defValue = currentGroup.note.orEmpty(),
                            label = noteHint,
                            desc = noteEditDesc,
                            // 即时剔除会破坏 tag/JSON 的字符并限制长度，避免落盘后出现边界问题
                            inputFilter = com.xayah.core.model.restic.ResticNoteTag::filterInput,
                        )
                        if (dismiss.isConfirm) {
                            // 提交即返回：写入在应用级作用域里跑，页面关闭/返回列表都不会中断。
                            // 结果通过协调器状态回显，这里无需等待，也不做任何跨页面传值。
                            viewModel.submitGroupNote(currentGroup, text)
                        }
                    }
                }
                // 已有备注时提供显式删除入口（清空文本也算删除，这里是为了更明确）
                if (currentGroup.note != null) {
                    Clickable(
                        title = stringResource(R.string.backup_note_clear),
                        leadingIcon = ImageVector.vectorResource(id = R.drawable.ic_rounded_cancel_circle),
                        enabled = !isDeleting && !noteWriting,
                        horizontalPadding = 0.dp,
                    ) {
                        viewModel.submitGroupNote(currentGroup, "")
                    }
                }
            }

            Spacer(modifier = Modifier.height(SizeTokens.Level24))

            // 备份类型详情
            Title(
                title = stringResource(R.string.restore_backup_type_details),
                horizontalPadding = 0.dp,
            ) {
                currentGroup.backups.forEach { backup ->
                    Column(
                        modifier = Modifier.padding(vertical = SizeTokens.Level8)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(
                                    text = backup.dataType.type.uppercase(),
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = stringResource(R.string.restore_snapshot_id, backup.snapshotId),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = stringResource(R.string.restore_snapshot_size, backup.totalBytesProcessed.formatSize()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = SizeTokens.Level4)
                        )
                    }
                }
            }
        }
    }
}

private fun Long.formatSize(): String {
    return when {
        this < 1024 -> "$this B"
        this < 1024 * 1024 -> String.format("%.2f KiB", this / 1024.0)
        this < 1024 * 1024 * 1024 -> String.format("%.2f MiB", this / (1024.0 * 1024))
        else -> String.format("%.2f GiB", this / (1024.0 * 1024 * 1024))
    }
}