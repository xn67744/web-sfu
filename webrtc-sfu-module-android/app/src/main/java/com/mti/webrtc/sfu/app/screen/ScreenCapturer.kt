package com.mti.webrtc.sfu.app.screen

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.ThreadUtils
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * 屏幕采集器。
 *
 * 没有直接用 org.webrtc.ScreenCapturerAndroid：它把 VirtualDisplay 的尺寸在 startCapture 时写死，
 * 用户切到横屏应用（比如全屏播视频）后画面会被缩放成竖屏里的一条横带。这里自己持有 VirtualDisplay，
 * 屏幕旋转时用 resize() 跟上新尺寸，不需要让用户重新授权。
 */
class ScreenCapturer(
	private val resultCode: Int,
	private val projectionData: Intent
) : VideoCapturer, VideoSink {

	private val main = Handler(Looper.getMainLooper())

	private var surfaceTextureHelper: SurfaceTextureHelper? = null
	private var capturerObserver: CapturerObserver? = null
	private var appContext: Context? = null

	private var mediaProjection: MediaProjection? = null
	private var virtualDisplay: VirtualDisplay? = null
	private var surface: Surface? = null
	private var displayListener: DisplayManager.DisplayListener? = null

	private var width = 0
	private var height = 0
	private var frameCount = 0L
	private var disposed = false

	/** 采集使用的投影，应用音频捕获要复用它（系统只允许投影生效期间做回放捕获）。 */
	val projection: MediaProjection?
		get() = mediaProjection

	/** 系统侧结束共享（状态栏的停止按钮、权限回收）时回调，主线程。 */
	var onProjectionStopped: (() -> Unit)? = null

	/** 采集启动失败（前台服务没起来、投影已被回收等），主线程。 */
	var onError: ((Throwable) -> Unit)? = null

	private val projectionCallback = object : MediaProjection.Callback() {
		override fun onStop() {
			main.post { onProjectionStopped?.invoke() }
		}
	}

	override fun initialize(
		surfaceTextureHelper: SurfaceTextureHelper,
		applicationContext: Context,
		capturerObserver: CapturerObserver
	) {
		check(!disposed) { "capturer already disposed" }
		check(this.surfaceTextureHelper == null) { "capturer already initialized" }
		this.surfaceTextureHelper = surfaceTextureHelper
		this.capturerObserver = capturerObserver
		this.appContext = applicationContext.applicationContext
		// startListening 放到 startCapture 里：SurfaceTextureHelper 必须先 setTextureSize，
		// 否则出来的帧是 0x0，VideoSource 收到后什么都不会发。
	}

	override fun isScreencast(): Boolean = true

	override fun startCapture(width: Int, height: Int, framerate: Int) {
		// 真实尺寸跟着屏幕走，这里传入的值只是接口要求。
		runOnMain { startInternal() }
	}

	/**
	 * 主线程直接执行，其他线程投递过去。同步执行很关键：调用方（ScreenSharer）依赖
	 * dispose() 返回后采集侧已经彻底停掉，再去释放 SurfaceTextureHelper。
	 */
	private fun runOnMain(block: () -> Unit) {
		if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
	}

	private fun startInternal() {
		if (disposed || mediaProjection != null) return
		val context = appContext ?: return
		val observer = capturerObserver ?: return
		try {
			val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
			// Android 14+ 要求调用前已有 mediaProjection 类型的前台服务，否则这里抛 SecurityException。
			val projection = manager.getMediaProjection(resultCode, projectionData)
				?: throw IllegalStateException("screen capture permission was not granted")
			// Android 14 起必须注册回调，否则系统会立即回收投影。
			projection.registerCallback(projectionCallback, main)
			mediaProjection = projection

			val size = realScreenSize(context)
			width = size[0]
			height = size[1]
			val textureHelper = surfaceTextureHelper ?: throw IllegalStateException("not initialized")
			// 必须在 SurfaceTextureHelper 自己的线程上设置缓冲尺寸并开始监听，顺序不能反。
			ThreadUtils.invokeAtFrontUninterruptibly(textureHelper.handler) {
				textureHelper.setTextureSize(width, height)
				textureHelper.startListening(this)
			}
			val output = Surface(textureHelper.surfaceTexture)
			surface = output
			virtualDisplay = projection.createVirtualDisplay(
				VIRTUAL_DISPLAY_NAME,
				width,
				height,
				context.resources.displayMetrics.densityDpi,
				DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC,
				output,
				null,
				null
			)
			watchRotation(context)
			observer.onCapturerStarted(true)
			Log.i(TAG, "screen capture started ${width}x$height")
		} catch (t: Throwable) {
			Log.e(TAG, "screen capture start failed", t)
			observer.onCapturerStarted(false)
			releaseProjection()
			onError?.invoke(t)
		}
	}

	/** 屏幕旋转时把 VirtualDisplay 调到新分辨率，横屏视频才不会被压成一条带。 */
	private fun watchRotation(context: Context) {
		if (displayListener != null) return
		val manager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
		val listener = object : DisplayManager.DisplayListener {
			override fun onDisplayAdded(displayId: Int) {
			}

			override fun onDisplayRemoved(displayId: Int) {
			}

			override fun onDisplayChanged(displayId: Int) {
				val display = virtualDisplay ?: return
				val helper = surfaceTextureHelper ?: return
				val size = realScreenSize(context)
				if (size[0] == width && size[1] == height) return
				try {
					// 缓冲尺寸和 VirtualDisplay 一起换，横屏内容才不会被压扁。
					ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) {
						helper.setTextureSize(size[0], size[1])
					}
					display.resize(size[0], size[1], context.resources.displayMetrics.densityDpi)
					width = size[0]
					height = size[1]
					Log.i(TAG, "screen capture resized ${width}x$height")
				} catch (t: Throwable) {
					Log.w(TAG, "resize failed", t)
				}
			}
		}
		manager.registerDisplayListener(listener, main)
		displayListener = listener
	}

	/**
	 * 取屏幕的真实像素尺寸（含系统栏）。和 VirtualDisplay 1:1 对应时既不会裁剪也不会缩放，
	 * 旋转前后这个值会自动交换宽高。
	 */
	@Suppress("DEPRECATION")
	private fun realScreenSize(context: Context): IntArray {
		val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
		val metrics = DisplayMetrics()
		wm.defaultDisplay.getRealMetrics(metrics)
		return intArrayOf(metrics.widthPixels, metrics.heightPixels)
	}

	override fun onFrame(frame: VideoFrame) {
		if (frameCount++ % 60L == 0L) {
			// 每两秒一条：能直接从 logcat 判断采集有没有真的出帧、尺寸对不对。
			Log.d(TAG, "frame #$frameCount ${frame.buffer.width}x${frame.buffer.height}")
		}
		capturerObserver?.onFrameCaptured(frame)
	}

	override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
		// 尺寸完全跟随屏幕，交给 DisplayListener 处理。
	}

	override fun stopCapture() {
		runOnMain { releaseDisplay() }
	}

	private fun releaseDisplay() {
		try {
			virtualDisplay?.release()
		} catch (t: Throwable) {
			Log.w(TAG, "virtualDisplay release failed", t)
		}
		virtualDisplay = null
		try {
			surface?.release()
		} catch (t: Throwable) {
			Log.w(TAG, "surface release failed", t)
		}
		surface = null
	}

	/** 停掉投影：dispose 时调用，系统状态栏的共享提示随之消失。 */
	private fun releaseProjection() {
		releaseDisplay()
		val context = appContext
		displayListener?.let { listener ->
			(context?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.unregisterDisplayListener(listener)
		}
		displayListener = null
		val projection = mediaProjection
		mediaProjection = null
		if (projection != null) {
			try {
				projection.unregisterCallback(projectionCallback)
			} catch (t: Throwable) {
				Log.w(TAG, "unregisterCallback failed", t)
			}
			try {
				projection.stop()
			} catch (t: Throwable) {
				Log.w(TAG, "projection stop failed", t)
			}
		}
	}

	override fun dispose() {
		runOnMain {
			if (disposed) return@runOnMain
			disposed = true
			releaseProjection()
			val helper = surfaceTextureHelper
			if (helper != null) {
				try {
					ThreadUtils.invokeAtFrontUninterruptibly(helper.handler) { helper.stopListening() }
				} catch (t: Throwable) {
					Log.w(TAG, "stopListening failed", t)
				}
			}
			surfaceTextureHelper = null
			capturerObserver = null
			appContext = null
		}
	}

	companion object {
		private const val TAG = "ScreenCapturer"
		private const val VIRTUAL_DISPLAY_NAME = "SfuScreenCapture"
	}
}
