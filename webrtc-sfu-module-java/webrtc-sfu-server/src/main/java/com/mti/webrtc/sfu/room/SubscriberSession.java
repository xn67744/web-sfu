package com.mti.webrtc.sfu.room;

import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.forward.QualityRequest;
import com.mti.webrtc.sfu.forward.SendSlot;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.rtc.MediaKind;
import com.mti.webrtc.sfu.rtc.Rtc;
import com.mti.webrtc.sfu.rtc.SdpUtils;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.AudioTrackSink;
import dev.onvoid.webrtc.media.audio.CustomAudioSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Sending peer connection of a peer: the server offers the subscribed tracks, the client answers. Subscriptions
 * change at any time, so offers go through a queue: while an offer waits for its answer further changes only
 * mark the session dirty and are folded into one follow-up offer. Runs on the peer's executor.
 */
public final class SubscriberSession implements PeerConnectionObserver, SendSlot.Owner {

	private static final Logger LOG = LoggerFactory.getLogger(SubscriberSession.class);
	private static final int AUDIO_BITRATE_RESERVE = 48_000;

	private final Peer peer;
	private final RoomManager manager;
	private final SfuProperties props;
	private final List<SendSlot> slots = new ArrayList<>();
	private final Map<String, SendSlot> byTrack = new LinkedHashMap<>();
	/** Decoded audio feeding a sender whose codec is chosen by the subscriber's answer. */
	private final Map<String, PcmFeed> pcmFeeds = new HashMap<>();
	/** Translated speech injected for this listener only, keyed by the publisher peer id. */
	private final Map<String, TranslationOutlet> translations = new java.util.concurrent.ConcurrentHashMap<>();
	private final List<RTCIceCandidate> pendingCandidates = new ArrayList<>();
	/** Slot attachments covered by the offer in flight (slot → attach sequence). */
	private final Map<SendSlot, Integer> offered = new IdentityHashMap<>();
	private RTCPeerConnection pc;
	private boolean negotiating;
	private boolean pending;
	private boolean iceRestart;
	private int negotiationId;
	private int consecutiveTimeouts;
	private ScheduledFuture<?> answerTimer;
	private boolean closed;

	private long availableOutgoingBitrate;
	private double roundTripTime;
	private int congestedTicks;
	private int headroomTicks;

	SubscriberSession(Peer peer, RoomManager manager) {
		this.peer = peer;
		this.manager = manager;
		this.props = manager.props();
	}

	private void ensurePc() {
		if (pc == null) {
			pc = manager.engine().createPeerConnection(this);
			for (RTCIceCandidate c : pendingCandidates) {
				addCandidate(c);
			}
			pendingCandidates.clear();
		}
	}

	public boolean subscribe(TrackForwarder f, QualityRequest quality) {
		return subscribe(f, quality, true);
	}

	/**
	 * Subscribes every track with a single follow-up offer. Used when a peer joins a room that already has
	 * published tracks: attaching all of them first gives one offer that already carries every track, instead
	 * of a burst of per-track offers (and tracks whose mid is not yet negotiated in between).
	 */
	public void subscribeAll(List<TrackForwarder> tracks, QualityRequest quality) {
		boolean any = false;
		for (TrackForwarder f : tracks) {
			if (subscribe(f, quality, false)) {
				any = true;
			}
		}
		if (any) {
			negotiate();
		}
	}

	public boolean subscribe(TrackForwarder f, QualityRequest quality, boolean negotiate) {
		if (closed || f.isClosed() || byTrack.containsKey(f.trackId()) || f.peerId().equals(peer.id())) {
			return false;
		}
		ensurePc();
		boolean pcm = decodeForSubscriber(f);
		SendSlot slot = null;
		for (SendSlot s : slots) {
			if (s.kind() == f.kind() && s.source() == null && !byTrack.containsValue(s) && s.holdsTrack() == pcm) {
				slot = s;
				break;
			}
		}
		if (slot == null) {
			RTCRtpTransceiverInit init = new RTCRtpTransceiverInit();
			init.direction = RTCRtpTransceiverDirection.SEND_ONLY;
			init.streamIds = List.of(f.streamId());
			RTCRtpTransceiver t = pc.addTransceiver(f.kind().mediaType(), init);
			preferCodecs(t, f);
			if (pcm) {
				attachPcmFeed(t.getSender(), f);
			}
			slot = new SendSlot(t, f.kind(), this, pcm);
			slots.add(slot);
		}
		else {
			slot.transceiver().setDirection(RTCRtpTransceiverDirection.SEND_ONLY);
			slot.sender().setStreams(List.of(f.streamId()));
			preferCodecs(slot.transceiver(), f);
			if (pcm) {
				attachPcmFeed(slot.sender(), f);
			}
		}
		slot.attach(f, quality);
		byTrack.put(f.trackId(), slot);
		if (negotiate) {
			negotiate();
		}
		return true;
	}

