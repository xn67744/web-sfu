package com.mti.webrtc.sfu.sip

/**
 * Direct SIP UA config (REGISTER to a PBX). Prefer SFU [sipCall] for media-through-SFU softphone.
 */
data class SipUaConfig(
	val localIp: String,
	val localPort: Int = 5060,
	val displayName: String = "android",
	val username: String,
	val password: String,
	/** host:port of the registrar / outbound proxy */
	val domain: String,
	val transport: String = "udp",
)
