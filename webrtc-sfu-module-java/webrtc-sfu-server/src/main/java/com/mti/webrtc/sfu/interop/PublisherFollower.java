package com.mti.webrtc.sfu.interop;

import com.mti.webrtc.sfu.forward.QualityRequest;
import com.mti.webrtc.sfu.forward.SendSlot;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.room.Peer;
import com.mti.webrtc.sfu.room.Room;
import com.mti.webrtc.sfu.rtc.MediaKind;

import java.util.List;

/**
 * Points a fixed set of send slots (one per kind) at a single publisher: a fixed peer, or whoever is the active
 * speaker. Used by endpoints that cannot renegotiate per publisher, like WHEP viewers and SIP calls. Confined to the
 * owning peer's executor.
 */
public final class PublisherFollower {

	private final Peer self;
	private final String target;
	private final List<SendSlot> slots;
	private String watching;

	/** @param target publisher peer id, or null to follow the active speaker. */
	public PublisherFollower(Peer self, String target, List<SendSlot> slots) {
		this.self = self;
		this.target = target;
		this.slots = slots;
	}

	public String target() {
		return target;
	}

	public String watching() {
		return watching;
	}

	public String pickPublisher() {
		Room room = self.room();
		if (target != null) {
			return target;
		}
		String speaker = room.activeSpeaker();
		if (speaker != null && !speaker.equals(self.id()) && room.peer(speaker) != null && hasTracks(speaker)) {
			return speaker;
		}
		return room.tracks().stream()
				.filter(f -> f.kind() == MediaKind.VIDEO && !f.peerId().equals(self.id()))
				.map(TrackForwarder::peerId).findFirst()
				.orElse(room.tracks().stream().map(TrackForwarder::peerId)
						.filter(id -> !id.equals(self.id())).findFirst().orElse(null));
	}

	private boolean hasTracks(String peerId) {
		return self.room().tracks().stream().anyMatch(f -> f.peerId().equals(peerId));
	}

	public TrackForwarder trackOf(String peerId, MediaKind kind) {
		TrackForwarder best = null;
		for (TrackForwarder f : self.room().tracks()) {
			if (f.peerId().equals(peerId) && f.kind() == kind) {
				// Camera before screen share.
				if (best == null || (best.source() != null && best.source().startsWith("screen"))) {
					best = f;
				}
			}
		}
		return best;
	}

	/** Points the slots at the current publisher; keeps the current one unless {@code allowSwitch}. */
	public void retarget(boolean allowSwitch) {
		if (watching != null && !allowSwitch && hasTracks(watching)) {
			for (SendSlot slot : slots) {
				if (slot.source() == null) {
					attach(slot, trackOf(watching, slot.kind()));
				}
			}
			return;
		}
		String next = pickPublisher();
		if (next == null) {
			return;
		}
		boolean changed = !next.equals(watching);
		watching = next;
		for (SendSlot slot : slots) {
			TrackForwarder f = trackOf(next, slot.kind());
			if (changed || slot.source() == null || slot.source() != f) {
				attach(slot, f);
			}
		}
	}

	public void onActiveSpeaker() {
		if (target == null) {
			retarget(true);
		}
	}

	public void onTrackGone(TrackForwarder track) {
		for (SendSlot slot : slots) {
			if (slot.source() == track) {
				slot.detach();
			}
		}
		if (track.peerId().equals(watching) && !hasTracks(watching)) {
			if (target == null) {
				watching = null;
			}
			retarget(true);
		}
	}

	private void attach(SendSlot slot, TrackForwarder f) {
		if (f == null) {
			if (slot.source() != null) {
				slot.detach();
			}
			return;
		}
		if (slot.source() == f) {
			return;
		}
		if (slot.source() != null) {
			slot.detach();
		}
		slot.attach(f, QualityRequest.DEFAULT);
		slot.onNegotiated();
	}
}
