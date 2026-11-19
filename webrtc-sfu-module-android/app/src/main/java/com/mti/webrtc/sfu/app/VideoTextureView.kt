package com.mti.webrtc.sfu.app

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Draws a WebRTC track inside the normal view tree. [org.webrtc.SurfaceViewRenderer] stays black
 * inside a ScrollView on several phones, including this Redmi.
 */
class VideoTextureView @JvmOverloads constructor(
	context: Context,
	attrs: AttributeSet? = null,
) : TextureView(context, attrs), TextureView.SurfaceTextureListener, VideoSink {

	init {
		isOpaque = true
	}

	private val eglRenderer = EglRenderer(resourceName)
	private var initialized = false
	private var released = false

	fun init(sharedContext: EglBase.Context, events: RendererCommon.RendererEvents?) {
		if (initialized) {
			return
		}
		eglRenderer.init(sharedContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
		initialized = true
		surfaceTextureListener = this
		if (isAvailable) {
			onSurfaceTextureAvailable(surfaceTexture!!, width, height)
		}
	}

	fun setMirror(mirror: Boolean) {
		eglRenderer.setMirror(mirror)
	}

	fun clearImage() {
		eglRenderer.clearImage()
	}

	fun release() {
		if (released) return
		released = true
		initialized = false
		val latch = CountDownLatch(1)
		eglRenderer.releaseEglSurface { latch.countDown() }
		latch.await(1, TimeUnit.SECONDS)
		eglRenderer.release()
	}

	override fun onFrame(frame: VideoFrame) {
		eglRenderer.onFrame(frame)
	}

	override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
		if (initialized) {
			eglRenderer.createEglSurface(surface)
			updateAspect(width, height)
		}
	}

	override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
		updateAspect(width, height)
	}

	override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
		if (released) return true
		val latch = CountDownLatch(1)
		eglRenderer.releaseEglSurface { latch.countDown() }
		latch.await(1, TimeUnit.SECONDS)
		return true
	}

	override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
	}

	private fun updateAspect(width: Int, height: Int) {
		if (height > 0) {
			eglRenderer.setLayoutAspectRatio(width.toFloat() / height)
		}
	}

	private val resourceName: String
		get() = Integer.toHexString(hashCode())
}
