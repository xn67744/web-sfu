package com.mti.webrtc.sfu.media;

import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.room.*;
import com.mti.webrtc.sfu.rtc.Rtc;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.MediaType;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.player.MediaFileSource;
import dev.onvoid.webrtc.media.player.MediaInfo;
import dev.onvoid.webrtc.media.player.MediaPlayerListener;
import dev.onvoid.webrtc.media.video.VideoTrack;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Brings files and network streams (RTSP cameras, RTMP/HTTP/HLS ...) into a room. The source is decoded once,
 * encoded once by an in-process sender connection and enters the room through an ordinary publisher session, so
 * subscribers, recording and analysis treat it like any other participant.
 */
@Service
public class IngestService {

	private static final Logger LOG = LoggerFactory.getLogger(IngestService.class);

	private final RoomManager manager;
	private final WebRtcEngine engine;
	private final SfuProperties props;
	private final Map<String, Ingest> active = new ConcurrentHashMap<>();

	public IngestService(RoomManager manager, SfuProperties props) {
		this.manager = manager;
		this.engine = manager.engine();
		this.props = props;
	}

	/** Makes a wrong/missing application-prod.yml visible at startup instead of on the first failed pull. */
	@PostConstruct
	void logConfig() {
		String ffmpeg = ffmpegPath();
		LOG.info("Ingest config: ffmpeg-path={} ({}), prefer-ffmpeg={}, rtsp-transport={}, open-timeout={}",
				ffmpeg == null ? "\"\"" : ffmpeg,
				ffmpeg == null ? "disabled" : (FfmpegHlsRelay.isAvailable(ffmpeg) ? "runnable" : "NOT RUNNABLE"),
				props.getIngest().isPreferFfmpeg(), props.getIngest().getRtspTransport(),
				props.getIngest().getOpenTimeout());
	}

	public CompletableFuture<Map<String, Object>> start(String roomId, String url, String name, boolean loop) {
		if (url == null || url.isBlank()) {
			return CompletableFuture.failedFuture(SfuException.badRequest("url is required"));
		}
		return CompletableFuture.supplyAsync(() -> open(url), engine.workers())
				.thenCompose(opened -> {
					try {
						return connect(roomId, url, name, loop, opened);
					}
					catch (RuntimeException e) {
						try {
							opened.source().close();
						}
						catch (Throwable ignore) {
							// ignore
						}
						closeQuietly(opened.relay());
						throw e;
					}
				});
	}

	/** Opened media plus the optional external FFmpeg→HLS relay that must be closed with the ingest. */
	private record Opened(MediaFileSource source, AutoCloseable relay) {
	}

	private Opened open(String url) {
		String ffmpeg = ffmpegPath();
		StringBuilder relayError = new StringBuilder();
		boolean relayTried = false;
		if (ffmpeg != null && isRtsp(url) && props.getIngest().isPreferFfmpeg()) {
			Opened relayed = openViaFfmpeg(url, relayMode(url), ffmpeg, relayError);
			if (relayed != null) {
				return relayed;
			}
			relayTried = true;
		}
		List<String> candidates = openCandidates(url);
		Exception last = null;
		for (String candidate : candidates) {
			try {
				return openOne(candidate, candidate.equals(url) ? null : candidate);
			}
			catch (SfuException e) {
				last = e;
			}
			catch (Exception e) {
				last = e;
				LOG.warn("Ingest open failed for {}: {}", candidate, e.toString());
			}
		}
		// Only retry the relay when it has not already been tried: each attempt spends the stream's session.
		if (ffmpeg != null && !relayTried) {
			Opened viaFfmpeg = openViaFfmpeg(url, relayMode(url), ffmpeg, relayError);
			if (viaFfmpeg != null) {
				return viaFfmpeg;
			}
		}
		throw new SfuException("INGEST", describeFailure(url, last, ffmpeg, candidates, relayError.toString()));
	}

