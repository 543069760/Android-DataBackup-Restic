package com.xayah.feature.main.processing.packages.backup

import android.content.Context
import android.util.Log
import androidx.compose.material3.ExperimentalMaterial3Api
import com.xayah.core.data.repository.CloudRepository
import com.xayah.core.data.repository.DirectoryRepository
import com.xayah.core.data.repository.PackageRepository
import com.xayah.core.data.repository.ResticRepoLocator
import com.xayah.core.data.repository.TaskRepository
import com.xayah.core.datastore.readResticOtgPassword
import com.xayah.core.datastore.resticOtgPasswordCandidates
import com.xayah.core.datastore.readResticOtgRepoPath
import com.xayah.core.datastore.readResticActiveIsOtg
import com.xayah.core.datastore.saveResticActiveIsOtg
import com.xayah.core.datastore.readResticPassword
import com.xayah.core.datastore.readResticRepoPath
import com.xayah.core.datastore.saveCloudActivatedAccountName
import com.xayah.core.datastore.saveResticPassword
import com.xayah.core.datastore.saveResticRepoConfigId
import com.xayah.core.datastore.saveResticRepoPath
import com.xayah.core.datastore.saveResticOtgPassword
import com.xayah.core.datastore.saveResticOtgRepoConfigId
import com.xayah.core.datastore.saveResticOtgRepoPath
import com.xayah.core.datastore.readResticOtgRepoConfigId
import com.xayah.core.model.CloudType
import com.xayah.core.model.OpType
import com.xayah.core.model.StorageMode
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.PackageEntity
import com.xayah.core.model.util.formatSize
import com.xayah.core.network.client.getCloud
import com.xayah.core.restic.CloudResticBackend
import com.xayah.core.restic.ResticRepository
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.service.packages.backup.ProcessingServiceProxyCloudImpl
import com.xayah.core.service.packages.backup.ProcessingServiceProxyLocalImpl
import com.xayah.core.ui.material3.SnackbarDuration
import com.xayah.core.ui.material3.SnackbarType
import com.xayah.core.ui.model.DialogRadioItem
import com.xayah.core.ui.route.MainRoutes
import com.xayah.core.ui.viewmodel.IndexUiEffect
import com.xayah.core.util.navigateSingle
import com.xayah.core.util.toFriendlyMessage
import com.xayah.feature.main.processing.AbstractPackagesProcessingViewModel
import com.xayah.feature.main.processing.FinishSetup
import com.xayah.feature.main.processing.IndexUiState
import com.xayah.feature.main.processing.ProcessingUiIntent
import com.xayah.feature.main.processing.R
import com.xayah.feature.main.processing.SetCloudEntity
import com.xayah.feature.main.processing.UpdateApps
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Inject

