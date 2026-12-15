package com.xayah.core.rootservice.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageInfo
import android.content.pm.UserInfo
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserHandle
import com.google.gson.reflect.TypeToken
import com.topjohnwu.superuser.ipc.RootService
import com.xayah.core.datastore.ConstantUtil.DEFAULT_TIMEOUT
import com.xayah.core.model.database.PackagePermission
import com.xayah.core.rootservice.IRemoteRootService
import com.xayah.core.rootservice.impl.RemoteRootServiceImpl
import com.xayah.core.rootservice.parcelables.InstalledAppsSnapshot
import com.xayah.core.rootservice.parcelables.InstalledAppsSnapshotCodec
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.core.rootservice.parcelables.StatFsParcelable
import com.xayah.core.rootservice.parcelables.StorageStatsParcelable
import com.xayah.core.rootservice.util.ExceptionUtil.tryOnScope
import com.xayah.core.rootservice.util.KillJournal
import com.xayah.core.rootservice.util.RootDeathCollector
import com.xayah.core.rootservice.util.RootDeathHeartbeat
import com.xayah.core.rootservice.util.withMainContext
import com.xayah.core.rootservice.ICallback
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.model.ShellResult
import com.xayah.core.util.withLog
import com.xayah.libnative.Rustic
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** 同一错误文案在该时间窗内只上报一次，避免一次故障刷屏。 */
private const val REPORT_DEDUP_WINDOW_MS = 3_000L

/**
 * calculateSize 的 Binder 超时兜底。
 *
 * 必须严格大于 native 侧的 NATIVELIB_WALK_MAX_MILLIS（45s），否则会先被这层掐断，
 * 让 native 的「降级给出部分值」失去意义。取值 60s：实测本机最大目录（含完整 rootfs
 * 的容器目录，约 19 万条目）单次遍历约 8.8s，微信 34GB / 27.8 万条目约 2s，余量充足。
 */
private const val CALCULATE_SIZE_TIMEOUT_MILLIS = 60_000L

class RemoteRootService(private val context: Context) {
    @Volatile
    private var mService: IRemoteRootService? = null
    @Volatile
    private var mConnection: ServiceConnection? = null
    private var mutex = Mutex()
    private var retries = 0

    /**
     * 每次成功拿到新的 binder 自增。守护进程（root 进程）死亡属于「基础设施级」事件，
     * 一次死亡会让所有在途/紧随其后的调用同时抛 DeadObjectException，如果每个调用都上报，
     * 用户会连收 N 条「操作失败」。这里按绑定代际去重：同一次死亡只上报一次。
     */
    @Volatile
    private var mBinderGeneration = 0
    private var mDeathReportedGeneration = -1
    private val reportLock = Any()
    private var mLastReportedMessage: String? = null
    private var mLastReportedAt = 0L

    /** 取消兜底强杀守护进程期间，binder 死亡是预期行为，不应再弹错误。 */
    @Volatile
    private var mSuppressFailureReporting = false

    private val intent by lazy {
        Intent().apply {
            component = ComponentName(context.packageName, RemoteRootService::class.java.name)
        }
    }
    val gsonUtil by lazy { GsonUtil() }

    // TODO: Will this cause memory leak? It needs to test.
    var onFailure: (Throwable) -> Unit = {}

    private fun log(msg: () -> String) = LogUtil.log { "RemoteRootService" to msg() }

    /**
     * 是否由「守护进程死亡」导致的失败。
     * 这类失败调用方只会拿到默认值，本身没有可操作的补救动作，重复弹窗只会制造噪音。
     */
    private fun isBinderDeath(t: Throwable): Boolean {
        var current: Throwable? = t
        repeat(3) {
            val e = current ?: return false
            if (e is android.os.DeadObjectException) return true
            val msg = e.message.orEmpty().lowercase()
            if (
                msg.contains("service disconnected") ||
                msg.contains("binding died") ||
                msg.contains("null binding") ||
                msg.contains("binder died") ||
                msg.contains("binder has died")
            ) return true
            current = e.cause
        }
        return false
    }

    /**
     * 所有 root 调用的统一失败出口：去重后再交给 [onFailure]。
     * 包装方法（含 public inline + reified 的 readJson/readProtoBuf）与跨模块调用都走这里，
     * 避免同一次守护进程死亡被每个调用点各弹一次错误。
     */
    fun reportFailure(t: Throwable) {
        val message = t.message ?: t.javaClass.name
        if (mSuppressFailureReporting) {
            log { "Root failure (suppressed): $message" }
            return
        }
        val now = SystemClock.elapsedRealtime()
        val shouldReport = synchronized(reportLock) {
            if (isBinderDeath(t)) {
                val generation = mBinderGeneration
                if (mDeathReportedGeneration == generation) {
                    false
                } else {
                    mDeathReportedGeneration = generation
                    mLastReportedMessage = message
                    mLastReportedAt = now
                    true
                }
            } else if (message == mLastReportedMessage && now - mLastReportedAt < REPORT_DEDUP_WINDOW_MS) {
                false
            } else {
                mLastReportedMessage = message
                mLastReportedAt = now
                true
            }
        }
        if (shouldReport) {
            if (isBinderDeath(t)) {
                log { "[RootDeath] root daemon died, reporting once: $message" }
                // 同一次死亡只取证一次（与上面的代际去重一致），异步执行，不阻塞失败上报链路。
                RootDeathCollector.captureAsync(context, message)
            }
            onFailure(t)
        } else {
            log { "Root failure (deduped): $message" }
        }
    }

