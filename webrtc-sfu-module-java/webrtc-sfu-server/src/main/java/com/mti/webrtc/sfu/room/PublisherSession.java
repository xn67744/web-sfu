package com.mti.webrtc.sfu.room;

import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.rtc.MediaKind;
import com.mti.webrtc.sfu.rtc.Rtc;
import com.mti.webrtc.sfu.rtc.SdpUtils;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Receiving peer connection of a peer: the client offers its outgoing tracks, the server answers. Every received
 * track becomes a {@link TrackForwarder} published into the room. Runs on the peer's executor.
 */
public final class PublisherSession implements PeerConnectionObserver {

	private static final Logger LOG = LoggerFactory.getLogger(PublisherSession.class);

	private final Peer peer;
	private final RoomManager manager;
	private final SfuProperties props;
	private final Map<String, TrackForwarder> forwarders = new LinkedHashMap<>();
	private final Map<String, String> sources = new HashMap<>();
	private final List<RTCIceCandidate> pendingCandidates = new ArrayList<>();
	private RTCPeerConnection pc;
	private CompletableFuture<?> chain = CompletableFuture.completedFuture(null);
	private final CompletableFuture<Void> gathered = new CompletableFuture<>();
	private boolean closed;

	PublisherSession(Peer peer, RoomManager manager) {
		this.peer = peer;
		this.manager = manager;
		this.props = manager.props();
	}

	/**
	 * Applies a publisher offer and returns the answer SDP. Renegotiations (new tracks, removed tracks, ICE
	 * restart) arrive the same way and are chained so they never overlap.
	 */
	public CompletableFuture<String> handleOffer(String sdp, Map<String, String> midSources) {
		if (closed) {
			return CompletableFuture.failedFuture(new SfuException("CLOSED", "peer closed"));
		}
		if (pc == null) {
			pc = manager.engine().createPeerConnection(this);
			for (RTCIceCandidate c : pendingCandidates) {
				addCandidate(c);
			}
			pendingCandidates.clear();
		}
		if (midSources != null) {
			sources.putAll(midSources);
		}
		CompletableFuture<String> result = new CompletableFuture<>();
		chain = chain.handle((v, e) -> null)
				.thenCompose(v -> negotiate(sdp))
				.whenComplete((answer, e) -> {
					if (e != null) {
						result.completeExceptionally(e);
					}
					else {
						result.complete(answer);
					}
				});
		return result;
	}

	private CompletableFuture<String> negotiate(String sdp) {
		RTCPeerConnection connection = pc;
		return Rtc.setRemote(connection, new RTCSessionDescription(RTCSdpType.OFFER, sdp))
				.thenApplyAsync(v -> {
					applyCodecPreferences(connection);
					return null;
				}, peer.executor())
				.thenCompose(v -> Rtc.createAnswer(connection))
				.thenCompose(answer -> Rtc.setLocal(connection, answer).thenApply(v -> answer))
				.thenApplyAsync(answer -> {
					syncTracks();
					return munge(answer.sdp);
				}, peer.executor());
	}

	private void applyCodecPreferences(RTCPeerConnection connection) {
		List<RTCRtpCodecCapability> video = null;
		for (RTCRtpTransceiver t : connection.getTransceivers()) {
			if (t.getMid() == null || forwarders.containsKey(t.getMid())) {
				continue;
			}
			MediaStreamTrack track = t.getReceiver().getTrack();
			if (track == null || !MediaStreamTrack.VIDEO_TRACK_KIND.equals(track.getKind())) {
				continue;
			}
			if (video == null) {
				video = manager.engine().publisherVideoPreferences();
			}
			try {
				t.setCodecPreferences(video);
			}
			catch (Throwable e) {
				LOG.warn("[{}] codec preferences rejected for mid {}: {}", peer.id(), t.getMid(), e.toString());
			}
		}
	}

