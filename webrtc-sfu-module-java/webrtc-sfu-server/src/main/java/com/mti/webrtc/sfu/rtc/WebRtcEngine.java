package com.mti.webrtc.sfu.rtc;

import com.mti.webrtc.sfu.config.SfuProperties;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaType;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.CustomAudioSource;
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule;
import dev.onvoid.webrtc.media.video.codec.HardwareVideoDecoderFactory;
import dev.onvoid.webrtc.media.video.codec.HardwareVideoEncoderFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Owns the single {@link PeerConnectionFactory} of the server. Every peer connection, forwarded track and media
 * source must come from this factory: tracks can only be attached to peer connections of the factory that created
 * them, and a factory runs its own signaling/worker/network threads, so one factory per connection (as in the 1.x
 * server) multiplies threads and breaks forwarding between connections.
 */
@Component
public class WebRtcEngine implements DisposableBean {

	private static final Logger LOG = LoggerFactory.getLogger(WebRtcEngine.class);

	private static final Set<String> AUXILIARY_CODECS = Set.of("rtx", "red", "ulpfec", "flexfec-03");

	private final SfuProperties props;
	private final HeadlessAudioDeviceModule audioModule;
	private final PeerConnectionFactory factory;
	private final CustomAudioSource bootstrapAudioSource;
	private final AudioTrack bootstrapAudioTrack;
	private final ExecutorService workers;
	private final ScheduledExecutorService scheduler;
	private final boolean hardwareCodecs;

	public WebRtcEngine(SfuProperties props) {
		this.props = props;

		// No sound card is used. Playout still has to run: it is the clock that pulls decoded audio out of
		// remote tracks, which audio sinks (recording/analysis) and audio transcoding depend on.
		audioModule = new HeadlessAudioDeviceModule();
		audioModule.initPlayout();
		audioModule.startPlayout();

		PeerConnectionFactory.Builder builder = PeerConnectionFactory.builder().setAudioDeviceModule(audioModule);
		if (!props.getCodecs().getFieldTrials().isEmpty()) {
			builder.setFieldTrials(props.getCodecs().getFieldTrials());
		}
		boolean hw = false;
		if (props.getCodecs().isHardwareAcceleration()) {
			try {
				builder.setVideoEncoderFactory(new HardwareVideoEncoderFactory());
				builder.setVideoDecoderFactory(new HardwareVideoDecoderFactory());
				hw = true;
			}
			catch (Throwable t) {
				LOG.warn("Hardware video codecs unavailable, using software codecs: {}", t.toString());
			}
		}
		hardwareCodecs = hw;
		factory = builder.build();

		// A factory commits to one audio input mode on first use. The server only feeds audio from remote
		// tracks and custom sources, so commit to the custom mode up front.
		bootstrapAudioSource = new CustomAudioSource();
		bootstrapAudioTrack = factory.createAudioTrack("bootstrap-audio", bootstrapAudioSource);

		int threads = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
		workers = Executors.newFixedThreadPool(threads, named("sfu-worker"));
		scheduler = Executors.newScheduledThreadPool(2, named("sfu-timer"));

		LOG.info("WebRTC engine ready: video send codecs {}, hardware codecs {}",
				codecNames(MediaType.VIDEO, true), hardwareCodecs);
	}

	public PeerConnectionFactory factory() {
		return factory;
	}

	public ExecutorService workers() {
		return workers;
	}

	public ScheduledExecutorService scheduler() {
		return scheduler;
	}

	public SerialExecutor newSerialExecutor(String name) {
		return new SerialExecutor(workers, name);
	}

	public boolean isHardwareCodecs() {
		return hardwareCodecs;
	}

	public RTCPeerConnection createPeerConnection(PeerConnectionObserver observer) {
		RTCPeerConnection pc = factory.createPeerConnection(rtcConfiguration(), observer);
		if (pc == null) {
			throw new IllegalStateException("Peer connection creation failed");
		}
		return pc;
	}

	public RTCConfiguration rtcConfiguration() {
		SfuProperties.Ice ice = props.getIce();
		RTCConfiguration config = new RTCConfiguration();
		config.iceServers = toRtcIceServers(ice.getServers());
		config.bundlePolicy = RTCBundlePolicy.MAX_BUNDLE;
		config.rtcpMuxPolicy = RTCRtcpMuxPolicy.REQUIRE;
		PortAllocatorConfig ports = new PortAllocatorConfig(ice.getMinPort(), ice.getMaxPort(), 0);
		ports.setDisableTcp(ice.isDisableTcp());
		ports.setEnableIpv6(ice.isEnableIpv6());
		config.portAllocatorConfig = ports;
		return config;
	}

	public List<SfuProperties.IceServer> clientIceServers() {
		List<SfuProperties.IceServer> client = props.getIce().getClientServers();
		return client.isEmpty() ? props.getIce().getServers() : client;
	}

	/**
	 * Codec preferences for a publisher's receiving video transceiver: the configured codecs in configured order,
	 * plus RTX for retransmissions.
	 */
	public List<RTCRtpCodecCapability> publisherVideoPreferences() {
		List<RTCRtpCodecCapability> caps = factory.getRtpReceiverCapabilities(MediaType.VIDEO).getCodecs();
		List<String> order = upper(props.getCodecs().getVideo());
		List<RTCRtpCodecCapability> result = caps.stream()
				.filter(c -> order.contains(c.getName().toUpperCase()))
				.sorted(Comparator.comparingInt(c -> order.indexOf(c.getName().toUpperCase())))
				.collect(Collectors.toCollection(ArrayList::new));
		caps.stream().filter(c -> c.getName().equalsIgnoreCase("rtx")).forEach(result::add);
		return result;
	}