	private String ffmpegPath() {
		String path = props.getIngest().getFfmpegPath();
		return path == null || path.isBlank() ? null : path.trim();
	}

	private static boolean isNetwork(String url) {
		return url != null && url.contains("://");
	}

	private static boolean isRtsp(String url) {
		return url != null && url.toLowerCase(Locale.ROOT).startsWith("rtsp");
	}

	/** RTMP has to be remuxed (no protocol in the bundle); everything else may need real transcoding. */
	private static FfmpegHlsRelay.Mode relayMode(String url) {
		return isRtmp(url) ? FfmpegHlsRelay.Mode.REMUX : FfmpegHlsRelay.Mode.TRANSCODE;
	}

	private String describeFailure(String url, Exception last, String ffmpeg, List<String> candidates,
			String relayError) {
		String detail = last == null ? "unknown error" : String.valueOf(last.getMessage());
		String lower = detail.toLowerCase(Locale.ROOT);
		StringBuilder sb = new StringBuilder("cannot open ").append(url).append(": ").append(detail);
		if (lower.contains("decoder") || lower.contains("pixel format") || lower.contains("sample format")
				|| lower.contains("codec")) {
			sb.append("。内置 FFmpeg 只有 WebRTC 需要的解码器，MPEG-4 Part2 / MJPEG 摄像机常见此错；"
					+ "请把摄像机主/子码流改为 H.264，或设置 sfu.ingest.ffmpeg-path 让其自动转码");
		}
		else if (lower.contains("5xx") || lower.contains("500") || lower.contains("server error")) {
			sb.append("。摄像机拒绝了 RTSP 请求（5XX）：多为会话数已满、openUrl 令牌失效或通道号不存在，"
					+ "先用 VLC/ffplay 确认该 URL 可播");
		}
		else if (lower.contains("timed out") || lower.contains("timeout")) {
			sb.append("。拉流超时：检查摄像机 RTSP 端口与网络；UDP 丢包严重时走外部 FFmpeg 并设置 "
					+ "sfu.ingest.rtsp-transport=tcp");
		}
		if (isNetwork(url)) {
			if (ffmpeg == null) {
				sb.append("；未配置 sfu.ingest.ffmpeg-path，无法回退到外部 FFmpeg 转码");
			}
			else if (relayError == null || relayError.isEmpty()) {
				sb.append("；外部 FFmpeg 未执行");
			}
			else {
				String relayed = relayError.length() > 260 ? relayError.substring(0, 260) + "…" : relayError;
				sb.append("；外部 FFmpeg 也失败: ").append(relayed);
			}
		}
		if (isRtmp(url)) {
			sb.append("；已尝试: ").append(candidates);
		}
		return sb.toString();
	}

	private Opened openOne(String candidate, String viaLabel) throws Exception {
		String resolved = resolve(candidate);
		MediaFileSource source = new MediaFileSource(resolved, props.getIngest().getOpenTimeout(),
				props.getIngest().isHardwareDecoding());
		MediaInfo info;
		try {
			info = source.getInfo();
			if (!info.hasVideo() && !info.hasAudio()) {
				throw new SfuException("INGEST", "no audio or video in " + candidate);
			}
		}
		catch (Exception e) {
			// A half-open RTSP session still uses one of the camera's slots; release it before the next attempt,
			// otherwise retries end in "Server returned 5XX" (too many sessions).
			try {
				source.close();
			}
			catch (Throwable ignore) {
				// ignore
			}
			throw e;
		}
		if (viaLabel != null) {
			LOG.info("Ingest opened via {}: {}", viaLabel, info);
		}
		else {
			LOG.info("Ingest opened {}: {}", candidate, info);
		}
		return new Opened(source, null);
	}