	/**
	 * Opus from another WebRTC publisher is forwarded as-is. SIP and any other codec are decoded to PCM and
	 * encoded as whatever this subscriber's answer selects, on a track attached before the offer.
	 */
	private boolean decodeForSubscriber(TrackForwarder f) {
		if (f.kind() != MediaKind.AUDIO) {
			return false;
		}
		Peer publisher = peer.room().peer(f.peerId());
		if (publisher != null && publisher.kind() == PeerKind.SIP) {
			return true;
		}
		String codec = f.codec();
		return codec != null && !codec.equalsIgnoreCase("opus");
	}

	private void preferCodecs(RTCRtpTransceiver transceiver, TrackForwarder f) {
		try {
			if (f.kind() == MediaKind.VIDEO) {
				transceiver.setCodecPreferences(manager.engine().subscriberVideoPreferences(f.codec(), f.fmtp()));
			}
			else {
				transceiver.setCodecPreferences(manager.engine().subscriberAudioPreferences(f.codec()));
			}
		}
		catch (Throwable e) {
			LOG.warn("[{}] codec preferences rejected: {}", peer.id(), e.toString());
		}
	}

	private void attachPcmFeed(RTCRtpSender sender, TrackForwarder f) {
		detachPcmFeed(f.trackId());
		if (!(f.track() instanceof AudioTrack remote)) {
			LOG.warn("[{}] {} has no audio track to decode", peer.id(), f.trackId());
			return;
		}
		remote.setEnabled(true);
		CustomAudioSource source = new CustomAudioSource();
		AudioTrack local = manager.engine().factory().createAudioTrack(f.trackId() + "-pcm-" + peer.id(), source);
		local.setEnabled(true);
		sender.replaceTrack(local);
		AtomicBoolean logged = new AtomicBoolean();
		AudioTrackSink sink = (data, bits, rate, channels, frames) -> {
			if (closed || data == null || data.length == 0 || frames <= 0) {
				return;
			}
			source.pushAudio(Arrays.copyOf(data, data.length), bits, rate, channels, frames);
			if (logged.compareAndSet(false, true)) {
				LOG.info("[{}] decoded {} {} to PCM {} Hz x{}", peer.id(), f.peerId(), f.codec(), rate, channels);
			}
		};
		remote.addSink(sink);
		pcmFeeds.put(f.trackId(), new PcmFeed(remote, sink));
		LOG.info("[{}] encoding {} {} into the subscriber's negotiated codec", peer.id(), f.peerId(), f.codec());
	}

	private void detachPcmFeed(String trackId) {
		PcmFeed feed = pcmFeeds.remove(trackId);
		if (feed == null) {
			return;
		}
		try {
			feed.remote.removeSink(feed.sink);
		}
		catch (Throwable t) {
			LOG.debug("[{}] remove decoded-audio sink failed: {}", peer.id(), t.toString());
		}
	}

	public void unsubscribe(String trackId) {
		SendSlot slot = byTrack.remove(trackId);
		if (slot == null || closed) {
			return;
		}
		detachPcmFeed(trackId);
		slot.detach();
		slot.transceiver().setDirection(RTCRtpTransceiverDirection.INACTIVE);
		negotiate();
	}

	public boolean isSubscribed(String trackId) {
		return byTrack.containsKey(trackId);
	}

	public Set<String> subscribedTrackIds() {
		return new LinkedHashSet<>(byTrack.keySet());
	}

