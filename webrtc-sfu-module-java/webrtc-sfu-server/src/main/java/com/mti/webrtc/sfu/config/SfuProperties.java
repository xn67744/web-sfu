package com.mti.webrtc.sfu.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@ConfigurationProperties(prefix = "sfu")
public class SfuProperties {

	private final Ice ice = new Ice();
	private final Codecs codecs = new Codecs();
	private final Publisher publisher = new Publisher();
	private final Subscriber subscriber = new Subscriber();
	private final Forwarding forwarding = new Forwarding();
	private final Session session = new Session();
	private final Speaker speaker = new Speaker();
	private final Recording recording = new Recording();
	private final Ingest ingest = new Ingest();
	private final Motion motion = new Motion();
	private final Auth auth = new Auth();
	private final Translation translation = new Translation();
	private final Reconstruction reconstruction = new Reconstruction();

	public Ice getIce() {
		return ice;
	}

	public Codecs getCodecs() {
		return codecs;
	}

	public Publisher getPublisher() {
		return publisher;
	}

	public Subscriber getSubscriber() {
		return subscriber;
	}

	public Forwarding getForwarding() {
		return forwarding;
	}

	public Session getSession() {
		return session;
	}

	public Speaker getSpeaker() {
		return speaker;
	}

	public Recording getRecording() {
		return recording;
	}

	public Ingest getIngest() {
		return ingest;
	}

	public Motion getMotion() {
		return motion;
	}

	public Auth getAuth() {
		return auth;
	}

	public Reconstruction getReconstruction() {
		return reconstruction;
	}

	public Translation getTranslation() {
		return translation;
	}

	public static class IceServer {
		private List<String> urls = new ArrayList<>();
		private String username;
		private String credential;

		public List<String> getUrls() {
			return urls;
		}

		public void setUrls(List<String> urls) {
			this.urls = urls;
		}

		public String getUsername() {
			return username;
		}

		public void setUsername(String username) {
			this.username = username;
		}

		public String getCredential() {
			return credential;
		}

		public void setCredential(String credential) {
			this.credential = credential;
		}
	}

	public static class Ice {
		/** ICE servers used by the server-side peer connections. */
		private List<IceServer> servers = new ArrayList<>();
		/** ICE servers handed to clients on join; falls back to {@link #servers} when empty. */
		private List<IceServer> clientServers = new ArrayList<>();
		private int minPort;
		private int maxPort;
		/** Public address that replaces private host candidate addresses (1:1 NAT, cloud VMs). */
		private String announcedIp;
		private boolean disableTcp;
		private boolean enableIpv6;

		public List<IceServer> getServers() {
			return servers;
		}

		public void setServers(List<IceServer> servers) {
			this.servers = servers;
		}

		public List<IceServer> getClientServers() {
			return clientServers;
		}

		public void setClientServers(List<IceServer> clientServers) {
			this.clientServers = clientServers;
		}

		public int getMinPort() {
			return minPort;
		}

		public void setMinPort(int minPort) {
			this.minPort = minPort;
		}

		public int getMaxPort() {
			return maxPort;
		}

		public void setMaxPort(int maxPort) {
			this.maxPort = maxPort;
		}

		public String getAnnouncedIp() {
			return announcedIp;
		}

		public void setAnnouncedIp(String announcedIp) {
			this.announcedIp = announcedIp;
		}

		public boolean isDisableTcp() {
			return disableTcp;
		}

		public void setDisableTcp(boolean disableTcp) {
			this.disableTcp = disableTcp;
		}

		public boolean isEnableIpv6() {
			return enableIpv6;
		}

		public void setEnableIpv6(boolean enableIpv6) {
			this.enableIpv6 = enableIpv6;
		}
	}

	public static class Codecs {
		/** Video codecs accepted from publishers, in order of preference. */
		private List<String> video = new ArrayList<>(List.of("VP8", "H264", "AV1"));
		/**
		 * Audio codecs offered to subscribers, in order of preference. The publisher's codec is moved to the front
		 * so matching subscribers are forwarded; the rest are fallbacks the slot transcodes into (for example a SIP
		 * peer that only accepts PCMU).
		 */
		private List<String> audio = new ArrayList<>(List.of("opus", "PCMU", "PCMA", "G722"));
		private boolean hardwareAcceleration;
		private Map<String, String> fieldTrials = new LinkedHashMap<>();

		public List<String> getVideo() {
			return video;
		}

		public void setVideo(List<String> video) {
			this.video = video;
		}

		public List<String> getAudio() {
			return audio;
		}