	/**
	 * Codec preferences for a subscriber's sending video transceiver. The publisher's codec goes first so the
	 * browser picks it and frames can be forwarded untouched; the other configured codecs follow so the m-line is
	 * not rejected by a browser lacking that codec (the slot then transcodes).
	 */
	public List<RTCRtpCodecCapability> subscriberVideoPreferences(String codec, Map<String, String> fmtp) {
		List<RTCRtpCodecCapability> caps = factory.getRtpSenderCapabilities(MediaType.VIDEO).getCodecs();
		List<String> order = new ArrayList<>(upper(props.getCodecs().getVideo()));
		if (codec != null) {
			order.remove(codec.toUpperCase());
			order.add(0, codec.toUpperCase());
		}
		Comparator<RTCRtpCodecCapability> byOrder = Comparator.comparingInt(c -> order.indexOf(c.getName().toUpperCase()));
		Comparator<RTCRtpCodecCapability> byFmtp = Comparator.comparingInt(c -> -fmtpScore(c.getSDPFmtp(), fmtp));
		List<RTCRtpCodecCapability> result = caps.stream()
				.filter(c -> order.contains(c.getName().toUpperCase()))
				.sorted(byOrder.thenComparing(byFmtp))
				.collect(Collectors.toCollection(ArrayList::new));
		caps.stream().filter(c -> c.getName().equalsIgnoreCase("rtx")).forEach(result::add);
		return result;
	}

	/**
	 * Codec preferences for a sending audio transceiver. The publisher's codec goes first so a matching peer can be
	 * forwarded; the configured fallbacks (opus, PCMU, PCMA, G722) follow so a peer that only speaks one of them
	 * still negotiates. The sender's parameters after the answer say which one was selected.
	 */
	public List<RTCRtpCodecCapability> subscriberAudioPreferences(String codec) {
		List<RTCRtpCodecCapability> caps = factory.getRtpSenderCapabilities(MediaType.AUDIO).getCodecs();
		List<String> order = new ArrayList<>(upper(props.getCodecs().getAudio()));
		if (codec != null) {
			order.remove(codec.toUpperCase());
			order.add(0, codec.toUpperCase());
		}
		List<RTCRtpCodecCapability> result = caps.stream()
				.filter(c -> order.contains(c.getName().toUpperCase()))
				.sorted(Comparator.comparingInt(c -> order.indexOf(c.getName().toUpperCase())))
				.collect(Collectors.toCollection(ArrayList::new));
		caps.stream().filter(c -> {
			String name = c.getName().toLowerCase();
			return name.equals("telephone-event") || name.equals("cn");
		}).forEach(result::add);
		return result;
	}

	/** Prefers H.264 entries with the publisher's profile and packetization mode. */
	private static int fmtpScore(Map<String, String> candidate, Map<String, String> wanted) {
		if (candidate == null || wanted == null) {
			return 0;
		}
		int score = 0;
		String mode = wanted.getOrDefault("packetization-mode", "1");
		if (mode.equals(candidate.getOrDefault("packetization-mode", "0"))) {
			score += 2;
		}
		String profile = wanted.get("profile-level-id");
		String cp = candidate.get("profile-level-id");
		if (profile != null && cp != null && profile.length() >= 4 && cp.length() >= 4
				&& profile.substring(0, 4).equalsIgnoreCase(cp.substring(0, 4))) {
			score += 1;
		}
		return score;
	}

	public static boolean isAuxiliaryCodec(String name) {
		return name != null && AUXILIARY_CODECS.contains(name.toLowerCase());
	}

	public List<String> codecNames(MediaType type, boolean send) {
		RTCRtpCapabilities caps = send ? factory.getRtpSenderCapabilities(type) : factory.getRtpReceiverCapabilities(type);
		return caps.getCodecs().stream().map(RTCRtpCodecCapability::getName)
				.filter(n -> !isAuxiliaryCodec(n)).distinct().collect(Collectors.toList());
	}

	public static List<RTCIceServer> toRtcIceServers(List<SfuProperties.IceServer> servers) {
		List<RTCIceServer> result = new ArrayList<>();
		for (SfuProperties.IceServer s : servers) {
			RTCIceServer server = new RTCIceServer();
			server.urls = new ArrayList<>(s.getUrls());
			server.username = s.getUsername();
			server.password = s.getCredential();
			result.add(server);
		}
		return result;
	}

	private static List<String> upper(List<String> names) {
		return names.stream().map(String::toUpperCase).collect(Collectors.toList());
	}

	private static ThreadFactory named(String prefix) {
		AtomicInteger n = new AtomicInteger();
		return r -> {
			Thread t = new Thread(r, prefix + "-" + n.incrementAndGet());
			t.setDaemon(true);
			return t;
		};
	}

	@Override
	public void destroy() {
		scheduler.shutdownNow();
		workers.shutdown();
		try {
			workers.awaitTermination(5, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		bootstrapAudioTrack.dispose();
		factory.dispose();
		audioModule.stopPlayout();
		audioModule.dispose();
		LOG.info("WebRTC engine stopped");
	}
}
