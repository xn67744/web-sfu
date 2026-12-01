package com.mti.webrtc.sfu.app.screen

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.util.Log
import com.mti.webrtc.sfu.sdk.WebRtcFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * 屏幕画面采集：MediaProjection + VirtualDisplay。
 *
 * 只负责采集和出 VideoTrack，发布交给调用方。开始采集前必须保证
 * mediaProjection 类型的前台服务已经在运行（Android 14+ 的硬性要求）。
 */
class ScreenSharer(private val appContext: Context) {

	private var capturer: ScreenCapturer? = null
	private var helper: SurfaceTextureHelper? = null
	private var source: VideoSource? = null

	var track: VideoTrack? = null
		private set

	/** 屏幕投影；应用音频捕获要复用它，没有投影就采不到其他应用的声音。 */
	val mediaProjection: MediaProjection?
		get() = capturer?.projection

	/** 系统侧停止共享，或采集启动失败时回调，主线程。 */
	var onStopped: (() -> Unit)? = null

	fun start(resultCode: Int, data: Intent, onDone: (Result<VideoTrack>) -> Unit) {
		try {
			val factory = WebRtcFactory.factory
			// isScreencast = true：编码器按屏幕内容调参，不做摄像头式的降噪与亮度补偿。
			val videoSource = factory.createVideoSource(true)
			val surfaceHelper = SurfaceTextureHelper.create(CAPTURE_THREAD, WebRtcFactory.eglBase.eglBaseContext)
			val videoTrack = factory.createVideoTrack(TRACK_ID, videoSource)
			videoTrack.setEnabled(true)
			val screenCapturer = ScreenCapturer(resultCode, data)
			screenCapturer.onProjectionStopped = { onStopped?.invoke() }
			screenCapturer.onError = { t ->
				Log.e(TAG, "screen capture failed", t)
				onStopped?.invoke()
			}
			screenCapturer.initialize(surfaceHelper, appContext, videoSource.capturerObserver)
			screenCapturer.startCapture(FALLBACK_WIDTH, FALLBACK_HEIGHT, FPS)
			capturer = screenCapturer
			helper = surfaceHelper
			source = videoSource
			track = videoTrack
			Log.i(TAG, "screen sharer ready")
			onDone(Result.success(videoTrack))
		} catch (t: Throwable) {
			Log.e(TAG, "screen capture failed", t)
			stop()
			onDone(Result.failure(t))
		}
	}

	fun stop() {
		val videoTrack = track
		track = null
		try {
			capturer?.stopCapture()
		} catch (t: Throwable) {
			Log.w(TAG, "stopCapture failed", t)
		}
		// dispose 会顺带 stop 掉 MediaProjection，系统状态栏的共享提示随之消失。
		try {
			capturer?.dispose()
		} catch (t: Throwable) {
			Log.w(TAG, "capturer dispose failed", t)
		}
		capturer = null
		try {
			videoTrack?.dispose()
		} catch (t: Throwable) {
			Log.w(TAG, "track dispose failed", t)
		}
		source?.dispose()
		source = null
		helper?.dispose()
		helper = null
	}

	companion object {
		private const val TAG = "ScreenSharer"
		private const val CAPTURE_THREAD = "ScreenCapture"
		private const val TRACK_ID = "video_screen"
		private const val FPS = 30
		private const val FALLBACK_WIDTH = 1280
		private const val FALLBACK_HEIGHT = 720

		/** 系统授权弹窗。Android 14 起每次共享都要重新申请，不能复用上一次的授权结果。 */
		fun requestIntent(context: Context): Intent {
			val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
			return manager.createScreenCaptureIntent()
		}
	}
}