    /**
     * 取消兜底（强杀守护进程）前后调用：
     * 静默期内的 root 失败只写日志，不再以 Snackbar 形式打扰用户。
     */
    fun setSuppressFailureReporting(suppress: Boolean) {
        mSuppressFailureReporting = suppress
    }

    class RemoteRootService : RootService() {
        init {
            if (Process.myUid() == 0) {
                Log.d("LoadDiag", "[RootInit] init block start, uid=${Process.myUid()}")

                Log.d("LoadDiag", "[RootInit] loading nativelib")
                try {
                    System.loadLibrary("nativelib")
                    Log.d("LoadDiag", "[RootInit] nativelib loaded")
                } catch (e: Throwable) {
                    Log.e("LoadDiag", "[RootInit] loadLibrary nativelib failed", e)
                    throw e
                }

                Log.d("LoadDiag", "[RootInit] loading rustic")
                try {
                    System.loadLibrary("rustic")
                    Log.d("LoadDiag", "[RootInit] rustic loaded")
                } catch (e: Throwable) {
                    Log.e("LoadDiag", "[RootInit] loadLibrary rustic failed", e)
                    throw e
                }

                Log.d("LoadDiag", "[RootInit] loading gojni")
                try {
                    System.loadLibrary("gojni")
                    Log.d("LoadDiag", "[RootInit] gojni loaded")
                } catch (e: Throwable) {
                    Log.e("LoadDiag", "[RootInit] loadLibrary gojni failed", e)
                    throw e
                }

                Log.d("LoadDiag", "[RootInit] loading tar-wrapper")
                try {
                    System.loadLibrary("tar-wrapper")
                    Log.d("LoadDiag", "[RootInit] tar-wrapper loaded")
                } catch (e: Throwable) {
                    Log.e("LoadDiag", "[RootInit] loadLibrary tar-wrapper failed", e)
                    throw e
                }

                Log.d("LoadDiag", "[RootInit] Rustic.initLogger() start")
                try {
                    Rustic.initLogger()
                    Log.d("LoadDiag", "[RootInit] Rustic.initLogger() done")
                } catch (e: Throwable) {
                    Log.e("LoadDiag", "[RootInit] Rustic.initLogger() failed", e)
                    throw e
                }

                Log.d("LoadDiag", "[RootInit] Gomobile.rcloneInitialize() start")
                try {
                    org.rclone.gomobile.Gomobile.rcloneInitialize()
                    Log.d("LoadDiag", "[RootInit] Gomobile.rcloneInitialize() done")
                } catch (e: Throwable) {
                    Log.e("LoadDiag", "[RootInit] Gomobile.rcloneInitialize() failed", e)
                    throw e
                }

                Log.d("LoadDiag", "[RootInit] init block done")
            }
        }

        override fun onCreate() {
            super.onCreate()
            Log.d("LoadDiag", "[RootInit] onCreate uid=${Process.myUid()}")
            if (Process.myUid() == 0) {
                Log.d("LoadDiag", "[RootInit] initPlatformVerifier start")
                try {
                    Rustic.initPlatformVerifier(applicationContext)
                    Log.d("LoadDiag", "[RootInit] initPlatformVerifier done")
                } catch (e: Throwable) {
                    Log.e("LoadDiag", "[RootInit] initPlatformVerifier failed", e)
                    throw e
                }
                // 死亡取证的心跳与 pidfile：只有守护进程需要，
                // 让下一次死因报告能把窗口对准真实死亡时刻（见 RootDeathHeartbeat）。
                RootDeathHeartbeat.start(applicationContext)
            }
        }

        override fun onDestroy() {
            // 走正常销毁路径时留下明确遗言，取证侧据此不必再靠证据推断死因。
            RootDeathHeartbeat.noteStop(applicationContext, "RootService.onDestroy")
            Log.d("LoadDiag", "[RootInit] onDestroy")
            super.onDestroy()
        }

        override fun onBind(intent: Intent): IBinder {
            Log.d("LoadDiag", "[RootInit] onBind")
            return RemoteRootServiceImpl(applicationContext)
        }
    }

