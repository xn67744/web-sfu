package com.mti.webrtc.sfu.room;

import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.forward.QualityRequest;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@Component
public class RoomManager {

	private static final Logger LOG = LoggerFactory.getLogger(RoomManager.class);

	public interface ActiveSpeakerListener {
		void onActiveSpeaker(Room room, String peerId);
	}

	private final WebRtcEngine engine;
	private final SfuProperties props;
	private final Map<String, Room> rooms = new ConcurrentHashMap<>();
	private final Map<String, Peer> peers = new ConcurrentHashMap<>();
	private final List<RoomEventListener> listeners = new CopyOnWriteArrayList<>();
	private final List<ActiveSpeakerListener> speakerListeners = new CopyOnWriteArrayList<>();
	private final List<ScheduledFuture<?>> timers = new ArrayList<>();

	public RoomManager(WebRtcEngine engine, SfuProperties props, ObjectProvider<MeterRegistry> registry) {
		this.engine = engine;
		this.props = props;

		var scheduler = engine.scheduler();
		timers.add(scheduler.scheduleAtFixedRate(this::tickSecond, 1, 1, TimeUnit.SECONDS));
		if (props.getSpeaker().isEnabled()) {
			long ms = props.getSpeaker().getInterval().toMillis();
			timers.add(scheduler.scheduleAtFixedRate(this::tickSpeaker, ms, ms, TimeUnit.MILLISECONDS));
		}
		timers.add(scheduler.scheduleAtFixedRate(this::checkIdle, 5, 5, TimeUnit.SECONDS));

		registry.ifAvailable(r -> {
			Gauge.builder("sfu.rooms", rooms, Map::size).register(r);
			Gauge.builder("sfu.peers", peers, Map::size).register(r);
			Gauge.builder("sfu.tracks", this, m -> m.rooms.values().stream().mapToInt(x -> x.tracks().size()).sum())
					.register(r);
			Gauge.builder("sfu.subscriptions", this, m -> m.rooms.values().stream()
					.flatMap(x -> x.tracks().stream()).mapToInt(f -> f.slots().size()).sum()).register(r);
		});
	}

	public WebRtcEngine engine() {
		return engine;
	}

	public SfuProperties props() {
		return props;
	}

	public void addListener(RoomEventListener listener) {
		listeners.add(listener);
	}

	public void addSpeakerListener(ActiveSpeakerListener listener) {
		speakerListeners.add(listener);
	}

	public Peer join(String roomId, String peerId, String name, PeerKind kind, PeerTransport transport,
			Map<String, Object> metadata, Boolean autoSubscribe) {
		if (roomId == null || roomId.isBlank()) {
			throw SfuException.badRequest("room is required");
		}
		String id = peerId == null || peerId.isBlank() ? newId() : peerId;
		Peer previous = peers.get(id);
		if (previous != null) {
			// Same identity joining again (reload, network switch): the newer session wins.
			LOG.info("[{}] joined again, replacing previous session", id);
			previous.send("kicked", Map.of("reason", "replaced"));
			leave(previous, "replaced");
			previous.transport().close("replaced");
		}
		boolean subscribe = autoSubscribe == null ? props.getSubscriber().isAutoSubscribe() : autoSubscribe;
		while (true) {
			Room room = rooms.computeIfAbsent(roomId, r -> {
				if (rooms.size() >= props.getSession().getMaxRooms()) {
					throw new SfuException("LIMIT", "room limit reached");
				}
				LOG.info("Room {} created", r);
				return new Room(r, this);
			});
			synchronized (room) {
				if (room.isClosed()) {
					continue;
				}
				if (room.peers().size() >= props.getSession().getMaxPeersPerRoom()) {
					throw new SfuException("LIMIT", "room is full");
				}
				Peer peer = new Peer(id, name == null ? id : name, kind, room, this, transport, metadata, subscribe);
				if (peers.putIfAbsent(id, peer) != null) {
					throw SfuException.conflict("peer id in use: " + id);
				}
				boolean firstInRoom = room.peers().isEmpty();
				room.addPeer(peer);
				LOG.info("[{}] joined room {} as {} ({} peers{})", id, roomId, kind, room.peers().size(),
						firstInRoom ? ", host" : "");
				room.broadcast("peerJoined", Map.of("peerId", id, "name", peer.name(), "kind", kind.name(),
						"joinedAt", peer.joinedAt(), "metadata", peer.metadata()), id);
				if (firstInRoom) {
					room.broadcast("hostChanged", Map.of("hostPeerId", id, "fromPeerId", id), id);
				}
				if (subscribe) {
					List<TrackForwarder> existing = new ArrayList<>(room.tracks());
					peer.executor().execute(() -> {
						for (TrackForwarder f : existing) {
							if (!peer.isClosed()) {
								peer.subscriber().subscribe(f, QualityRequest.DEFAULT);
							}
						}
					});
				}
				for (RoomEventListener l : listeners) {
					safe(() -> l.onPeerJoined(room, peer));
				}
				return peer;
			}
		}
	}

