package com.mti.webrtc.sfu.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mti.webrtc.sfu.rtc.Rtc;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaType;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.CustomAudioSource;
import dev.onvoid.webrtc.media.video.CustomVideoSource;
import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrack;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Minimal client of the v2 signaling protocol, playing the role of a browser in tests. */
final class TestClient implements AutoCloseable {

	private static final ObjectMapper JSON = new ObjectMapper();

	final String name;
	private final PeerConnectionFactory factory;

	/** Load-test knobs: defaults keep the functional E2E tests unchanged. */
	int fps = 30;
	int frameWidth = 640;
	int frameHeight = 360;
	Integer maxBitrateKbps;
	/** High-entropy frames so the encoder produces realistic bitrates instead of near-zero for flat test patterns. */
	boolean noise;
	private WebSocket ws;
	private final StringBuilder partial = new StringBuilder();
	private final AtomicInteger ids = new AtomicInteger();
	private final Map<Integer, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();
	final List<JsonNode> notifications = new CopyOnWriteArrayList<>();
	private final Map<String, Consumer<JsonNode>> listeners = new ConcurrentHashMap<>();
	private final ExecutorService signaling = Executors.newSingleThreadExecutor();

	String peerId;
	RTCPeerConnection pub;
	RTCPeerConnection sub;
	private CustomVideoSource videoSource;
	private CustomAudioSource audioSource;
	private ScheduledExecutorService pump;

	/**
	 * When set, the subscriber answer keeps only this audio codec (plus telephone-event), so the server has to
	 * transcode into it.
	 */
	String answerAudioCodec;

	/** mid → track id, from the "tracks" list of subscriber offers. */
	final Map<String, String> midToTrack = new ConcurrentHashMap<>();
	/** track id → decoded video frames / audio samples. */
	final Map<String, AtomicInteger> received = new ConcurrentHashMap<>();
	private final Map<String, int[]> resolution = new ConcurrentHashMap<>();

	TestClient(String name, PeerConnectionFactory factory) {
		this.name = name;
		this.factory = factory;
	}

