package com.mti.webrtc.sfu.media;

/** How an external relay treats the source codecs. */
enum RelayMode {
	/** Copy the source codecs; only the container changes. */
	REMUX,
	/** Re-encode to H.264/AAC so the bundled decoder is out of the picture. */
	TRANSCODE
}
