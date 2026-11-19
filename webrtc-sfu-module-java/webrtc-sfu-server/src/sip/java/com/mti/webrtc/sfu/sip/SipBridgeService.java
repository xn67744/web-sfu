package com.mti.webrtc.sfu.sip;

import com.mti.webrtc.sfu.forward.SendSlot;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.interop.PublisherFollower;
import com.mti.webrtc.sfu.room.*;
import com.mti.webrtc.sfu.rtc.MediaKind;
import com.mti.webrtc.sfu.rtc.Rtc;
import com.mti.webrtc.sfu.rtc.SdpUtils;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.MediaType;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.AudioTrackSink;
import dev.onvoid.webrtc.media.audio.CustomAudioSource;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;
import sipserver.com.core.sip.parameter.param.RCClient;
import sipserver.com.core.sip.parameter.param.RCConnection;
import sipserver.com.core.sip.parameter.param.RCDevice;
import sipserver.com.core.sip.server.JainSipClient;
import sipserver.com.core.sip.server.listener.JainSipCallListener;
import sipserver.com.core.sip.server.listener.JainSipClientListener;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Bridges SIP endpoints (FreeSWITCH, IP phones, SIP trunks with WebRTC media) into rooms. A call is a server-side
 * participant of kind SIP with one send-receive connection: what the SIP side sends is published into the room like
 * any other track (everyone hears it, it can be recorded), and the room is sent back to the SIP side by following
 * one publisher, the caller by default or the active speaker. Outbound audio is a local track attached before the
 * offer and fed with that publisher's decoded PCM, so the encoder uses whichever codec the answer selected.
 * <p>
 * The gateway reports every call event to one listener with the job id, so this service routes by job id; all
 * call state is confined to the call's peer executor.
 */
