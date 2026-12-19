package com.xayah.feature.setup.page.two

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.material3.ExperimentalMaterial3Api
import com.xayah.core.datastore.ConstantUtil
import com.xayah.core.datastore.readBackupSavePathSaved
import com.xayah.core.datastore.readResticRepoPath
import com.xayah.core.datastore.clearActiveResticRepository
import com.xayah.core.datastore.saveAppVersionName
import com.xayah.core.datastore.saveBackupSavePath
import com.xayah.core.datastore.saveActiveResticRepository
import com.xayah.core.restic.ResticRepository
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.ui.viewmodel.BaseViewModel
import com.xayah.core.ui.viewmodel.IndexUiEffect
import com.xayah.core.ui.viewmodel.UiIntent
import com.xayah.core.ui.viewmodel.UiState
import com.xayah.core.util.ActivityUtil
import com.xayah.core.util.toFriendlyMessage
import com.xayah.core.util.command.SELinux
import com.xayah.core.work.WorkManagerInitializer
import com.xayah.feature.setup.R
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

data object IndexUiState : UiState

sealed class IndexUiIntent : UiIntent {
    data class ToMain(val context: Activity) : IndexUiIntent()
    data class Initialize(val password: String) : IndexUiIntent()
    data class OpenExisting(val repoPath: String, val password: String) : IndexUiIntent()

    /**
     * 用户在「密码不匹配」弹窗里确认删除旧仓库。
     *
     * 刻意不携带 password：删除与初始化是两个独立动作，删除后必须由用户重新输入密码再点初始化，
     * 绝不能拿弹窗时刻的（已知错误的）密码顺手建库。
     */
    data class DeleteRepository(val repoPath: String) : IndexUiIntent()
}

