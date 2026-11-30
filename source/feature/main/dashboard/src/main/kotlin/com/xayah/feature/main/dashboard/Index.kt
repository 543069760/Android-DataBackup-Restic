package com.xayah.feature.main.dashboard

import android.annotation.SuppressLint
import android.os.Build
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.ListAlt
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xayah.core.common.util.BuildConfigUtil
import com.xayah.core.model.OpType
import com.xayah.core.model.Target
import com.xayah.core.network.model.Release
import com.xayah.core.ui.component.IconButton
import com.xayah.core.ui.component.LocalSlotScope
import com.xayah.core.ui.component.MainIndexSubScaffold
import com.xayah.core.ui.component.paddingTop
import com.xayah.core.ui.component.SetOnResume
import com.xayah.core.ui.model.DialogAction
import com.xayah.core.ui.model.SegmentProgress
import com.xayah.core.ui.route.MainRoutes
import com.xayah.core.ui.token.SizeTokens
import com.xayah.core.ui.util.LocalNavController
import com.xayah.core.util.navigateSingle
import kotlinx.coroutines.launch

@SuppressLint("StringFormatInvalid")
@ExperimentalFoundationApi
@ExperimentalLayoutApi
@ExperimentalAnimationApi
@ExperimentalMaterial3Api
@Composable
fun PageDashboard() {
    val context = LocalContext.current
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val viewModel = hiltViewModel<IndexViewModel>()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val navController = LocalNavController.current!!
    val lastBackupTime by viewModel.lastBackupTimeState.collectAsStateWithLifecycle()
    val directoryState by viewModel.directoryState.collectAsStateWithLifecycle()
    val cacheSize by viewModel.cacheSizeState.collectAsStateWithLifecycle()
    // OTG 仓库发现状态：None 不显示、Registered 显示 OTG 卡片、NeedsSetup 显示引导卡片
    val otgDiscoveryState by viewModel.otgDiscoveryState.collectAsStateWithLifecycle()
    // 引导第二步已完成 restic 仓库初始化，首页不再校验目录初始化状态，恒为已就绪
    val nullBackupDir = false
    val dialogState = LocalSlotScope.current!!.dialogSlot
    val scope = rememberCoroutineScope()
    val updateAvailableText = stringResource(id = R.string.update_available)
    val changelogText = stringResource(id = R.string.changelog)
    val downloadGithubText = stringResource(id = R.string.download_github)
    val downloadCnbText = stringResource(id = R.string.download_cnb)
    val argsUpdateFromText = stringResource(
        id = R.string.args_update_from,
        "${BuildConfigUtil.VERSION_NAME}（Build ${BuildConfigUtil.VERSION_CODE}）",
        uiState.latestRelease?.name ?: ""
    )

    // 首次进入：刷新目录/容量/缓存等首页数据。
    // OTG 的初始刷新由 IndexViewModel.init 里订阅的 otgMountEvents() 初始 trySend 承担，不依赖此处。
    LaunchedEffect(null) {
        viewModel.emitIntentOnIO(IndexUiIntent.Update)
    }

    // 回到前台：刷新目录/容量/缓存。OTG 已改为事件驱动（otgMountEvents 广播→重跑 detectOtgRepository），
    // 此处 Update 仅作为其它首页数据刷新，并作为收不到 OTG 挂载广播机型的兜底。
    SetOnResume {
        viewModel.emitIntentOnIO(IndexUiIntent.Update)
    }

    MainIndexSubScaffold(
        scrollBehavior = scrollBehavior,
        snackbarHostState = viewModel.snackbarHostState,
        title = stringResource(id = R.string.app_name),
        updateAvailable = uiState.latestRelease != null,
        onVersionChipClick = {
            scope.launch {
                // 三个动作：查看更新日志（GitHub）/ 下载（CNB）/ 下载（GitHub）
                val action = dialogState.openWithActions(
                    initialState = false,
                    title = updateAvailableText,
                    actions = listOf(
                        DialogAction(text = changelogText),
                        DialogAction(text = downloadCnbText),
                        DialogAction(text = downloadGithubText),
                    ),
                    block = { _ ->
                        Column(
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(SizeTokens.Level8)
                        ) {
                            Text(text = argsUpdateFromText)
                            uiState.newerReleases.forEachIndexed { index, release ->
                                // 相邻版本之间加分隔线（第一条之前不加）
                                if (index > 0) {
                                    HorizontalDivider()
                                }
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        // 列表按 code 降序，第一条即最新版本，标题前方标记
                                        if (index == 0) {
                                            Text(
                                                text = stringResource(id = R.string.latest_version),
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                fontWeight = FontWeight.Bold,
                                            )
                                            Spacer(modifier = Modifier.height(SizeTokens.Level4).let { Modifier })
                                        }
                                        Text(
                                            text = release.name,
                                            style = MaterialTheme.typography.labelLarge,
                                        )
                                    }
                                    if (release.changelog.isNotEmpty()) {
                                        Text(
                                            text = release.changelog,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                ).first
                val release = uiState.latestRelease
                when (action) {
                    // 更新日志：仍跳 GitHub 的该版本 release 页面
                    0 -> release?.url?.takeIf { it.isNotEmpty() }?.let {
                        viewModel.emitIntent(IndexUiIntent.ToBrowser(context = context, url = it))
                    }

                    // 下载（CNB）：直接下当前设备对应的 APK，挑不到附件时才回退到 Release 页面
                    1 -> {
                        val url = cnbAssetDownloadUrl(
                            tagName = release?.tagName,
                            assetName = cnbAssetNameOf(release),
                        ) ?: cnbReleaseWebUrl(release?.tagName)
                        viewModel.emitIntent(IndexUiIntent.ToBrowser(context = context, url = url))
                    }

                    // 下载（GitHub）：原下载逻辑，release 页面优先，缺失时回退到 APK 直链
                    2 -> {
                        val url = release?.url?.takeIf { it.isNotEmpty() }
                            ?: release?.assets?.firstOrNull {
                                it.url.lowercase().contains("revived")
                            }?.url
                        url?.let { viewModel.emitIntent(IndexUiIntent.ToBrowser(context = context, url = it)) }
                    }
                }
            }
        },
        actions = {
            IconButton(
                enabled = nullBackupDir.not(),
                icon = Icons.Outlined.Settings,
                onClick = {
                    navController.navigateSingle(MainRoutes.Settings.route)
                }
            )
        }
    ) {
        Column(
            modifier = Modifier
                .paddingTop(SizeTokens.Level16)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(SizeTokens.Level16)
        ) {
            // 1. 存储信息区域（平铺大号数字 + 进度条）
            if (directoryState != null) {
                StorageOverviewSection(
                    title = stringResource(id = directoryState!!.titleResId),
                    used = SegmentProgress(used = directoryState!!.usedBytes, total = directoryState!!.totalBytes),
                    backupUsed = SegmentProgress(used = directoryState!!.childUsedBytes, total = directoryState!!.totalBytes),
                    cacheUsed = SegmentProgress(used = cacheSize, total = directoryState!!.totalBytes),
                ) {
                    navController.navigateSingle(MainRoutes.StorageStats.route)
                }
            }

            // 1b. OTG 卡片 / 引导卡片（仅插入 OTG 时显示，位于容量卡片正下方）
            when (val otg = otgDiscoveryState) {
                is IndexViewModel.OtgDiscoveryState.Registered -> {
                    OtgStorageCard(
                        used = SegmentProgress(used = otg.usedBytes, total = otg.totalBytes),
                        backupUsed = SegmentProgress(used = otg.backupUsedBytes, total = otg.totalBytes),
                        fsType = otg.fsType,
                    ) {
                        navController.navigateSingle(MainRoutes.StorageStats.getRoute(isOtg = true))
                    }
                }

                is IndexViewModel.OtgDiscoveryState.NeedsSetup -> {
                    OtgSetupHintCard {
                        navController.navigateSingle(MainRoutes.Settings.route)
                    }
                }

                IndexViewModel.OtgDiscoveryState.NeedsReconnect -> {
                    OtgReconnectHintCard {
                        navController.navigateSingle(MainRoutes.ResticInitialization.getRoute(isOtg = true))
                    }
                }

                IndexViewModel.OtgDiscoveryState.NotInitialized -> {
                    OtgNotInitializedCard {
                        navController.navigateSingle(MainRoutes.ResticInitialization.getRoute(isOtg = true))
                    }
                }

                IndexViewModel.OtgDiscoveryState.None -> {
                    // 未插 OTG：不显示任何 OTG UI
                }
            }

            // 2. 上次备份小卡片
            LastBackupChip(nullBackupDir = nullBackupDir, lastBackupTime = lastBackupTime) {
                if (nullBackupDir)
                    navController.navigateSingle(MainRoutes.Directory.route)
            }

            // 3. 备份应用 - 全宽填充按钮
            PrimaryActionButton(
                modifier = Modifier.padding(horizontal = SizeTokens.Level16),
                enabled = nullBackupDir.not(),
                title = stringResource(id = R.string.backup_apps),
                icon = Icons.Rounded.Apps,
            ) {
                navController.navigateSingle(MainRoutes.List.getRoute(target = Target.Apps, opType = OpType.BACKUP))
            }

            // 4. 备份文件 - 全宽描边按钮
            SecondaryActionButton(
                modifier = Modifier.padding(horizontal = SizeTokens.Level16),
                enabled = nullBackupDir.not(),
                title = stringResource(id = R.string.backup_files),
                icon = Icons.Rounded.Description,
            ) {
                navController.navigateSingle(MainRoutes.List.getRoute(target = Target.Files, opType = OpType.BACKUP))
            }

            Spacer(modifier = Modifier.height(SizeTokens.Level8))

            // 5. 导航列表项
            Column(
                modifier = Modifier.padding(horizontal = SizeTokens.Level16),
                verticalArrangement = Arrangement.spacedBy(SizeTokens.Level8)
            ) {
                // Cloud
                NavigationListItem(
                    icon = Icons.Outlined.Cloud,
                    iconTint = MaterialTheme.colorScheme.primary,
                    iconBackgroundColor = MaterialTheme.colorScheme.primaryContainer,
                    title = stringResource(id = R.string.cloud_account_manage),
                    enabled = nullBackupDir.not(),
                ) {
                    navController.navigateSingle(MainRoutes.Cloud.route)
                }

                // Restore
                NavigationListItem(
                    icon = ImageVector.vectorResource(id = R.drawable.ic_rounded_history),
                    iconTint = MaterialTheme.colorScheme.tertiary,
                    iconBackgroundColor = MaterialTheme.colorScheme.tertiaryContainer,
                    title = stringResource(id = R.string.backup_restore_delete),
                    enabled = nullBackupDir.not(),
                ) {
                    navController.navigateSingle(MainRoutes.Restore.route)
                }

                // History
                NavigationListItem(
                    icon = Icons.Rounded.ListAlt,
                    iconTint = MaterialTheme.colorScheme.secondary,
                    iconBackgroundColor = MaterialTheme.colorScheme.secondaryContainer,
                    title = stringResource(R.string.history),
                    enabled = nullBackupDir.not(),
                ) {
                    navController.navigateSingle(MainRoutes.History.route)
                }
            }

            Spacer(modifier = Modifier.height(SizeTokens.Level16))
        }
    }
}

/**
 * CNB 镜像仓库的 Web 地址。
 * 与 GitHub 同源镜像（cnb-mirror 工作流），Release 的 tag 与 GitHub 侧完全一致。
 */
private const val CNB_REPO_WEB_URL = "https://cnb.cool/AndroidDataBackupRestic/Android-DataBackup-Restic"

/**
 * 对应版本的 CNB Release 页面。
 *
 * CNB 的 Release 详情页路由是 `/-/releases/tag/<tag>`（`/-/releases/<tag>` 不会渲染附件列表）；
 * tag 缺失时回退到 Release 列表页，避免拼出无效链接。
 */
private fun cnbReleaseWebUrl(tagName: String?): String {
    val tag = tagName?.trim().orEmpty()
    return if (tag.isEmpty()) "$CNB_REPO_WEB_URL/-/releases"
    else "$CNB_REPO_WEB_URL/-/releases/tag/$tag"
}

/**
 * 对应版本某个附件的 CNB 下载直链。
 *
 * CNB 的 Release 详情页里附件右侧只有「复制链接」之类的按钮，要手工粘到地址栏才能下载；
 * 而附件本身的下载地址是公开可直连的：
 * `https://cnb.cool/<owner>/<repo>/-/releases/download/<tag>/<file>`
 * （302 到 `asset.cnb.cool` 的预签名地址，最终返回
 * `application/vnd.android.package-archive`，浏览器打开即直接下载）。
 *
 * tag 或文件名缺失时返回 null，由调用方回退到 Release 页面。
 */
private fun cnbAssetDownloadUrl(tagName: String?, assetName: String?): String? {
    val tag = tagName?.trim().orEmpty()
    val name = assetName?.trim().orEmpty()
    if (tag.isEmpty() || name.isEmpty()) return null
    return "$CNB_REPO_WEB_URL/-/releases/download/$tag/$name"
}

/**
 * 从 Release 的附件里挑出与当前这份安装包完全对应的 APK 文件名。
 *
 * CNB 镜像工作流（cnb-mirror）按 GitHub 的附件名原样上传，实测两侧附件名逐字相同，
 * 所以这里可以直接用 GitHub 的附件名去拼 CNB 直链 —— 客户端不需要任何 CNB 凭证。
 *
 * 发行版（feature flavor）有三种：foss / premium / alpha，构建产物名形如
 * `<versionName>-<versionCode>-<abi>-<feature>-<buildType>.apk`。必须严格匹配自身那一种：
 * 装了 premium / alpha 却下成 foss 属于下错包（applicationId 后缀不同，装上去是另一份应用）。
 * 因此不做任何跨发行版降级 —— 匹配不到返回 null，由调用方回退到 Release 页面让用户自选，
 * 这与 GitHub 侧的行为一致。
 *
 * ABI 取构建时指定的 [BuildConfigUtil.FLAVOR_abi]（设备首个 ABI 未必等于安装包实际打包的
 * ABI，例如 32 位包装在 64 位设备上），缺失时才退回设备 ABI。
 * 连写的 `-<abi>-<feature>-` 同时锁定两段，既不误命中 `x86` → `x86_64`，也不靠 feature 段
 * 撞上版本号里的字样。
 */
private fun cnbAssetNameOf(release: Release?): String? {
    val assets = release?.assets?.takeIf { it.isNotEmpty() } ?: return null
    val names = assets.mapNotNull { asset ->
        asset.name.ifEmpty { asset.url.substringAfterLast('/') }
            .takeIf { it.endsWith(".apk", ignoreCase = true) }
    }
    if (names.isEmpty()) return null
    val abi = BuildConfigUtil.FLAVOR_abi.trim().ifEmpty {
        Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
    }
    val flavor = BuildConfigUtil.FLAVOR_feature.trim().lowercase()
    if (abi.isEmpty() || flavor.isEmpty()) return null
    val marker = "-$abi-$flavor-"
    return names.firstOrNull { it.contains(marker, ignoreCase = true) }
}