	private Opened openViaFfmpeg(String url, FfmpegHlsRelay.Mode mode, String ffmpeg, StringBuilder errorOut) {
		if (!FfmpegHlsRelay.isAvailable(ffmpeg)) {
			LOG.warn("sfu.ingest.ffmpeg-path={} is set but not runnable", ffmpeg);
			errorOut.append("外部 FFmpeg 不可执行: ").append(ffmpeg);
			return null;
		}
		Duration timeout = mode == FfmpegHlsRelay.Mode.TRANSCODE
				? props.getIngest().getOpenTimeout().plusSeconds(10) : props.getIngest().getOpenTimeout();
		for (String transport : transports(url)) {
			FfmpegHlsRelay relay = null;
			try {
				relay = FfmpegHlsRelay.start(ffmpeg, url, timeout, mode, transport);
				MediaFileSource source = new MediaFileSource(relay.playlist().toAbsolutePath().toString(),
						props.getIngest().getOpenTimeout(), props.getIngest().isHardwareDecoding());
				MediaInfo info = source.getInfo();
				if (!info.hasVideo() && !info.hasAudio()) {
					source.close();
					relay.close();
					throw new SfuException("INGEST", "ffmpeg HLS has no audio/video for " + url);
				}
				LOG.info("Ingest opened {} via external ffmpeg ({}): {}", url, mode, info);
				return new Opened(source, relay);
			}
			catch (Exception e) {
				if (relay != null) {
					relay.close();
				}
				String label = transport.isEmpty() ? "auto" : transport;
				LOG.warn("FFmpeg {} relay failed for {} (transport={}): {}", mode, url, label, e.getMessage());
				if (errorOut.length() > 0) {
					errorOut.append("；");
				}
				errorOut.append("transport=").append(label).append(": ").append(e.getMessage());
			}
		}
		return null;
	}

	/**
	 * TCP survives packet loss on the way to a camera, but some RTSP servers or NAT forwards only accept UDP,
	 * so the other transport is tried once before giving up.
	 */
	private List<String> transports(String url) {
		if (!isRtsp(url)) {
			return List.of("");
		}
		String configured = props.getIngest().getRtspTransport();
		String value = configured == null ? "" : configured.trim().toLowerCase(Locale.ROOT);
		if ("tcp".equals(value)) {
			return List.of("tcp", "udp");
		}
		if ("udp".equals(value)) {
			return List.of("udp", "tcp");
		}
		return List.of("");
	}

	/**
	 * Bundled FFmpeg in webrtc-java-media often has no RTMP protocol. Prefer the original URL, then common
	 * HTTP-FLV / HLS rewrites used by many CDN live demos.
	 */
	static List<String> openCandidates(String url) {
		String trimmed = url == null ? "" : url.trim();
		List<String> out = new ArrayList<>();
		out.add(trimmed);
		if (!isRtmp(trimmed)) {
			return out;
		}
		String path = trimmed.replaceFirst("(?i)^rtmps?://", "");
		if (path.endsWith("/")) {
			path = path.substring(0, path.length() - 1);
		}
		out.add("http://" + path + ".flv");
		out.add("https://" + path + ".flv");
		out.add("http://" + path + ".m3u8");
		out.add("https://" + path + ".m3u8");
		return out;
	}

	private static boolean isRtmp(String url) {
		if (url == null) {
			return false;
		}
		String lower = url.toLowerCase(Locale.ROOT);
		return lower.startsWith("rtmp://") || lower.startsWith("rtmps://");
	}

	private String resolve(String url) {
		if (url.contains("://")) {
			return url;
		}
		Path p = Paths.get(url);
		if (!p.isAbsolute()) {
			p = Paths.get(props.getIngest().getMediaDir()).resolve(p);
		}
		return p.toAbsolutePath().normalize().toString();
	}

	private static void closeQuietly(AutoCloseable c) {
		if (c == null) {
			return;
		}
		try {
			c.close();
		}
		catch (Exception e) {
			LOG.debug("close {}: {}", c, e.toString());
		}
	}

