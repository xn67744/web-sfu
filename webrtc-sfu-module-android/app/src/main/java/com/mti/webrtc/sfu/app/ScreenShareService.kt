package com.mti.webrtc.sfu.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * 屏幕共享期间的前台服务。
 *
 * 两个作用：
 * 1. 用户切到别的应用演示时（本页退到后台）进程不被回收，MediaProjection 采集继续；
 * 2. Android 14 起要求 `MediaProjection#getMediaProjection` 之前必须有 mediaProjection 类型的前台服务，
 *    否则直接抛 SecurityException。所以这里必须先把前台服务拉起来，再去构造 ScreenCapturerAndroid。
 */
class ScreenShareService : Service() {

	override fun onBind(intent: Intent?): IBinder? = null

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		val ready = startAsForeground()
		val callback = pendingReady
		pendingReady = null
		callback?.invoke(ready)
		return START_NOT_STICKY
	}

	private fun startAsForeground(): Boolean {
		return try {
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
				val manager = getSystemService(NotificationManager::class.java)
				manager.createNotificationChannel(
					NotificationChannel(CHANNEL_ID, "屏幕共享", NotificationManager.IMPORTANCE_LOW).apply {
						setShowBadge(false)
						description = "共享期间保持屏幕采集"
					}
				)
			}
			val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
				.setSmallIcon(R.drawable.ic_share_screen)
				.setContentTitle("正在共享屏幕")
				.setContentText("其他人可以看到你屏幕上的画面")
				.setContentIntent(returnIntent())
				.setOngoing(true)
				.setPriority(NotificationCompat.PRIORITY_LOW)
				.build()
			val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
				ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
			} else {
				0
			}
			ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
			true
		} catch (t: Throwable) {
			Log.e(TAG, "startForeground failed", t)
			false
		}
	}

	/** 点通知回到自己所在的任务栈，不会额外新建一个房间页。 */
	private fun returnIntent(): PendingIntent? {
		val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return null
		return PendingIntent.getActivity(
			this,
			0,
			launch,
			PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
		)
	}

	companion object {
		private const val TAG = "ScreenShareService"
		private const val CHANNEL_ID = "screen-share"
		private const val NOTIFICATION_ID = 0x5C12

		/** 只有一次共享会话，所以用一个静态回调即可；onStartCommand 在主线程回调。 */
		@Volatile
		private var pendingReady: ((Boolean) -> Unit)? = null

		fun start(context: Context, onReady: (Boolean) -> Unit) {
			pendingReady = onReady
			try {
				ContextCompat.startForegroundService(context, Intent(context, ScreenShareService::class.java))
			} catch (t: Throwable) {
				pendingReady = null
				Log.e(TAG, "startForegroundService failed", t)
				onReady(false)
			}
		}

		fun stop(context: Context) {
			pendingReady = null
			try {
				context.stopService(Intent(context, ScreenShareService::class.java))
			} catch (t: Throwable) {
				Log.w(TAG, "stopService failed", t)
			}
		}
	}
}
