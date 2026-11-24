package com.mti.webrtc.sfu.recon;

import com.mti.webrtc.sfu.auth.TokenService;
import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.room.Peer;
import com.mti.webrtc.sfu.room.Room;
import com.mti.webrtc.sfu.room.RoomEventListener;
import com.mti.webrtc.sfu.room.RoomManager;
import com.mti.webrtc.sfu.room.SfuException;
import com.mti.webrtc.sfu.rtc.MediaKind;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Orchestrates 3D reconstruction sessions against recon-sidecar.
 *
 * <p>The sidecar pulls the target publisher over WHEP and pushes the rendered 3D scene back over WHIP as a
 * normal peer named {@code recon-<sessionId>}. This service only tracks lifecycle, mints the sidecar token,
 * broadcasts state to the room and tears sessions down when the source peer leaves.</p>
 */
@Service
public class ReconstructionService implements RoomEventListener {

	private static final Logger LOG = LoggerFactory.getLogger(ReconstructionService.class);

	private record Session(String id, String roomId, List<String> targets, String requesterPeerId, boolean autoPin,
			long startedAt) {
		String key() {
			return roomId + "/" + (targets.isEmpty() ? id : targets.get(0));
		}

		String primaryTarget() {
			return targets.isEmpty() ? "" : targets.get(0);
		}
	}

	/** Upper bound per session; the sidecar's max_sources is the real capacity limit. */
	private static final int MAX_TARGETS = 4;

	private final RoomManager rooms;
	private final SidecarClient client;
	private final TokenService tokens;
	private final SfuProperties.Reconstruction cfg;
	private final Map<String, Session> sessions = new ConcurrentHashMap<>();
	private final Map<String, Session> byTarget = new ConcurrentHashMap<>();
	private final ExecutorService executor;
	private final AtomicInteger threadSeq = new AtomicInteger();

	public ReconstructionService(RoomManager rooms, SidecarClient client, TokenService tokens, SfuProperties props) {
		this.rooms = rooms;
		this.client = client;
		this.tokens = tokens;
		this.cfg = props.getReconstruction();
		// Sidecar calls block on HTTP, so keep the pool unbounded but daemon: maxSessions bounds real usage.
		this.executor = Executors.newCachedThreadPool(r -> {
			Thread t = new Thread(r, "recon-" + threadSeq.incrementAndGet());
			t.setDaemon(true);
			return t;
		});
		rooms.addListener(this);
	}

	public boolean enabled() {
		return cfg.isEnabled();
	}

	public boolean autoPin() {
		return cfg.isAutoPin();
	}

	/** Starts one session; several targets share one map (multi-camera fusion in the sidecar). */
	public CompletableFuture<Map<String, Object>> start(Peer requester, List<String> peerIds, String mode,
			boolean autoPin) {
		requireEnabled();
		Room room = requester.room();
		List<String> targets = peerIds == null ? List.of() : peerIds.stream()
				.filter(id -> id != null && !id.isBlank())
				.distinct()
				.toList();
		if (targets.isEmpty()) {
			throw SfuException.badRequest("peerId or peerIds is required");
		}
		if (targets.size() > MAX_TARGETS) {
			throw SfuException.badRequest("at most " + MAX_TARGETS + " targets per session");
		}
		List<Peer> peers = new ArrayList<>();
		for (String targetId : targets) {
			Peer target = room.peer(targetId);
			if (target == null) {
				throw SfuException.notFound("peer not in room: " + targetId);
			}
			peers.add(target);
		}
		Session existing = byTarget.get(room.id() + "/" + targets.get(0));
		if (existing != null) {
			return CompletableFuture.completedFuture(statusMap(existing));
		}
		if (sessions.size() >= cfg.getMaxSessions()) {
			throw new SfuException("RECONSTRUCTION", "session limit reached (" + cfg.getMaxSessions() + ")");
		}
		String token = sidecarToken(room.id());
		String requestedMode = mode == null || mode.isBlank() ? "phone" : mode;
		return CompletableFuture.supplyAsync(() -> {
			try {
				// Intrinsics are per device; version 1 forwards the first target's values to the sidecar.
				Map<String, Object> started = client.start(room.id(), targets, requestedMode, autoPin, token,
						targetIntrinsics(peers.get(0)), targetPoses(peers));
				Object raw = started.get("sessionId");
				String id = raw == null ? "" : String.valueOf(raw);
				if (id.isBlank() || "null".equals(id)) {
					throw new SfuException("RECONSTRUCTION", "sidecar did not return a sessionId");
				}
				Session session = new Session(id, room.id(), List.copyOf(targets), requester.id(), autoPin,
						System.currentTimeMillis());
				sessions.put(id, session);
				byTarget.put(session.key(), session);
				LOG.info("[{}] reconstruction {} started for {} in room {}", requester.id(), id, targets, room.id());
				broadcast(room, session, "starting", null, started.get("publisher"));
				return statusMap(session);
			}
			catch (RuntimeException e) {
				LOG.warn("[{}] reconstruction start failed in room {}: {}", requester.id(), room.id(), e.getMessage());
				Map<String, Object> event = new LinkedHashMap<>();
				event.put("roomId", room.id());
				event.put("state", "error");
				event.put("targetPeerIds", targets);
				event.put("error", e.getMessage());
				room.broadcast("reconstruction", event, null);
				throw e;
			}
		}, executor);
	}