	private CompletableFuture<Map<String, Object>> connect(String roomId, String url, String name, boolean loop,
			Opened opened) {
		MediaFileSource source = opened.source();
		String peerId = "ingest-" + RoomManager.newId();
		Ingest ingest = new Ingest(peerId, url, source, loop, opened.relay());
		Peer peer = manager.join(roomId, peerId, name == null ? url : name, PeerKind.INGEST, ingest,
				Map.of("url", url), false);
		ingest.peer = peer;
		peer.addResource(ingest);
		active.put(peerId, ingest);

		MediaInfo info = source.getInfo();
		Map<String, String> sources = new HashMap<>();
		RTCPeerConnection pc = engine.createPeerConnection(ingest);
		ingest.pc = pc;
		if (info.hasVideo()) {
			ingest.videoTrack = engine.factory().createVideoTrack("ingest-video-" + peerId, source.getVideoSource());
			pc.addTrack(ingest.videoTrack, List.of(peerId));
		}
		if (info.hasAudio()) {
			ingest.audioTrack = engine.factory().createAudioTrack("ingest-audio-" + peerId, source.getAudioSource());
			pc.addTrack(ingest.audioTrack, List.of(peerId));
		}
		String codec = props.getIngest().getVideoCodec() != null ? props.getIngest().getVideoCodec()
				: props.getCodecs().getVideo().get(0);
		for (RTCRtpTransceiver t : pc.getTransceivers()) {
			if (t.getSender().getTrack() instanceof VideoTrack) {
				t.setCodecPreferences(engine.factory().getRtpSenderCapabilities(MediaType.VIDEO).getCodecs().stream()
						.filter(c -> c.getName().equalsIgnoreCase(codec) || c.getName().equalsIgnoreCase("rtx"))
						.collect(Collectors.toList()));
			}
		}
		int maxBps = Math.max(500, props.getPublisher().getMaxVideoBitrateKbps()) * 1000;
		pc.setBitrate(300_000, Math.min(1_500_000, maxBps), maxBps);

		return Rtc.createOffer(pc, new RTCOfferOptions())
				.thenCompose(offer -> Rtc.setLocal(pc, offer).thenApply(v -> offer))
				.thenCompose(offer -> {
					for (RTCRtpTransceiver t : pc.getTransceivers()) {
						sources.put(t.getMid(), t.getSender().getTrack() instanceof AudioTrack ? "mic" : "camera");
					}
					CompletableFuture<String> answer = new CompletableFuture<>();
					peer.executor().execute(() -> peer.publisher().handleOffer(offer.sdp, sources).whenComplete((a, e) -> {
						if (e != null) {
							answer.completeExceptionally(e);
						}
						else {
							answer.complete(a);
						}
					}));
					return answer;
				})
				.thenCompose(answer -> Rtc.setRemote(pc, new RTCSessionDescription(RTCSdpType.ANSWER, answer)))
				.thenApply(v -> {
					source.setLooping(loop);
					source.setListener(ingest);
					source.play();
					LOG.info("Ingest {} playing {} into room {}", peerId, url, roomId);
					return ingest.describe();
				})
				.whenComplete((v, e) -> {
					if (e != null) {
						LOG.warn("Ingest {} failed: {}", url, e.getMessage());
						manager.leave(peer, "ingest failed");
					}
				});
	}

	public void stop(String peerId) {
		Ingest ingest = active.get(peerId);
		if (ingest == null) {
			throw SfuException.notFound("ingest not found: " + peerId);
		}
		manager.leave(ingest.peer, "ingest stopped");
	}

	public List<Map<String, Object>> list() {
		return active.values().stream().map(Ingest::describe).toList();
	}

	/**
	 * The in-process sender side: transport of the server-side peer (its publisher candidates go straight into
	 * the sender connection), observer of the sender connection and player listener.
	 */
	private final class Ingest implements PeerTransport, PeerConnectionObserver, MediaPlayerListener, AutoCloseable {
		final String peerId;
		final String url;
		final MediaFileSource source;
		final boolean loop;
		final AutoCloseable relay;
		final long startedAt = System.currentTimeMillis();
		volatile Peer peer;
		volatile RTCPeerConnection pc;
		VideoTrack videoTrack;
		AudioTrack audioTrack;
		volatile boolean closed;