    private suspend fun bindService(): IRemoteRootService = run {
        delay(1000)
        suspendCoroutine { continuation ->
            if (mService == null) {
                retries++
                destroyService()
                log { "Trying to bind the service..." }
                mConnection = object : ServiceConnection {
                    /**
                     * 连接是被替换掉的旧连接时要忽略它的回调：
                     * 否则旧连接稍后的 onServiceDisconnected 会把「新连接」的 mService 清空，
                     * 引发无意义的反复重绑（每次重绑都要多等 1s）。
                     */
                    private fun isStale(): Boolean = this !== mConnection

                    override fun onServiceConnected(name: ComponentName, service: IBinder) {
                        if (isStale()) {
                            log { "Ignore stale onServiceConnected." }
                            return
                        }
                        // 主动监听守护进程死亡：进程一死立即作废本地引用，
                        // 下一次调用会先重绑再发起，而不是拿死掉的 binder 去抛 DeadObjectException。
                        runCatching {
                            service.linkToDeath({
                                log { "[RootDeath] The root daemon died, invalidating binder." }
                                if (mService?.asBinder() === service) mService = null
                            }, 0)
                        }.onFailure { e ->
                            log { "[RootDeath] linkToDeath threw (ignored): ${e.message}" }
                        }
                        // 用局部变量 resume：mService 可能在死亡回调里被置空，避免 !! 崩在竞态上
                        val binderProxy = IRemoteRootService.Stub.asInterface(service)
                        mService = binderProxy
                        mBinderGeneration++
                        // 记下「本次会话里守护进程活过」，供下次启动时补抓「app 与守护进程一起被杀」的现场。
                        RootDeathCollector.markDaemonAlive(context)
                        if (continuation.context.isActive) continuation.resume(binderProxy)
                    }

                    override fun onServiceDisconnected(name: ComponentName) {
                        if (isStale()) return
                        mService = null
                        mConnection = null
                        val msg = "Service disconnected."
                        log { msg }
                        if (continuation.context.isActive) continuation.resumeWithException(RemoteException(msg))
                    }

                    override fun onBindingDied(name: ComponentName) {
                        if (isStale()) return
                        mService = null
                        mConnection = null
                        val msg = "Binding died."
                        log { msg }
                        if (continuation.context.isActive) continuation.resumeWithException(RemoteException(msg))
                    }

                    override fun onNullBinding(name: ComponentName) {
                        if (isStale()) return
                        mService = null
                        mConnection = null
                        val msg = "Null binding."
                        log { msg }
                        if (continuation.context.isActive) continuation.resumeWithException(RemoteException(msg))
                    }
                }
                // bind 同步抛异常时回调不会再回来，必须手动唤醒 continuation，否则调用方永久挂起
                runCatching {
                    RootService.bind(intent, mConnection!!)
                }.onFailure { e ->
                    log { "bind threw: ${e.message}" }
                    mService = null
                    mConnection = null
                    if (continuation.context.isActive) continuation.resumeWithException(e)
                }
            } else {
                retries = 0
                mService
            }
        }
    }

    /**
     * Destroy the service.
     */
    fun destroyService(killDaemon: Boolean = false) {
        log { "Trying to destroy the service..." }
        try {
            // 只要有连接就必须解绑：之前只在 killDaemon 时解绑，每次重绑都会残留一个
            // ServiceConnection，旧连接后续回调还会把新连接的 mService 清空。
            mConnection?.let { connection ->
                runCatching {
                    RootService.unbind(connection)
                }.onFailure { e ->
                    log { "destroyService: unbind threw (ignored): ${e.message}" }
                }
            }
            if (killDaemon) {
                // 动手之前先记账：守护进程起来后会重新 bind，这条记录是「谁杀的」的唯一旁证。
                KillJournal.record(context, caller = "destroyService", killDaemon = true, detail = "stopOrTask")
                runCatching {
                    RootService.stopOrTask(intent)
                }.onFailure { e ->
                    log { "[CancelFallback] destroyService: stopOrTask threw (ignored): ${e.message}" }
                }
            }
        } finally {
            // 无论 unbind/stopOrTask 是否抛异常，本地引用一定清空，
            // 不再依赖 onServiceDisconnected 回调的时序。
            mConnection = null
            mService = null
        }
    }

    private suspend fun getService(): IRemoteRootService = mutex.withLock {
        return tryOnScope(
            block = {
                withMainContext {
                    if (mService == null) {
                        val msg = "Service is null, trying to bind: $retries."
                        log { msg }
                        bindService()
                    } else if (mService!!.asBinder().isBinderAlive.not()) {
                        mService = null
                        val msg = "Service is dead, trying to bind: $retries."
                        log { msg }
                        bindService()
                    } else {
                        mService!!
                    }
                }
            },
            onException = {
                withMainContext {
                    mService = null
                    val msg = it.message
                    if (msg != null)
                        log { msg }
                    bindService()
                }
            }
        )
    }