		public void setAudio(List<String> audio) {
			this.audio = audio;
		}

		public boolean isHardwareAcceleration() {
			return hardwareAcceleration;
		}

		public void setHardwareAcceleration(boolean hardwareAcceleration) {
			this.hardwareAcceleration = hardwareAcceleration;
		}

		public Map<String, String> getFieldTrials() {
			return fieldTrials;
		}

		public void setFieldTrials(Map<String, String> fieldTrials) {
			this.fieldTrials = fieldTrials;
		}
	}

	public static class Publisher {
		/** Upper bound for each published video track, signalled to the client with b=AS (0 = unlimited). */
		private int maxVideoBitrateKbps = 2500;
		private int maxAudioBitrateKbps = 0;
		private int maxTracksPerPeer = 8;

		public int getMaxVideoBitrateKbps() {
			return maxVideoBitrateKbps;
		}

		public void setMaxVideoBitrateKbps(int maxVideoBitrateKbps) {
			this.maxVideoBitrateKbps = maxVideoBitrateKbps;
		}

		public int getMaxAudioBitrateKbps() {
			return maxAudioBitrateKbps;
		}

		public void setMaxAudioBitrateKbps(int maxAudioBitrateKbps) {
			this.maxAudioBitrateKbps = maxAudioBitrateKbps;
		}

		public int getMaxTracksPerPeer() {
			return maxTracksPerPeer;
		}

		public void setMaxTracksPerPeer(int maxTracksPerPeer) {
			this.maxTracksPerPeer = maxTracksPerPeer;
		}
	}

	public static class Subscriber {
		private boolean autoSubscribe = true;
		private Duration negotiationTimeout = Duration.ofSeconds(10);
		/**
		 * Switch a congested subscriber from forwarding to a server-side transcode at a lower bitrate, and back
		 * once its link recovers.
		 */
		private boolean adaptiveTranscode = true;
		private int transcodeMinBitrateKbps = 150;
		/** Seconds of sustained congestion before stepping down, and of headroom before stepping back up. */
		private int downgradeAfterSeconds = 4;
		private int upgradeAfterSeconds = 12;

		public boolean isAutoSubscribe() {
			return autoSubscribe;
		}

		public void setAutoSubscribe(boolean autoSubscribe) {
			this.autoSubscribe = autoSubscribe;
		}

		public Duration getNegotiationTimeout() {
			return negotiationTimeout;
		}

		public void setNegotiationTimeout(Duration negotiationTimeout) {
			this.negotiationTimeout = negotiationTimeout;
		}

		public boolean isAdaptiveTranscode() {
			return adaptiveTranscode;
		}

		public void setAdaptiveTranscode(boolean adaptiveTranscode) {
			this.adaptiveTranscode = adaptiveTranscode;
		}

		public int getTranscodeMinBitrateKbps() {
			return transcodeMinBitrateKbps;
		}

		public void setTranscodeMinBitrateKbps(int transcodeMinBitrateKbps) {
			this.transcodeMinBitrateKbps = transcodeMinBitrateKbps;
		}

		public int getDowngradeAfterSeconds() {
			return downgradeAfterSeconds;
		}

		public void setDowngradeAfterSeconds(int downgradeAfterSeconds) {
			this.downgradeAfterSeconds = downgradeAfterSeconds;
		}

		public int getUpgradeAfterSeconds() {
			return upgradeAfterSeconds;
		}

		public void setUpgradeAfterSeconds(int upgradeAfterSeconds) {
			this.upgradeAfterSeconds = upgradeAfterSeconds;
		}
	}

	public static class Forwarding {
		/** Minimum spacing of key frame requests sent to one publisher track. */
		private Duration keyFrameMinInterval = Duration.ofMillis(500);

		public Duration getKeyFrameMinInterval() {
			return keyFrameMinInterval;
		}

		public void setKeyFrameMinInterval(Duration keyFrameMinInterval) {
			this.keyFrameMinInterval = keyFrameMinInterval;
		}
	}

	public static class Session {
		/** WebSocket sessions without any message (including ping) for this long are closed. */
		private Duration idleTimeout = Duration.ofSeconds(45);
		/** A peer connection that stays DISCONNECTED this long is treated as failed. */
		private Duration disconnectTimeout = Duration.ofSeconds(10);
		private int maxPeersPerRoom = 100;
		private int maxRooms = 1000;

		public Duration getIdleTimeout() {
			return idleTimeout;
		}

		public void setIdleTimeout(Duration idleTimeout) {
			this.idleTimeout = idleTimeout;
		}