	public void setPaused(String trackId, boolean paused) {
		SendSlot slot = requireSlot(trackId);
		slot.setPaused(paused);
	}

	public void setQuality(String trackId, QualityRequest quality) {
		requireSlot(trackId).setQuality(quality);
	}

	private SendSlot requireSlot(String trackId) {
		SendSlot slot = byTrack.get(trackId);
		if (slot == null) {
			throw SfuException.notFound("not subscribed to " + trackId);
		}
		return slot;
	}

	public void restartIce() {
		iceRestart = true;
		negotiate();
	}

	// ---- negotiation ----

	private void negotiate() {
		if (pc == null || closed) {
			return;
		}
		if (negotiating) {
			pending = true;
			return;
		}
		negotiating = true;
		pending = false;
		offered.clear();
		for (SendSlot slot : byTrack.values()) {
			if (!slot.isReady()) {
				offered.put(slot, slot.attachSeq());
			}
		}
		RTCOfferOptions options = new RTCOfferOptions();
		options.iceRestart = iceRestart;
		iceRestart = false;
		int id = ++negotiationId;
		RTCPeerConnection connection = pc;
		Rtc.createOffer(connection, options)
				.thenCompose(offer -> Rtc.setLocal(connection, offer).thenApply(v -> offer))
				.whenCompleteAsync((offer, e) -> {
					if (closed || id != negotiationId) {
						return;
					}
					if (e != null) {
						LOG.warn("[{}] subscriber offer failed: {}", peer.id(), e.getMessage());
						negotiating = false;
						if (pending) {
							negotiate();
						}
						return;
					}
					Map<String, Object> msg = new LinkedHashMap<>();
					msg.put("sdp", SdpUtils.announceSdp(offer.sdp, peer.announcedIp()));
					msg.put("tracks", trackMap());
					peer.send("offer", msg);
					long timeout = props.getSubscriber().getNegotiationTimeout().toMillis();
					answerTimer = manager.engine().scheduler().schedule(
							() -> peer.executor().execute(() -> onAnswerTimeout(id)), timeout, TimeUnit.MILLISECONDS);
				}, peer.executor());
	}

	/** mid → track description, so the client can label the tracks of the offer. */
	private List<Map<String, Object>> trackMap() {
		List<Map<String, Object>> list = new ArrayList<>();
		for (SendSlot slot : byTrack.values()) {
			TrackForwarder f = slot.source();
			// A slot attached while this offer was being built is not part of its SDP yet (mid not negotiated);
			// listing it with a null mid only confuses clients. The follow-up offer announces it.
			if (f == null || slot.mid() == null) {
				continue;
			}
			Map<String, Object> m = f.describe();
			m.put("mid", slot.mid());
			list.add(m);
		}
		for (TranslationOutlet outlet : translations.values()) {
			if (outlet.transceiver.getMid() == null) {
				continue;
			}
			list.add(outlet.describe());
		}
		return list;
	}

	/**
	 * Adds a send-only Opus track that carries translated speech for one remote publisher.
	 * Must run on the peer executor. The original mic track is left untouched.
	 */
	public void ensureTranslationTrack(String publisherPeerId) {
		if (closed || translations.containsKey(publisherPeerId)) {
			return;
		}
		ensurePc();
		CustomAudioSource source = new CustomAudioSource();
		String trackId = "tr-" + peer.id() + "-" + publisherPeerId;
		AudioTrack track = manager.engine().factory().createAudioTrack(trackId, source);
		String streamId = publisherPeerId + "-translation";
		RTCRtpTransceiverInit init = new RTCRtpTransceiverInit();
		init.direction = RTCRtpTransceiverDirection.SEND_ONLY;
		init.streamIds = List.of(streamId);
		RTCRtpTransceiver transceiver = pc.addTransceiver(MediaKind.AUDIO.mediaType(), init);
		try {
			transceiver.setCodecPreferences(manager.engine().subscriberAudioPreferences("opus"));
		}
		catch (Throwable e) {
			LOG.warn("[{}] translation codec preferences rejected: {}", peer.id(), e.toString());
		}
		transceiver.getSender().setStreams(List.of(streamId));
		transceiver.getSender().replaceTrack(track);
		translations.put(publisherPeerId, new TranslationOutlet(publisherPeerId, trackId, streamId, source, track, transceiver));
		negotiate();
	}