    /**
     * 识别「AIDL 无异常地返回 null」这种空应答。
     *
     * Binder 只有在两种情况下才会返回「null 且不抛异常」：对端 onTransact 返回 false
     * （transaction 未被识别，典型原因是 root 守护进程还在跑重装前的旧 APK 代码），
     * 或对端显式写回了 null。此时拿到的对象不能直接用（调用方会 NPE），也不该继续
     * 往这个 binder 上打，所以顺手让守护进程重启，下一次调用会重新 bind 并加载当前 APK。
     */
    private suspend fun <T : Any> T?.orNullReply(what: String, fallback: () -> T): T {
        if (this != null) return this
        log { "[NullReply] $what returned null; killing the root daemon to reload the current APK" }
        // 和 destroyService 各记一条：一个说「因为空回复」，一个说「硬停」，时间戳相邻可互相印证。
        KillJournal.record(context, caller = "orNullReply", killDaemon = true, detail = what)
        runCatching {
            withMainContext { destroyService(killDaemon = true) }
        }.onFailure { e -> log { "[NullReply] destroyService threw (ignored): ${e.message}" } }
        return fallback()
    }

    suspend fun readStatFs(path: String): StatFsParcelable = runCatching { getService().readStatFs(path) }.onFailure(::reportFailure).getOrNull()
        .orNullReply("readStatFs($path)") { StatFsParcelable() }

