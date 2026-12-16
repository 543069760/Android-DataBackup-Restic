package com.xayah.core.util

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.provider.Settings.EXTRA_APP_PACKAGE
import android.provider.Settings.EXTRA_CHANNEL_ID
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ForegroundInfo


object NotificationUtil {
    private const val ForegroundServiceChannelId = "ForegroundServiceChannel"
    private const val ForegroundServiceChannelName = "ForegroundService"
    private const val ForegroundServiceChannelDesc = "For foreground service"
    private var progressNotificationId = 0

    fun checkPermission(context: Context) =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }

    fun requestPermissions(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ActivityCompat.requestPermissions(context.getActivity(), arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val intent = Intent()
                intent.setAction(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                intent.putExtra(EXTRA_APP_PACKAGE, context.packageName)
                intent.putExtra(EXTRA_CHANNEL_ID, context.applicationInfo.uid)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }.onFailure {
                Toast.makeText(context, context.getString(R.string.grant_ntfy_perm_manually), Toast.LENGTH_SHORT).show()
            }
        } else {
            runCatching {
                val intent = Intent().apply {
                    setAction(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    addCategory(Intent.CATEGORY_DEFAULT)
                    setData(Uri.parse("package:${context.packageName}"))
                }
                context.startActivity(intent)
            }
        }
    }

    /**
     * 前台服务常驻通知。
     *
     * 注意必须保证「永远能构造出合法通知」：本 app 的桌面入口全部是 activity-alias，
     * 由 [com.xayah.core.util.AppIconUtil.apply] 动态启停，`getLaunchIntentForPackage`
     * 可能返回 null；旧实现把返回值直接传给 `PendingIntent.getActivity`，在
     * `startForeground()` 路径上抛 NPE 并被吞掉，导致前台服务永远无法提升
     * （`startForegroundCount=0`），约 1 分钟后被系统按 FGS 超时杀掉整个进程。
     */
    fun getForegroundNotification(context: Context): android.app.Notification {
        createChannelIfNecessary(context)
        val pendingIntent: PendingIntent? = runCatching {
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
            }
        }.onFailure {
            android.util.Log.w("NotificationUtil", "resolve launch intent failed", it)
        }.getOrNull()
        val title = runCatching {
            context.applicationInfo.loadLabel(context.packageManager).toString()
        }.getOrDefault(context.packageName)
        return NotificationCompat.Builder(context, ForegroundServiceChannelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setOngoing(true)
            .apply { if (pendingIntent != null) setContentIntent(pendingIntent) }
            .build()
    }

    /**
     * 最小前台通知：只含 smallIcon 与标题，不依赖 PendingIntent / launch intent。
     * 作为 [getForegroundNotification] 失败时的降级重试，用于排除通知构建本身的问题。
     */
    fun getMinimalForegroundNotification(context: Context): android.app.Notification {
        createChannelIfNecessary(context)
        return NotificationCompat.Builder(context, ForegroundServiceChannelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(context.packageName)
            .setOngoing(true)
            .build()
    }

    fun getProgressNotificationBuilder(context: Context) =
        NotificationCompat.Builder(context, ForegroundServiceChannelId).setSmallIcon(R.mipmap.ic_launcher)

    fun notify(
        context: Context,
        builder: NotificationCompat.Builder,
        title: String,
        content: String,
        max: Int = 0,
        progress: Int = 0,
        indeterminate: Boolean = false,
        ongoing: Boolean = true,
    ) {
        builder.setContentTitle(title).setContentText(content).setProgress(max, progress, indeterminate).setOngoing(ongoing)
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(progressNotificationId, builder.build())
    }

    fun cancel(context: Context) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(progressNotificationId)
    }


    private fun createChannelIfNecessary(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                ForegroundServiceChannelId,
                ForegroundServiceChannelName,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = ForegroundServiceChannelDesc
            }
            val notificationManager: NotificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun createForegroundInfo(
        context: Context,
        builder: NotificationCompat.Builder,
        title: String,
        content: String,
        max: Int = 0,
        progress: Int = 0,
        indeterminate: Boolean = false,
        ongoing: Boolean = true,
    ): ForegroundInfo {
        createChannelIfNecessary(context)
        val notification = builder.setContentTitle(title).setContentText(content).setProgress(max, progress, indeterminate).setOngoing(ongoing)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(progressNotificationId, notification.build(), FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(progressNotificationId, notification.build())
        }
    }

    fun createForegroundInfo(
        context: Context,
        builder: NotificationCompat.Builder,
        title: String,
        content: String,
        ongoing: Boolean = true,
    ): ForegroundInfo {
        createChannelIfNecessary(context)
        val notification = builder.setContentTitle(title).setContentText(content).setOngoing(ongoing)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(progressNotificationId, notification.build(), FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(progressNotificationId, notification.build())
        }
    }
}
