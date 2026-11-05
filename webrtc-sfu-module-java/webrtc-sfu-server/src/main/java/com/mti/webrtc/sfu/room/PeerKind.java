package com.mti.webrtc.sfu.room;

public enum PeerKind {
	/** Browser or SDK client on the WebSocket signaling protocol. */
	WEBRTC,
	/** WHIP publisher (OBS, GStreamer, ffmpeg-whip ...). */
	WHIP,
	/** WHEP viewer. */
	WHEP,
	/** File or RTSP/RTMP/HTTP source pulled by the server. */
	INGEST,
	/** SIP call bridged into the room. */
	SIP
}
