package com.mti.webrtc.sfu.sdk

import org.webrtc.MediaStreamTrack
import org.webrtc.RtpReceiver

data class RemoteTrackInfo(
	val mid: String,
	val trackId: String?,
	val peerId: String?,
	val source: String?,
	val streamId: String,
	val track: MediaStreamTrack,
	val receiver: RtpReceiver,
	val raw: Map<String, Any?>,
)