@ExperimentalMaterial3Api
@HiltViewModel
class IndexViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val resticRepo: ResticRepository,
    private val rootService: RemoteRootService,
) : BaseViewModel<IndexUiState, IndexUiIntent, IndexUiEffect>(IndexUiState) {

    sealed class InitializationState {
        data object Idle : InitializationState()
        data object Preparing : InitializationState()
        data object Initializing : InitializationState()
        data class ReadyToUse(
            val repoPath: String,
            /** true 表示本次是只读校验后打开/复用已有仓库，而不是新建仓库。 */
            val adoptedExisting: Boolean = false,
            /** 每次成功结果唯一：UI 只消费一次对应的结果提示，旋转或进程重建后既不会重复也不会认错陈旧路径。 */
            val completionId: String = UUID.randomUUID().toString(),
        ) : InitializationState()
        data class Error(val message: String) : InitializationState()

        /**
         * 仓库结构完好（config 存在）但打不开：几乎总是密码与原仓库不一致。
         * 与 [Error] 分开是因为 UI 要为它弹「删除并重新初始化 / 取消」对话框，
         * 普通 Error 只显示一张红卡片。
         */
        data class PasswordMismatch(val repoPath: String) : InitializationState()

        /**
         * 旧仓库已被删除（用户确认过两层弹窗）。
         *
         * 删除后停在 Idle 会让 UI 看起来"什么都没发生"，用户很可能再点一次初始化，
         * 于是又用刚才那个不匹配的密码走一遍探测 → 又是密码错误。这个状态是为了把
         * "删除已完成、接下来需要你自己输入密码再初始化"明确摆到界面上。
         */
        data class RepositoryDeleted(val repoPath: String) : InitializationState()
    }

    /**
     * 进行中互斥。
     * 不能再用 `initializationState` 兼任互斥锁：一旦某条异常路径漏了收尾（例如 native 抛的是
     * Error 而非 Exception），状态会永久停在 Preparing/Initializing，UI 一直转圈且之后每次点击
     * 都被状态守卫挡回去，只能杀掉应用。这里用独立标志互斥，状态只负责展示。
     */
    private val inFlight = AtomicBoolean(false)

    private fun beginInitialization(): Boolean = inFlight.compareAndSet(false, true)

    private fun endInitialization() {
        inFlight.set(false)
        // 兜底收尾：任何异常逃逸后都不允许把中间态留在 UI 上
        when (_initializationState.value) {
            is InitializationState.Preparing, is InitializationState.Initializing ->
                _initializationState.value =
                    InitializationState.Error(context.getString(R.string.setup_repo_unknown_failure))
            else -> {}
        }
    }

    /** 新建/删除等非打开仓库操作：与打开请求共用门控锁，原子地抢占执行权并撤销过期挂起请求。 */
    private fun beginExclusiveOperation(): Boolean = synchronized(openExistingGate) {
        val reserved = openExistingGate.reserveExclusive { beginInitialization() }
        if (reserved) _pendingPasswordlessOpen.value = null
        reserved
    }

    /** 统一取友好文案：native 异常原文可能带类名前缀，取不到资源时退回 message。 */
    private fun friendlyMessageOf(e: Throwable): String =
        runCatching { e.toFriendlyMessage(context) }.getOrElse { e.message ?: e.javaClass.simpleName }

    private val _initializationState = MutableStateFlow<InitializationState>(InitializationState.Idle)
    val initializationState = _initializationState.asStateFlow()

    private val openExistingGate = PasswordlessOpenGate()
    private val _pendingPasswordlessOpen = MutableStateFlow<PasswordlessOpenGate.Pending?>(null)

    /** 等待用户确认无密码打开的挂起请求（含一次性 attemptId）；非空时 UI 必须展示 10 秒倒计时确认框。 */
    internal val pendingPasswordlessOpen = _pendingPasswordlessOpen.asStateFlow()

    override suspend fun onEvent(state: IndexUiState, intent: IndexUiIntent) {
        when (intent) {
            is IndexUiIntent.ToMain -> {
                val activity = intent.context
                WorkManagerInitializer.fullInitialize(activity)
                activity.saveAppVersionName()
                activity.startActivity(Intent(activity, ActivityUtil.classMainActivity))
                activity.finish()
            }

            is IndexUiIntent.Initialize -> {
                setupBackupDirAndRepository(intent.password)
            }

            is IndexUiIntent.OpenExisting -> {
                openExistingRepository(intent.repoPath, intent.password)
            }

            is IndexUiIntent.DeleteRepository -> {
                deleteRepository(intent.repoPath)
            }
        }
    }

    private suspend fun setupBackupDirAndRepository(password: String) {
        // 已可用则不再重复执行；"进行中"交给 inFlight 判定
        if (_initializationState.value is InitializationState.ReadyToUse) return

        // 纵深防御：目标目录若已经是仓库，绝不能 init。
        // rustic_core 的 init 对已存在 config 的仓库只会返回 Configuration 错误（"Config file already exists"），
        // 用户看到的是一条底层英文报错，以为仓库被弄坏了；这里直接按"打开已有仓库"处理，
        // 语义也更准确：压缩档位只在建库时写进 config，已有仓库无论如何都不会因新推荐值改变。
        val existing = probeExistingRepository()
        if (existing != null) {
            Log.i(TAG, "setup: repository already exists at $existing, open instead of init")
            openExistingRepository(existing, password)
            return
        }

        if (!beginExclusiveOperation()) return
        _initializationState.value = InitializationState.Preparing
        try {
            withContext(Dispatchers.IO) {
                // a) 传统恢复目录：仅创建 DEFAULT_PATH 并写入
                if (context.readBackupSavePathSaved().first().not()) {
                    createDirWithPermissions(ConstantUtil.DEFAULT_PATH)
                    context.saveBackupSavePath(ConstantUtil.DEFAULT_PATH)
                }

                // b) Restic 仓库：独立目录 /storage/emulated/0/DataBackupRustic/restic_repo
                val repoPath = File(ConstantUtil.DEFAULT_RUSTIC_REPO_ROOT, RESTIC_REPO_DIR_NAME).absolutePath
                // 留空即真正的无密码仓库（不再悄悄回退到内置默认密码 databackup_default）。
                val pwd = password

                _initializationState.value = InitializationState.Initializing
                createDirWithPermissions(repoPath)

                val initResult = resticRepo.initRepository(repoPath, pwd)
                if (initResult.isSuccess) {
                    context.saveActiveResticRepository(repoPath, pwd)
                    _initializationState.value = InitializationState.ReadyToUse(repoPath)
                } else {
                    val initError = initResult.exceptionOrNull()
                    // Logcat 保留完整原文，界面只拿友好文案
                    Log.e(TAG, "Restic init failed: ${initError?.message}")
                    _initializationState.value = InitializationState.Error(friendlyMessageOf(initError ?: Exception("Restic init failed")))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 必须捕 Throwable：native 侧抛 UnsatisfiedLinkError / NoSuchMethodError 时若只捕 Exception，
            // 协程会直接终止，状态永久停在 Initializing，用户看到的就是"一直转圈且点不动"
            Log.e(TAG, "setup init error", e)
            _initializationState.value = InitializationState.Error(friendlyMessageOf(e))
        } finally {
            endInitialization()
        }
    }

    /**
     * 目录语义统一：用户既可以选中仓库目录本身，也可以选中它的上一层（内含 restic_repo），
     * 两种选择方式一视同仁，由这里自动归一化成真正的仓库目录。
     */
    private suspend fun resolveRepoPath(selectedPath: String): String {
        if (selectedPath.isBlank()) return selectedPath
        if (isRepository(selectedPath)) {
            Log.i(TAG, "resolveRepoPath: 选中目录本身即仓库 -> $selectedPath")
            return selectedPath
        }
        val child = File(selectedPath, RESTIC_REPO_DIR_NAME).absolutePath
        return if (isRepository(child)) {
            Log.i(TAG, "resolveRepoPath: 选中目录下的 $RESTIC_REPO_DIR_NAME 才是仓库 -> $child")
            child
        } else {
            Log.w(TAG, "resolveRepoPath: 未识别到仓库，按原路径校验 -> $selectedPath")
            selectedPath
        }
    }

    /** 结构性判断某目录是否为 rustic 仓库（只看 config 是否存在，与密码无关）。 */
    private suspend fun isRepository(path: String): Boolean = runCatching { rootService.rusticRepositoryExists(path) }
        .onFailure { Log.w(TAG, "rusticRepositoryExists failed for $path: ${it.message}") }
        .getOrDefault(false)

    /**
     * 探测「磁盘上已经存在的仓库」，null 表示还没有。
     *
     * 只读：只看 config 是否存在（与密码无关），既不创建目录也不 init，可安全地在点击时调用。
     * 判定顺序对应真实链路：
     *   1. datastore 记录的当前仓库（可能在 OTG，拔盘时视为不存在，不会误判）
     *   2. 新建模式的固定目标目录 DEFAULT_RUSTIC_REPO_ROOT/restic_repo
     * 两者都命中时优先已记录路径：用户此前选定的位置比默认位置更权威。
     */
    suspend fun probeExistingRepository(): String? = withContext(Dispatchers.IO) {
        val saved = context.readResticRepoPath()
        val defaultPath = File(ConstantUtil.DEFAULT_RUSTIC_REPO_ROOT, RESTIC_REPO_DIR_NAME).absolutePath
        listOfNotNull(saved, defaultPath).distinct().firstOrNull { isRepository(it) }
    }

    /**
     * 打开已有仓库模式：用户选中从旧设备完整复制过来的仓库目录（或它的上一层），此处只做只读校验（exists → validate → check），
     * 绝不会 createDirWithPermissions(repoPath)，也不会执行 initRepository，避免破坏已复制的仓库数据。
     */
    private suspend fun openExistingRepository(repoPath: String, password: String) {
        // 空密码打开已有仓库必须由 UI 先走完 10 秒无密码确认：已有仓库模式、自动探测复用以及
        // Initialize 在 VM 内的兜底都在这里统一拦截。门控状态与 StateFlow 的更新放在同一把锁内，
        // 避免并发请求导致 UI 显示已失效的挂起请求。被拦下的请求只挂起，不做任何仓库校验或写入。
        val decision = synchronized(openExistingGate) {
            val result = openExistingGate.request(
                repoPath = repoPath,
                password = password,
                canStart = _initializationState.value !is InitializationState.ReadyToUse && !inFlight.get(),
                reserve = { beginInitialization() },
            )
            when (result) {
                is PasswordlessOpenGate.Decision.AwaitConfirmation -> _pendingPasswordlessOpen.value = result.pending
                PasswordlessOpenGate.Decision.Proceed -> _pendingPasswordlessOpen.value = null
                PasswordlessOpenGate.Decision.Ignore -> Unit
            }
            result
        }
        if (decision !is PasswordlessOpenGate.Decision.Proceed) return
        // Proceed 分支已在门控锁内由 reserve 抢占 inFlight。
        try {
            openExistingRepositoryReserved(repoPath, password)
        } finally {
            endInitialization()
        }
    }

    /**
     * 用户在倒计时结束后点击「仍然继续」。
     *
     * 与 UI 点击同一主线程同步完成状态转换（不投递到 IO 协程排队），避免与取消乱序：
     * 取消先发生会立即清掉挂起，此后的确认因 attemptId 已不存在而直接忽略、不会发起任何仓库 I/O；
     * 确认先发生则在同一把锁内消费请求并用 [beginInitialization] 抢占 inFlight，重复确认/取消均无效。
     * 若当前已有其他操作占着 inFlight，则保留挂起请求不消费，用户可稍后重试或取消，不会静默丢弃。
     *
     * @return 本次确认是否被接受并开始打开已有仓库。
     */
    fun confirmPasswordlessOpen(attemptId: String): Boolean {
        val confirmed = synchronized(openExistingGate) {
            if (_initializationState.value is InitializationState.ReadyToUse) {
                // 仓库已可用：该挂起请求已过期，只撤销状态，不再执行任何 I/O。
                openExistingGate.cancel(attemptId)
                _pendingPasswordlessOpen.value = openExistingGate.pending
                null
            } else {
                val request = openExistingGate.confirm(attemptId) { beginInitialization() }
                _pendingPasswordlessOpen.value = openExistingGate.pending
                request
            }
        } ?: return false
        // beginInitialization() 已在门控锁内成功，inFlight 已为本次打开保留。
        launchOnIO {
            try {
                openExistingRepositoryReserved(confirmed.repoPath, password = "")
            } finally {
                endInitialization()
            }
        }
        return true
    }

    /** 用户取消/返回：同步撤销对应 attemptId 的挂起请求；不触碰仓库，也不会撤销后来挂起的新请求。 */
    fun cancelPasswordlessOpen(attemptId: String) {
        synchronized(openExistingGate) {
            openExistingGate.cancel(attemptId)
            _pendingPasswordlessOpen.value = openExistingGate.pending
        }
    }

    /** 已通过门控并持有 inFlight 的打开已有仓库执行体；绝不 init，也不写仓库。 */
    private suspend fun openExistingRepositoryReserved(repoPath: String, password: String) {
        _initializationState.value = InitializationState.Preparing
        try {
            withContext(Dispatchers.IO) {
                // a) 传统恢复目录：仅创建 DEFAULT_PATH 并写入
                if (context.readBackupSavePathSaved().first().not()) {
                    createDirWithPermissions(ConstantUtil.DEFAULT_PATH)
                    context.saveBackupSavePath(ConstantUtil.DEFAULT_PATH)
                }

                // b) Restic 仓库：对用户在目录选择器中选中的仓库目录做只读校验
                _initializationState.value = InitializationState.Initializing

                // 已有仓库只做只读校验（exists → validate → check），绝不 init
                // 用户可选中仓库目录本身或其上一层，这里统一归一化
                val resolvedRepoPath = resolveRepoPath(repoPath)
                if (!isRepository(resolvedRepoPath)) {
                    Log.e(TAG, "open existing: not a repository -> $resolvedRepoPath")
                    _initializationState.value =
                        InitializationState.Error(context.getString(R.string.restic_open_existing_failed))
                    return@withContext
                }

                // 密码校验单独一步：verifyRepository 会把"密码错"和"仓库损坏"都折叠成 false，
                // 而 UI 只有区分出密码错才该弹「删除并重新初始化 / 取消」，否则就是误导用户删库。
                // 外层套超时：root 服务未连接或 native 卡住时，宁可报"校验超时"也不能让按钮一直转圈。
                //
                // 留空密码时兼容两种仓库：先按历史默认密码 databackup_default 尝试（旧仓库），
                // 失败再尝试真正的空密码（新无密码仓库）。成功时保存实际生效的那个密码。
                val candidates = if (password.isEmpty()) {
                    listOf(DEFAULT_RESTIC_PASSWORD, "")
                } else {
                    listOf(password)
                }
                var validatedPassword: String? = null
                for (candidate in candidates) {
                    val validated = withTimeoutOrNull(REPO_AUTH_TIMEOUT_MS) {
                        resticRepo.validateRepository(resolvedRepoPath, candidate)
                    }
                    if (validated == null) {
                        Log.e(TAG, "open existing: validate timed out -> $resolvedRepoPath")
                        _initializationState.value =
                            InitializationState.Error(context.getString(R.string.setup_repo_auth_timeout))
                        return@withContext
                    }
                    if (validated) {
                        validatedPassword = candidate
                        break
                    }
                }
                if (validatedPassword == null) {
                    Log.e(TAG, "open existing: validate failed, password likely mismatched -> $resolvedRepoPath")
                    _initializationState.value = InitializationState.PasswordMismatch(resolvedRepoPath)
                    return@withContext
                }

                // 这里刻意不再跑 checkRepository：原实现用 verifyRepository(=exists+validate+check)，
                // check 会遍历整个仓库的全部 index，几十 GB 的仓库要跑几分钟，用户看到的就是"一直转圈"。
                // 设置页打开仓库也只做 validate，validate 通过即可证明 key 正确、仓库可用；
                // 完整性检查属于维护工具，不该卡在引导流程里。
                val matchedPassword = validatedPassword
                context.saveActiveResticRepository(resolvedRepoPath, matchedPassword)
                _initializationState.value = InitializationState.ReadyToUse(
                    repoPath = resolvedRepoPath,
                    adoptedExisting = true,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "open existing repo error", e)
            _initializationState.value = InitializationState.Error(friendlyMessageOf(e))
        }
    }

    /**
     * 删除旧仓库。
     *
     * 只在「密码不匹配」弹窗里被用户明确确认后调用，因此这里的删除是预期的破坏性操作；
     * 仍然做两道防护：路径必须是绝对路径且当前确实是仓库，避免把 datastore 里的脏路径当成待删目录。
     *
     * 删除即结束：不重建目录、不 init、不写回密码。
     * 原实现把「删除 + 用当前输入框里的密码重建」揉在一个动作里，而触发这段代码的前提恰恰是
     * 那个密码校验失败，于是用户点完删除就被自动用错密码建了个新库，还以为旧数据还在。
     */
    private suspend fun deleteRepository(repoPath: String) {
        if (repoPath.isBlank() || !repoPath.startsWith("/")) {
            Log.e(TAG, "delete repo: refuse non-absolute path -> $repoPath")
            _initializationState.value =
                InitializationState.Error(context.getString(R.string.setup_repo_delete_failed))
            return
        }
        if (!beginExclusiveOperation()) return
        _initializationState.value = InitializationState.Preparing
        try {
            withContext(Dispatchers.IO) {
                _initializationState.value = InitializationState.Initializing

                val resolvedRepoPath = resolveRepoPath(repoPath)
                if (!isRepository(resolvedRepoPath)) {
                    Log.e(TAG, "delete repo: not a repository -> $resolvedRepoPath")
                    _initializationState.value =
                        InitializationState.Error(context.getString(R.string.setup_repo_delete_failed))
                    return@withContext
                }

                if (!resticRepo.deleteRepository(resolvedRepoPath)) {
                    Log.e(TAG, "delete repo: delete failed -> $resolvedRepoPath")
                    _initializationState.value =
                        InitializationState.Error(context.getString(R.string.setup_repo_delete_failed))
                    return@withContext
                }

                // 仓库没了，datastore 里指向它的配置也必须一起清掉：
                // 否则 probeExistingRepository / 其它页面仍会认为它存在，并拿旧密码去打开一个不存在的目录。
                context.clearActiveResticRepository()

                Log.i(TAG, "delete repo: deleted -> $resolvedRepoPath, waiting for user to re-initialize")
                // 停在"已删除"，而不是顺手 init：用户需要重新输入密码并显式点初始化
                _initializationState.value = InitializationState.RepositoryDeleted(resolvedRepoPath)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "delete repo error", e)
            _initializationState.value = InitializationState.Error(friendlyMessageOf(e))
        } finally {
            endInitialization()
        }
    }

    private suspend fun createDirWithPermissions(path: String) {
        rootService.mkdirs(path)
        rootService.setAllPermissions(path)
        SELinux.getContext(path = path).also { result ->
            val pathContext = if (result.isSuccess) result.outString else ""
            SELinux.chcon(context = pathContext, path = path)
            val uidGid = context.applicationInfo.uid.toUInt()
            SELinux.chown(uid = uidGid, gid = uidGid, path = path)
        }
    }

    companion object {
        const val DEFAULT_RESTIC_PASSWORD = "databackup_default"
        /** 仓库父目录下的固定仓库子目录名，与 ResticRepoLocator.RESTIC_REPO_CHILD 一致。 */
        const val RESTIC_REPO_DIR_NAME = "restic_repo"
        /** 打开已有仓库时的密码校验超时：root/binder 未就绪或 native 卡住时不能无限转圈。 */
        private const val REPO_AUTH_TIMEOUT_MS = 30_000L
        private const val TAG = "SetupIndexViewModel"
    }
}
