package com.mti.webrtc.sfu.room;

import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.rtc.SdpUtils;
import com.mti.webrtc.sfu.rtc.SerialExecutor;
import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.RTCPeerConnectionState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A participant of a room. All state below is confined to {@link #executor()}: signaling requests, native
 * callbacks and room events are all funnelled through it, so a peer never needs locks and never blocks WebRTC
 * threads.
 */
public final class Peer {

	private static final Logger LOG = LoggerFactory.getLogger(Peer.class);

	public enum Role {
		PUBLISHER,
		SUBSCRIBER
	}

	private final String id;
	private final String name;
	private final PeerKind kind;
	private final Room room;
	private final RoomManager manager;
	private final PeerTransport transport;
	private final SerialExecutor executor;
	private volatile Map<String, Object> metadata;
	private final boolean autoSubscribe;
	private final long joinedAt = System.currentTimeMillis();
	private final AtomicBoolean closed = new AtomicBoolean();
	private final List<AutoCloseable> resources = new CopyOnWriteArrayList<>();
	private final Map<Role, RTCPeerConnectionState> states = new EnumMap<>(Role.class);
	private final Map<Role, ScheduledFuture<?>> disconnectTimers = new EnumMap<>(Role.class);
	private final Map<Role, Integer> iceRestarts = new EnumMap<>(Role.class);

	private PublisherSession publisher;
	private SubscriberSession subscriber;

	Peer(String id, String name, PeerKind kind, Room room, RoomManager manager, PeerTransport transport,
			Map<String, Object> metadata, boolean autoSubscribe) {
		this.id = id;
		this.name = name;
		this.kind = kind;
		this.room = room;
		this.manager = manager;
		this.transport = transport;
		this.metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
		this.autoSubscribe = autoSubscribe;
		this.executor = manager.engine().newSerialExecutor("peer-" + id);
	}

	public PublisherSession publisher() {
		if (publisher == null) {
			publisher = new PublisherSession(this, manager);
		}
		return publisher;
	}

	public SubscriberSession subscriber() {
		if (subscriber == null) {
			subscriber = new SubscriberSession(this, manager);
		}
		return subscriber;
	}

	public Optional<SubscriberSession> existingSubscriber() {
		return Optional.ofNullable(subscriber);
	}

	public Optional<PublisherSession> existingPublisher() {
		return Optional.ofNullable(publisher);
	}

	/** Resources closed when the peer leaves (bridges, ingest sources ...). */
	public void addResource(AutoCloseable resource) {
		resources.add(resource);
	}

	public void send(String method, Object data) {
		if (!closed.get()) {
			transport.send(method, data);
		}
	}

	void sendCandidate(String target, RTCIceCandidate c) {
		Map<String, Object> candidate = new LinkedHashMap<>();
		candidate.put("candidate", SdpUtils.announceCandidate(c.sdp, announcedIp()));
		candidate.put("sdpMid", c.sdpMid);
		candidate.put("sdpMLineIndex", c.sdpMLineIndex);
		send("trickle", Map.of("target", target, "candidate", candidate));
	}

	/** Public address for candidates; in-process peers connect locally and keep their real addresses. */
	String announcedIp() {
		return kind == PeerKind.INGEST ? null : manager.props().getIce().getAnnouncedIp();
	}

	void onConnectionState(Role role, RTCPeerConnectionState state) {
		if (closed.get()) {
			return;
		}
		RTCPeerConnectionState previous = states.put(role, state);
		if (state != previous) {
			LOG.info("[{}] {} connection {}", id, role.name().toLowerCase(), state);
		}
		ScheduledFuture<?> timer = disconnectTimers.remove(role);
		if (timer != null) {
			timer.cancel(false);
		}
		switch (state) {
			case CONNECTED -> iceRestarts.remove(role);
			case DISCONNECTED -> {
				long ms = manager.props().getSession().getDisconnectTimeout().toMillis();
				disconnectTimers.put(role, manager.engine().scheduler().schedule(() -> executor.execute(() -> {
					if (states.get(role) == RTCPeerConnectionState.DISCONNECTED) {
						onConnectionFailed(role);
					}
				}), ms, TimeUnit.MILLISECONDS));
			}
			case FAILED -> onConnectionFailed(role);
			default -> {
			}
		}
	}

	private void onConnectionFailed(Role role) {
		int attempts = iceRestarts.merge(role, 1, Integer::sum);
		if (kind != PeerKind.WEBRTC || attempts > 3) {
			// Server-side peers and clients that keep failing cannot be recovered by an ICE restart.
			LOG.warn("[{}] {} connection lost, removing peer", id, role.name().toLowerCase());
			manager.leave(this, "connection failed");
			// Close the signaling transport too: without it the client never learns it was removed
			// (its ping keeps succeeding) and stays in a silent zombie state. It reconnects and rejoins.
			transport().close("connection failed");
			return;
		}
		LOG.info("[{}] {} connection failed, ICE restart #{}", id, role.name().toLowerCase(), attempts);
		if (role == Role.SUBSCRIBER && subscriber != null) {
			subscriber.restartIce();
		}
		else {
			// The client is the offerer of the publisher connection; it has to restart.
			send("iceRestart", Map.of("target", "publisher"));
		}
	}

	/** Runs on the executor once the peer has left the room. */
	void dispose() {
		disconnectTimers.values().forEach(t -> t.cancel(false));
		disconnectTimers.clear();
		for (AutoCloseable r : resources) {
			try {
				r.close();
			}
			catch (Exception e) {
				LOG.warn("[{}] resource close failed: {}", id, e.toString());
			}
		}
		resources.clear();
		if (subscriber != null) {
			subscriber.close();
		}
		if (publisher != null) {
			publisher.close();
		}
	}

	boolean markClosed() {
		return closed.compareAndSet(false, true);
	}

	public boolean isClosed() {
		return closed.get();
	}

	public List<TrackForwarder> publishedTracks() {
		List<TrackForwarder> list = new ArrayList<>();
		for (TrackForwarder f : room.tracks()) {
			if (f.peerId().equals(id)) {
				list.add(f);
			}
		}
		return list;
	}

	public String id() {
		return id;
	}

	public String name() {
		return name;
	}

	public PeerKind kind() {
		return kind;
	}

	public Room room() {
		return room;
	}

	public PeerTransport transport() {
		return transport;
	}

	public SerialExecutor executor() {
		return executor;
	}

	public Map<String, Object> metadata() {
		return metadata;
	}

	/**
	 * Merges device-reported information (camera intrinsics, ARCore pose) into the peer record.
	 * Returns the merged map so callers can echo it back to the client.
	 */
	public Map<String, Object> updateMetadata(Map<String, Object> extra) {
		if (extra == null || extra.isEmpty()) {
			return metadata;
		}
		Map<String, Object> merged = new LinkedHashMap<>(metadata);
		merged.putAll(extra);
		metadata = Map.copyOf(merged);
		return metadata;
	}

	public boolean autoSubscribe() {
		return autoSubscribe;
	}

	public long joinedAt() {
		return joinedAt;
	}

	public Map<String, Object> describe() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("peerId", id);
		m.put("name", name);
		m.put("kind", kind.name());
		m.put("joinedAt", joinedAt);
		m.put("metadata", metadata);
		m.put("tracks", publishedTracks().stream().map(TrackForwarder::describe).toList());
		return m;
	}

	public Map<String, Object> connectionStates() {
		Map<String, Object> m = new LinkedHashMap<>();
		states.forEach((role, state) -> m.put(role.name().toLowerCase(), state.name()));
		return m;
	}
}