	public CompletableFuture<Map<String, Object>> status(String sessionId) {
		requireEnabled();
		Session session = requireSession(sessionId);
		return CompletableFuture.supplyAsync(() -> {
			Map<String, Object> status = client.status(sessionId, sidecarToken(session.roomId()));
			Room room = rooms.room(session.roomId());
			if (room != null) {
				Map<String, Object> event = new LinkedHashMap<>(status);
				event.put("roomId", session.roomId());
				event.put("targetPeerId", session.primaryTarget());
				event.put("targetPeerIds", session.targets());
				room.broadcast("reconstruction", event, null);
			}
			return status;
		}, executor);
	}

	public CompletableFuture<Map<String, Object>> stop(Peer requester, String sessionId) {
		requireEnabled();
		Session session = requireSession(sessionId);
		Room room = rooms.room(session.roomId());
		if (room == null) {
			throw SfuException.notFound("room not found: " + session.roomId());
		}
		return CompletableFuture.supplyAsync(() -> {
			stopInternal(session, "stopped by " + requester.id());
			broadcast(room, session, "stopped", null, null);
			return Map.<String, Object>of("sessionId", session.id(), "state", "stopped");
		}, executor);
	}

	@Override
	public void onPeerLeft(Room room, Peer peer) {
		for (Session session : sessions.values()) {
			if (session.roomId().equals(room.id()) && session.targets().contains(peer.id())) {
				executor.execute(() -> {
					stopInternal(session, "source peer left");
					broadcast(room, session, "stopped", "source peer left", null);
				});
			}
		}
	}

	@Override
	public void onTrackUnpublished(Room room, TrackForwarder track) {
		if (track.kind() != MediaKind.VIDEO) {
			return;
		}
		for (Session session : sessions.values()) {
			if (!session.roomId().equals(room.id()) || !session.targets().contains(track.peerId())) {
				continue;
			}
			boolean stillPublishing = room.tracks().stream()
					.anyMatch(t -> t.kind() == MediaKind.VIDEO && session.targets().contains(t.peerId()));
			if (stillPublishing) {
				continue;
			}
			executor.execute(() -> {
				stopInternal(session, "source video unpublished");
				broadcast(room, session, "stopped", "source video unpublished", null);
			});
		}
	}

	@Override
	public void onRoomClosed(Room room) {
		for (Session session : sessions.values()) {
			if (session.roomId().equals(room.id())) {
				executor.execute(() -> stopInternal(session, "room closed"));
			}
		}
	}

	@PreDestroy
	void shutdown() {
		for (Session session : List.copyOf(sessions.values())) {
			stopInternal(session, "server shutting down");
		}
		executor.shutdownNow();
	}

	private void stopInternal(Session session, String reason) {
		if (!sessions.remove(session.id(), session)) {
			return; // already stopped by another callback (peer left / track unpublished)
		}
		byTarget.remove(session.key(), session);
		try {
			client.stop(session.id(), sidecarToken(session.roomId()));
			LOG.info("reconstruction {} stopped ({})", session.id(), reason);
		}
		catch (RuntimeException e) {
			LOG.warn("reconstruction {} stop failed ({}): {}", session.id(), reason, e.getMessage());
		}
	}

	private Session requireSession(String sessionId) {
		Session session = sessions.get(sessionId);
		if (session == null) {
			throw SfuException.notFound("reconstruction session not found: " + sessionId);
		}
		return session;
	}

	private void requireEnabled() {
		if (!cfg.isEnabled()) {
			throw new SfuException("RECONSTRUCTION", "3D reconstruction is disabled");
		}
	}

	private void broadcast(Room room, Session session, String state, String error, Object publisher) {
		Map<String, Object> event = new LinkedHashMap<>();
		event.put("roomId", session.roomId());
		event.put("sessionId", session.id());
		event.put("targetPeerId", session.primaryTarget());
		event.put("targetPeerIds", session.targets());
		event.put("state", state);
		event.put("autoPin", session.autoPin());
		if (publisher != null) {
			event.put("publisher", publisher);
		}
		if (error != null) {
			event.put("error", error);
		}
		room.broadcast("reconstruction", event, null);
	}

	private Map<String, Object> statusMap(Session session) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("sessionId", session.id());
		map.put("roomId", session.roomId());
		map.put("targetPeerId", session.primaryTarget());
		map.put("targetPeerIds", session.targets());
		map.put("requesterPeerId", session.requesterPeerId());
		map.put("autoPin", session.autoPin());
		map.put("startedAt", session.startedAt());
		map.put("state", "starting");
		return map;
	}

	/** ARCore poses reported by the publishers, keyed by the sidecar's source id (whep:&lt;peerId&gt;). */
	private static Map<String, Object> targetPoses(List<Peer> targets) {
		Map<String, Object> poses = new LinkedHashMap<>();
		for (Peer target : targets) {
			Object pose = target.metadata().get("pose");
			if (pose instanceof Map<?, ?> map && !map.isEmpty()) {
				poses.put("whep:" + target.id(), map);
			}
		}
		return poses;
	}

	/** Camera intrinsics reported by the Android publisher (setCameraIntrinsics), if any. */
	private static Map<String, Object> targetIntrinsics(Peer target) {
		Object value = target.metadata().get("intrinsics");
		if (value instanceof Map<?, ?> map && !map.isEmpty()) {
			Map<String, Object> intrinsics = new LinkedHashMap<>();
			map.forEach((key, item) -> intrinsics.put(String.valueOf(key), item));
			return intrinsics;
		}
		return null;
	}

	/** A static token from config wins; otherwise mint a room-scoped RECONSTRUCT token. */
	private String sidecarToken(String roomId) {
		if (cfg.getToken() != null && !cfg.getToken().isBlank()) {
			return cfg.getToken();
		}
		if (!tokens.isEnabled()) {
			return null;
		}
		return tokens.create(roomId, null, List.of(TokenService.Permission.RECONSTRUCT), Duration.ofMinutes(10));
	}
}
