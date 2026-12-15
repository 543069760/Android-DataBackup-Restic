package com.xayah.core.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Build
import android.os.RemoteException
import com.xayah.core.model.ProgressStat
import com.xayah.core.util.NotificationUtil
import com.xayah.core.util.withMainContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.flow.StateFlow

abstract class AbstractProcessingServiceProxy {
    private var mBinder: IBinder? = null
    private var mService: AbstractProcessingService? = null
    private var mConnection: ServiceConnection? = null
    abstract val context: Context
    abstract val intent: Intent

    private suspend fun bindService(): AbstractProcessingService = suspendCoroutine { continuation ->
        if (mService == null) {
            mConnection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    mBinder = service

                    mService = (mBinder as AbstractProcessingService.OperationLocalBinder).getService()
                    continuation.resume(mService!!)
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    mBinder = null
                    mService = null
                    mConnection = null
                    val msg = "Service disconnected."
                    continuation.resumeWithException(RemoteException(msg))
                }

                override fun onBindingDied(name: ComponentName) {
                    mBinder = null
                    mService = null
                    mConnection = null
                    val msg = "Binding died."
                    continuation.resumeWithException(RemoteException(msg))
                }

                override fun onNullBinding(name: ComponentName) {
                    mBinder = null
                    mService = null
                    mConnection = null
                    val msg = "Null binding."
                    continuation.resumeWithException(RemoteException(msg))
                }
            }
            // 先以前台服务方式启动，获取合法调用 startForeground() 的时间窗口，
            // 避免 Android 12+ 在后台绑定时抛 ForegroundServiceStartNotAllowedException
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                android.util.Log.w("AbstractProcessingServiceProxy", "startForegroundService failed: ${e.message}")
            }
            context.bindService(intent, mConnection!!, Context.BIND_AUTO_CREATE)
        } else {
            mService
        }
    }

    /**
     * Destroy the service.
     */
    fun destroyService(clearNotification: Boolean = false) {
        if (clearNotification) NotificationUtil.cancel(context)
        if (mConnection != null) {
            runCatching {
                context.unbindService(mConnection!!)
            }.onFailure { e ->
                // 服务可能已经解绑,忽略异常
                android.util.Log.w("AbstractProcessingServiceProxy", "Failed to unbind service: ${e.message}")
            }
        }
        mService?.stopSelf()
        mBinder = null
        mService = null
        mConnection = null
    }

    private suspend fun getService(): AbstractProcessingService = withMainContext {
        if (mService == null) {
            bindService()
        } else if (mBinder!!.isBinderAlive.not()) {
            destroyService()
            bindService()
        } else {
            mService!!
        }
    }

    abstract fun startRestore(packageName: String = "")

    abstract suspend fun startMediaRestore(mediaName: String = "")

    suspend fun initialize() = getService().initialize()

    /**
     * 传递本次备份的应用维度备注（key = packageName）。
     *
     * 必须在 [initialize] 之前调用。备注不落库，只在内存里从 UI 传到建快照的那一刻，
     * 最终以 `note:` tag 写进 restic 仓库，跟随仓库走。
     */
    suspend fun setPackageNotes(notes: Map<String, String>) = getService().setPackageNotes(notes)

    suspend fun preprocessing() = getService().preprocessing()

    suspend fun processing() = getService().processing()

    suspend fun postProcessing() = getService().postProcessing()

    suspend fun cleanupIncompleteBackup(currentIndex: Int) = getService().cleanupIncompleteBackup(currentIndex)

    suspend fun requestCancel() = getService().requestCancel()

    suspend fun cancel() = getService().cancel()

    /**
     * 处理服务的内存实时进度流。
     *
     * 处理服务与本代理运行在同一个进程（本地 binder），因此这里直接把服务侧的 StateFlow 委托出来，
     * 不经过 AIDL，也不读写 Room。UI 侧收集它即可得到「总量 / 增量 / 速度」三元组。
     */
    suspend fun getProgressStats(): StateFlow<Map<String, ProgressStat>> = getService().progressStats

    suspend fun clearProgressStats() = getService().clearProgressStats()

}
