package com.mti.webrtc.sfu.app.arcore

import android.content.Context
import android.util.Log
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session

/**
 * ARCore availability probe plus the camera-sharing plan.
 *
 * Camera2 and ARCore cannot both own the camera, so an ARCore session replaces the WebRTC
 * `Camera2Enumerator` capturer instead of running beside it:
 *
 *  1. [createSession] builds an ARCore session on the process-wide `EglBase` context;
 *  2. the capture loop calls `Session.update()` on the GL thread and copies ARCore's camera texture
 *     into the WebRTC `SurfaceTextureHelper`, so the same frames feed both the encoder and tracking;
 *  3. [PoseReporter] forwards `frame.camera.pose` for multi-camera alignment.
 *
 * Steps 1-2 need a depth/pose capable phone (emulators have neither), so the app keeps the Camera2
 * path as the default and only switches when [isSupported] is true and the user opts in.
 */
object ArCoreCapture {

	private const val TAG = "ArCoreCapture"

	fun isSupported(context: Context): Boolean = try {
		ArCoreApk.getInstance().checkAvailability(context).isSupported
	} catch (e: Exception) {
		Log.w(TAG, "ARCore availability check failed: ${e.message}")
		false
	}

	/** Creates a session; returns null when ARCore is missing, not installed, or the camera is busy. */
	fun createSession(context: Context, enableDepth: Boolean = true): Session? = try {
		Session(context).apply {
			val config = Config(this)
			config.focusMode = Config.FocusMode.AUTO
			config.depthMode = if (enableDepth && isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
				Config.DepthMode.AUTOMATIC
			} else {
				Config.DepthMode.DISABLED
			}
			configure(config)
		}
	} catch (e: Exception) {
		Log.w(TAG, "cannot create ARCore session: ${e.message}")
		null
	}
}
