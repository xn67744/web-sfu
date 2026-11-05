package com.mti.webrtc.sfu.room;

/**
 * Signaling channel towards a peer: a WebSocket for browser clients, or an in-process adapter for server-side
 * peers (WHIP/WHEP, ingest, SIP).
 */
public interface PeerTransport {

	/** Sends a notification; must be thread-safe and must not block on the network. */
	void send(String method, Object data);

	void close(String reason);

	default boolean isOpen() {
		return true;
	}

	/** Millis of the last message received from the peer, for idle detection; 0 disables the check. */
	default long lastSeen() {
		return 0;
	}

	PeerTransport NONE = new PeerTransport() {
		@Override
		public void send(String method, Object data) {
		}

		@Override
		public void close(String reason) {
		}
	};
}