		Ingest(String peerId, String url, MediaFileSource source, boolean loop, AutoCloseable relay) {
			this.peerId = peerId;
			this.url = url;
			this.source = source;
			this.loop = loop;
			this.relay = relay;
		}

		@Override
		public void send(String method, Object data) {
			if (!"trickle".equals(method) || pc == null || closed) {
				return;
			}
			@SuppressWarnings("unchecked")
			Map<String, Object> m = (Map<String, Object>) data;
			@SuppressWarnings("unchecked")
			Map<String, Object> c = (Map<String, Object>) m.get("candidate");
			Rtc.addIceCandidate(pc, new RTCIceCandidate((String) c.get("sdpMid"), (Integer) c.get("sdpMLineIndex"),
					(String) c.get("candidate"))).exceptionally(e -> null);
		}

		@Override
		public void close(String reason) {
		}

		@Override
		public void onIceCandidate(RTCIceCandidate candidate) {
			Peer p = peer;
			if (p != null) {
				p.executor().execute(() -> p.publisher().addCandidate(candidate));
			}
		}

		@Override
		public void onConnectionChange(RTCPeerConnectionState state) {
			if (state == RTCPeerConnectionState.FAILED && peer != null) {
				manager.leave(peer, "ingest connection failed");
			}
		}

		@Override
		public void onAddStream(MediaStream stream) {
		}

		@Override
		public void onEndOfStream() {
			if (!loop && peer != null) {
				LOG.info("Ingest {} reached end of {}", peerId, url);
				engine.scheduler().schedule(() -> manager.leave(peer, "end of stream"), 500, TimeUnit.MILLISECONDS);
			}
		}

		@Override
		public void onError(String message) {
			LOG.warn("Ingest {} error: {}", peerId, message);
			if (peer != null) {
				engine.scheduler().execute(() -> manager.leave(peer, "ingest error"));
			}
		}

		@Override
		public void close() {
			if (closed) {
				return;
			}
			closed = true;
			active.remove(peerId);
			try {
				source.close();
			}
			catch (Throwable t) {
				LOG.debug("Ingest source close failed: {}", t.toString());
			}
			closeQuietly(relay);
			if (pc != null) {
				// Senders keep a native reference to their track; release it or the track cannot be disposed.
				for (RTCRtpSender sender : pc.getSenders()) {
					try {
						pc.removeTrack(sender);
					}
					catch (Throwable t) {
						LOG.debug("Ingest removeTrack failed: {}", t.toString());
					}
				}
				pc.close();
			}
			dispose(videoTrack);
			dispose(audioTrack);
			LOG.info("Ingest {} stopped", peerId);
		}

		private void dispose(MediaStreamTrack track) {
			if (track == null) {
				return;
			}
			try {
				track.dispose();
			}
			catch (Throwable t) {
				LOG.debug("Ingest track dispose failed: {}", t.toString());
			}
		}

		Map<String, Object> describe() {
			Map<String, Object> m = new LinkedHashMap<>();
			m.put("peerId", peerId);
			m.put("roomId", peer == null ? null : peer.room().id());
			m.put("url", url);
			m.put("loop", loop);
			m.put("startedAt", startedAt);
			m.put("state", String.valueOf(source.getState()));
			MediaInfo info = source.getInfo();
			if (info != null) {
				m.put("durationUs", info.getDurationUs());
				m.put("video", info.hasVideo() ? info.getVideoCodec() + " " + info.getVideoWidth() + "x" + info.getVideoHeight() : null);
				m.put("audio", info.hasAudio() ? info.getAudioCodec() + " " + info.getSampleRate() + "Hz" : null);
			}
			return m;
		}
	}
}
