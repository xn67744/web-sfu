package com.mti.webrtc.sfu.room;

import com.mti.webrtc.sfu.forward.TrackForwarder;

/**
 * Hook for media services (recording, analysis, bridges). Callbacks run on the thread that changed the room and
 * must return quickly; do heavy work on an own executor.
 */
public interface RoomEventListener {

	default void onPeerJoined(Room room, Peer peer) {
	}

	default void onPeerLeft(Room room, Peer peer) {
	}

	default void onTrackPublished(Room room, TrackForwarder track) {
	}

	default void onTrackUnpublished(Room room, TrackForwarder track) {
	}

	default void onRoomClosed(Room room) {
	}
}
