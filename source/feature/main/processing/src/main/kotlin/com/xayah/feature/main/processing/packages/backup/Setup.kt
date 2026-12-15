package com.xayah.feature.main.processing.packages.backup

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.xayah.core.datastore.KeyAutoScreenOff
import com.xayah.core.datastore.KeyResetBackupList
import com.xayah.core.datastore.KeyBackupConfigs
import com.xayah.core.model.StorageMode
import com.xayah.core.ui.component.Clickable
import com.xayah.core.ui.component.LocalSlotScope
import com.xayah.core.ui.component.confirm
import com.xayah.core.ui.component.edit
import com.xayah.core.ui.component.PackageIcons
import com.xayah.core.ui.component.Selectable
import com.xayah.core.ui.component.Switchable
import com.xayah.core.ui.component.Title
import com.xayah.core.ui.component.TitleSmallText
import com.xayah.core.ui.component.paddingHorizontal
import com.xayah.core.ui.component.paddingTop
import com.xayah.core.ui.component.paddingVertical
import com.xayah.core.ui.component.paddingBottom
import com.xayah.core.ui.component.select
import com.xayah.core.ui.model.DialogAction
import com.xayah.core.ui.theme.ThemedColorSchemeKeyTokens
import com.xayah.core.ui.theme.value
import androidx.compose.ui.text.font.FontWeight
import com.xayah.core.ui.route.MainRoutes
import com.xayah.core.ui.token.SizeTokens
import com.xayah.core.ui.util.LocalNavController
import com.xayah.core.ui.util.icon
import com.xayah.core.util.navigateSingle
import com.xayah.feature.main.processing.FinishSetup
import com.xayah.feature.main.processing.ProcessingSetupScaffold
import com.xayah.feature.main.processing.R
import com.xayah.feature.main.processing.SetCloudEntity
import com.xayah.feature.main.processing.UpdateApps
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * 选中应用数超过该阈值时，从「统一备注」切到「按应用备注」需二次确认，
 * 并建议继续用统一备注或分批备份。
 */
private const val NOTE_PER_APP_WARN_THRESHOLD = 8

