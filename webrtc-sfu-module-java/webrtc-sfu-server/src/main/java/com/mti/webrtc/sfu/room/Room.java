package com.mti.webrtc.sfu.room;

import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.forward.QualityRequest;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.rtc.MediaKind;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Membership and published tracks of one room. Collections are concurrent; per-peer work is always dispatched to
 * the respective peer executor.
 */
public final class Room {

	private final String id;
	private final RoomManager manager;
	private final long createdAt = System.currentTimeMillis();
	private final Map<String, Peer> peers = new ConcurrentHashMap<>();
	private final Map<String, TrackForwarder> tracks = new ConcurrentHashMap<>();
	private volatile boolean closed;

	private volatile String activeSpeaker;
	private long activeSpeakerSinceNs;
	/** Cinema / room host. Set to the peer who creates the room; only the current host can transfer it. */
	private volatile String hostPeerId;

	Room(String id, RoomManager manager) {
		this.id = id;
		this.manager = manager;
	}

	void addPeer(Peer peer) {
		peers.put(peer.id(), peer);
		// The 3D sidecar joins over WHIP before any human; it must not take the host seat.
		boolean sidecar = "reconstruction".equals(peer.metadata().get("kind"));
		if (!sidecar && (hostPeerId == null || hostPeerId.isEmpty())) {
			hostPeerId = peer.id();
		}
	}

	boolean removePeer(Peer peer) {
		boolean removed = peers.remove(peer.id(), peer);
		if (removed && peer.id().equals(hostPeerId)) {
			hostPeerId = null;
		}
		return removed;
	}

	/**
	 * Transfers room host. Caller must be the current host (or reclaim when vacant). Target must be in the room.
	 * @return the new host peer id
	 */
	public String setHost(String requesterId, String nextHostId) {
		if (nextHostId == null || nextHostId.isEmpty()) {
			throw SfuException.badRequest("peerId is required");
		}
		Peer next = peers.get(nextHostId);
		if (next == null) {
			throw SfuException.notFound("peer not in room: " + nextHostId);
		}
		if (next.kind() == PeerKind.INGEST || next.kind() == PeerKind.SIP) {
			throw SfuException.badRequest("cannot assign host to " + next.kind());
		}
		String current = hostPeerId;
		boolean vacant = current == null || current.isEmpty();
		if (!vacant && !current.equals(requesterId)) {
			throw SfuException.forbidden("only the current host can transfer the host role");
		}
		if (vacant && !nextHostId.equals(requesterId)) {
			throw SfuException.forbidden("host seat is vacant; claim it for yourself first");
		}
		hostPeerId = nextHostId;
		broadcast("hostChanged", Map.of("hostPeerId", nextHostId, "fromPeerId", requesterId), null);
		return nextHostId;
	}

	public String hostPeerId() {
		return hostPeerId;
	}

	public void publishTrack(TrackForwarder f) {
		if (closed) {
			f.close();
			return;
		}
		tracks.put(f.trackId(), f);
		broadcast("trackPublished", f.describe(), f.peerId());
		for (Peer p : peers.values()) {
			if (p.autoSubscribe() && !p.id().equals(f.peerId())) {
				p.executor().execute(() -> {
					if (!p.isClosed()) {
						p.subscriber().subscribe(f, QualityRequest.DEFAULT);
					}
				});
			}
		}
		manager.fireTrackPublished(this, f);
	}

	public void unpublishTrack(TrackForwarder f) {
		if (!tracks.remove(f.trackId(), f)) {
			return;
		}
		f.close();
		broadcast("trackUnpublished", Map.of("trackId", f.trackId(), "peerId", f.peerId()), f.peerId());
		for (Peer p : peers.values()) {
			p.executor().execute(() -> p.existingSubscriber().ifPresent(s -> s.unsubscribe(f.trackId())));
		}
		manager.fireTrackUnpublished(this, f);
	}

	public void setTrackMuted(TrackForwarder f, boolean muted) {
		f.setMuted(muted);
		broadcast("trackMuted", Map.of("trackId", f.trackId(), "peerId", f.peerId(), "muted", muted), null);
	}

	public void broadcast(String method, Object data, String exceptPeerId) {
		for (Peer p : peers.values()) {
			if (exceptPeerId == null || !exceptPeerId.equals(p.id())) {
				p.send(method, data);
			}
		}
	}

	/** Picks the loudest recent audio track, with hold time against flapping between speakers. */
	void updateActiveSpeaker(SfuProperties.Speaker cfg) {
		long now = System.nanoTime();
		long maxAge = cfg.getInterval().toNanos() * 3;
		String loudest = null;
		int best = cfg.getThreshold();
		for (TrackForwarder f : tracks.values()) {
			if (f.kind() != MediaKind.AUDIO || f.isMuted()) {
				continue;
			}
			int level = f.recentAudioLevel(maxAge);
			if (level < best) {
				best = level;
				loudest = f.peerId();
			}
		}
		String current = activeSpeaker;
		if (loudest == null || loudest.equals(current)) {
			if (loudest != null) {
				activeSpeakerSinceNs = now;
			}
			return;
		}
		if (current != null && now - activeSpeakerSinceNs < cfg.getHold().toNanos()) {
			return;
		}
		activeSpeaker = loudest;
		activeSpeakerSinceNs = now;
		broadcast("activeSpeaker", Map.of("peerId", loudest, "level", best), null);
		manager.fireActiveSpeaker(this, loudest);
	}

	public String id() {
		return id;
	}

	public long createdAt() {
		return createdAt;
	}

	public Collection<Peer> peers() {
		return peers.values();
	}

	public Peer peer(String peerId) {
		return peers.get(peerId);
	}

	public Collection<TrackForwarder> tracks() {
		return tracks.values();
	}

	public TrackForwarder track(String trackId) {
		return tracks.get(trackId);
	}

	public String activeSpeaker() {
		return activeSpeaker;
	}

	public boolean isEmpty() {
		return peers.isEmpty();
	}

	public boolean isClosed() {
		return closed;
	}

	void markClosed() {
		closed = true;
	}

	public Map<String, Object> describe() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("roomId", id);
		m.put("createdAt", createdAt);
		m.put("hostPeerId", hostPeerId);
		m.put("activeSpeaker", activeSpeaker);
		m.put("peers", peers.values().stream().map(Peer::describe).toList());
		return m;
	}
}