    suspend fun mkdirs(path: String): Boolean = runCatching { getService().mkdirs(path) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun copyRecursively(path: String, targetPath: String, overwrite: Boolean): Boolean =
        runCatching { getService().copyRecursively(path, targetPath, overwrite) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun copyTo(path: String, targetPath: String, overwrite: Boolean): Boolean =
        runCatching { getService().copyTo(path, targetPath, overwrite) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun renameTo(src: String, dst: String): Boolean = runCatching { getService().renameTo(src, dst) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun writeText(text: String, dst: String): Boolean = runCatching {
        var isSuccess = true
        val tmpFilePath = "${context.cacheDir.path}/tmp"
        val tmpFile = File(tmpFilePath)
        tmpFile.writeText(text)
        if (getService().mkdirs(PathUtil.getParentPath(dst)).not()) isSuccess = false
        if (getService().copyTo(tmpFilePath, dst, true).not()) isSuccess = false
        tmpFile.deleteRecursively()
        isSuccess
    }.onFailure(::reportFailure).getOrElse { false }

    suspend fun writeBytes(bytes: ByteArray, dst: String): Boolean = runCatching {
        var isSuccess = true
        val tmpFilePath = "${context.cacheDir.path}/tmp"
        val tmpFile = File(tmpFilePath)
        tmpFile.writeBytes(bytes)
        getService().mkdirs(PathUtil.getParentPath(dst))
        isSuccess = isSuccess and getService().copyTo(tmpFilePath, dst, true)
        tmpFile.deleteRecursively()
        isSuccess
    }.onFailure(::reportFailure).getOrElse { false }

    // 判否必须留痕：以前这里异常/ false 都折叠成 false，PACKAGE_USER 整类失败时日志里只有
    // 调用方的 "Not exist"，看不出是 binder 死了还是 root 侧真的 stat 不到。
    suspend fun exists(path: String): Boolean = runCatching { getService().exists(path) }
        .onFailure {
            log { "exists($path) failed: ${it.javaClass.simpleName}(${it.message})" }
            reportFailure(it)
        }
        .getOrElse { false }
        .also { if (!it) log { "exists($path)=false" } }

    suspend fun createNewFile(path: String): Boolean = runCatching { getService().createNewFile(path) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun deleteRecursively(path: String): Boolean = runCatching { getService().deleteRecursively(path) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun listFilePaths(path: String, listFiles: Boolean = true, listDirs: Boolean = true): List<String> =
        runCatching { getService().listFilePaths(path, listFiles, listDirs) }.onFailure(::reportFailure).getOrNull()
            .orNullReply("listFilePaths($path)") { listOf() }

    private fun readFromParcel(pfd: ParcelFileDescriptor, block: (Parcel) -> Unit) = run {
        val stream = ParcelFileDescriptor.AutoCloseInputStream(pfd)
        val bytes = stream.readBytes()
        val parcel = Parcel.obtain()
        parcel.unmarshall(bytes, 0, bytes.size)
        parcel.setDataPosition(0)
        block(parcel)
        parcel.recycle()
    }

    suspend fun readText(path: String): String = runCatching {
        val pfd = getService().readText(path)
        var text: String? = null
        readFromParcel(pfd) {
            text = it.readString()
        }
        text ?: ""
    }.onFailure(::reportFailure).getOrElse { "" }

    suspend fun readBytes(src: String): ByteArray = runCatching {
        val pfd = getService().readBytes(src)
        var bytes = ByteArray(0)
        readFromParcel(pfd) {
            bytes = ByteArray(it.readInt())
            it.readByteArray(bytes)
        }
        bytes
    }.onFailure(::reportFailure).getOrElse { ByteArray(0) }

    /**
     * 计算目录大小。
     *
     * 原生侧已用 FTW_PHYS 修掉符号链接导致的死循环，并自带条目数/时长/深度兜底；
     * 但这是一次同步 Binder 调用，为防极端情况（病态文件系统、root 服务异常）把备份主流程
     * 永久挂起，这里再加一层超时兜底。
     *
     * 关于超时语义：这里刻意区分「算出来是 0」和「没能算」。
     * 旧实现在超时时返回 0，与「目录确实为空」无法区分 —— UI 上直接显示 0.00，
     * 备份侧则可能把 0 当成有效大小写进 DB，两者都会误导。因此内部一律用 null 表示未知，
     * 只在 [calculateSize] 这一层为兼容既有调用方才折算成 0。
     */
    suspend fun calculateSizeOrNull(path: String): Long? = runCatching {
        withTimeoutOrNull(CALCULATE_SIZE_TIMEOUT_MILLIS) { getService().calculateSize(path) }.also {
            if (it == null) log { "calculateSize timeout (${CALCULATE_SIZE_TIMEOUT_MILLIS}ms), size unknown: $path" }
        }
    }.onFailure(::reportFailure).getOrNull()

    /**
     * 计算目录大小，无法得出结果时返回 0。
     *
     * 保留该签名是因为它有 18 个直接调用方（备份/恢复/媒体/仪表盘等），
     * 改成可空会波及整条备份链路。需要区分「0」与「未知」的调用方应使用 [calculateSizeOrNull]。
     */
    suspend fun calculateSize(path: String): Long = calculateSizeOrNull(path) ?: 0L

    suspend fun clearEmptyDirectoriesRecursively(path: String) = runCatching { getService().clearEmptyDirectoriesRecursively(path) }.onFailure(::reportFailure)

    suspend fun setAllPermissions(src: String) = runCatching { getService().setAllPermissions(src) }.onFailure(::reportFailure)

    /**
     * Get the uid and gid of the file/directory
     *
     * @param path
     * @return Uid to Gid
     */
    suspend fun getUidGid(path: String): Pair<UInt, UInt> = runCatching { getService().getUidGid(path).let { it[0].toUInt() to it[1].toUInt() } }.onFailure(::reportFailure).getOrElse { UInt.MAX_VALUE to UInt.MAX_VALUE }

    suspend fun getInstalledPackagesAsUser(flags: Int, userId: Int): List<PackageInfo> = runCatching {
        val pfd = getService().getInstalledPackagesAsUser(flags, userId)
        val packages = mutableListOf<PackageInfo>()
        readFromParcel(pfd) {
            it.readTypedList(packages, PackageInfo.CREATOR)
        }
        packages
    }.onFailure(::reportFailure).getOrElse { listOf() }

    /** 一次往返拿到所有用户的已安装应用快照；返回 null 表示调用方需回退到旧的逐包初始化。 */
    suspend fun getInstalledAppsSnapshot(knownDigest: String, forceFull: Boolean, schema: Int): InstalledAppsSnapshot? =
        runCatching {
            val pfd = getService().getInstalledAppsSnapshot(knownDigest, forceFull, schema)
            var snapshot: InstalledAppsSnapshot? = null
            readFromParcel(pfd) { snapshot = InstalledAppsSnapshotCodec.read(it) }
            snapshot
        }.onFailure(::reportFailure).getOrNull()

    suspend fun getPackageInfoAsUser(packageName: String, flags: Int, userId: Int) =
        runCatching { getService().getPackageInfoAsUser(packageName, flags, userId) }.onFailure(::reportFailure).getOrNull()

    suspend fun grantRuntimePermission(packageName: String, permName: String, user: UserHandle) =
        runCatching { getService().grantRuntimePermission(packageName, permName, user) }.withLog()

    suspend fun revokeRuntimePermission(packageName: String, permName: String, user: UserHandle) =
        runCatching { getService().revokeRuntimePermission(packageName, permName, user) }.withLog()

    suspend fun getPermissionFlags(packageName: String, permName: String, user: UserHandle) =
        runCatching { getService().getPermissionFlags(packageName, permName, user) }.onFailure(::reportFailure).getOrElse { 0 }

    suspend fun updatePermissionFlags(packageName: String, permName: String, user: UserHandle, flagMask: Int, flagValues: Int) =
        runCatching { getService().updatePermissionFlags(packageName, permName, user, flagMask, flagValues) }.onFailure(::reportFailure)

    suspend fun getPackageSourceDir(packageName: String, userId: Int): List<String> =
        runCatching { getService().getPackageSourceDir(packageName, userId) }.onFailure(::reportFailure).getOrElse { listOf() }

    suspend fun queryInstalled(packageName: String, userId: Int): Boolean =
        runCatching { getService().queryInstalled(packageName, userId) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun getPackageUid(packageName: String, userId: Int): Int =
        runCatching { getService().getPackageUid(packageName, userId) }.onFailure(::reportFailure).getOrElse { -1 }

    suspend fun getPackageDataDirs(packageName: String, userId: Int): List<String> =
        runCatching { getService().getPackageDataDirs(packageName, userId) }.onFailure(::reportFailure).getOrElse { listOf("", "") }

    suspend fun isUserUnlocked(userId: Int): Boolean =
        runCatching { getService().isUserUnlocked(userId) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun getUserHandle(userId: Int): UserHandle? = runCatching { getService().getUserHandle(userId) }.onFailure(::reportFailure).getOrNull()

    suspend fun queryStatsForPackage(packageInfo: PackageInfo, user: UserHandle): StorageStatsParcelable? =
        runCatching { getService().queryStatsForPackage(packageInfo, user) }.onFailure(::reportFailure).getOrNull()

    suspend fun getUsers(): List<UserInfo> = runCatching { getService().users }.onFailure(::reportFailure).getOrElse { listOf() }

    /** `cmd user list -v` 的原始行；用于按 userType 区分应用分身/系统分身 */
    suspend fun getUserListVerbose(): List<String> = runCatching { getService().getUserListVerbose() }.onFailure(::reportFailure).getOrElse { listOf() }

    suspend fun createUser(name: String): Int =
        runCatching { getService().createUser(name) }.onFailure(::reportFailure).getOrElse { -1 }

    suspend fun removeUser(userId: Int): Boolean =
        runCatching { getService().removeUser(userId) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun startUser(userId: Int): Boolean =
        runCatching { getService().startUser(userId) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun walkFileTree(path: String): List<PathParcelable> = runCatching {
        val pfd = getService().walkFileTree(path)
        val list = mutableListOf<PathParcelable>()
        readFromParcel(pfd) {
            it.readTypedList(list, PathParcelable.CREATOR)
        }
        list
    }.onFailure(::reportFailure).getOrElse { listOf() }

    suspend fun getPackageArchiveInfo(path: String): PackageInfo? = runCatching { getService().getPackageArchiveInfo(path) }.onFailure(::reportFailure).getOrNull()

    suspend fun getPackageSsaidAsUser(packageName: String, uid: Int, userId: Int): String =
        runCatching { getService().getPackageSsaidAsUser(packageName, uid, userId) ?: "" }.onFailure(::reportFailure).getOrElse { "" }

    suspend fun setPackageSsaidAsUser(packageName: String, uid: Int, userId: Int, ssaid: String) =
        runCatching { getService().setPackageSsaidAsUser(packageName, uid, userId, ssaid) }.onFailure(::reportFailure)

    // 息屏属于尽力而为的体验功能：失败只影响「自动息屏」，不值得给整个任务弹一次错误。
    // allowRiskyPath：调用方确认「此刻没有长任务（备份/恢复流）在途」时才传 true ——
    // 守护进程仅在此情况下才允许首次验证 DisplayControl 这条可能 abort 的路径，
    // 否则宁可这次不息屏，也不能把正在流式读写的往返连同守护进程一起带走。
    // 返回 false 时调用方应回滚 screen_off_timeout，避免屏幕在任务期间常亮。
    suspend fun setDisplayPowerMode(mode: Int, allowRiskyPath: Boolean = false): Boolean =
        runCatching { getService().setDisplayPowerMode(mode, allowRiskyPath) }
            .onFailure { log { "setDisplayPowerMode failed (ignored): ${it.message}" } }
            .getOrDefault(false)

    suspend fun getScreenOffTimeout() =
        runCatching { getService().getScreenOffTimeout() }
            .onFailure { log { "getScreenOffTimeout failed (ignored): ${it.message}" } }
            .getOrElse { DEFAULT_TIMEOUT }

    suspend fun setScreenOffTimeout(timeout: Int) =
        runCatching { getService().setScreenOffTimeout(timeout) }.onFailure { log { "setScreenOffTimeout failed (ignored): ${it.message}" } }

    suspend fun forceStopPackageAsUser(packageName: String, userId: Int) =
        runCatching { getService().forceStopPackageAsUser(packageName, userId) }.onFailure(::reportFailure)

    suspend fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int, userId: Int, callingPackage: String?) =
        runCatching { getService().setApplicationEnabledSetting(packageName, newState, flags, userId, callingPackage) }.onFailure(::reportFailure)

    suspend fun getApplicationEnabledSetting(packageName: String, userId: Int): Int? =
        runCatching { getService().getApplicationEnabledSetting(packageName, userId) }.onFailure(::reportFailure).getOrNull()

    suspend fun getPermissions(packageInfo: PackageInfo): List<PackagePermission> =
        runCatching { getService().getPermissions(packageInfo) }.onFailure(::reportFailure).getOrElse { listOf() }

    suspend fun setOpsMode(code: Int, uid: Int, packageName: String?, mode: Int) =
        runCatching { getService().setOpsMode(code, uid, packageName, mode) }.withLog()

    suspend fun calculateMD5(src: String): String? =
        runCatching { getService().calculateMD5(src) }.onFailure(::reportFailure).getOrNull()

    suspend fun getRusticVersion(): String =
        runCatching { getService().rusticVersion }.onFailure(::reportFailure).getOrElse { "" }

    suspend fun initRusticRepository(repositoryPath: String, password: String, options: Map<String, String> = emptyMap()) =
        runCatching { getService().initRusticRepository(repositoryPath, password, options) }.onFailure(::reportFailure)

    suspend fun rusticRepositoryExists(repositoryPath: String, options: Map<String, String> = emptyMap()): Boolean =
        runCatching { getService().rusticRepositoryExists(repositoryPath, options) }.onFailure(::reportFailure).getOrElse { false }

    suspend fun rusticRepositoryConfigId(
        repositoryPath: String,
        options: Map<String, String> = emptyMap(),
    ): String? = tryOnScope(
        block = { getService().rusticRepositoryConfigId(repositoryPath, options) },
        onException = { null },
    )

    suspend fun validateRusticRepository(repositoryPath: String, password: String, options: Map<String, String> = emptyMap()) =
        runCatching { getService().validateRusticRepository(repositoryPath, password, options) }.onFailure(::reportFailure)

    suspend fun createRusticSnapshot(repositoryPath: String, password: String, sourcePaths: List<String>, tags: List<String> = emptyList(), options: Map<String, String> = emptyMap(), callback: ICallback? = null, cancelId: Long = 0L): String =
        runCatching { getService().createRusticSnapshot(repositoryPath, password, sourcePaths, tags, options, callback, cancelId) }.onFailure(::reportFailure).getOrThrow()

    /**
     * fd 流式备份：root 进程内建 pipe，后台线程跑 tar -cpf -，前台
     * Rustic.createSnapshotFromFd 阻塞读；返回 JSON：
     * {"snapshotId":"...","fedBytes":N,"tarCode":X,"warnings":M}
     *
     * 参数顺序与 IRemoteRootService.aidl / RemoteRootServiceImpl 保持一致
     * （filename 第三、argv 第四），调用处统一用命名参数防止错位——
     * binder 跨进程调用编译器不校验位置参数。
     */
    suspend fun backupTarToRustic(
        repositoryPath: String,
        password: String,
        filename: String,
        argv: Array<String>,
        tags: List<String> = emptyList(),
        options: Map<String, String> = emptyMap(),
        callback: ICallback? = null,
        cancelId: Long = 0L,
    ): String =
        runCatching {
            getService().backupTarToRustic(repositoryPath, password, filename, argv, tags, options, callback, cancelId)
        }.onFailure(::reportFailure).getOrNull().orNullReply("backupTarToRustic($filename)") {
            throw IllegalStateException("root service returned a null reply for backupTarToRustic (daemon restarted, please retry)")
        }

    suspend fun cancelRusticBackup(cancelId: Long) =
        runCatching { getService().cancelRusticBackup(cancelId) }.onFailure(::reportFailure)

    /**
     * 兜底：协作式取消（cancelRusticBackup）在阈值内无效时，硬杀整个 root 守护进程。
     * 先请求 root 进程内部自杀（forceStopSelf），进程死亡会让卡死的 binder 调用抛
     * DeadObjectException 解栈；随后仍走 destroyService(true) 清理本地 mConnection/mService。
     */
    suspend fun forceStopDaemon() {
        log { "[CancelFallback] forceStopDaemon called, trying forceStopSelf" }
        // 1) 硬杀 root 进程：进程被杀瞬间该 binder 调用抛 DeadObjectException/RemoteException，属预期
        runCatching { getService().forceStopSelf() }
            .onSuccess { log { "[CancelFallback] forceStopSelf returned normally" } }
            .onFailure { log { "[CancelFallback] forceStopSelf threw (expected on process death): ${it.message}" } }

        // 2) 清理本地绑定状态：RootService.unbind/stopOrTask 必须在主线程执行，
        //    因此用 withMainContext 切主线程；单独 runCatching，异常仅记日志不冒泡
        runCatching {
            withMainContext {
                destroyService(true)
            }
        }.onFailure {
            log { "[CancelFallback] destroyService after force stop threw: ${it.message}" }
        }
    }

    suspend fun restoreRusticSnapshot(
        repositoryPath: String,
        password: String,
        snapshotId: String,
        destinationPath: String,
        options: Map<String, String> = emptyMap(),
        includeGlob: String = "",
        callback: ICallback? = null,
    ) = runCatching {
        getService().restoreRusticSnapshot(
            repositoryPath, password, snapshotId, destinationPath,
            options, includeGlob, callback
        )
    }.onFailure(::reportFailure)

    /**
     * 批量解快照：一次打开仓库解 N 个快照，返回与入参等长的结果列表。
     * 失败时返回空列表，调用方需按 `getOrNull(index)` 判空处理。
     */
    suspend fun restoreRusticSnapshotsBatch(
        repositoryPath: String,
        password: String,
        snapshotIds: List<String>,
        destinationPaths: List<String>,
        includeGlobs: List<String>,
        options: Map<String, String> = emptyMap(),
    ): List<Boolean> = runCatching {
        getService().restoreRusticSnapshotsBatch(
            repositoryPath, password, snapshotIds, destinationPaths, includeGlobs, options
        ).split(",").filter { it.isNotEmpty() }.map { it.toBoolean() }
    }.onFailure(::reportFailure).getOrDefault(emptyList())

    suspend fun callTarCli(stdOut: String, stdErr: String, argv: Array<String>): Int =
        runCatching { getService().callTarCli(stdOut, stdErr, argv) }.onFailure(::reportFailure).getOrElse { -1 }

    suspend fun checkRusticRepository(repositoryPath: String, password: String, options: Map<String, String> = emptyMap()) =
        runCatching { getService().checkRusticRepository(repositoryPath, password, options) }.onFailure(::reportFailure)

    suspend fun forgetRusticSnapshot(repositoryPath: String, password: String, snapshotId: String, options: Map<String, String> = emptyMap()) =
        runCatching { getService().forgetRusticSnapshot(repositoryPath, password, options, snapshotId) }.onFailure(::reportFailure)

    /**
     * 设置/修改/删除快照备注（`note:` tag）。
     * 覆盖语义：只改 note: 前缀的 tag，新建快照并删除旧的，返回新 id 的 JSON。
     */
    suspend fun setRusticSnapshotNote(repositoryPath: String, password: String, snapshotId: String, note: String, options: Map<String, String> = emptyMap()) =
        runCatching { getService().setRusticSnapshotNote(repositoryPath, password, options, snapshotId, note) }.onFailure(::reportFailure)

    suspend fun pruneRusticRepository(repositoryPath: String, password: String, maxUnused: String, options: Map<String, String> = emptyMap(), instantDelete: Boolean = false) =
        runCatching { getService().pruneRusticRepository(repositoryPath, password, options, maxUnused, instantDelete) }.onFailure(::reportFailure)

    suspend fun listRusticSnapshotsDb(repositoryPath: String, password: String, dbPath: String, options: Map<String, String> = emptyMap()) =
        runCatching { getService().listRusticSnapshotsDb(repositoryPath, password, options, dbPath) }.onFailure(::reportFailure)

    suspend fun rcloneRpc(method: String, input: String): String =
        runCatching { getService().rcloneRpc(method, input) }.onFailure(::reportFailure).getOrThrow()

    suspend fun rcloneRpcNoLock(method: String, input: String): String =
        runCatching { getService().rcloneRpcNoLock(method, input) }.onFailure(::reportFailure).getOrThrow()

    suspend fun opendalList(scheme: String, path: String, options: Map<String, String> = emptyMap()): String =
        runCatching { getService().opendalList(scheme, path, options) }.onFailure(::reportFailure).getOrThrow()

    suspend fun opendalCreateDir(scheme: String, path: String, options: Map<String, String> = emptyMap()) =
        runCatching { getService().opendalCreateDir(scheme, path, options) }.onFailure(::reportFailure)

    suspend fun writeJson(data: Any, dst: String): ShellResult = runCatching {
        var isSuccess: Boolean
        val out = mutableListOf<String>()

        writeText(text = gsonUtil.toJson(data), dst = dst).also {
            isSuccess = it
            if (isSuccess) {
                out.add("Succeed to write configs: $dst")
            } else {
                out.add("Failed to write configs: $dst")
            }
        }
        setAllPermissions(src = dst)

        ShellResult(code = if (isSuccess) 0 else -1, input = listOf(), out = out)
    }.onFailure(::reportFailure).getOrElse { ShellResult(code = -1, input = listOf(), out = listOf()) }

    suspend inline fun <reified T> readJson(src: String): T? = runCatching<T?> {
        val json = readText(path = src)
        gsonUtil.fromJson<T>(json, object : TypeToken<T>() {}.type)
    }.onFailure(::reportFailure).getOrNull()

    @OptIn(ExperimentalSerializationApi::class)
    suspend inline fun <reified T> writeProtoBuf(data: T, dst: String): ShellResult = runCatching {
        var isSuccess: Boolean
        val out = mutableListOf<String>()

        val bytes = ProtoBuf.encodeToByteArray<T>(data)
        writeBytes(bytes = bytes, dst = dst).also {
            isSuccess = it
            if (isSuccess) {
                out.add("Succeed to write configs: $dst")
            } else {
                out.add("Failed to write configs: $dst")
            }
        }
        setAllPermissions(src = dst)

        ShellResult(code = if (isSuccess) 0 else -1, input = listOf(), out = out)
    }.onFailure(::reportFailure).getOrElse { ShellResult(code = -1, input = listOf(), out = listOf()) }

    /**
     * @see <a href="https://github.com/Kotlin/kotlinx.serialization/issues/2185#issuecomment-1420612365">Unsupported start group or end group wire type: 7</a>
     */
    @OptIn(ExperimentalSerializationApi::class)
    suspend inline fun <reified T> readProtoBuf(src: String): T? = runCatching<T?> {
        val bytes = readBytes(src = src)
        ProtoBuf.decodeFromByteArray<T>(bytes)
    }.onFailure(::reportFailure).getOrNull()
}
