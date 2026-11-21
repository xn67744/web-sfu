package com.mti.webrtc.sfu.sdk

import org.webrtc.MediaStreamTrack
import org.webrtc.RtpReceiver

data class RemoteTrackInfo(
	val mid: String,
	val trackId: String? = null,
	val peerId: String? = null,
	val source: String? = null,
	val streamId: String = "",
	val track: MediaStreamTrack,
	val receiver: RtpReceiver,
	val raw: Map<String, Any?> = emptyMap(),
)
