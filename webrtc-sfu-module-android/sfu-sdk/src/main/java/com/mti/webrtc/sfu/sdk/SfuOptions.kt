package com.mti.webrtc.sfu.sdk

/**
 * Options for [SfuClient], aligned with the browser `sfu-client.js`.
 */
data class SfuOptions(
	val url: String,
	val room: String,
	val name: String? = null,
	val peerId: String? = null,
	val token: String? = null,
	val metadata: Map<String, Any?>? = null,
	val autoSubscribe: Boolean = true,
	val reconnect: Boolean = true,
	val requestTimeoutMs: Long = 15_000L,
)