@Service
@ConditionalOnProperty(prefix = "sfu.sip", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(SipProperties.class)
public class SipBridgeService implements JainSipClientListener, JainSipCallListener, RoomEventListener,
		RoomManager.ActiveSpeakerListener {

	private static final Logger LOG = LoggerFactory.getLogger(SipBridgeService.class);

	private final RoomManager manager;
	private final WebRtcEngine engine;
	private final SipProperties props;
	private final Map<String, Call> calls = new ConcurrentHashMap<>();
	private JainSipClient client;
	private volatile String registration = "unregistered";

	public SipBridgeService(RoomManager manager, SipProperties props) {
		this.manager = manager;
		this.engine = manager.engine();
		this.props = props;
		manager.addListener(this);
		manager.addSpeakerListener(this);
	}

	@PostConstruct
	void open() {
		if (props.getLocalIp() == null || props.getLocalIp().isBlank()) {
			throw new IllegalStateException("sfu.sip.local-ip is required when the SIP bridge is enabled");
		}
		HashMap<String, Object> conf = new HashMap<>();
		conf.put(RCDevice.ParameterKeys.SIGNALING_DOMAIN, props.getDomain() == null ? "" : props.getDomain());
		conf.put(RCDevice.ParameterKeys.SIGNALING_USERNAME, props.getUsername());
		conf.put(RCDevice.ParameterKeys.SIGNALING_PASSWORD, props.getPassword());
		conf.put(RCDevice.ParameterKeys.SIGNALING_SECURE_ENABLED, false);
		if (props.getLocalPort() != null) {
			conf.put(RCDevice.ParameterKeys.SIGNALING_LOCAL_PORT, props.getLocalPort());
		}
		client = new JainSipClient("mti-sfu-sip", props.getLogDir());
		client.open(props.getLocalIp(), conf, this);
		client.register("register-" + System.currentTimeMillis());
		LOG.info("SIP bridge on {} (registrar {})", props.getLocalIp(),
				props.getDomain() == null || props.getDomain().isBlank() ? "none" : props.getDomain());
	}

	@PreDestroy
	void shutdown() {
		for (Call c : calls.values()) {
			manager.leave(c.peer, "server shutdown");
		}
		if (client != null) {
			try {
				client.close("close-" + System.currentTimeMillis());
			}
			catch (Throwable t) {
				LOG.debug("SIP client close failed: {}", t.toString());
			}
		}
	}

	// ---- API ----

	/**
	 * Dials {@code number} and brings the call into the room.
	 *
	 * @param follow publisher sent to the SIP side: a peer id, or null for the active speaker
	 */
	public Map<String, Object> call(String roomId, String number, String follow, Boolean video) {
		if (number == null || number.isBlank()) {
			throw SfuException.badRequest("number is required");
		}
		Room room = manager.requireRoom(roomId);
		if (follow != null && room.peer(follow) == null) {
			throw SfuException.notFound("peer not in room: " + follow);
		}
		String peerId = "sip-" + RoomManager.newId();
		Call c = new Call(peerId, number, follow, video == null ? props.isVideo() : video, false);
		Peer peer = manager.join(roomId, peerId, "sip:" + number, PeerKind.SIP, PeerTransport.NONE,
				Map.of("number", number, "direction", "outgoing"), false);
		c.bind(peer);
		peer.executor().execute(c::dial);
		return c.describe();
	}

	public void hangup(String peerId) {
		Call c = calls.values().stream().filter(x -> x.peer != null && x.peer.id().equals(peerId)).findFirst()
				.orElseThrow(() -> SfuException.notFound("call not found: " + peerId));
		manager.leave(c.peer, "hangup");
	}

	public List<Map<String, Object>> list() {
		return calls.values().stream().map(Call::describe).toList();
	}

	public Map<String, Object> status() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("registration", registration);
		m.put("domain", props.getDomain());
		m.put("username", props.getUsername());
		m.put("calls", calls.size());
		return m;
	}

	// ---- room events ----

	@Override
	public void onTrackPublished(Room room, TrackForwarder track) {
		forRoom(room, c -> {
			c.follower.retarget(false);
			c.followOutboundAudio();
		});
	}

	@Override
	public void onTrackUnpublished(Room room, TrackForwarder track) {
		forRoom(room, c -> {
			c.follower.onTrackGone(track);
			c.followOutboundAudio();
		});
	}

	@Override
	public void onActiveSpeaker(Room room, String peerId) {
		forRoom(room, c -> {
			c.follower.onActiveSpeaker();
			c.followOutboundAudio();
		});
	}

	private void forRoom(Room room, java.util.function.Consumer<Call> action) {
		for (Call c : calls.values()) {
			Peer p = c.peer;
			if (p != null && p.room() == room) {
				p.executor().execute(() -> {
					if (c.mediaReady && !c.closed) {
						action.accept(c);
					}
				});
			}
		}
	}

	// ---- gateway callbacks (SIP stack threads) ----

	private void route(String jobId, java.util.function.Consumer<Call> action) {
		Call c = calls.get(jobId);
		if (c != null && c.peer != null) {
			c.peer.executor().execute(() -> {
				if (!c.closed) {
					action.accept(c);
				}
			});
		}
	}

	@Override
	public void onCallOutgoingPeerRingingEvent(String jobId) {
		route(jobId, c -> c.setState("ringing"));
	}

	@Override
	public void onCallOutgoingConnectedEvent(String jobId, String sdpAnswer, HashMap<String, String> customHeaders) {
		route(jobId, c -> c.onAnswer(sdpAnswer));
	}

	@Override
	public void onCallIncomingConnectedEvent(String jobId) {
		route(jobId, c -> c.setState("connected"));
	}

	@Override
	public void onCallLocalDisconnectedEvent(String jobId) {
		ended(jobId, "local hangup");
	}

	@Override
	public void onCallPeerDisconnectedEvent(String jobId) {
		ended(jobId, "remote hangup");
	}

	@Override
	public void onCallIncomingCanceledEvent(String jobId) {
		ended(jobId, "caller cancelled");
	}

	@Override
	public void onCallIgnoredEvent(String jobId) {
		ended(jobId, "ignored");
	}

	@Override
	public void onCallErrorEvent(String jobId, RCClient.ErrorCodes status, String text) {
		LOG.warn("SIP call {} error {}: {}", jobId, status, text);
		ended(jobId, "error: " + text);
	}

	private void ended(String jobId, String reason) {
		Call c = calls.get(jobId);
		if (c != null) {
			c.sipEnded = true;
			manager.leave(c.peer, reason);
		}
	}

	@Override
	public void onCallArrivedEvent(String jobId, String from, String sdpOffer, HashMap<String, String> customHeaders) {
		String roomId = props.getIncomingRoom();
		if (roomId == null || roomId.isBlank()) {
			LOG.info("Declining SIP call {} from {}: no incoming room configured", jobId, from);
			client.disconnect(jobId, "declined", this);
			return;
		}
		String peerId = "sip-" + RoomManager.newId();
		Call c = new Call(jobId, from, null, props.isVideo(), true);
		try {
			Peer peer = manager.join(roomId, peerId, "sip:" + from, PeerKind.SIP, PeerTransport.NONE,
					Map.of("number", from, "direction", "incoming"), false);
			c.bind(peer);
			peer.executor().execute(() -> c.answerIncoming(sdpOffer));
		}
		catch (RuntimeException e) {
			LOG.warn("Declining SIP call {} from {}: {}", jobId, from, e.getMessage());
			client.disconnect(jobId, "declined", this);
		}
	}

	@Override
	public void onCallDigitsEvent(String jobId, RCClient.ErrorCodes status, String text) {
	}

	@Override
	public void onClientOpenedReply(String jobId, RCClient.ErrorCodes status, String text) {
		registration = status == RCClient.ErrorCodes.SUCCESS ? "registered" : "failed: " + text;
		LOG.info("SIP registration: {}", registration);
	}

	@Override
	public void onClientErrorReply(String jobId, RCClient.ErrorCodes status, String text) {
		registration = "failed: " + text;
		LOG.warn("SIP client error {}: {}", status, text);
	}

	@Override
	public void onClientClosedEvent(String jobId, RCClient.ErrorCodes status, String text) {
		registration = "unregistered";
	}

	@Override
	public void onClientReconfigureReply(String jobId, RCClient.ErrorCodes status, String text) {
	}

	@Override
	public void onClientConnectivityEvent(String jobId) {
	}

	@Override
	public void onClientMessageArrivedEvent(String jobId, String peer, String messageText) {
		LOG.info("SIP MESSAGE from {}: {}", peer, messageText);
	}

	@Override
	public void onClientMessageReply(String jobId, RCClient.ErrorCodes status, String text) {
	}

	@Override
	public void onClientRegisteringEvent(String jobId) {
		registration = "registering";
	}

	// ---- one call ----

	private final class Call implements PeerConnectionObserver, SendSlot.Owner, AutoCloseable {
		/** Gateway job id: the peer id for outgoing calls, the gateway's id for incoming ones. */
		final String jobId;
		final String number;
		final String follow;
		final boolean video;
		final boolean incoming;
		final long startedAt = System.currentTimeMillis();
		final List<SendSlot> slots = new ArrayList<>();
		final Map<String, TrackForwarder> published = new LinkedHashMap<>();
		final CompletableFuture<Void> gathered = new CompletableFuture<>();
		volatile Peer peer;
		volatile String state = "new";
		volatile boolean closed;
		volatile boolean sipEnded;
		volatile boolean mediaReady;
		PublisherFollower follower;
		RTCPeerConnection pc;
		ScheduledFuture<?> answerTimer;
		/** Local track offered to the SIP peer. Attached before the offer so the send stream exists. */
		CustomAudioSource outboundAudio;
		AudioTrack outboundTrack;
		AudioTrack feeding;
		AudioTrackSink outboundSink;
		final AtomicBoolean loggedPcm = new AtomicBoolean();
		/** Answer SDP, so the published track is labeled with the codec the peer actually sends. */
		volatile String remoteAnswer;

		Call(String jobId, String number, String follow, boolean video, boolean incoming) {
			this.jobId = jobId;
			this.number = number;
			this.follow = follow;
			this.video = video;
			this.incoming = incoming;
		}

		void bind(Peer peer) {
			this.peer = peer;
			this.follower = new PublisherFollower(peer, follow, slots);
			peer.addResource(this);
			calls.put(jobId, this);
		}

		void setState(String s) {
			state = s;
			peer.room().broadcast("sipState", Map.of("peerId", peer.id(), "number", number, "state", s), null);
		}

		void dial() {
			pc = engine.createPeerConnection(this);
			addTransceiver(MediaType.AUDIO);
			if (video) {
				addTransceiver(MediaType.VIDEO);
			}
			setState("dialing");
			Rtc.createOffer(pc, new RTCOfferOptions())
					.thenCompose(offer -> Rtc.setLocal(pc, offer))
					.thenCompose(v -> gathered.completeOnTimeout(null, 3, TimeUnit.SECONDS))
					.thenRunAsync(() -> {
						if (closed) {
							return;
						}
						HashMap<String, Object> params = new HashMap<>();
						params.put(RCConnection.ParameterKeys.CONNECTION_PEER, number);
						params.put(RCConnection.ParameterKeys.CONNECTION_VIDEO_ENABLED, video);
						params.put("sdp", sipSdp(pc.getLocalDescription().sdp));
						client.call(jobId, params, SipBridgeService.this);
						setState("calling");
						long ms = props.getAnswerTimeout().toMillis();
						answerTimer = engine.scheduler().schedule(() -> peer.executor().execute(() -> {
							if (!mediaReady && !closed) {
								LOG.info("[{}] {} did not answer within {} ms", peer.id(), number, ms);
								manager.leave(peer, "no answer");
							}
						}), ms, TimeUnit.MILLISECONDS);
					}, peer.executor())
					.exceptionally(e -> fail("dial", e));
		}

		void addTransceiver(MediaType type) {
			RTCRtpTransceiverInit init = new RTCRtpTransceiverInit();
			init.direction = RTCRtpTransceiverDirection.SEND_RECV;
			init.streamIds = List.of(peer.id());
			RTCRtpTransceiver t = pc.addTransceiver(type, init);
			applyCodecPreferences(t, type);
			MediaKind kind = type == MediaType.AUDIO ? MediaKind.AUDIO : MediaKind.VIDEO;
			if (kind == MediaKind.AUDIO) {
				bindOutboundAudio(t.getSender());
			}
			slots.add(new SendSlot(t, kind, this, kind == MediaKind.AUDIO));
			if (kind == MediaKind.AUDIO) {
				followOutboundAudio();
			}
		}

		void applyCodecPreferences(RTCRtpTransceiver t, MediaType type) {
			try {
				MediaKind kind = type == MediaType.AUDIO ? MediaKind.AUDIO : MediaKind.VIDEO;
				TrackForwarder src = initialSource(kind);
				t.setCodecPreferences(kind == MediaKind.AUDIO
						? engine.subscriberAudioPreferences(src == null ? null : src.codec())
						: engine.subscriberVideoPreferences(src == null ? null : src.codec(),
								src == null ? null : src.fmtp()));
			}
			catch (Throwable e) {
				LOG.debug("[{}] codec preferences rejected: {}", peer.id(), e.toString());
			}
		}

		/** A live track has to be on the sender before the offer, or a later replaceTrack never starts RTP. */
		void bindOutboundAudio(RTCRtpSender sender) {
			outboundAudio = new CustomAudioSource();
			outboundTrack = engine.factory().createAudioTrack(peer.id() + "-sip-out", outboundAudio);
			outboundTrack.setEnabled(true);
			sender.replaceTrack(outboundTrack);
		}

		/**
		 * Copies the followed publisher's decoded audio into the track that was offered. The encoder emits whatever
		 * codec the answer selected; the choice is read from our sender, not from the remote's logs.
		 */
		void followOutboundAudio() {
			if (outboundAudio == null || closed || follower == null) {
				return;
			}
			String who = follower.watching() != null ? follower.watching() : follower.pickPublisher();
			TrackForwarder src = who == null ? null : follower.trackOf(who, MediaKind.AUDIO);
			AudioTrack remote = src != null && src.track() instanceof AudioTrack audio ? audio : null;
			if (remote == feeding) {
				return;
			}
			detachFeed();
			feeding = remote;
			if (remote == null) {
				LOG.info("[{}] SIP outbound audio has no publisher track yet", peer.id());
				return;
			}
			CustomAudioSource dest = outboundAudio;
			String from = src.peerId();
			outboundSink = (data, bits, rate, channels, frames) -> {
				if (closed || data == null || data.length == 0 || frames <= 0) {
					return;
				}
				dest.pushAudio(Arrays.copyOf(data, data.length), bits, rate, channels, frames);
				if (loggedPcm.compareAndSet(false, true)) {
					LOG.info("[{}] SIP outbound audio receiving PCM {} Hz x{} from {}", peer.id(), rate, channels, from);
				}
			};
			remote.addSink(outboundSink);
		}

		void detachFeed() {
			if (feeding != null && outboundSink != null) {
				try {
					feeding.removeSink(outboundSink);
				}
				catch (Throwable t) {
					LOG.debug("[{}] remove audio sink failed: {}", peer.id(), t.toString());
				}
			}
			feeding = null;
			outboundSink = null;
			loggedPcm.set(false);
		}

		void logNegotiatedAudio() {
			for (SendSlot s : slots) {
				if (s.kind() != MediaKind.AUDIO) {
					continue;
				}
				s.onNegotiated();
				TrackForwarder src = s.source();
				LOG.info("[{}] SIP audio negotiated {} (publisher {})", peer.id(),
						s.negotiatedCodec() == null ? "unknown" : s.negotiatedCodec(),
						src == null || src.codec() == null ? "none" : src.codec());
			}
		}

		TrackForwarder initialSource(MediaKind kind) {
			String p = follower.pickPublisher();
			return p == null ? null : follower.trackOf(p, kind);
		}

		void onAnswer(String sdpAnswer) {
			if (answerTimer != null) {
				answerTimer.cancel(false);
			}
			if (sdpAnswer == null || !sdpAnswer.contains("a=fingerprint:")) {
				LOG.warn("[{}] SIP answer has no DTLS fingerprint; media needs ICE + DTLS-SRTP:\n{}", peer.id(), sdpAnswer);
			}
			String offer = pc.getLocalDescription() == null ? "" : pc.getLocalDescription().sdp;
			String answer = SdpUtils.ensureAnswerCandidate(SdpUtils.alignAnswerBundle(offer, sdpAnswer));
			remoteAnswer = answer;
			if (!answer.equals(sdpAnswer)) {
				LOG.info("[{}] aligned SIP answer mids with the WebRTC BUNDLE offer", peer.id());
			}
			Rtc.setRemote(pc, new RTCSessionDescription(RTCSdpType.ANSWER, answer))
					.thenRunAsync(() -> {
						onMediaNegotiated();
						setState("connected");
					}, peer.executor())
					.exceptionally(e -> {
						LOG.warn("[{}] rejected SIP answer SDP:\n{}", peer.id(), answer);
						return fail("answer", e);
					});
		}

		void answerIncoming(String sdpOffer) {
			remoteAnswer = sdpOffer;
			pc = engine.createPeerConnection(this);
			setState("answering");
			Rtc.setRemote(pc, new RTCSessionDescription(RTCSdpType.OFFER, sdpOffer))
					.thenRunAsync(() -> {
						for (RTCRtpTransceiver t : pc.getTransceivers()) {
							MediaStreamTrack track = t.getReceiver().getTrack();
							if (track == null) {
								continue;
							}
							MediaKind kind = MediaKind.of(track.getKind());
							t.setDirection(RTCRtpTransceiverDirection.SEND_RECV);
							applyCodecPreferences(t, kind == MediaKind.AUDIO ? MediaType.AUDIO : MediaType.VIDEO);
							if (kind == MediaKind.AUDIO) {
								bindOutboundAudio(t.getSender());
							}
							slots.add(new SendSlot(t, kind, this, kind == MediaKind.AUDIO));
						}
						followOutboundAudio();
					}, peer.executor())
					.thenCompose(v -> Rtc.createAnswer(pc))
					.thenCompose(answer -> Rtc.setLocal(pc, answer))
					.thenCompose(v -> gathered.completeOnTimeout(null, 3, TimeUnit.SECONDS))
					.thenRunAsync(() -> {
						if (closed) {
							return;
						}
						HashMap<String, Object> params = new HashMap<>();
						params.put("sdp", sipSdp(pc.getLocalDescription().sdp));
						client.accept(jobId, params, SipBridgeService.this);
						onMediaNegotiated();
					}, peer.executor())
					.exceptionally(e -> fail("answer incoming", e));
		}

		/** Publishes what the SIP side sends and points the send slots at the followed publisher. */
		void onMediaNegotiated() {
			if (closed) {
				return;
			}
			for (RTCRtpTransceiver t : pc.getTransceivers()) {
				String mid = t.getMid();
				RTCRtpTransceiverDirection dir = t.getCurrentDirection();
				boolean receiving = dir == RTCRtpTransceiverDirection.RECV_ONLY || dir == RTCRtpTransceiverDirection.SEND_RECV;
				if (mid == null || !receiving || published.containsKey(mid) || t.getReceiver().getTrack() == null) {
					continue;
				}
				MediaKind kind = MediaKind.of(t.getReceiver().getTrack().getKind());
				TrackForwarder f = new TrackForwarder(peer.id() + "_" + mid, peer.id(), kind,
						kind == MediaKind.AUDIO ? "mic" : "camera", t,
						manager.props().getForwarding().getKeyFrameMinInterval().toMillis(), engine.factory());
				if (kind == MediaKind.AUDIO) {
					String codec = SdpUtils.firstAudioCodec(remoteAnswer);
					if (codec != null) {
						f.setCodec(codec);
					}
				}
				f.start();
				published.put(mid, f);
				peer.room().publishTrack(f);
			}
			mediaReady = true;
			follower.retarget(true);
			followOutboundAudio();
			logNegotiatedAudio();
			LOG.info("[{}] SIP call with {} established ({} tracks in, following {})", peer.id(), number,
					published.size(), follower.watching());
		}

		/** SIP has no trickle: the offer carries the LAN host candidate and a routable connection address. */
		String sipSdp(String sdp) {
			String announced = manager.props().getIce().getAnnouncedIp();
			String address = announced != null && !announced.isBlank() ? announced : props.getLocalIp();
			return SdpUtils.directSipSdp(sdp, address);
		}

		Void fail(String step, Throwable e) {
			LOG.warn("[{}] SIP {} failed: {}", peer.id(), step, e.getMessage());
			manager.leave(peer, "sip " + step + " failed");
			return null;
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
		public void onIceGatheringChange(RTCIceGatheringState s) {
			if (s == RTCIceGatheringState.COMPLETE) {
				gathered.complete(null);
			}
		}

		@Override
		public void onConnectionChange(RTCPeerConnectionState s) {
			Peer p = peer;
			LOG.info("[{}] SIP media {}", p == null ? "?" : p.id(), s);
			if (p != null && !closed && (s == RTCPeerConnectionState.FAILED || s == RTCPeerConnectionState.CLOSED)) {
				engine.scheduler().execute(() -> manager.leave(p, "sip media " + s));
			}
		}

		@Override
		public void onAddStream(MediaStream stream) {
		}

		Map<String, Object> describe() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("peerId", peer == null ? null : peer.id());
			m.put("roomId", peer == null ? null : peer.room().id());
			m.put("number", number);
			m.put("direction", incoming ? "incoming" : "outgoing");
			m.put("state", state);
			m.put("video", video);
			m.put("follow", follow == null ? "speaker" : follow);
			m.put("startedAt", startedAt);
			return m;
		}

		@Override
		public void close() {
			closed = true;
			calls.remove(jobId, this);
			if (answerTimer != null) {
				answerTimer.cancel(false);
			}
			detachFeed();
			if (!sipEnded) {
				sipEnded = true;
				try {
					client.disconnect(jobId, "hangup", SipBridgeService.this);
				}
				catch (Throwable t) {
					LOG.debug("[{}] SIP disconnect failed: {}", jobId, t.toString());
				}
			}
			for (SendSlot s : slots) {
				s.close();
			}
			slots.clear();
			if (pc != null) {
				pc.close();
			}
			LOG.info("SIP call {} with {} ended", jobId, number);
		}
	}
}
