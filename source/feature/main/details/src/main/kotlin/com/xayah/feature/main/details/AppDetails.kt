package com.xayah.feature.main.details

import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.outlined.DeleteForever
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.AcUnit
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.RemoveRedEye
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded._123
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.SheetState
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SingleChoiceSegmentedButtonRowScope
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import com.xayah.core.restic.ResticSnapshot
import com.xayah.core.common.util.toLineString
import com.xayah.core.model.DataType
import com.xayah.core.model.OpType
import com.xayah.core.model.database.LabelAppCrossRefEntity
import com.xayah.core.model.database.LabelEntity
import com.xayah.core.model.database.PackageDataStates
import com.xayah.core.model.database.PackageDataStates.Companion.setSelected
import com.xayah.core.model.database.PackageEntity
import com.xayah.core.model.database.PackagePermission
import com.xayah.core.model.util.formatSize
import com.xayah.core.ui.component.ActionSegmentedButton
import com.xayah.core.ui.component.AnimatedModalDropdownMenu
import com.xayah.core.ui.component.BodyLargeText
import com.xayah.core.ui.component.BodyMediumText
import com.xayah.core.ui.component.BottomButton
import com.xayah.core.ui.component.Clickable
import com.xayah.core.ui.component.DataChips
import com.xayah.core.ui.component.DropdownMenuItem
import com.xayah.core.ui.component.HeadlineMediumText
import com.xayah.core.ui.component.LabelSmallText
import com.xayah.core.ui.component.LocalSlotScope
import com.xayah.core.ui.component.ModalBottomSheet
import com.xayah.core.ui.component.PackageIconImage
import com.xayah.core.ui.component.Title
import com.xayah.core.ui.component.TitleLargeText
import com.xayah.core.ui.component.TitleSmallText
import com.xayah.core.ui.component.confirm
import com.xayah.core.ui.component.edit
import com.xayah.core.ui.component.paddingHorizontal
import com.xayah.core.ui.component.paddingVertical
import com.xayah.core.ui.theme.ThemedColorSchemeKeyTokens
import com.xayah.core.ui.theme.value
import com.xayah.core.ui.theme.withState
import com.xayah.core.ui.token.SizeTokens
import com.xayah.core.util.DateUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue


