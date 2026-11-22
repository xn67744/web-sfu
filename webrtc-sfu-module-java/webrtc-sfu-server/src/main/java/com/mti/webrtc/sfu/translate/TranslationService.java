package com.mti.webrtc.sfu.translate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.room.Peer;
import com.mti.webrtc.sfu.room.Room;
import com.mti.webrtc.sfu.room.RoomEventListener;
import com.mti.webrtc.sfu.room.RoomManager;
import com.mti.webrtc.sfu.room.SfuException;
import com.mti.webrtc.sfu.rtc.MediaKind;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.AudioTrackSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Per-listener speech translation. Publisher audio is decoded to PCM, sent to the GPU sidecar, and the
 * synthesized speech is injected as a private subscriber track. The original encoded audio keeps forwarding.
 */
@Service
public class TranslationService implements RoomEventListener {

	private static final Logger LOG = LoggerFactory.getLogger(TranslationService.class);
	private static final int PLAY_BYTES_16K = 160 * 2;

	private final SfuProperties props;
	private final RoomManager rooms;
	private final ObjectMapper json;
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
	private final ScheduledExecutorService pace = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "sfu-translation");
		t.setDaemon(true);
		return t;
	});
	private final Map<String, Pipe> pipes = new ConcurrentHashMap<>();

	public TranslationService(SfuProperties props, RoomManager rooms, ObjectMapper json) {
		this.props = props;
		this.rooms = rooms;
		this.json = json;
		rooms.addListener(this);
	}

	public CompletableFuture<Map<String, Object>> set(Peer listener, String publisherPeerId, String sourceLang, String targetLang) {
		if (!props.getTranslation().isEnabled()) {
			return CompletableFuture.failedFuture(new SfuException("TRANSLATION", "translation is disabled"));
		}
		CompletableFuture<Map<String, Object>> done = new CompletableFuture<>();
		listener.executor().execute(() -> {
			try {
				if ("off".equals(sourceLang)) {
					stop(listener, publisherPeerId, true);
					done.complete(Map.of("enabled", false, "peerId", publisherPeerId));
					return;
				}
				String source = normalize(sourceLang);
				String target = targetLang == null || targetLang.isBlank() ? other(source) : normalize(targetLang);
				if (source.equals(target)) {
					throw SfuException.badRequest("source and target language must differ");
				}
				Peer publisher = listener.room().peer(publisherPeerId);
				if (publisher == null || publisher.isClosed()) {
					throw SfuException.notFound("peer not in the room: " + publisherPeerId);
				}
				if (publisher.id().equals(listener.id())) {
					throw SfuException.badRequest("cannot translate your own audio");
				}
				TrackForwarder audio = microphone(publisher);
				listener.subscriber().ensureTranslationTrack(publisherPeerId);
				String key = key(listener.id(), publisherPeerId);
				Pipe previous = pipes.remove(key);
				if (previous != null) {
					previous.close(false);
				}
				try {
					if (audio == null) {
						pipes.put(key, Pipe.pending(this, listener, publisherPeerId, source, target));
						done.complete(result(publisherPeerId, source, target, false));
						return;
					}
					Pipe pipe = Pipe.start(this, listener, publisher, audio, source, target);
					pipes.put(key, pipe);
					done.complete(result(publisherPeerId, source, target, true));
				}
				catch (Throwable openError) {
					listener.subscriber().closeTranslationTrack(publisherPeerId);
					throw openError;
				}
			}
			catch (Throwable t) {
				done.completeExceptionally(t);
			}
		});
		return done;
	}

	@Override
	public void onTrackPublished(Room room, TrackForwarder track) {
		if (track.kind() != MediaKind.AUDIO || !"mic".equals(track.source())) {
			return;
		}
		for (Pipe pipe : pipes.values()) {
			if (pipe.pending && pipe.publisherPeerId.equals(track.peerId())) {
				Peer listener = rooms.peer(pipe.listenerId);
				if (listener != null) {
					listener.executor().execute(() -> attachPending(pipe, track));
				}
			}
		}
	}

	@Override
	public void onPeerLeft(Room room, Peer peer) {
		List<Pipe> mine = new ArrayList<>();
		for (Pipe pipe : pipes.values()) {
			if (pipe.listenerId.equals(peer.id()) || pipe.publisherPeerId.equals(peer.id())) {
				mine.add(pipe);
			}
		}
		for (Pipe pipe : mine) {
			pipes.remove(key(pipe.listenerId, pipe.publisherPeerId), pipe);
			boolean listenerLeaving = pipe.listenerId.equals(peer.id());
			pipe.close(!listenerLeaving);
		}
	}

	private void attachPending(Pipe pending, TrackForwarder track) {
		String key = key(pending.listenerId, pending.publisherPeerId);
		if (pipes.get(key) != pending || !pending.pending) {
			return;
		}
		Peer listener = rooms.peer(pending.listenerId);
		Peer publisher = listener == null ? null : listener.room().peer(pending.publisherPeerId);
		if (listener == null || publisher == null) {
			return;
		}
		try {
			listener.subscriber().ensureTranslationTrack(pending.publisherPeerId);
			Pipe live = Pipe.start(this, listener, publisher, track, pending.sourceLang, pending.targetLang);
			pipes.put(key, live);
			pending.close(false);
			LOG.info("[{}] translation of {} started ({}→{})", listener.id(), pending.publisherPeerId,
					pending.sourceLang, pending.targetLang);
		}
		catch (Throwable t) {
			LOG.warn("[{}] translation attach failed: {}", pending.listenerId, t.toString());
		}
	}

	private void stop(Peer listener, String publisherPeerId, boolean dropTrack) {
		Pipe pipe = pipes.remove(key(listener.id(), publisherPeerId));
		if (pipe != null) {
			pipe.close(false);
		}
		if (dropTrack) {
			listener.subscriber().closeTranslationTrack(publisherPeerId);
		}
	}

	private static TrackForwarder microphone(Peer publisher) {
		TrackForwarder fallback = null;
		for (TrackForwarder f : publisher.publishedTracks()) {
			if (f.kind() != MediaKind.AUDIO || f.isClosed() || !(f.track() instanceof AudioTrack)) {
				continue;
			}
			if ("mic".equals(f.source())) {
				return f;
			}
			if (fallback == null && (f.source() == null || !f.source().startsWith("translation"))) {
				fallback = f;
			}
		}
		return fallback;
	}

	private static String normalize(String lang) {
		if (lang == null) {
			throw SfuException.badRequest("language required");
		}
		String v = lang.trim().toLowerCase();
		if (!v.equals("zh") && !v.equals("en")) {
			throw SfuException.badRequest("language must be zh or en");
		}
		return v;
	}

	private static String other(String lang) {
		return "zh".equals(lang) ? "en" : "zh";
	}

	private static String key(String listenerId, String publisherId) {
		return listenerId + "|" + publisherId;
	}

	private static Map<String, Object> result(String publisherPeerId, String source, String target, boolean live) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("enabled", true);
		m.put("peerId", publisherPeerId);
		m.put("sourceLang", source);
		m.put("targetLang", target);
		m.put("live", live);
		return m;
	}

	private final class Pipe implements AudioTrackSink {
		final String listenerId;
		final String publisherPeerId;
		final String sourceLang;
		final String targetLang;
		final boolean pending;
		private final Peer listener;
		private final AudioTrack captured;
		private final int chunkBytes;
		private final byte[] playSilence = new byte[480 * 2];
		private final Object playLock = new Object();
		private final java.util.concurrent.ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "sfu-translation-send");
			t.setDaemon(true);
			return t;
		});
		/** Stateful: the anti-alias filter has to be continuous from one callback to the next. */
		private final PcmAudio.Downsampler downsampler = new PcmAudio.Downsampler();
		private byte[] sendBuf = new byte[0];
		private byte[] playBuf = new byte[0];
		private WebSocket socket;
		private volatile boolean closed;
		private java.util.concurrent.ScheduledFuture<?> pacer;

		private Pipe(Peer listener, String publisherPeerId, String sourceLang, String targetLang, boolean pending,
				AudioTrack captured) {
			this.listener = listener;
			this.listenerId = listener.id();
			this.publisherPeerId = publisherPeerId;
			this.sourceLang = sourceLang;
			this.targetLang = targetLang;
			this.pending = pending;
			this.captured = captured;
			int ms = Math.max(200, props.getTranslation().getChunkMs());
			this.chunkBytes = 16000 * ms / 1000 * 2;
		}

		static Pipe pending(TranslationService owner, Peer listener, String publisherPeerId, String source, String target) {
			return owner.new Pipe(listener, publisherPeerId, source, target, true, null);
		}

		static Pipe start(TranslationService owner, Peer listener, Peer publisher, TrackForwarder audio,
				String source, String target) {
			Pipe pipe = owner.new Pipe(listener, publisher.id(), source, target, false, (AudioTrack) audio.track());
			pipe.open();
			return pipe;
		}

		void open() {
			String url = props.getTranslation().getSidecarUrl();
			try {
				socket = http.newWebSocketBuilder()
						.connectTimeout(Duration.ofSeconds(3))
						.buildAsync(URI.create(url), new SocketListener())
						.get(4, TimeUnit.SECONDS);
			}
			catch (Exception e) {
				throw new SfuException("TRANSLATION",
						"翻译服务未启动（" + url + "）。请先运行 tools/speech-translate");
			}
			String hello = "{\"type\":\"start\",\"source\":\"" + sourceLang + "\",\"target\":\"" + targetLang
					+ "\",\"rate\":16000}";
			socket.sendText(hello, true).join();
			captured.addSink(this);
			pacer = pace.scheduleAtFixedRate(this::pump, 10, 10, TimeUnit.MILLISECONDS);
			LOG.info("[{}] translating {} ({}→{}) via {}", listenerId, publisherPeerId, sourceLang, targetLang, url);
		}

		@Override
		public void onData(byte[] data, int bitsPerSample, int sampleRate, int channels, int frames) {
			if (closed) {
				return;
			}
			byte[] mono = downsampler.process(data, bitsPerSample, sampleRate, channels);
			if (mono.length == 0) {
				return;
			}
			byte[] chunk = null;
			synchronized (playLock) {
				sendBuf = concat(sendBuf, mono);
				if (sendBuf.length >= chunkBytes) {
					chunk = sendBuf;
					sendBuf = new byte[0];
				}
			}
			if (chunk != null) {
				byte[] payload = chunk;
				sender.execute(() -> {
					if (!closed && socket != null) {
						socket.sendBinary(ByteBuffer.wrap(payload), true).join();
					}
				});
			}
		}

		void pump() {
			if (closed || listener.isClosed()) {
				return;
			}
			byte[] frame16;
			synchronized (playLock) {
				if (playBuf.length < PLAY_BYTES_16K) {
					frame16 = null;
				}
				else {
					frame16 = new byte[PLAY_BYTES_16K];
					System.arraycopy(playBuf, 0, frame16, 0, PLAY_BYTES_16K);
					byte[] rest = new byte[playBuf.length - PLAY_BYTES_16K];
					System.arraycopy(playBuf, PLAY_BYTES_16K, rest, 0, rest.length);
					playBuf = rest;
				}
			}
			byte[] pcm48 = frame16 == null ? playSilence : PcmAudio.upsample16kTo48k(frame16);
			if (!listener.isClosed()) {
				listener.subscriber().pushTranslationPcm(publisherPeerId, pcm48);
			}
		}

		void onSidecarBinary(byte[] pcm16k) {
			if (closed || pcm16k.length == 0) {
				return;
			}
			synchronized (playLock) {
				playBuf = concat(playBuf, pcm16k);
				// Keep the buffer short so a slow sidecar cannot make the voice drift seconds behind
				// the caption. Dropping the oldest speech is visible as a skipped phrase; letting the
				// buffer grow is worse, the listener hears yesterday's sentence.
				int cap = PLAY_BYTES_16K * 150;
				int keep = PLAY_BYTES_16K * 100;
				if (playBuf.length > cap) {
					int drop = playBuf.length - keep;
					drop -= drop % PLAY_BYTES_16K;
					playBuf = java.util.Arrays.copyOfRange(playBuf, drop, playBuf.length);
					LOG.warn("[{}] translated audio lagging {} ms, dropped the oldest {} ms", listenerId,
							playBuf.length * 1000 / 32000, drop * 1000 / 32000);
				}
			}
		}

		void onSidecarText(String text) {
			try {
				JsonNode node = json.readTree(text);
				if (!"caption".equals(node.path("type").asText())) {
					return;
				}
				Map<String, Object> event = new LinkedHashMap<>();
				event.put("peerId", publisherPeerId);
				event.put("sourceLang", sourceLang);
				event.put("targetLang", targetLang);
				event.put("sourceText", node.path("sourceText").asText(""));
				event.put("text", node.path("text").asText(""));
				listener.send("translation", event);
			}
			catch (Exception e) {
				LOG.debug("translation caption ignored: {}", e.toString());
			}
		}

		void close(boolean dropTrack) {
			if (closed) {
				return;
			}
			closed = true;
			if (pacer != null) {
				pacer.cancel(false);
			}
			if (captured != null) {
				try {
					captured.removeSink(this);
				}
				catch (Throwable ignored) {
				}
			}
			sender.shutdown();
			if (socket != null) {
				try {
					socket.sendClose(WebSocket.NORMAL_CLOSURE, "stop").join();
				}
				catch (Exception ignored) {
				}
			}
			if (dropTrack) {
				Peer live = rooms.peer(listenerId);
				if (live != null && !live.isClosed()) {
					live.executor().execute(() -> {
						if (!live.isClosed()) {
							live.subscriber().closeTranslationTrack(publisherPeerId);
						}
					});
				}
			}
		}

		private final class SocketListener implements WebSocket.Listener {
			private final StringBuilder text = new StringBuilder();
			private final List<byte[]> bin = new ArrayList<>();

			@Override
			public void onOpen(WebSocket webSocket) {
				webSocket.request(1);
			}

			@Override
			public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
				text.append(data);
				if (last) {
					String msg = text.toString();
					text.setLength(0);
					onSidecarText(msg);
				}
				webSocket.request(1);
				return null;
			}

			@Override
			public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
				byte[] copy = new byte[data.remaining()];
				data.get(copy);
				bin.add(copy);
				if (last) {
					int n = 0;
					for (byte[] p : bin) {
						n += p.length;
					}
					byte[] all = new byte[n];
					int o = 0;
					for (byte[] p : bin) {
						System.arraycopy(p, 0, all, o, p.length);
						o += p.length;
					}
					bin.clear();
					onSidecarBinary(all);
				}
				webSocket.request(1);
				return null;
			}

			@Override
			public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
				LOG.info("[{}] translation sidecar closed: {} {}", listenerId, statusCode, reason);
				return null;
			}

			@Override
			public void onError(WebSocket webSocket, Throwable error) {
				LOG.warn("[{}] translation sidecar error: {}", listenerId, error.toString());
			}
		}
	}

	private static byte[] concat(byte[] a, byte[] b) {
		byte[] out = new byte[a.length + b.length];
		System.arraycopy(a, 0, out, 0, a.length);
		System.arraycopy(b, 0, out, a.length, b.length);
		return out;
	}
}