		public Duration getDisconnectTimeout() {
			return disconnectTimeout;
		}

		public void setDisconnectTimeout(Duration disconnectTimeout) {
			this.disconnectTimeout = disconnectTimeout;
		}

		public int getMaxPeersPerRoom() {
			return maxPeersPerRoom;
		}

		public void setMaxPeersPerRoom(int maxPeersPerRoom) {
			this.maxPeersPerRoom = maxPeersPerRoom;
		}

		public int getMaxRooms() {
			return maxRooms;
		}

		public void setMaxRooms(int maxRooms) {
			this.maxRooms = maxRooms;
		}
	}

	public static class Speaker {
		private boolean enabled = true;
		private Duration interval = Duration.ofMillis(300);
		/** Audio level in -dBov (0 loudest, 127 silence); quieter tracks are ignored. */
		private int threshold = 50;
		/** Minimum time a speaker stays active before another one may take over. */
		private Duration hold = Duration.ofMillis(1500);

		public boolean isEnabled() {
			return enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}

		public Duration getInterval() {
			return interval;
		}

		public void setInterval(Duration interval) {
			this.interval = interval;
		}

		public int getThreshold() {
			return threshold;
		}

		public void setThreshold(int threshold) {
			this.threshold = threshold;
		}

		public Duration getHold() {
			return hold;
		}

		public void setHold(Duration hold) {
			this.hold = hold;
		}
	}

	public static class Recording {
		private String dir = "recordings";
		/** Container: mkv (any codec), webm (VP8/VP9/AV1 + Opus) or mp4 (no VP8; falls back to mkv). */
		private String format = "mkv";

		public String getDir() {
			return dir;
		}

		public void setDir(String dir) {
			this.dir = dir;
		}

		public String getFormat() {
			return format;
		}

		public void setFormat(String format) {
			this.format = format;
		}
	}

	public static class Ingest {
		private Duration openTimeout = Duration.ofSeconds(10);
		private boolean hardwareDecoding;
		/** Codec the ingested media is encoded with once, before being forwarded; defaults to the first video codec. */
		private String videoCodec;
		/** Local directory that file ingest paths are resolved against; URLs (rtsp://, http://) are passed through. */
		private String mediaDir = "media";
		/**
		 * Optional path to a system FFmpeg binary (e.g. {@code ffmpeg} on PATH, or an absolute path). When set it
		 * is used as a fallback when the bundled FFmpeg cannot open a network source: {@code rtmp://} is remuxed,
		 * anything else (MPEG-4 Part 2 / MJPEG cameras, lossy RTSP) is transcoded to H.264/AAC HLS.
		 * Empty = only the codecs/protocols of webrtc-java-media work.
		 */
		private String ffmpegPath = "";

		/**
		 * Send {@code rtsp://} ingest through the external FFmpeg relay first instead of always burning the open
		 * timeout on a bundled decoder that may not support the camera's codec. HTTP/HLS sources are unaffected.
		 */
		private boolean preferFfmpeg;

		/** RTSP transport used by the external relay: {@code tcp} survives packet loss, {@code udp}/{@code auto}. */
		private String rtspTransport = "tcp";

		/**
		 * How the external relay hands the stream to the bundled decoder: {@code auto} (default) probes what this
		 * host accepts and falls back to the other format when one turns out to be unusable; {@code ts} writes
		 * MPEG-TS into a FIFO (needs {@code mkfifo} plus the mpegts demuxer, which the bundle ships);
		 * {@code hls} writes an HLS playlist (needs an HLS demuxer, which the current bundle does not ship).
		 */
		private String relayFormat = "auto";

		public Duration getOpenTimeout() {
			return openTimeout;
		}

		public void setOpenTimeout(Duration openTimeout) {
			this.openTimeout = openTimeout;
		}

		public boolean isHardwareDecoding() {
			return hardwareDecoding;
		}

		public void setHardwareDecoding(boolean hardwareDecoding) {
			this.hardwareDecoding = hardwareDecoding;
		}

		public String getVideoCodec() {
			return videoCodec;
		}

		public void setVideoCodec(String videoCodec) {
			this.videoCodec = videoCodec;
		}

		public String getMediaDir() {
			return mediaDir;
		}

		public void setMediaDir(String mediaDir) {
			this.mediaDir = mediaDir;
		}

		public String getFfmpegPath() {
			return ffmpegPath;
		}

		public void setFfmpegPath(String ffmpegPath) {
			this.ffmpegPath = ffmpegPath;
		}