	void connect(String url) throws Exception {
		ws = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create(url), new WebSocket.Listener() {
			@Override
			public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
				partial.append(data);
				if (last) {
					String text = partial.toString();
					partial.setLength(0);
					signaling.execute(() -> onMessage(text));
				}
				socket.request(1);
				return null;
			}
		}).get(5, TimeUnit.SECONDS);
		on("offer", this::onOffer);
		on("trickle", this::onTrickle);
	}

	void on(String method, Consumer<JsonNode> listener) {
		listeners.put(method, listener);
	}

	private void onMessage(String text) {
		try {
			JsonNode msg = JSON.readTree(text);
			if (msg.has("id") && !msg.get("id").isNull()) {
				CompletableFuture<JsonNode> f = pending.remove(msg.get("id").asInt());
				if (f != null) {
					if (msg.path("ok").asBoolean()) {
						f.complete(msg.get("data"));
					}
					else {
						f.completeExceptionally(new RuntimeException(msg.get("error").toString()));
					}
				}
				return;
			}
			notifications.add(msg);
			Consumer<JsonNode> l = listeners.get(msg.path("method").asText());
			if (l != null) {
				l.accept(msg.get("data"));
			}
		}
		catch (Exception e) {
			e.printStackTrace();
		}
	}

	CompletableFuture<JsonNode> request(String method, Object data) {
		int id = ids.incrementAndGet();
		CompletableFuture<JsonNode> f = new CompletableFuture<>();
		pending.put(id, f);
		ObjectNode msg = JSON.createObjectNode();
		msg.put("id", id);
		msg.put("method", method);
		msg.set("data", JSON.valueToTree(data));
		synchronized (this) {
			ws.sendText(msg.toString(), true).join();
		}
		return f.orTimeout(15, TimeUnit.SECONDS);
	}

	JsonNode call(String method, Object data) throws Exception {
		try {
			return request(method, data).get(20, TimeUnit.SECONDS);
		}
		catch (ExecutionException e) {
			throw (Exception) e.getCause();
		}
	}

	JsonNode join(String room, Map<String, Object> extra) throws Exception {
		Map<String, Object> d = new HashMap<>(extra);
		d.put("room", room);
		d.put("name", name);
		JsonNode r = call("join", d);
		peerId = r.get("peerId").asText();
		return r;
	}

	// ---- publishing ----

	void publish(String codec, boolean video, boolean audio) throws Exception {
		pub = factory.createPeerConnection(new RTCConfiguration(), new Observer("publisher"));
		if (video) {
			videoSource = new CustomVideoSource();
			pub.addTrack(factory.createVideoTrack(name + "-v", videoSource), List.of(name));
		}
		if (audio) {
			audioSource = new CustomAudioSource();
			pub.addTrack(factory.createAudioTrack(name + "-a", audioSource), List.of(name));
		}
		for (RTCRtpTransceiver t : pub.getTransceivers()) {
			if (t.getSender().getTrack() instanceof VideoTrack && codec != null) {
				t.setCodecPreferences(factory.getRtpSenderCapabilities(MediaType.VIDEO).getCodecs().stream()
						.filter(c -> c.getName().equalsIgnoreCase(codec) || c.getName().equalsIgnoreCase("rtx"))
						.collect(Collectors.toList()));
			}
		}
		RTCSessionDescription offer = Rtc.createOffer(pub, new RTCOfferOptions()).get(5, TimeUnit.SECONDS);
		Rtc.setLocal(pub, offer).get(5, TimeUnit.SECONDS);
		Map<String, String> tracks = new HashMap<>();
		for (RTCRtpTransceiver t : pub.getTransceivers()) {
			tracks.put(t.getMid(), t.getSender().getTrack() instanceof AudioTrack ? "mic" : "camera");
		}
		JsonNode answer = call("publish", Map.of("sdp", offer.sdp, "tracks", tracks));
		Rtc.setRemote(pub, new RTCSessionDescription(RTCSdpType.ANSWER, answer.get("sdp").asText())).get(5, TimeUnit.SECONDS);
		for (RTCRtpSender s : pub.getSenders()) {
			if (s.getTrack() instanceof VideoTrack) {
				RTCRtpSendParameters p = s.getParameters();
				p.degradationPreference = RTCDegradationPreference.MAINTAIN_RESOLUTION;
				if (maxBitrateKbps != null && p.encodings != null && !p.encodings.isEmpty()) {
					p.encodings.get(0).maxBitrate = maxBitrateKbps * 1000;
				}
				s.setParameters(p);
			}
		}
		startPump();
	}

	private void startPump() {
		pump = Executors.newScheduledThreadPool(1);
		if (videoSource != null) {
			int width = frameWidth;
			pump.scheduleAtFixedRate(() -> {
				NativeI420Buffer b = NativeI420Buffer.allocate(width, frameHeight);
				ByteBuffer y = b.getDataY();
				if (noise) {
					long seed = System.nanoTime() | 1;
					for (ByteBuffer plane : new ByteBuffer[] {y, b.getDataU(), b.getDataV()}) {
						for (int i = 0; i < plane.capacity(); i++) {
							seed ^= seed << 13;
							seed ^= seed >>> 17;
							seed ^= seed << 5;
							plane.put(i, (byte) seed);
						}
					}
				}
				else {
					byte v = (byte) (System.nanoTime() >> 22);
					for (int i = 0; i < y.capacity(); i++) {
						y.put(i, (byte) (v + (i % width)));
					}
					for (ByteBuffer c : new ByteBuffer[] {b.getDataU(), b.getDataV()}) {
						for (int i = 0; i < c.capacity(); i++) {
							c.put(i, (byte) 128);
						}
					}
				}
				VideoFrame f = new VideoFrame(b, System.nanoTime());
				videoSource.pushFrame(f);
				f.release();
			}, 0, Math.max(10, 1000 / Math.max(1, fps)), TimeUnit.MILLISECONDS);
		}
		if (audioSource != null) {
			byte[] pcm = new byte[480 * 2];
			int[] phase = {0};
			pump.scheduleAtFixedRate(() -> {
				for (int i = 0; i < 480; i++) {
					short s = (short) (Math.sin((phase[0]++) / 8.0) * 12000);
					pcm[2 * i] = (byte) s;
					pcm[2 * i + 1] = (byte) (s >> 8);
				}
				audioSource.pushAudio(pcm, 16, 48000, 1, 480);
			}, 0, 10, TimeUnit.MILLISECONDS);
		}
	}

	// ---- subscribing ----

	private void onOffer(JsonNode data) {
		try {
			for (JsonNode t : data.get("tracks")) {
				midToTrack.put(t.get("mid").asText(), t.get("trackId").asText());
			}
			if (sub == null) {
				sub = factory.createPeerConnection(new RTCConfiguration(), new Observer("subscriber"));
			}
			Rtc.setRemote(sub, new RTCSessionDescription(RTCSdpType.OFFER, data.get("sdp").asText())).get(5, TimeUnit.SECONDS);
			if (answerAudioCodec != null) {
				List<RTCRtpCodecCapability> only = factory.getRtpReceiverCapabilities(MediaType.AUDIO).getCodecs().stream()
						.filter(c -> c.getName().equalsIgnoreCase(answerAudioCodec)
								|| c.getName().equalsIgnoreCase("telephone-event"))
						.collect(Collectors.toList());
				for (RTCRtpTransceiver t : sub.getTransceivers()) {
					if (t.getReceiver().getTrack() instanceof AudioTrack) {
						t.setCodecPreferences(only);
					}
				}
			}
			RTCSessionDescription answer = Rtc.createAnswer(sub).get(5, TimeUnit.SECONDS);
			Rtc.setLocal(sub, answer).get(5, TimeUnit.SECONDS);
			request("answer", Map.of("sdp", answer.sdp));
		}
		catch (Exception e) {
			e.printStackTrace();
		}
	}

	private void onTrickle(JsonNode data) {
		JsonNode c = data.get("candidate");
		RTCIceCandidate candidate = new RTCIceCandidate(c.get("sdpMid").asText(), c.get("sdpMLineIndex").asInt(),
				c.get("candidate").asText());
		RTCPeerConnection pc = "subscriber".equals(data.get("target").asText()) ? sub : pub;
		if (pc != null) {
			Rtc.addIceCandidate(pc, candidate).exceptionally(e -> null);
		}
	}

	int receivedFor(String trackId) {
		AtomicInteger n = received.get(trackId);
		return n == null ? 0 : n.get();
	}

	int[] resolutionOf(String trackId) {
		return resolution.get(trackId);
	}

	/** Waits until the track has received at least {@code count} more frames/samples than now. */
	boolean awaitMore(String trackId, int count, long timeoutMs) throws InterruptedException {
		int start = receivedFor(trackId);
		long end = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < end) {
			if (receivedFor(trackId) - start >= count) {
				return true;
			}
			Thread.sleep(50);
		}
		return false;
	}

	JsonNode awaitNotification(String method, long timeoutMs) throws InterruptedException {
		long end = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < end) {
			for (JsonNode n : notifications) {
				if (method.equals(n.path("method").asText())) {
					notifications.remove(n);
					return n.get("data");
				}
			}
			Thread.sleep(50);
		}
		return null;
	}

	@Override
	public void close() {
		if (pump != null) {
			pump.shutdownNow();
		}
		try {
			ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(2, TimeUnit.SECONDS);
		}
		catch (Exception ignored) {
		}
		if (pub != null) {
			pub.close();
		}
		if (sub != null) {
			sub.close();
		}
		signaling.shutdownNow();
	}

	private final class Observer implements PeerConnectionObserver {
		final String target;

		Observer(String target) {
			this.target = target;
		}

		@Override
		public void onIceCandidate(RTCIceCandidate c) {
			signaling.execute(() -> request("trickle", Map.of("target", target, "candidate",
					Map.of("candidate", c.sdp, "sdpMid", c.sdpMid, "sdpMLineIndex", c.sdpMLineIndex))));
		}

		@Override
		public void onTrack(RTCRtpTransceiver transceiver) {
			String mid = transceiver.getMid();
			var track = transceiver.getReceiver().getTrack();
			if (track instanceof VideoTrack v) {
				v.addSink(frame -> {
					String id = midToTrack.get(mid);
					if (id != null) {
						received.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
						resolution.put(id, new int[] {frame.buffer.getWidth(), frame.buffer.getHeight()});
					}
				});
			}
			else if (track instanceof AudioTrack a) {
				a.addSink((data, bits, rate, channels, frames) -> {
					String id = midToTrack.get(mid);
					if (id != null) {
						received.computeIfAbsent(id, k -> new AtomicInteger()).addAndGet(frames);
					}
				});
			}
		}

		@Override
		public void onAddStream(MediaStream stream) {
		}
	}
}
