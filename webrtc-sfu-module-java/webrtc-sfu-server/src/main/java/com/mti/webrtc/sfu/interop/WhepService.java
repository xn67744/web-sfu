package com.mti.webrtc.sfu.interop;

import com.mti.webrtc.sfu.forward.SendSlot;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.room.*;
import com.mti.webrtc.sfu.rtc.MediaKind;
import com.mti.webrtc.sfu.rtc.Rtc;
import com.mti.webrtc.sfu.rtc.SdpUtils;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * WHEP viewers. The viewer offers a fixed set of receive-only m-lines and never renegotiates, so each session
 * keeps one video and one audio slot and re-points them: at a fixed publisher, or at whoever is the active speaker
 * ("follow=speaker"), which makes a single WHEP URL a ready-made program feed.
 */
@Service
public class WhepService implements RoomEventListener, RoomManager.ActiveSpeakerListener {

	private static final Logger LOG = LoggerFactory.getLogger(WhepService.class);

	private final RoomManager manager;
	private final WebRtcEngine engine;
	private final Map<String, Session> sessions = new ConcurrentHashMap<>();

	public WhepService(RoomManager manager) {
		this.manager = manager;
		this.engine = manager.engine();
		manager.addListener(this);
		manager.addSpeakerListener(this);
	}

	/** @param target publisher peer id to watch, or null to follow the active speaker. */
	public CompletableFuture<Map<String, String>> start(String roomId, String target, String offerSdp) {
		Room room = manager.requireRoom(roomId);
		if (target != null && room.peer(target) == null) {
			throw SfuException.notFound("peer not in room: " + target);
		}
		String peerId = "whep-" + RoomManager.newId();
		Session s = new Session(target);
		Peer peer = manager.join(roomId, peerId, peerId, PeerKind.WHEP, PeerTransport.NONE, Map.of(), false);
		s.peer = peer;
		peer.addResource(s);
		sessions.put(peerId, s);
		CompletableFuture<Map<String, String>> result = CompletableFuture
				.supplyAsync(() -> s.negotiate(offerSdp), peer.executor())
				.thenCompose(f -> f)
				.thenApply(sdp -> Map.of("peerId", peerId, "sdp", sdp));
		result.whenComplete((v, e) -> {
			if (e != null) {
				manager.leave(peer, "whep negotiation failed");
			}
		});
		return result;
	}

	public void stop(String peerId) {
		Session s = sessions.get(peerId);
		if (s == null) {
			throw SfuException.notFound("session not found");
		}
		manager.leave(s.peer, "whep closed");
	}

	@Override
	public void onTrackPublished(Room room, TrackForwarder track) {
		forRoom(room, s -> s.retarget(false));
	}

	@Override
	public void onTrackUnpublished(Room room, TrackForwarder track) {
		forRoom(room, s -> s.onTrackGone(track));
	}

	@Override
	public void onActiveSpeaker(Room room, String peerId) {
		forRoom(room, s -> {
			if (s.negotiated) {
				s.follower.onActiveSpeaker();
			}
		});
	}

	private void forRoom(Room room, java.util.function.Consumer<Session> action) {
		for (Session s : sessions.values()) {
			Peer p = s.peer;
			if (p != null && p.room() == room) {
				p.executor().execute(() -> {
					if (!s.closed) {
						action.accept(s);
					}
				});
			}
		}
	}

	private final class Session implements PeerConnectionObserver, SendSlot.Owner, AutoCloseable {
		final String target;
		volatile Peer peer;
		RTCPeerConnection pc;
		final List<SendSlot> slots = new ArrayList<>();
		final CompletableFuture<Void> gathered = new CompletableFuture<>();
		PublisherFollower follower;
		boolean negotiated;
		volatile boolean closed;

		Session(String target) {
			this.target = target;
		}

		CompletableFuture<String> negotiate(String offer) {
			follower = new PublisherFollower(peer, target, slots);
			pc = engine.createPeerConnection(this);
			return Rtc.setRemote(pc, new RTCSessionDescription(RTCSdpType.OFFER, offer))
					.thenApplyAsync(v -> {
						String initial = follower.pickPublisher();
						TrackForwarder video = initial == null ? null : follower.trackOf(initial, MediaKind.VIDEO);
						TrackForwarder audio = initial == null ? null : follower.trackOf(initial, MediaKind.AUDIO);
						for (RTCRtpTransceiver t : pc.getTransceivers()) {
							MediaStreamTrack track = t.getReceiver().getTrack();
							if (track == null) {
								continue;
							}
							MediaKind kind = MediaKind.of(track.getKind());
							t.setDirection(RTCRtpTransceiverDirection.SEND_ONLY);
							try {
								if (kind == MediaKind.VIDEO) {
									t.setCodecPreferences(engine.subscriberVideoPreferences(
											video == null ? null : video.codec(), video == null ? null : video.fmtp()));
								}
								else if (kind == MediaKind.AUDIO) {
									t.setCodecPreferences(engine.subscriberAudioPreferences(
											audio == null ? null : audio.codec()));
								}
							}
							catch (Throwable e) {
								LOG.debug("WHEP codec preferences rejected: {}", e.toString());
							}
							slots.add(new SendSlot(t, kind, this));
						}
						return null;
					}, peer.executor())
					.thenCompose(v -> Rtc.createAnswer(pc))
					.thenCompose(answer -> Rtc.setLocal(pc, answer))
					.thenCompose(v -> gathered.completeOnTimeout(null, 3, TimeUnit.SECONDS))
					.thenApplyAsync(v -> {
						negotiated = true;
						retarget(true);
						return SdpUtils.announceSdp(pc.getLocalDescription().sdp,
								manager.props().getIce().getAnnouncedIp());
					}, peer.executor());
		}

		void retarget(boolean allowSwitch) {
			if (negotiated && !closed) {
				follower.retarget(allowSwitch);
			}
		}

		void onTrackGone(TrackForwarder track) {
			if (negotiated && !closed) {
				follower.onTrackGone(track);
			}
		}

		@Override
		public void onSlotCodecMismatch(SendSlot slot) {
			peer.executor().execute(() -> {
				if (!closed) {
					slot.reevaluate();
				}
			});
		}

		@Override
		public void onIceCandidate(RTCIceCandidate candidate) {
		}

		@Override
		public void onIceGatheringChange(RTCIceGatheringState state) {
			if (state == RTCIceGatheringState.COMPLETE) {
				gathered.complete(null);
			}
		}

		@Override
		public void onConnectionChange(RTCPeerConnectionState state) {
			if (state == RTCPeerConnectionState.FAILED || state == RTCPeerConnectionState.CLOSED) {
				Peer p = peer;
				if (p != null && !closed) {
					engine.scheduler().execute(() -> manager.leave(p, "whep connection " + state));
				}
			}
		}

		@Override
		public void onAddStream(MediaStream stream) {
		}

		@Override
		public void close() {
			closed = true;
			sessions.values().remove(this);
			for (SendSlot s : slots) {
				s.close();
			}
			slots.clear();
			if (pc != null) {
				pc.close();
			}
		}
	}
}