	/** 10 ms of 48 kHz mono s16le. Must run on the peer executor. */
	public void pushTranslationPcm(String publisherPeerId, byte[] pcm48kMono) {
		TranslationOutlet outlet = translations.get(publisherPeerId);
		if (outlet == null || closed || pcm48kMono == null || pcm48kMono.length < 960) {
			return;
		}
		outlet.source.pushAudio(pcm48kMono, 16, 48000, 1, 480);
	}

	public void closeTranslationTrack(String publisherPeerId) {
		TranslationOutlet outlet = translations.remove(publisherPeerId);
		if (outlet == null || closed) {
			return;
		}
		try {
			outlet.transceiver.setDirection(RTCRtpTransceiverDirection.INACTIVE);
			outlet.track.setEnabled(false);
		}
		catch (Throwable e) {
			LOG.debug("[{}] translation track stop: {}", peer.id(), e.toString());
		}
		negotiate();
	}

	public CompletableFuture<Void> handleAnswer(String sdp) {
		if (closed || pc == null) {
			return CompletableFuture.failedFuture(new SfuException("CLOSED", "no subscriber connection"));
		}
		if (!negotiating) {
			return CompletableFuture.failedFuture(SfuException.conflict("no offer pending"));
		}
		if (answerTimer != null) {
			answerTimer.cancel(false);
		}
		int id = negotiationId;
		CompletableFuture<Void> result = new CompletableFuture<>();
		Rtc.setRemote(pc, new RTCSessionDescription(RTCSdpType.ANSWER, sdp))
				.whenCompleteAsync((v, e) -> {
					if (closed || id != negotiationId) {
						result.complete(null);
						return;
					}
					negotiating = false;
					if (e != null) {
						LOG.warn("[{}] subscriber answer rejected: {}", peer.id(), e.getMessage());
						result.completeExceptionally(SfuException.badRequest(e.getMessage()));
						pending = true;
					}
					else {
						consecutiveTimeouts = 0;
						// Only attachments the offer was built for; later ones wait for the follow-up offer.
						offered.forEach((slot, seq) -> {
							if (slot.attachSeq() == seq && slot.source() != null && byTrack.containsValue(slot)) {
								slot.onNegotiated();
							}
						});
						offered.clear();
						result.complete(null);
					}
					if (pending) {
						negotiate();
					}
				}, peer.executor());
		return result;
	}

	private void onAnswerTimeout(int id) {
		if (closed || id != negotiationId || !negotiating) {
			return;
		}
		consecutiveTimeouts++;
		LOG.warn("[{}] no subscriber answer within {} (attempt {})", peer.id(),
				props.getSubscriber().getNegotiationTimeout(), consecutiveTimeouts);
		if (consecutiveTimeouts >= 3) {
			// The client is gone or cannot negotiate. Closing the transport makes it reconnect and rejoin
			// cleanly; leaving the socket open would keep it in a silent zombie state (ping still succeeds).
			LOG.warn("[{}] no subscriber answer {} times, closing transport for reconnect", peer.id(),
					consecutiveTimeouts);
			manager.leave(peer, "negotiation timeout");
			peer.transport().close("negotiation timeout");
			return;
		}
		Rtc.setLocal(pc, new RTCSessionDescription(RTCSdpType.ROLLBACK, ""))
				.whenCompleteAsync((v, e) -> {
					if (closed) {
						return;
					}
					negotiating = false;
					negotiationId++;
					negotiate();
				}, peer.executor());
	}

	@Override
	public void onSlotCodecMismatch(SendSlot slot) {
		peer.executor().execute(() -> {
			if (!closed && slot.isReady()) {
				slot.reevaluate();
			}
		});
	}

	// ---- congestion adaptation, every second ----

	void tick() {
		if (closed || pc == null || byTrack.isEmpty()) {
			return;
		}
		Rtc.stats(pc).thenAcceptAsync(this::adapt, peer.executor());
	}