@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun AppDetails(
    coroutineScope: CoroutineScope = rememberCoroutineScope(),
    uiState: DetailsUiState.Success.App,
    viewModel: DetailsViewModel = hiltViewModel(),
    onSetDataStates: (Long, PackageDataStates) -> Unit,
    onAddLabel: (String) -> Unit,
    onDeleteLabel: (String) -> Unit,
    onSelectLabel: (Boolean, LabelAppCrossRefEntity?) -> Unit,
    onBlock: (Boolean) -> Unit,
    onFreeze: (Boolean) -> Unit,
    onLaunch: () -> Unit,
    onProtect: () -> Unit,
    onDelete: () -> Unit
) {
    val snapshotDetail by viewModel.snapshotDetailState.collectAsStateWithLifecycle()
    // 加载快照详情
    LaunchedEffect(uiState.app.id) {
        viewModel.loadSnapshotDetail(uiState.app)
    }
    val dialogState = LocalSlotScope.current!!.dialogSlot
    val ceLockedTitle = stringResource(id = R.string.ce_locked_title)
    val ceLockedMessage = stringResource(id = R.string.ce_locked_message, uiState.app.userId)
    // CE 锁定时统计不可信，进入页面即提示去解锁。只在该应用所属用户被锁定时弹，
    // 主用户与已解锁的次级用户（含应用分身 profile.CLONE）都不会走到这里。
    // key 取 isCeLocked：解锁后重新进入页面会重新探测，false → 不弹；再次锁定则再弹一次。
    LaunchedEffect(uiState.isCeLocked) {
        if (uiState.isCeLocked) {
            dialogState.confirm(title = ceLockedTitle, text = ceLockedMessage)
        }
    }
    var isShow by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState()
    val onDismissRequest: () -> Unit = {
        coroutineScope.launch { sheetState.hide() }.invokeOnCompletion {
            if (!sheetState.isVisible) {
                isShow = false
            }
        }
    }
    val app = uiState.app
    val opType = app.indexInfo.opType

    LabelsBottomSheet(isShow, sheetState, onDismissRequest, app, uiState.refs, uiState.labels, onAddLabel, onDeleteLabel, onSelectLabel)

    Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(SizeTokens.Level12))

        PackageIconImage(packageName = app.packageName, size = SizeTokens.Level128)

        Spacer(Modifier.height(SizeTokens.Level12))

        // 应用名单独一行；有备份时间时再单独一行显示，避免与名称挤在同一行
        HeadlineMediumText(text = app.packageInfo.label, color = ThemedColorSchemeKeyTokens.OnSurface.value)
        if (app.indexInfo.backupTimestamp > 0L) {
            BodyLargeText(
                text = DateUtil.formatTimestamp(app.indexInfo.backupTimestamp, DateUtil.PATTERN_YMD_HMS),
                color = ThemedColorSchemeKeyTokens.OnSurfaceVariant.value
            )
        }
        BodyLargeText(text = app.packageName, color = ThemedColorSchemeKeyTokens.OnSurfaceVariant.value)
        LabelsFlow(opType = opType, app = app, refs = uiState.refs) { isShow = true }

        Spacer(Modifier.height(SizeTokens.Level12))

        ActionsRow(
            opType = opType,
            blocked = app.extraInfo.blocked,
            frozen = app.extraInfo.enabled.not(),  // 添加这一行
            protected = app.extraInfo.isProtected,
            isProtecting = uiState.isProtecting,
            protectProgress = uiState.protectProgress,  // 如果您添加了这个参数
            onBlock = onBlock,
            onFreeze = onFreeze,
            onLaunch = onLaunch,
            onProtect = onProtect,
            onDelete = onDelete
        )

        Spacer(Modifier.height(SizeTokens.Level12))

        BackupParts(app = app, isCalculating = uiState.isRefreshing, isCeLocked = uiState.isCeLocked, onSetDataStates = onSetDataStates)

        Info(app = uiState.app, snapshotDetail = snapshotDetail)

        Permissions(permissions = app.extraInfo.permissions)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LabelsFlow(opType: OpType, app: PackageEntity, refs: List<LabelAppCrossRefEntity>, onAdd: () -> Unit) {
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .paddingHorizontal(SizeTokens.Level24),
        horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level8, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(-SizeTokens.Level8)
    ) {
        when (opType) {
            OpType.BACKUP -> {
                if (app.extraInfo.enabled.not()) {
                    FilterChip(
                        onClick = { },
                        selected = true,
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ThemedColorSchemeKeyTokens.ErrorContainer.value, selectedLabelColor = ThemedColorSchemeKeyTokens.OnErrorContainer.value),
                        label = { Text(stringResource(R.string.disabled)) },
                    )
                }
                if (app.extraInfo.blocked) {
                    FilterChip(
                        onClick = { },
                        selected = true,
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ThemedColorSchemeKeyTokens.ErrorContainer.value, selectedLabelColor = ThemedColorSchemeKeyTokens.OnErrorContainer.value),
                        label = { Text(stringResource(R.string.blacklist)) },
                    )
                }
            }

            OpType.RESTORE -> {
                if (app.extraInfo.isProtected) {
                    FilterChip(
                        onClick = { },
                        selected = true,
                        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ThemedColorSchemeKeyTokens.YellowPrimaryContainer.value, selectedLabelColor = ThemedColorSchemeKeyTokens.YellowOnPrimaryContainer.value),
                        label = { Text(stringResource(R.string._protected)) },
                    )
                }
            }
        }

        if (app.extraInfo.hasKeystore) {
            FilterChip(
                onClick = { },
                selected = true,
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ThemedColorSchemeKeyTokens.BluePrimaryContainer.value, selectedLabelColor = ThemedColorSchemeKeyTokens.BlueOnPrimaryContainer.value),
                label = { Text(stringResource(R.string.keystore)) },
            )
        }
        if (app.extraInfo.ssaid.isNotEmpty()) {
            FilterChip(
                onClick = { },
                selected = true,
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = ThemedColorSchemeKeyTokens.BluePrimaryContainer.value, selectedLabelColor = ThemedColorSchemeKeyTokens.BlueOnPrimaryContainer.value),
                label = { Text(stringResource(R.string.ssaid)) },
            )
        }

        refs.forEach { item ->
            AssistChip(
                onClick = { },
                label = { Text(item.label) },
            )
        }
        IconButton(onClick = onAdd) {
            Icon(Icons.Rounded.Add, contentDescription = null)
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
private fun LabelsBottomSheet(
    isShow: Boolean,
    sheetState: SheetState,
    onDismissRequest: () -> Unit,
    app: PackageEntity,
    refs: List<LabelAppCrossRefEntity>,
    labels: List<LabelEntity>,
    onAddLabel: (String) -> Unit,
    onDeleteLabel: (String) -> Unit,
    onSelectLabel: (Boolean, LabelAppCrossRefEntity?) -> Unit,
) {
    val addLabelText = stringResource(R.string.add_label)
    val labelText = stringResource(R.string.label)
    val dialogState = LocalSlotScope.current!!.dialogSlot
    if (isShow) {
        ModalBottomSheet(onDismissRequest = onDismissRequest, sheetState = sheetState) {
            val selectedLabels by remember(refs) { mutableStateOf(refs.map { it.label }) }

            Title(text = stringResource(id = R.string.labels))

            if (labels.isEmpty()) {
                BodyLargeText(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    text = stringResource(R.string.no_labels_here),
                    color = ThemedColorSchemeKeyTokens.OnSurfaceVariant.value
                )
            } else {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level8),
                    verticalArrangement = Arrangement.spacedBy(-SizeTokens.Level8)
                ) {
                    labels.forEach { item ->
                        var expanded by remember { mutableStateOf(false) }
                        Box(modifier = Modifier.wrapContentSize(Alignment.TopStart)) {
                            val interactionSource = remember { MutableInteractionSource() }
                            val selected by remember(item.label, selectedLabels) { mutableStateOf(item.label in selectedLabels) }
                            Box {
                                FilterChip(
                                    onClick = {},
                                    label = { Text(item.label) },
                                    selected = selected,
                                    leadingIcon = if (selected) {
                                        {
                                            Icon(
                                                imageVector = Icons.Filled.Done,
                                                contentDescription = null,
                                                modifier = Modifier.size(FilterChipDefaults.IconSize)
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    interactionSource = interactionSource,
                                )
                                Box(
                                    modifier = Modifier
                                        .matchParentSize()
                                        .combinedClickable(
                                            onLongClick = { expanded = true },
                                            onClick = { onSelectLabel(selected, LabelAppCrossRefEntity(item.label, app.packageName, app.userId, 0L)) },
                                            interactionSource = interactionSource,
                                            indication = null,
                                        )
                                )
                            }

                            AnimatedModalDropdownMenu(
                                targetState = null,
                                expanded = expanded,
                                onDismissRequest = { expanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = stringResource(id = R.string.delete),
                                    leadingIcon = Icons.Rounded.DeleteForever,
                                    onClick = { onDeleteLabel(item.label) },
                                )
                            }
                        }
                    }
                }
            }

            BottomButton(text = stringResource(id = R.string.add_label)) {
                dialogState.edit(addLabelText, label = labelText, onConfirm = onAddLabel)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SingleChoiceSegmentedButtonRowScope.ActionItem(
    enabled: Boolean = true,
    isLoading: Boolean = false,  // 新增参数  
    index: Int,
    count: Int,
    title: String,
    icon: ImageVector,
    containerColor: Color = ThemedColorSchemeKeyTokens.SurfaceContainer.value,
    onClick: () -> Unit,
) {
    ActionSegmentedButton(
        enabled = enabled,
        onClick = onClick,
        containerColor = containerColor,
        index = index,
        count = count
    ) {
        CompositionLocalProvider(LocalContentColor provides LocalContentColor.current.withState(enabled)) {
            Column(modifier = Modifier.paddingVertical(SizeTokens.Level8), horizontalAlignment = Alignment.CenterHorizontally) {
                if (isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                        strokeCap = StrokeCap.Round
                    )
                } else {
                    Icon(imageVector = icon, contentDescription = null)
                }
                Text(text = title)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ActionsRow(
    opType: OpType,
    blocked: Boolean,
    frozen: Boolean,
    protected: Boolean,
    isProtecting: Boolean,
    protectProgress: String? = null,  // 添加这个参数
    onBlock: (Boolean) -> Unit,
    onFreeze: (Boolean) -> Unit,
    onLaunch: () -> Unit,
    onProtect: () -> Unit,
    onDelete: () -> Unit
) {
    SingleChoiceSegmentedButtonRow(
        modifier = Modifier
            .fillMaxWidth()
            .paddingHorizontal(SizeTokens.Level24)
            .height(IntrinsicSize.Min),
        space = SizeTokens.Level0
    ) {
        when (opType) {
            OpType.BACKUP -> {
                BackupActions(blocked, frozen, onBlock, onFreeze, onLaunch)
            }

            OpType.RESTORE -> {
                RestoreActions(protected, isProtecting, protectProgress, onProtect, onDelete) // 传递参数
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SingleChoiceSegmentedButtonRowScope.BackupActions(blocked: Boolean, frozen: Boolean, onBlock: (Boolean) -> Unit, onFreeze: (Boolean) -> Unit, onLaunch: () -> Unit) {
    val promptText = stringResource(R.string.prompt)
    val blacklistText = stringResource(if (blocked) R.string.confirm_remove_from_blacklist else R.string.confirm_add_to_blacklist)
    val freezeText = stringResource(if (frozen) R.string.confirm_unfreeze else R.string.confirm_freeze)
    val launchText = stringResource(R.string.launch)
    val dialogState = LocalSlotScope.current!!.dialogSlot
    ActionItem(
        index = 0,
        count = 3,
        title = stringResource(if (blocked) R.string.unblock else R.string.block),
        icon = Icons.Rounded.Block
    ) {
        dialogState.confirm(
            title = promptText,
            text = blacklistText,
            onConfirm = {
                onBlock(blocked)
            }
        )
    }
    ActionItem(
        index = 1,
        count = 3,
        title = stringResource(if (frozen) R.string.unfreeze else R.string.freeze),
        icon = Icons.Rounded.AcUnit
    ) {
        dialogState.confirm(
            title = promptText,
            text = freezeText,
            onConfirm = {
                onFreeze(frozen)
            }
        )
    }
    ActionItem(
        enabled = frozen.not(),
        index = 2,
        count = 3,
        title = launchText,
        icon = Icons.Rounded.RocketLaunch
    ) {
        onLaunch()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SingleChoiceSegmentedButtonRowScope.RestoreActions(
    protected: Boolean,
    isProtecting: Boolean,
    protectProgress: String?,
    onProtect: () -> Unit,
    onDelete: () -> Unit
) {
    val protectText = stringResource(R.string.protect)
    val protectDescText = stringResource(R.string.protect_desc)
    val deleteText = stringResource(R.string.delete)
    val deleteDescText = stringResource(R.string.delete_desc)
    val dialogState = LocalSlotScope.current!!.dialogSlot

    // "受保护"按钮
    ActionSegmentedButton(
        enabled = protected.not() && isProtecting.not(),
        onClick = {
            dialogState.confirm(
                title = protectText,
                text = protectDescText,
                onConfirm = onProtect
            )
        },
        containerColor = ThemedColorSchemeKeyTokens.SurfaceContainer.value,  // 添加这一行
        index = 0,
        count = 2
    ) {
        CompositionLocalProvider(LocalContentColor provides LocalContentColor.current.withState(protected.not() && isProtecting.not())) {
            Column(modifier = Modifier.paddingVertical(SizeTokens.Level8), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    protectProgress != null -> {
                        Text(
                            text = protectProgress,
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                    isProtecting -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp,
                            strokeCap = StrokeCap.Round
                        )
                    }
                    else -> {
                        Icon(imageVector = Icons.Outlined.Shield, contentDescription = null)
                    }
                }
                Text(text = stringResource(R.string._protected))
            }
        }
    }

    // "删除"按钮保持不变
    ActionItem(
        index = 1,
        count = 2,
        title = stringResource(R.string.delete),
        icon = Icons.Outlined.DeleteForever,
        containerColor = ThemedColorSchemeKeyTokens.ErrorContainer.value
    ) {
        dialogState.confirm(
            title = deleteText,
            text = deleteDescText,
            onConfirm = onDelete
        )
    }
}

@Composable
private fun BackupParts(app: PackageEntity, isCalculating: Boolean, isCeLocked: Boolean, onSetDataStates: (Long, PackageDataStates) -> Unit) {
    Title(title = stringResource(id = R.string.backup_parts)) {
        DataChips(
            selections = app.dataStates,
            displayStats = app.displayStats,
            isCalculating = isCalculating,
            unreadableTypes = if (isCeLocked) CE_LOCKED_UNREADABLE_TYPES else emptySet(),
            unreadableText = stringResource(id = R.string.stats_unreadable_placeholder),
        ) { type, selected ->
            onSetDataStates(app.id, type.setSelected(app.dataStates, selected.not()))
        }
        Spacer(Modifier.height(SizeTokens.Level12))
        // 上面六项是「逐个目录扫描」的结果，与系统「存储占用」不是一个数：
        // 系统那个是 installd 的 StorageStats（appBytes + dataBytes，不含 cacheBytes），
        // 与本页六项的口径不同，采样时刻也不同。两者并排给出，才不会拿单项去比总量而误判成「统计错了」。
        StatsComparison(app = app, isCalculating = isCalculating, isCeLocked = isCeLocked)
        Spacer(Modifier.height(SizeTokens.Level12))
    }
}

/**
 * 把「六项合计（本应用逐目录扫描）」与「系统统计」并排展示，并给出两者的差值判定。
 *
 * 之前的界面只显示六项各自的数值，用户很容易拿单独的 USER 一项去比系统里整个应用的占用，
 * 得出「少了 20GB」的错误结论。实测（微信 35GB 场景）六项合计与系统 dataBytes+cacheBytes
 * 只差约 0.3%，差异来自口径而非漏算，所以把两个口径摆在一起说明。
 *
 * 判定用 [statsDeviationToleranceBytes]，胶囊跟在「扫描合计」的数值后面：
 * 绿色是正常口径差异，红色说明差得太多，值得怀疑扫描不完整。
 * 这里没有复用 `Clickable(title=..., value=..., trailingContent=...)`：那个重载把胶囊放在整行末尾，
 * 会和标题抢宽度，把「扫描合计（全部内容）」压成两行。改成自己排版，标题独占一行、胶囊跟在数值后面。
 *
 * 正在统计时（[isCalculating]）标题旁会转一个加载圈：此时 `displayStats` 是上一次的旧值甚至全 0，
 * 差值必然偏大，胶囊可能短暂变红 —— 这是中间态，统计完会自己刷新成正确判定，
 * 用加载圈明确告诉用户「数还没定」，不需要为这个瞬间单独做特殊处理。
 *
 * 但 [isCeLocked] 不是中间态：目标用户 CE 未解密时 /data/user/<id> 整块不可读，
 * 逐目录扫描只能得到接近 0 的合计，与系统统计一比就是几十个百分点的「误差」。
 * 这种情况下既不给胶囊也不给误差说明卡 —— 那个数字本身就是错的，画什么判定都是误导；
 * 改为在原位置放一张「未解锁」说明卡，讲清为什么这里是未统计状态。
 * 数值仍照常显示（APK 等在加密区之外，本来就准确），只是不再与系统统计做比较。
 */
@OptIn(ExperimentalAnimationApi::class)
@Composable
private fun StatsComparison(app: PackageEntity, isCalculating: Boolean, isCeLocked: Boolean) {
    val ourBytes = app.displayStatsBytes
    val sysBytes = app.storageStatsBytes
    // 系统统计可能整块缺失（hidden API 被拒 / 未授权 PACKAGE_USAGE_STATS），此时不展示，避免出现「0 对比」。
    val hasSystemStats = sysBytes > 0
    // 锁定时差值无意义，干脆不算：避免任何形式地把「扫不到」当成「扫出来是 0」。
    val canCompare = hasSystemStats && !isCeLocked
    val diffBytes = (ourBytes - sysBytes).absoluteValue
    val isNormal = diffBytes <= statsDeviationToleranceBytes(sysBytes)

    Clickable(
        desc = if (hasSystemStats) null else stringResource(id = R.string.stats_system_unavailable),
        onClick = {},
        indication = null,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level16),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TitleLargeText(
                        text = stringResource(id = R.string.stats_our_total),
                        color = ThemedColorSchemeKeyTokens.OnSurface.value,
                        fontWeight = FontWeight.Normal,
                    )
                    AnimatedVisibility(
                        visible = isCalculating,
                        enter = fadeIn() + expandHorizontally(),
                        exit = fadeOut() + shrinkHorizontally(),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(SizeTokens.Level16),
                            color = ThemedColorSchemeKeyTokens.Primary.value,
                            strokeWidth = SizeTokens.Level2,
                            trackColor = ThemedColorSchemeKeyTokens.SurfaceVariant.value,
                        )
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TitleSmallText(
                        text = ourBytes.formatSize(),
                        color = ThemedColorSchemeKeyTokens.Outline.value,
                        fontWeight = FontWeight.Normal,
                    )
                    if (canCompare) {
                        StatsDeviationChip(diffBytes = diffBytes, isNormal = isNormal)
                    }
                }
            }
        }
    }
    if (isCeLocked) {
        // 锁定：系统统计那行也不给（同样是不可信的对照），只讲清原因。
        StatsCeLockedCard()
    } else if (hasSystemStats) {
        Clickable(
            title = stringResource(id = R.string.stats_system_total),
            value = sysBytes.formatSize(),
            readOnly = true,
        )
        StatsDeviationCard()
    }
}

/**
 * 目标用户 CE 锁定时的说明卡片（替换误差说明卡的同一位置）。
 *
 * 用 tertiary 容器而不是蓝色说明卡：蓝色在本 App 里表示「解释一个正常现象」，
 * 而这里是「这一项暂时算不了」，需要一点警示感又不至于像报错。
 * 不重复弹窗里的「去解锁」步骤，只说清「为什么这里是未统计状态」。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun StatsCeLockedCard() {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .paddingHorizontal(SizeTokens.Level24)
            .padding(top = SizeTokens.Level12),
        colors = CardDefaults.cardColors(containerColor = ThemedColorSchemeKeyTokens.TertiaryContainer.value),
    ) {
        Row(
            modifier = Modifier.padding(SizeTokens.Level16),
            horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level12),
        ) {
            Icon(
                modifier = Modifier.size(SizeTokens.Level20),
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = ThemedColorSchemeKeyTokens.OnTertiaryContainer.value,
            )
            BodyMediumText(
                modifier = Modifier.weight(1f),
                text = stringResource(id = R.string.ce_locked_stats_desc),
                color = ThemedColorSchemeKeyTokens.OnTertiaryContainer.value,
            )
        }
    }
}

/**
 * 两个口径的误差胶囊：绿色=正常误差，红色=差异偏大需要注意数据完整性。
 *
 * 展示**绝对差值**而不是百分比：百分比在不同体积上不可比（100 MB 的 20% 只有 20 MB，
 * 30 GB 的 5% 却是 1.5 GB），只给百分比会让人得出相反的结论。差值配上
 * [statsDeviationToleranceBytes] 的判定，才是「这个数能不能信」的直接依据。
 *
 * 不给 onClick，纯展示；用 [CircleShape] 全圆角做出 M3 的 pill 形态。
 * 字号取 labelSmall、内边距只留 8dp，避免撑高整行。
 */
@Composable
private fun StatsDeviationChip(diffBytes: Double, isNormal: Boolean) {
    val containerColor = if (isNormal) {
        ThemedColorSchemeKeyTokens.GreenPrimaryContainer.value
    } else {
        ThemedColorSchemeKeyTokens.RedPrimaryContainer.value
    }
    val contentColor = if (isNormal) {
        ThemedColorSchemeKeyTokens.GreenOnPrimaryContainer.value
    } else {
        ThemedColorSchemeKeyTokens.RedOnPrimaryContainer.value
    }
    val verdictText = stringResource(if (isNormal) R.string.stats_deviation_normal else R.string.stats_deviation_attention)

    Row(
        modifier = Modifier
            .background(containerColor, CircleShape)
            .padding(horizontal = SizeTokens.Level8, vertical = SizeTokens.Level4),
        horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            modifier = Modifier.size(SizeTokens.Level12),
            imageVector = if (isNormal) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = contentColor,
        )
        LabelSmallText(
            text = stringResource(id = R.string.stats_deviation_pill, diffBytes.formatSize(), verdictText),
            color = contentColor,
            maxLines = 1,
        )
    }
}

/**
 * 「系统统计占用」下方的 M3E 说明卡片，解释两个口径为何不是同一个数、以及胶囊的颜色含义。
 *
 * 与云端配置页的提示卡同一配方（`BluePrimaryContainer` + [BodyMediumText]），
 * 保持全 App「蓝色=说明、非报错」的视觉约定。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun StatsDeviationCard() {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .paddingHorizontal(SizeTokens.Level24)
            .padding(top = SizeTokens.Level12),
        colors = CardDefaults.cardColors(containerColor = ThemedColorSchemeKeyTokens.BluePrimaryContainer.value),
    ) {
        Row(
            modifier = Modifier.padding(SizeTokens.Level16),
            horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level12),
        ) {
            Icon(
                modifier = Modifier.size(SizeTokens.Level20),
                imageVector = Icons.Rounded.Info,
                contentDescription = null,
                tint = ThemedColorSchemeKeyTokens.BlueOnPrimaryContainer.value,
            )
            BodyMediumText(
                modifier = Modifier.weight(1f),
                text = stringResource(id = R.string.stats_deviation_desc),
                color = ThemedColorSchemeKeyTokens.BlueOnPrimaryContainer.value,
            )
        }
    }
}

/**
 * CE 锁定期间真正读不到的类型。
 *
 * 只有 USER 与 USER_DE 在 `/data/user/<id>`、`/data/user_de/<id>` 下，属于 FBE 加密范围，
 * 用户未解锁时整块不可读。其余四类都在加密区之外，锁定状态下照样能扫到：
 * APK 在 `/data/app`，DATA / OBB / MEDIA 在 `/data/media/<id>/Android/` 之下（`srcDir` 的口径），
 * 所以它们不给 `--`，避免把本来准确的数值也一起否定掉。
 */
private val CE_LOCKED_UNREADABLE_TYPES = setOf(
    DataType.PACKAGE_USER,
    DataType.PACKAGE_USER_DE,
)

/**
 * 判定「口径误差」可接受的容差（字节），随应用体积缩放。
 *
 * 单看百分比会在两端同时出错：
 * - 小应用（100 MB）差 20 MB 是 20%，看着吓人，其实只是日志/临时文件多写了几笔；
 * - 大应用（30 GB）差 1.5 GB 是 5%，比例漂亮，但漏掉一整个缓存目录就是量级问题。
 *
 * 所以取三条线里**最宽松**的那条当容差，宁可放过也不误报：
 * 1. 比例线：[STATS_DEVIATION_RATIO]（5%）× 系统值。实测正常场景 0.3%~2.7%，
 *    留一倍余量吸收数据实时变动与两次采样的时差；
 * 2. 下限：[STATS_DEVIATION_MIN_BYTES]（64 MB）。小应用的固定开销（APK 重装、
 *    日志缓冲、db-wal 等）比例上很显眼，绝对量却很小，用下限避免天天报红；
 * 3. 上限：[STATS_DEVIATION_MAX_BYTES]（1 GB）。超大应用的 5% 会有十几 GB，
 *    真漏这么多就是明确异常，不能因为分母大就一路放宽 —— 30 GB 的应用按 5% 是 1.5 GB，
 *    这个量级已经足够藏下整个 cache 目录，所以在这里截断到 1 GB。
 */
private fun statsDeviationToleranceBytes(sysBytes: Double): Double {
    val ratioLine = sysBytes * STATS_DEVIATION_RATIO
    return ratioLine.coerceIn(STATS_DEVIATION_MIN_BYTES, STATS_DEVIATION_MAX_BYTES)
}

/** 比例容差：正常口径差异（0.3%~2.7%）的两倍余量。 */
private const val STATS_DEVIATION_RATIO = 0.05

/** 绝对下限：小应用的噪声地板，低于 64 MB 的差值不报警。 */
private const val STATS_DEVIATION_MIN_BYTES = 64.0 * 1024 * 1024

/** 绝对上限：大应用的报警天花板，超过 1 GB 的差值一律视为可疑。 */
private const val STATS_DEVIATION_MAX_BYTES = 1.0 * 1024 * 1024 * 1024

@OptIn(ExperimentalAnimationApi::class)
@Composable
private fun Info(app: PackageEntity, snapshotDetail: ResticSnapshot?) {
    Title(title = stringResource(id = R.string.info)) {
        Clickable(
            icon = ImageVector.vectorResource(id = R.drawable.ic_rounded_person),
            title = stringResource(id = R.string.user),
            value = app.userId.toString()
        )
        Clickable(
            icon = Icons.Rounded._123,
            title = stringResource(id = R.string.uid),
            value = app.extraInfo.uid.toString()
        )
        Clickable(
            icon = Icons.Rounded.Apps,
            title = stringResource(id = R.string.version),
            value = app.packageInfo.versionName
        )
        if (app.packageInfo.firstInstallTime != 0L) {
            Clickable(
                icon = Icons.Rounded.Download,
                title = stringResource(id = R.string.first_install),
                value = DateUtil.formatTimestamp(app.packageInfo.firstInstallTime, DateUtil.PATTERN_YMD),
            )
        }
        if (app.packageInfo.lastUpdateTime != 0L) {
            Clickable(
                icon = Icons.Rounded.Update,
                title = stringResource(id = R.string.last_update),
                value = DateUtil.formatTimestamp(app.packageInfo.lastUpdateTime, DateUtil.PATTERN_YMD_HMS),
            )
        }

        // 显示快照时间和ID（如果有Restic快照）
        snapshotDetail?.let { snapshot ->
            Clickable(
                icon = Icons.Rounded.Update,
                title = stringResource(id = R.string.snapshot_time),
                value = DateUtil.formatTimestamp(
                    runCatching {
                        java.time.Instant.parse(snapshot.time).toEpochMilli()
                    }.getOrDefault(0L),
                    DateUtil.PATTERN_YMD_HMS
                )
            )
            Clickable(
                icon = Icons.Rounded._123,
                title = stringResource(id = R.string.snapshot_id),
                value = snapshot.id.substring(0, 5) + "..."  // 显示前5位
            )
        }

        if (app.extraInfo.lastBackupTime != 0L) {
            Clickable(
                icon = ImageVector.vectorResource(id = R.drawable.ic_rounded_acute),
                title = stringResource(id = R.string.last_backup),
                value = DateUtil.formatTimestamp(app.extraInfo.lastBackupTime, DateUtil.PATTERN_YMD_HMS),
            )
        }
        if (app.extraInfo.ssaid.isNotEmpty()) {
            Clickable(
                icon = Icons.Rounded.RemoveRedEye,
                title = stringResource(id = R.string.ssaid),
                value = app.extraInfo.ssaid,
            )
        }
        if (app.extraInfo.isProtected && app.indexInfo.backupTimestamp != 0L) {
            Clickable(
                icon = Icons.Outlined.Shield,
                title = stringResource(id = R.string._protected),
                value = DateUtil.formatTimestamp(app.indexInfo.backupTimestamp, DateUtil.PATTERN_FINISH),
            )
        }
    }
}

@OptIn(ExperimentalAnimationApi::class)
@Composable
private fun Permissions(permissions: List<PackagePermission>) {
    val granted by remember(permissions) { mutableStateOf(permissions.filter { it.isGranted || it.isOpsAllowed }.map { it.name }) }
    val denied by remember(permissions) { mutableStateOf(permissions.filter { it.isGranted.not() && it.isOpsAllowed.not() }.map { it.name }) }
    if (granted.isNotEmpty() || denied.isNotEmpty()) {
        Title(title = stringResource(id = R.string.permissions)) {
            if (granted.isNotEmpty()) {
                Clickable(
                    title = stringResource(R.string.granted),
                    value = granted.toLineString(),
                )
            }
            if (denied.isNotEmpty()) {
                Clickable(
                    title = stringResource(R.string.denied),
                    value = denied.toLineString(),
                )
            }
        }
    }
}