		public boolean isPreferFfmpeg() {
			return preferFfmpeg;
		}

		public void setPreferFfmpeg(boolean preferFfmpeg) {
			this.preferFfmpeg = preferFfmpeg;
		}

		public String getRtspTransport() {
			return rtspTransport;
		}

		public void setRtspTransport(String rtspTransport) {
			this.rtspTransport = rtspTransport;
		}

		public String getRelayFormat() {
			return relayFormat;
		}

		public void setRelayFormat(String relayFormat) {
			this.relayFormat = relayFormat;
		}
	}

	public static class Motion {
		private boolean enabled;
		/** Frames analysed per second per track. */
		private double sampleFps = 2;
		/** Mean absolute luma difference (0-255) on the downscaled grid that counts as motion. */
		private double threshold = 12;
		private Duration cooldown = Duration.ofSeconds(5);

		public boolean isEnabled() {
			return enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}

		public double getSampleFps() {
			return sampleFps;
		}

		public void setSampleFps(double sampleFps) {
			this.sampleFps = sampleFps;
		}

		public double getThreshold() {
			return threshold;
		}

		public void setThreshold(double threshold) {
			this.threshold = threshold;
		}

		public Duration getCooldown() {
			return cooldown;
		}

		public void setCooldown(Duration cooldown) {
			this.cooldown = cooldown;
		}
	}

	public static class Auth {
		/** HMAC secret for join tokens; authentication is off when empty. */
		private String secret = "";
		/** Key required in the X-Api-Key header for the admin REST API; open when empty. */
		private String apiKey = "";
		private Duration tokenTtl = Duration.ofHours(12);

		public String getSecret() {
			return secret;
		}

		public void setSecret(String secret) {
			this.secret = secret;
		}

		public String getApiKey() {
			return apiKey;
		}

		public void setApiKey(String apiKey) {
			this.apiKey = apiKey;
		}

		public Duration getTokenTtl() {
			return tokenTtl;
		}

		public void setTokenTtl(Duration tokenTtl) {
			this.tokenTtl = tokenTtl;
		}
	}

	/** Real-time 3D reconstruction. The GPU pipeline and its WHIP publisher live in the sidecar process. */
	public static class Reconstruction {
		private boolean enabled = true;
		/** REST base URL of recon-sidecar, e.g. http://127.0.0.1:9200. */
		private String sidecarUrl = "http://127.0.0.1:9200";
		/** Static bearer token for the sidecar; when blank the SFU mints one from sfu.auth.secret. */
		private String token = "";
		/** Max sessions kept alive per SFU instance (one GPU session each). */
		private int maxSessions = 4;
		/** REST timeout in milliseconds. */
		private int timeoutMs = 8000;
		/** Automatically pin the 3D track in the stage when it appears. */
		private boolean autoPin = true;

		public boolean isEnabled() {
			return enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}

		public String getSidecarUrl() {
			return sidecarUrl;
		}

		public void setSidecarUrl(String sidecarUrl) {
			this.sidecarUrl = sidecarUrl;
		}

		public String getToken() {
			return token;
		}

		public void setToken(String token) {
			this.token = token;
		}

		public int getMaxSessions() {
			return maxSessions;
		}

		public void setMaxSessions(int maxSessions) {
			this.maxSessions = maxSessions;
		}

		public int getTimeoutMs() {
			return timeoutMs;
		}

		public void setTimeoutMs(int timeoutMs) {
			this.timeoutMs = timeoutMs;
		}

		public boolean isAutoPin() {
			return autoPin;
		}

		public void setAutoPin(boolean autoPin) {
			this.autoPin = autoPin;
		}
	}

	/** Real-time speech translation. The GPU pipeline runs in the sidecar process. */
	public static class Translation {
		private boolean enabled = true;
		/** WebSocket of tools/speech-translate (one socket per listener/speaker pair). */
		private String sidecarUrl = "ws://127.0.0.1:9108/v1/stream";
		/**
		 * PCM chunk forwarded to the sidecar. Shorter is snappier and costs more WebSocket traffic:
		 * every chunk is a fixed delay, so 200 ms removes half of the old 400 ms.
		 */
		private int chunkMs = 200;

		public boolean isEnabled() {
			return enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}

		public String getSidecarUrl() {
			return sidecarUrl;
		}

		public void setSidecarUrl(String sidecarUrl) {
			this.sidecarUrl = sidecarUrl;
		}

		public int getChunkMs() {
			return chunkMs;
		}

		public void setChunkMs(int chunkMs) {
			this.chunkMs = chunkMs;
		}
	}
}