	private void adapt(RTCStatsReport report) {
		if (closed) {
			return;
		}
		readTransportStats(report);
		if (!props.getSubscriber().isAdaptiveTranscode() || availableOutgoingBitrate <= 0) {
			return;
		}
		List<SendSlot> forwarding = new ArrayList<>();
		List<SendSlot> adaptive = new ArrayList<>();
		int audio = 0;
		for (SendSlot s : byTrack.values()) {
			if (!s.isReady() || s.isPaused() || s.source() == null) {
				continue;
			}
			if (s.kind() == MediaKind.AUDIO) {
				audio++;
			}
			else if (s.isCongestionTranscode()) {
				adaptive.add(s);
			}
			else if (s.mode() == SendSlot.Mode.FORWARD && s.quality().mode() == QualityRequest.Mode.AUTO) {
				forwarding.add(s);
			}
		}
		long budget = (long) (availableOutgoingBitrate * 0.9) - (long) audio * AUDIO_BITRATE_RESERVE;
		long forwardNeed = forwarding.stream().mapToLong(s -> s.source().bitrateBps()).sum();
		long adaptiveNeed = adaptive.stream().mapToLong(s -> s.adaptiveBitrateBps() == null ? 0 : s.adaptiveBitrateBps()).sum();
		int minBps = props.getSubscriber().getTranscodeMinBitrateKbps() * 1000;

		if (!forwarding.isEmpty() && forwardNeed + adaptiveNeed > budget) {
			congestedTicks++;
		}
		else {
			congestedTicks = 0;
		}
		if (congestedTicks >= props.getSubscriber().getDowngradeAfterSeconds()) {
			congestedTicks = 0;
			SendSlot victim = forwarding.stream().max(Comparator.comparingLong(s -> s.source().bitrateBps())).orElseThrow();
			TrackForwarder src = victim.source();
			if (src.temporalLayers() > 1 && victim.maxTemporalLayer() > 0 && victim.quality().maxTemporalLayer() == null) {
				int layer = Math.min(victim.maxTemporalLayer(), src.temporalLayers() - 1) - 1;
				victim.setMaxTemporalLayer(layer);
				LOG.info("[{}] congestion: {} limited to temporal layer {}", peer.id(), src.trackId(), layer);
				notifyQuality(victim);
			}
			else {
				int share = (int) Math.max(minBps, budget / (forwarding.size() + adaptive.size()));
				LOG.info("[{}] congestion ({} bps available): transcoding {} at {} bps", peer.id(),
						availableOutgoingBitrate, src.trackId(), share);
				victim.setCongestionBitrate(share);
				notifyQuality(victim);
			}
			return;
		}

		if (!adaptive.isEmpty()) {
			long remaining = budget - forwardNeed;
			int share = (int) Math.max(minBps, remaining / adaptive.size());
			for (SendSlot s : adaptive) {
				Integer current = s.adaptiveBitrateBps();
				if (current == null || Math.abs(share - current) > current * 0.15) {
					s.setCongestionBitrate(share);
				}
			}
			SendSlot cheapest = adaptive.stream().min(Comparator.comparingLong(s -> s.source().bitrateBps())).orElseThrow();
			long upgradeNeed = forwardNeed + (long) (cheapest.source().bitrateBps() * 1.2) + adaptiveNeed
					- (cheapest.adaptiveBitrateBps() == null ? 0 : cheapest.adaptiveBitrateBps());
			headroomTicks = upgradeNeed < budget ? headroomTicks + 1 : 0;
			if (headroomTicks >= props.getSubscriber().getUpgradeAfterSeconds()) {
				headroomTicks = 0;
				LOG.info("[{}] link recovered: forwarding {} again", peer.id(), cheapest.source().trackId());
				cheapest.setCongestionBitrate(null);
				notifyQuality(cheapest);
			}
		}
		else {
			for (SendSlot s : forwarding) {
				TrackForwarder src = s.source();
				if (s.quality().maxTemporalLayer() == null && s.maxTemporalLayer() < Integer.MAX_VALUE
						&& forwardNeed * 1.3 < budget) {
					s.setMaxTemporalLayer(Integer.MAX_VALUE);
					LOG.info("[{}] link recovered: all temporal layers of {}", peer.id(), src.trackId());
					notifyQuality(s);
					break;
				}
			}
		}
	}