@ExperimentalCoroutinesApi
@ExperimentalMaterial3Api
@HiltViewModel
class BackupViewModelImpl @Inject constructor(
    @ApplicationContext private val mContext: Context,
    private val mRootService: RemoteRootService,
    mTaskRepo: TaskRepository,
    private val mPkgRepo: PackageRepository,
    private val mCloudRepo: CloudRepository,
    mLocalService: ProcessingServiceProxyLocalImpl,
    mCloudService: ProcessingServiceProxyCloudImpl,
    private val resticRepo: ResticRepository,
    private val mDirectoryRepo: DirectoryRepository,
    private val resticRepoLocator: ResticRepoLocator,
    private val resticBackends: Map<CloudType, @JvmSuppressWildcards CloudResticBackend>,
) : AbstractPackagesProcessingViewModel(mContext, mRootService, mTaskRepo, mLocalService, mCloudService) {

    private fun backend(entity: CloudEntity) = resticBackends.getValue(entity.type)
    // 当前备份任务是否针对 OTG 仓库。由导航参数（方案 B 第 4 步）在进入设置页时置位；
    // 默认 false，保证本地/云端任务零回归。
    @Volatile
    var mIsOtgTask: Boolean = false

    override suspend fun onOtherEvent(state: IndexUiState, intent: ProcessingUiIntent) {
        when (intent) {
            is UpdateApps -> {
                val packages = mPkgRepo.queryActivated(OpType.BACKUP)
                var bytes = 0.0
                packages.forEach {
                    bytes += it.storageStatsBytes
                }
                _packages.value = packages
                _packagesSize.value = bytes.formatSize()
            }

            is SetCloudEntity -> {
                mContext.saveCloudActivatedAccountName(intent.name)
                emitState(state.copy(cloudEntity = mCloudRepo.queryByName(intent.name)))
            }

            is FinishSetup -> {
                if (state.storageType == StorageMode.Cloud) {
                    _isTesting.value = true
                    // 复位 OTG 活动标记，杜绝上一次 OTG 任务残留 true 污染云端任务
                    mIsOtgTask = false
                    mContext.saveResticActiveIsOtg(false)
                    emitEffect(IndexUiEffect.DismissSnackbar)
                    emitEffectOnIO(
                        IndexUiEffect.ShowSnackbar(
                            type = SnackbarType.Loading,
                            message = mCloudRepo.getString(R.string.processing),
                            duration = SnackbarDuration.Indefinite,
                        )
                    )
                    runCatching {
                        val (client, _) = mCloudRepo.getClient(state.cloudEntity!!.name)
                        client.testConnection()

                        // 仓库可用性（exists + validate）由处理服务的 onTargetDirsCreated() 统一做一次，
                        // 此处只验证网络/凭据可达：云端每次检查都要走远程 IO，重复检查会把启动时间成倍拉长。
                        emitEffect(IndexUiEffect.DismissSnackbar)
                        // 备注必须先于 initialize 下发（服务内建快照时读取），否则本批次不带备注
                        mCloudService.setPackageNotes(intent.notes)
                        withMainContext {
                            intent.navController.popBackStack()
                            intent.navController.navigateSingle(MainRoutes.PackagesBackupProcessing.route)
                        }
                    }.onFailure {
                        emitEffect(IndexUiEffect.DismissSnackbar)
                        if (it.localizedMessage != null)
                            emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Error, message = it.toFriendlyMessage(mContext), duration = SnackbarDuration.Long))
                    }
                    _isTesting.value = false
                } else if (state.storageType == StorageMode.Otg) {
                    // ===== OTG 仓库前置检查（fail-fast）=====
                    _isTesting.value = true
                    // 落任务级 OTG 活动标记，供 service 读取侧按 OTG 独立键分流
                    mIsOtgTask = true
                    mContext.saveResticActiveIsOtg(true)
                    runCatching {
                        val otgPath = mContext.readResticOtgRepoPath()
                        if (otgPath.isNullOrEmpty()) {
                            // 未登记 OTG 仓库：复位标记并提示
                            mContext.saveResticActiveIsOtg(false)
                            mIsOtgTask = false
                            emitEffect(IndexUiEffect.DismissSnackbar)
                            emitEffectOnIO(
                                IndexUiEffect.ShowSnackbar(
                                    type = SnackbarType.Error,
                                    message = mContext.getString(R.string.restic_otg_not_found),
                                    duration = SnackbarDuration.Long,
                                )
                            )
                            return@runCatching
                        }
                        val otgPwd = mContext.readResticOtgPassword() ?: "databackup_default"
                        val ok = resticRepo.verifyRepository(otgPath, otgPwd, fullCheck = false)
                        if (!ok) {
                            // 校验失败（盘不在场/仓库损坏/密码错）：复位标记并提示
                            mContext.saveResticActiveIsOtg(false)
                            mIsOtgTask = false
                            emitEffect(IndexUiEffect.DismissSnackbar)
                            emitEffectOnIO(
                                IndexUiEffect.ShowSnackbar(
                                    type = SnackbarType.Error,
                                    message = mCloudRepo.getString(com.xayah.core.data.R.string.pre_backup_repository_check_failed),
                                    duration = SnackbarDuration.Long,
                                )
                            )
                            return@runCatching
                        }
                        Log.d("BackupOtg", "FinishSetup: OTG 校验通过 otgPath=$otgPath")
                        // ===== 检查通过，进入处理页 =====
                        emitEffect(IndexUiEffect.DismissSnackbar)
                        mLocalService.setPackageNotes(intent.notes)
                        withMainContext {
                            intent.navController.popBackStack()
                            intent.navController.navigateSingle(MainRoutes.PackagesBackupProcessing.route)
                        }
                    }.onFailure {
                        // 异常路径同样复位标记，避免污染下次本地任务
                        mContext.saveResticActiveIsOtg(false)
                        mIsOtgTask = false
                        emitEffect(IndexUiEffect.DismissSnackbar)
                        if (it.localizedMessage != null)
                            emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Error, message = it.toFriendlyMessage(mContext), duration = SnackbarDuration.Long))
                    }
                    _isTesting.value = false
                } else {
                    // ===== 本地仓库前置检查（fail-fast）=====
                    _isTesting.value = true
                    // 明确复位 OTG 活动标记，保证本地任务零回归
                    mIsOtgTask = false
                    mContext.saveResticActiveIsOtg(false)
                    runCatching {
                        val repoPath = mContext.readResticRepoPath()
                            ?: File(mContext.filesDir, "restic_repo").absolutePath
                        val password = mContext.readResticPassword() ?: "databackup_default"

                        val ok = resticRepo.verifyRepository(repoPath, password, fullCheck = false)
                        if (!ok) {
                            emitEffect(IndexUiEffect.DismissSnackbar)
                            emitEffectOnIO(
                                IndexUiEffect.ShowSnackbar(
                                    type = SnackbarType.Error,
                                    message = mCloudRepo.getString(com.xayah.core.data.R.string.pre_backup_repository_check_failed),
                                    duration = SnackbarDuration.Long,
                                )
                            )
                            return@runCatching
                        }
                        // ===== 检查通过，进入处理页 =====
                        emitEffect(IndexUiEffect.DismissSnackbar)
                        mLocalService.setPackageNotes(intent.notes)
                        withMainContext {
                            intent.navController.popBackStack()
                            intent.navController.navigateSingle(MainRoutes.PackagesBackupProcessing.route)
                        }
                    }.onFailure {
                        emitEffect(IndexUiEffect.DismissSnackbar)
                        if (it.localizedMessage != null)
                            emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Error, message = it.toFriendlyMessage(mContext), duration = SnackbarDuration.Long))
                    }
                    _isTesting.value = false
                }
            }

            else -> {

            }
        }
    }

    fun bootstrapOtg() = launchOnIO {
        // 情形 A：已登记 OTG 仓库——用精确路径键 + verifyRepository 判定，
        // 与 FinishSetup / hasOtg / 首页 detectOtgRepository 情形 A 保持同一判据。
        // 命中即静默成功，不再误弹「未检测到 OTG」。
        val registeredPath = mContext.readResticOtgRepoPath()
        if (!registeredPath.isNullOrEmpty()) {
            val otgPwd = mContext.readResticOtgPassword() ?: "databackup_default"
            val ok = runCatching { resticRepo.verifyRepository(registeredPath, otgPwd, fullCheck = false) }.getOrDefault(false)
            Log.d("BackupOtg", "bootstrapOtg(packages): registeredPath=$registeredPath checkOk=$ok")
            if (ok) {
                // 已登记且校验通过 → 零交互静默成功，不弹任何提示
                return@launchOnIO
            }
            // 已登记但盘不在场 / 仓库损坏 / 密码错 → 引导去设置页重连或重选
            emitEffectOnIO(
                IndexUiEffect.ShowSnackbar(
                    type = SnackbarType.Error,
                    message = mContext.getString(R.string.restic_otg_go_settings),
                    duration = SnackbarDuration.Long,
                )
            )
            return@launchOnIO
        }

        // 情形 B：未登记（换新机首次插盘）——回退到 discoverOtgRepositories() 扫描 bootstrap。
        val discovered = resticRepoLocator.discoverOtgRepositories()
        Log.d("BackupOtg", "bootstrapOtg(packages): unregistered, discovered=${discovered.size}")
        when {
            discovered.isEmpty() -> {
                // 没插盘 / 空盘 / 盘里无仓库 —— 提示去设置页初始化
                emitEffectOnIO(
                    IndexUiEffect.ShowSnackbar(
                        type = SnackbarType.Error,
                        message = mContext.getString(R.string.restic_otg_not_found),
                        duration = SnackbarDuration.Long,
                    )
                )
            }

            discovered.size == 1 -> {
                val repo = discovered.first()
                // 兼容三类 OTG 仓库：已登记密码、历史默认密码 databackup_default、真正的空密码。
                val candidates = resticOtgPasswordCandidates(mContext.readResticOtgPassword())
                var matchedPassword: String? = null
                for (candidate in candidates) {
                    if (resticRepo.validateRepository(repo.path, candidate)) {
                        matchedPassword = candidate
                        break
                    }
                }
                val matched = matchedPassword
                if (matched != null) {
                    // 零交互静默登记（只写 OTG 独立键），空串会同时标记为无密码仓库
                    mContext.saveResticOtgRepoPath(repo.path)
                    mContext.saveResticOtgRepoConfigId(repo.configId)
                    mContext.saveResticOtgPassword(matched)
                } else {
                    // 自定义密码 → 引导去设置页 bootstrap
                    emitEffectOnIO(
                        IndexUiEffect.ShowSnackbar(
                            type = SnackbarType.Error,
                            message = mContext.getString(R.string.restic_otg_go_settings),
                            duration = SnackbarDuration.Long,
                        )
                    )
                }
            }

            else -> {
                // 多盘 → 引导去设置页选择
                emitEffectOnIO(
                    IndexUiEffect.ShowSnackbar(
                        type = SnackbarType.Error,
                        message = mContext.getString(R.string.restic_otg_go_settings),
                        duration = SnackbarDuration.Long,
                    )
                )
            }
        }
    }

    private val _accounts: Flow<List<DialogRadioItem<Any>>> = mCloudRepo.clouds.map { entities ->
        entities.map {
            DialogRadioItem(
                enum = Any(),
                title = it.name,
                desc = it.user,
            )
        }
    }.flowOnIO()
    private val _isTesting: MutableStateFlow<Boolean> = MutableStateFlow(false)
    private val _packages: MutableStateFlow<List<PackageEntity>> = MutableStateFlow(listOf())
    private val _packagesSize: MutableStateFlow<String> = MutableStateFlow("")

    // ---- 备注（不落库，随仓库走）----
    /** 是否按应用分别填写备注；false = 统一备注（默认） */
    private val _notePerApp: MutableStateFlow<Boolean> = MutableStateFlow(false)
    /** 统一备注原文 */
    private val _noteBatch: MutableStateFlow<String> = MutableStateFlow("")
    /** 按应用备注：key = packageName */
    private val _notePerPackage: MutableStateFlow<Map<String, String>> = MutableStateFlow(emptyMap())

    val notePerApp: StateFlow<Boolean> = _notePerApp.stateInScope(false)
    val noteBatch: StateFlow<String> = _noteBatch.stateInScope("")
    val notePerPackage: StateFlow<Map<String, String>> = _notePerPackage.stateInScope(emptyMap())

    fun setNotePerApp(perApp: Boolean) {
        _notePerApp.value = perApp
        // 切回统一备注时清掉分散的按应用输入，避免残留旧值被误写入
        if (!perApp) _notePerPackage.value = emptyMap()
    }

    fun setNoteBatch(text: String) {
        _noteBatch.value = text
    }

    fun setNoteForPackage(packageName: String, text: String) {
        _notePerPackage.value = _notePerPackage.value.toMutableMap().apply {
            if (text.isBlank()) remove(packageName) else put(packageName, text)
        }
    }

    /**
     * 汇总成下发到 service 的 packageName -> 备注 映射。
     *
     * 统一备注模式下，把同一条备注铺给本次选中的每个包（即「分别在不同 apk 传入同一个备注」）；
     * 按应用模式下只取已填写的条目。空备注一律不产生条目，service 侧也就不会写 tag。
     */
    fun buildNotesForSubmit(selected: List<PackageEntity>): Map<String, String> {
        return if (_notePerApp.value) {
            _notePerPackage.value.filterValues { it.isNotBlank() }
        } else {
            val text = _noteBatch.value
            if (text.isBlank()) emptyMap()
            else selected.associate { it.packageName to text }
        }
    }

    val accounts: StateFlow<List<DialogRadioItem<Any>>> = _accounts.stateInScope(listOf())
    val isTesting: StateFlow<Boolean> = _isTesting.stateInScope(false)
    val packages: StateFlow<List<PackageEntity>> = _packages.stateInScope(listOf())
    val packagesSize: StateFlow<String> = _packages.let { _ -> _packagesSize }.stateInScope("")
    @OptIn(FlowPreview::class)
    val hasOtgState: StateFlow<Boolean> =
        resticRepoLocator.otgMountEvents()
            .onStart { emit(Unit) }
            .debounce(300)
            .mapLatest {
                // 盘在场前置短路：拔盘场景立即返回 false，绝不调用 verifyRepository（零 native 请求）
                val hasDisk = runCatching { mDirectoryRepo.hasLiveExternalStorage() }.getOrDefault(false)
                if (!hasDisk) {
                    Log.d("BackupOtg", "hasOtg: hasDisk=false → false (skip verify)")
                    return@mapLatest false
                }
                val otgPath = mContext.readResticOtgRepoPath()
                if (otgPath.isNullOrEmpty()) {
                    Log.d("BackupOtg", "hasOtg: otgPath=null → false")
                    return@mapLatest false
                }
                val otgPwd = mContext.readResticOtgPassword() ?: "databackup_default"
                val ok = runCatching { resticRepo.verifyRepository(otgPath, otgPwd, fullCheck = false) }.getOrDefault(false)
                val result = ok
                Log.d("BackupOtg", "hasOtg: otgPath=$otgPath hasDisk=$hasDisk checkOk=$ok → $result")
                result
            }
            .distinctUntilChanged()
            .flowOnIO()
            .stateInScope(false)
    /**
     * FBE 预检：目标用户 CE 存储是否已解锁。
     * user 0（主用户）始终解锁，直接返回 true。
     */
    suspend fun isUserUnlocked(userId: Int): Boolean =
        if (userId == 0) true else mRootService.isUserUnlocked(userId)

    /**
     * 返回集合中处于锁定态（未解锁）的 userId 列表；为空表示全部可备份。
     */
    suspend fun queryLockedUserIds(userIds: Set<Int>): List<Int> =
        userIds.filter { it > 0 && !mRootService.isUserUnlocked(it) }
}