	/** Diffs the negotiated transceivers against published tracks. */
	private void syncTracks() {
		if (closed) {
			return;
		}
		int maxTracks = props.getPublisher().getMaxTracksPerPeer();
		for (RTCRtpTransceiver t : pc.getTransceivers()) {
			String mid = t.getMid();
			if (mid == null) {
				continue;
			}
			RTCRtpTransceiverDirection dir = t.getCurrentDirection();
			boolean receiving = dir == RTCRtpTransceiverDirection.RECV_ONLY || dir == RTCRtpTransceiverDirection.SEND_RECV;
			TrackForwarder existing = forwarders.get(mid);
			if (receiving && existing == null) {
				if (forwarders.size() >= maxTracks) {
					LOG.warn("[{}] track limit {} reached, mid {} not published", peer.id(), maxTracks, mid);
					continue;
				}
				MediaKind kind = MediaKind.of(t.getReceiver().getTrack().getKind());
				String source = sources.getOrDefault(mid, kind == MediaKind.AUDIO ? "mic" : "camera");
				TrackForwarder f = new TrackForwarder(peer.id() + "_" + mid, peer.id(), kind, source, t,
						props.getForwarding().getKeyFrameMinInterval().toMillis(), manager.engine().factory());
				f.start();
				forwarders.put(mid, f);
				LOG.info("[{}] publishes {} {} ({}, {})", peer.id(), kind.id(), f.trackId(), source, f.codec());
				peer.room().publishTrack(f);
			}
			else if (receiving) {
				existing.setSource(sources.get(mid));
			}
			else if (existing != null) {
				forwarders.remove(mid);
				peer.room().unpublishTrack(existing);
			}
		}
	}

	private String munge(String sdp) {
		String out = SdpUtils.limitBandwidth(sdp, "video", props.getPublisher().getMaxVideoBitrateKbps());
		out = SdpUtils.limitBandwidth(out, "audio", props.getPublisher().getMaxAudioBitrateKbps());
		return SdpUtils.announceSdp(out, peer.announcedIp());
	}

	public void addCandidate(RTCIceCandidate candidate) {
		if (closed) {
			return;
		}
		if (pc == null) {
			pendingCandidates.add(candidate);
			return;
		}
		Rtc.addIceCandidate(pc, candidate).exceptionally(e -> {
			LOG.debug("[{}] publisher candidate rejected: {}", peer.id(), e.getMessage());
			return null;
		});
	}

	public Collection<TrackForwarder> forwarders() {
		return forwarders.values();
	}

	public TrackForwarder forwarder(String trackId) {
		for (TrackForwarder f : forwarders.values()) {
			if (f.trackId().equals(trackId)) {
				return f;
			}
		}
		return null;
	}

	public RTCPeerConnection pc() {
		return pc;
	}

	void close() {
		if (closed) {
			return;
		}
		closed = true;
		for (TrackForwarder f : forwarders.values()) {
			peer.room().unpublishTrack(f);
		}
		forwarders.clear();
		if (pc != null) {
			pc.close();
			pc = null;
		}
	}

	// ---- PeerConnectionObserver (WebRTC signaling thread: hand off, never block) ----

	@Override
	public void onIceCandidate(RTCIceCandidate candidate) {
		peer.sendCandidate("publisher", candidate);
	}

	@Override
	public void onConnectionChange(RTCPeerConnectionState state) {
		peer.executor().execute(() -> peer.onConnectionState(Peer.Role.PUBLISHER, state));
	}

	@Override
	public void onIceGatheringChange(RTCIceGatheringState state) {
		if (state == RTCIceGatheringState.COMPLETE) {
			gathered.complete(null);
		}
	}

	/**
	 * Answer including all gathered candidates, for clients without trickle ICE (WHIP). Waits up to the given
	 * time for gathering to finish and otherwise returns what has been gathered so far.
	 */
	public CompletableFuture<String> completeAnswer(long timeoutMs) {
		return gathered.completeOnTimeout(null, timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
				.thenApply(v -> {
					RTCPeerConnection connection = pc;
					RTCSessionDescription local = connection == null ? null : connection.getLocalDescription();
					if (local == null) {
						throw new SfuException("CLOSED", "publisher connection closed");
					}
					return munge(local.sdp);
				});
	}

	@Override
	public void onAddStream(MediaStream stream) {
	}
}