	/** Removes a peer from its room and releases its connections; idempotent. */
	public void leave(Peer peer, String reason) {
		if (!peer.markClosed()) {
			return;
		}
		Room room = peer.room();
		peers.remove(peer.id(), peer);
		LOG.info("[{}] left room {} ({})", peer.id(), room.id(), reason);
		for (TrackForwarder f : peer.publishedTracks()) {
			room.unpublishTrack(f);
		}
		boolean wasHost;
		synchronized (room) {
			wasHost = peer.id().equals(room.hostPeerId());
			room.removePeer(peer);
			if (room.isEmpty()) {
				room.markClosed();
				rooms.remove(room.id(), room);
			}
		}
		room.broadcast("peerLeft", Map.of("peerId", peer.id(), "reason", reason), peer.id());
		if (wasHost && !room.isClosed()) {
			room.broadcast("hostChanged", Map.of("hostPeerId", "", "fromPeerId", peer.id()), null);
		}
		for (RoomEventListener l : listeners) {
			safe(() -> l.onPeerLeft(room, peer));
		}
		peer.executor().execute(peer::dispose);
		if (room.isClosed()) {
			LOG.info("Room {} closed", room.id());
			for (RoomEventListener l : listeners) {
				safe(() -> l.onRoomClosed(room));
			}
		}
	}

	public void closeRoom(String roomId, String reason) {
		Room room = rooms.get(roomId);
		if (room == null) {
			throw SfuException.notFound("room not found: " + roomId);
		}
		for (Peer p : new ArrayList<>(room.peers())) {
			p.send("kicked", Map.of("reason", reason));
			leave(p, reason);
			p.transport().close(reason);
		}
	}

	void fireTrackPublished(Room room, TrackForwarder f) {
		for (RoomEventListener l : listeners) {
			safe(() -> l.onTrackPublished(room, f));
		}
	}

	void fireTrackUnpublished(Room room, TrackForwarder f) {
		for (RoomEventListener l : listeners) {
			safe(() -> l.onTrackUnpublished(room, f));
		}
	}

	void fireActiveSpeaker(Room room, String peerId) {
		for (ActiveSpeakerListener l : speakerListeners) {
			safe(() -> l.onActiveSpeaker(room, peerId));
		}
	}

	private void tickSecond() {
		for (Room room : rooms.values()) {
			for (TrackForwarder f : room.tracks()) {
				f.sampleBitrate();
			}
			for (Peer p : room.peers()) {
				p.executor().execute(() -> p.existingSubscriber().ifPresent(SubscriberSession::tick));
			}
		}
	}

	private void tickSpeaker() {
		for (Room room : rooms.values()) {
			safe(() -> room.updateActiveSpeaker(props.getSpeaker()));
		}
	}

	private void checkIdle() {
		long limit = System.currentTimeMillis() - props.getSession().getIdleTimeout().toMillis();
		for (Peer p : peers.values()) {
			long seen = p.transport().lastSeen();
			if (seen > 0 && seen < limit) {
				LOG.info("[{}] idle, closing", p.id());
				leave(p, "idle timeout");
				p.transport().close("idle timeout");
			}
		}
	}

	public Room room(String roomId) {
		return rooms.get(roomId);
	}

	public Room requireRoom(String roomId) {
		Room room = rooms.get(roomId);
		if (room == null) {
			throw SfuException.notFound("room not found: " + roomId);
		}
		return room;
	}

	public Collection<Room> rooms() {
		return rooms.values();
	}

	public Peer peer(String peerId) {
		return peers.get(peerId);
	}

	public Peer requirePeer(String peerId) {
		Peer p = peers.get(peerId);
		if (p == null) {
			throw SfuException.notFound("peer not found: " + peerId);
		}
		return p;
	}

	public TrackForwarder findTrack(String trackId) {
		for (Room room : rooms.values()) {
			TrackForwarder f = room.track(trackId);
			if (f != null) {
				return f;
			}
		}
		throw SfuException.notFound("track not found: " + trackId);
	}

	public static String newId() {
		return UUID.randomUUID().toString().replace("-", "").substring(0, 12);
	}

	private static void safe(Runnable r) {
		try {
			r.run();
		}
		catch (Throwable t) {
			LOG.error("Room listener failed", t);
		}
	}

	@PreDestroy
	public void shutdown() {
		timers.forEach(t -> t.cancel(false));
		List<Peer> all = new ArrayList<>(peers.values());
		CountDownLatch done = new CountDownLatch(all.size());
		for (Peer p : all) {
			p.send("kicked", Map.of("reason", "server shutdown"));
			leave(p, "server shutdown");
			p.executor().execute(done::countDown);
		}
		try {
			done.await(10, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