	private void notifyQuality(SendSlot slot) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("trackId", slot.source() == null ? null : slot.source().trackId());
		m.put("mode", slot.mode().name());
		m.put("congestion", slot.isCongestionTranscode());
		m.put("targetBitrateBps", slot.adaptiveBitrateBps());
		m.put("maxTemporalLayer", slot.maxTemporalLayer() == Integer.MAX_VALUE ? null : slot.maxTemporalLayer());
		peer.send("qualityChanged", m);
	}

	private void readTransportStats(RTCStatsReport report) {
		String selected = null;
		for (RTCStats s : report.getStats().values()) {
			if (s.getType() == RTCStatsType.TRANSPORT) {
				Object id = s.getAttributes().get("selectedCandidatePairId");
				if (id != null) {
					selected = id.toString();
				}
			}
		}
		for (RTCStats s : report.getStats().values()) {
			if (s.getType() != RTCStatsType.CANDIDATE_PAIR) {
				continue;
			}
			if (selected != null ? !selected.equals(s.getId()) : !Boolean.TRUE.equals(s.getAttributes().get("nominated"))) {
				continue;
			}
			Object bw = s.getAttributes().get("availableOutgoingBitrate");
			if (bw instanceof Number n) {
				availableOutgoingBitrate = n.longValue();
			}
			Object rtt = s.getAttributes().get("currentRoundTripTime");
			if (rtt instanceof Number n) {
				roundTripTime = n.doubleValue();
			}
		}
	}

	public Map<String, Object> stats() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("connectionState", pc == null ? null : String.valueOf(pc.getConnectionState()));
		m.put("availableOutgoingBitrate", availableOutgoingBitrate);
		m.put("roundTripTime", roundTripTime);
		List<Map<String, Object>> list = new ArrayList<>();
		for (SendSlot s : byTrack.values()) {
			list.add(s.stats());
		}
		m.put("slots", list);
		return m;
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
			LOG.debug("[{}] subscriber candidate rejected: {}", peer.id(), e.getMessage());
			return null;
		});
	}

	public RTCPeerConnection pc() {
		return pc;
	}

	void close() {
		if (closed) {
			return;
		}
		closed = true;
		if (answerTimer != null) {
			answerTimer.cancel(false);
		}
		for (String trackId : new ArrayList<>(pcmFeeds.keySet())) {
			detachPcmFeed(trackId);
		}
		for (SendSlot s : slots) {
			s.close();
		}
		slots.clear();
		byTrack.clear();
		translations.clear();
		if (pc != null) {
			pc.close();
			pc = null;
		}
	}

	// ---- PeerConnectionObserver ----

	@Override
	public void onIceCandidate(RTCIceCandidate candidate) {
		peer.sendCandidate("subscriber", candidate);
	}

	@Override
	public void onConnectionChange(RTCPeerConnectionState state) {
		peer.executor().execute(() -> peer.onConnectionState(Peer.Role.SUBSCRIBER, state));
	}

	@Override
	public void onAddStream(MediaStream stream) {
	}

	private final class TranslationOutlet {
		final String publisherPeerId;
		final String trackId;
		final String streamId;
		final CustomAudioSource source;
		final AudioTrack track;
		final RTCRtpTransceiver transceiver;

		TranslationOutlet(String publisherPeerId, String trackId, String streamId, CustomAudioSource source,
				AudioTrack track, RTCRtpTransceiver transceiver) {
			this.publisherPeerId = publisherPeerId;
			this.trackId = trackId;
			this.streamId = streamId;
			this.source = source;
			this.track = track;
			this.transceiver = transceiver;
		}

		Map<String, Object> describe() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("trackId", trackId);
			m.put("peerId", publisherPeerId);
			m.put("kind", "audio");
			m.put("source", "translation");
			m.put("codec", "opus");
			m.put("muted", false);
			m.put("streamId", streamId);
			m.put("mid", transceiver.getMid());
			return m;
		}
	}

	private record PcmFeed(AudioTrack remote, AudioTrackSink sink) {
	}
}
