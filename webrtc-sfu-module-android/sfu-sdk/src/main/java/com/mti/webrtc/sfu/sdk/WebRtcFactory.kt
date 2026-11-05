package com.mti.webrtc.sfu.sdk

import android.content.Context
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Shared PeerConnectionFactory + EGL context for the app process.
 */
object WebRtcFactory {
	@Volatile
	private var initialized = false

	lateinit var eglBase: EglBase
		private set
	lateinit var factory: PeerConnectionFactory
		private set

	@Synchronized
	fun init(context: Context) {
		if (initialized) {
			return
		}
		val app = context.applicationContext
		PeerConnectionFactory.initialize(
			PeerConnectionFactory.InitializationOptions.builder(app)
				.setEnableInternalTracer(false)
				.createInitializationOptions()
		)
		eglBase = EglBase.create()
		val adm = JavaAudioDeviceModule.builder(app).createAudioDeviceModule()
		val encoder = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
		val decoder = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
		factory = PeerConnectionFactory.builder()
			.setAudioDeviceModule(adm)
			.setVideoEncoderFactory(encoder)
			.setVideoDecoderFactory(decoder)
			.createPeerConnectionFactory()
		// Keep ADM alive for the process lifetime (do not release here).
		initialized = true
	}
}