@ExperimentalCoroutinesApi
@ExperimentalFoundationApi
@ExperimentalLayoutApi
@ExperimentalAnimationApi
@ExperimentalMaterial3Api
@Composable
fun PagePackagesBackupProcessingSetup(localNavController: NavHostController, viewModel: BackupViewModelImpl) {
    val navController = LocalNavController.current!!
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    val accounts by viewModel.accounts.collectAsStateWithLifecycle()
    val isTesting by viewModel.isTesting.collectAsStateWithLifecycle()
    val packages by viewModel.packages.collectAsStateWithLifecycle()
    val packagesSize by viewModel.packagesSize.collectAsStateWithLifecycle()
    val dialogState = LocalSlotScope.current!!.dialogSlot
    val lockedTitle = stringResource(id = R.string.backup_target_user_locked_title)
    val lockedMessage = stringResource(id = R.string.backup_target_user_locked_message)

    LaunchedEffect(null) {
        viewModel.emitIntentOnIO(UpdateApps)
    }

    ProcessingSetupScaffold(
        scrollBehavior = scrollBehavior,
        snackbarHostState = viewModel.snackbarHostState,
        title = stringResource(id = R.string.setup),
        actions = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .paddingHorizontal(SizeTokens.Level24)
                    .paddingVertical(SizeTokens.Level8),
                horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level12, Alignment.End),
            ) {
                Button(
                    enabled = uiState.storageType == StorageMode.Local
                            || uiState.storageType == StorageMode.Otg
                            || (uiState.cloudEntity != null && isTesting.not()),
                    onClick = {
                        viewModel.launchOnIO {
                            // 备注在进入处理页前一次性算好，随 FinishSetup 下发到 service
                            val notes = viewModel.buildNotesForSubmit(viewModel.packages.value)
                            // 目标 userId 集合：各包 userId 去重，排除主用户 0
                            val userIds = viewModel.packages.value
                                .map { it.userId }
                                .filter { it != 0 }
                                .toSet()

                            // 无次级用户 → 照旧启动
                            if (userIds.isEmpty()) {
                                viewModel.emitIntent(FinishSetup(navController = localNavController, notes = notes))
                                return@launchOnIO
                            }

                            // FBE 预检 + 循环复检
                            while (true) {
                                val locked = viewModel.queryLockedUserIds(userIds)
                                if (locked.isEmpty()) {
                                    viewModel.emitIntent(FinishSetup(navController = localNavController, notes = notes))
                                    return@launchOnIO
                                }
                                // 存在锁定用户 → 弹对话框提示去分身解锁
                                val confirmed = dialogState.confirm(
                                    title = lockedTitle,
                                    text = lockedMessage
                                )
                                if (!confirmed) {
                                    // 用户取消 → 放弃本次启动
                                    return@launchOnIO
                                }
                                // 确认后循环回到顶部再次 queryLockedUserIds 复检，仍锁定则再弹
                            }
                        }
                    }) {
                    Text(text = stringResource(id = R.string._continue))
                }
            }
        }
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .fillMaxSize(),
        ) {
            val hasOtg by viewModel.hasOtgState.collectAsStateWithLifecycle()
            // 拔盘后 OTG 段消失：若此前已选中 OTG，复位到本地，避免「继续」仍按 Otg 放行
            LaunchedEffect(hasOtg) {
                if (!hasOtg && uiState.storageType == StorageMode.Otg) {
                    viewModel.emitStateOnMain(
                        state = uiState.copy(storageIndex = 0, storageType = StorageMode.Local)
                    )
                }
            }
            val localText = stringResource(R.string.local)
            val otgText = stringResource(R.string.otg_usb)
            val cloudText = stringResource(R.string.cloud)
            // 有 OTG → [本地, OTG USB, 云端]；否则 [本地, 云端]
            val storageModes = remember(hasOtg) {
                if (hasOtg) listOf(StorageMode.Local, StorageMode.Otg, StorageMode.Cloud)
                else listOf(StorageMode.Local, StorageMode.Cloud)
            }
            val storageOptions = remember(hasOtg, localText, otgText, cloudText) {
                storageModes.map { mode ->
                    when (mode) {
                        StorageMode.Local -> localText
                        StorageMode.Otg -> otgText
                        StorageMode.Cloud -> cloudText
                    }
                }
            }
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .paddingHorizontal(SizeTokens.Level16)
                    .paddingTop(SizeTokens.Level16)
            ) {
                storageOptions.forEachIndexed { index, label ->
                    SegmentedButton(
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = storageOptions.size),
                        onClick = {
                            val mode = storageModes[index]
                            viewModel.emitStateOnMain(state = uiState.copy(storageIndex = index, storageType = mode))
                            if (mode == StorageMode.Otg) {
                                viewModel.bootstrapOtg()
                            }
                        },
                        selected = index == uiState.storageIndex
                    ) {
                        Text(label)
                    }
                }
            }

            Title(title = stringResource(id = R.string.storage)) {
                AnimatedVisibility(uiState.storageType == StorageMode.Cloud) {
                    if (accounts.isEmpty()) {
                        Clickable(
                            title = stringResource(id = R.string.account),
                            value = stringResource(id = R.string.no_available_account),
                            leadingIcon = ImageVector.vectorResource(id = R.drawable.ic_rounded_cancel_circle),
                            trailingIcon = Icons.Rounded.KeyboardArrowRight,
                        ) {
                            navController.navigateSingle(MainRoutes.Cloud.route)
                        }
                    } else {
                        val dialogState = LocalSlotScope.current!!.dialogSlot
                        val accountText = stringResource(R.string.account)
                        var currentIndex by remember { mutableIntStateOf(if (uiState.cloudEntity == null) 0 else accounts.indexOfFirst { it.title == uiState.cloudEntity!!.name }) }
                        LaunchedEffect(currentIndex) {
                            viewModel.emitIntentOnIO(SetCloudEntity(name = accounts[currentIndex].title))
                        }
                        Selectable(
                            title = stringResource(id = R.string.account),
                            leadingIcon = uiState.cloudEntity?.type?.icon ?: ImageVector.vectorResource(id = R.drawable.ic_rounded_person),
                            value = if (uiState.cloudEntity == null) stringResource(id = R.string.choose_an_account) else accounts[currentIndex].desc,
                            current = if (uiState.cloudEntity == null) stringResource(id = R.string.not_selected) else accounts[currentIndex].title
                        ) {
                            viewModel.launchOnIO {
                                val (state, selectedIndex) = dialogState.select(
                                    title = accountText,
                                    defIndex = currentIndex,
                                    items = accounts
                                )
                                if (state.isConfirm) {
                                    currentIndex = selectedIndex
                                }
                            }
                        }
                    }
                }

                val interactionSource = remember { MutableInteractionSource() }
                Clickable(
                    title = stringResource(id = R.string.apps),
                    value = packagesSize,
                    leadingIcon = ImageVector.vectorResource(id = R.drawable.ic_rounded_apps),
                    interactionSource = interactionSource,
                    content = {
                        PackageIcons(modifier = Modifier.paddingTop(SizeTokens.Level8), packages = packages)
                    }
                )
            }
            Title(title = stringResource(id = R.string.backup_note)) {
                val perApp by viewModel.notePerApp.collectAsStateWithLifecycle()
                val batchNote by viewModel.noteBatch.collectAsStateWithLifecycle()
                val perPkgNotes by viewModel.notePerPackage.collectAsStateWithLifecycle()
                val noteModeText = stringResource(R.string.backup_note_mode_batch)
                val notePerAppText = stringResource(R.string.backup_note_mode_per_app)
                val switchTitle = stringResource(R.string.backup_note_switch_title)
                val switchConfirm = stringResource(R.string.backup_note_switch_confirm)
                val switchCancel = stringResource(R.string.backup_note_switch_cancel)
                val noteTitle = stringResource(R.string.backup_note)
                val noteHint = stringResource(R.string.backup_note_hint)
                val noteDesc = stringResource(R.string.backup_note_desc)
                val switchMessageTemplate = stringResource(R.string.backup_note_switch_message)

                // 模式切换放在标题下第一行：统一备注 / 按应用
                SingleChoiceSegmentedButtonRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level16)
                ) {
                    val modes = listOf(false, true)
                    val labels = listOf(noteModeText, notePerAppText)
                    labels.forEachIndexed { index, label ->
                        SegmentedButton(
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = labels.size),
                            onClick = {
                                val target = modes[index]
                                if (target == perApp) return@SegmentedButton
                                viewModel.launchOnIO {
                                    // 超过 8 个应用切到「按应用」时二次确认，并建议改用统一备注
                                    if (target && packages.size > NOTE_PER_APP_WARN_THRESHOLD) {
                                        val message = switchMessageTemplate.format(packages.size)
                                        val (dismiss, _) = dialogState.openWithActions(
                                            initialState = Unit,
                                            title = switchTitle,
                                            actions = listOf(
                                                DialogAction(text = switchConfirm),
                                                DialogAction(text = switchCancel),
                                            ),
                                        ) { _ ->
                                            Column {
                                                Text(
                                                    text = message,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = ThemedColorSchemeKeyTokens.OnSurfaceVariant.value
                                                )
                                            }
                                        }
                                        // 0 = 仍要按应用；1/-1 = 保持统一备注
                                        viewModel.setNotePerApp(dismiss == 0)
                                    } else {
                                        viewModel.setNotePerApp(target)
                                    }
                                }
                            },
                            selected = index == if (perApp) 1 else 0
                        ) {
                            Text(label)
                        }
                    }
                }

                if (!perApp) {
                    // 统一备注：一条输入，铺给本批次全部选中应用
                    Clickable(
                        title = stringResource(id = R.string.backup_note),
                        value = batchNote.ifBlank { stringResource(id = R.string.backup_note_empty) },
                        desc = stringResource(id = R.string.backup_note_desc),
                        leadingIcon = ImageVector.vectorResource(id = R.drawable.ic_rounded_acute),
                    ) {
                        viewModel.launchOnIO {
                            // 用 DismissState 区分确认/取消：取消时必须保留原备注，不能被默认值覆盖
                            val (dismiss, text) = dialogState.edit(
                                title = noteTitle,
                                defValue = batchNote,
                                label = noteHint,
                                desc = noteDesc,
                                inputFilter = com.xayah.core.model.restic.ResticNoteTag::filterInput,
                            )
                            if (dismiss.isConfirm) viewModel.setNoteBatch(text)
                        }
                    }
                } else {
                    // 按应用备注：逐行编辑，行尾显示已填内容
                    TitleSmallText(
                        modifier = Modifier
                            .paddingHorizontal(SizeTokens.Level24)
                            .paddingBottom(SizeTokens.Level8),
                        text = stringResource(id = R.string.backup_note_per_app_desc),
                        color = ThemedColorSchemeKeyTokens.OnSurfaceVariant.value,
                        fontWeight = FontWeight.Normal,
                    )
                    packages.forEach { pkg ->
                        Clickable(
                            title = pkg.packageInfo.label,
                            value = perPkgNotes[pkg.packageName]?.ifBlank { null }
                                ?: stringResource(id = R.string.backup_note_empty),
                            onClick = {
                                viewModel.launchOnIO {
                                    val (dismiss, text) = dialogState.edit(
                                        title = pkg.packageInfo.label,
                                        defValue = perPkgNotes[pkg.packageName].orEmpty(),
                                        label = noteHint,
                                        desc = noteDesc,
                                        inputFilter = com.xayah.core.model.restic.ResticNoteTag::filterInput,
                                    )
                                    if (dismiss.isConfirm) viewModel.setNoteForPackage(pkg.packageName, text)
                                }
                            }
                        )
                    }
                }
            }
            Title(title = stringResource(id = R.string.settings)) {
                Switchable(
                    key = KeyAutoScreenOff,
                    defValue = false,
                    title = stringResource(id = R.string.auto_screen_off),
                    checkedText = stringResource(id = R.string.auto_screen_off_desc),
                )
                Switchable(
                    key = KeyResetBackupList,
                    defValue = false,
                    title = stringResource(id = R.string.reset_backup_list),
                    checkedText = stringResource(id = R.string.reset_backup_list_desc),
                )
                Switchable(
                    enabled = false,  // 禁用编辑
                    checked = true,   // 强制打开
                    title = stringResource(id = R.string.backup_configs),
                    checkedText = stringResource(id = R.string.backup_configs_desc),
                    onCheckedChange = {}  // 空回调
                )
            }
        }
    }
}
