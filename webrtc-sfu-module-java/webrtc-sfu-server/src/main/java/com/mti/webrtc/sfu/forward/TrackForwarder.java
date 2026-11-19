package com.mti.webrtc.sfu.forward;

import com.mti.webrtc.sfu.rtc.MediaKind;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.AudioTrackSink;
import dev.onvoid.webrtc.media.audio.CustomAudioSource;
import dev.onvoid.webrtc.media.video.CustomVideoSource;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrack;
import dev.onvoid.webrtc.media.video.VideoTrackSink;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * One published track. Installed as the encoded frame transformer of the publisher's receiver, it hands every
 * encoded frame to the send slots of all subscribers without decoding or re-encoding it. The frame then continues
 * to the server-side decoder, which feeds recording, snapshots, analysis and transcoding slots.
 * <p>
 * {@link #transform} runs on the receiver's dedicated transform thread; everything it touches is either immutable,
 * volatile or a concurrent collection.
 */
public final class TrackForwarder implements RTCEncodedFrameTransformer {

	private final String trackId;
	private final String peerId;
	private final MediaKind kind;
	private final RTCRtpTransceiver transceiver;
	private final RTCRtpReceiver receiver;
	private final MediaStreamTrack track;
	private final String mid;
	private final long keyFrameMinIntervalNs;
	private final long createdAt = System.currentTimeMillis();
	private final List<SendSlot> slots = new CopyOnWriteArrayList<>();

	private volatile String source;
	private volatile String codec;
	private volatile Map<String, String> fmtp = Map.of();
	private volatile boolean muted;
	private volatile boolean closed;
	private volatile int width;
	private volatile int height;
	private volatile int temporalLayers = 1;
	private volatile int audioLevel = 127;
	private volatile long audioLevelAtNs;
	private volatile long bitrateBps;

	private final LongAdder frames = new LongAdder();
	private final LongAdder bytes = new LongAdder();
	private final LongAdder keyFrames = new LongAdder();
	private final LongAdder keyFrameRequests = new LongAdder();
	private final AtomicLong lastKeyFrameRequestNs = new AtomicLong();
	private long lastBytes;
	private long lastSampleNs = System.nanoTime();

	private final PeerConnectionFactory factory;
	private final Object relayLock = new Object();
	private CustomVideoSource relaySource;
	private VideoTrack relayTrack;
	private VideoTrackSink relaySink;
	private CustomAudioSource relayAudioSource;
	private AudioTrack relayAudioTrack;
	private AudioTrackSink relayAudioSink;
	private int relayUsers;

	public TrackForwarder(String trackId, String peerId, MediaKind kind, String source, RTCRtpTransceiver transceiver,
			long keyFrameMinIntervalMs, PeerConnectionFactory factory) {
		this.factory = factory;
		this.trackId = trackId;
		this.peerId = peerId;
		this.kind = kind;
		this.source = source;
		this.transceiver = transceiver;
		this.receiver = transceiver.getReceiver();
		this.track = receiver.getTrack();
		this.mid = transceiver.getMid();
		this.keyFrameMinIntervalNs = keyFrameMinIntervalMs * 1_000_000L;
		readNegotiatedCodec();
	}

	public void start() {
		receiver.setTransform(this);
	}

	/** The codec the publisher sends is the first media codec of the answer the server gave it. */
	private void readNegotiatedCodec() {
		RTCRtpParameters params = receiver.getParameters();
		if (params == null || params.codecs == null) {
			return;
		}
		for (RTCRtpCodecParameters c : params.codecs) {
			if (c.codecName == null || WebRtcEngine.isAuxiliaryCodec(c.codecName)) {
				continue;
			}
			String lower = c.codecName.toLowerCase();
			if (lower.equals("telephone-event") || lower.equals("cn")) {
				continue;
			}
			codec = c.codecName;
			fmtp = c.parameters == null ? Map.of() : Map.copyOf(c.parameters);
			return;
		}
	}

	@Override
	public void transform(RTCEncodedFrame frame) {
		if (closed) {
			return;
		}
		frames.increment();
		bytes.add(frame.getSize());

		if (frame instanceof RTCEncodedVideoFrame vf) {
			boolean key = vf.isKeyFrame();
			if (key) {
				keyFrames.increment();
				if (vf.getWidth() > 0) {
					width = vf.getWidth();
					height = vf.getHeight();
				}
			}
			int tl = vf.getTemporalIndex();
			if (tl >= temporalLayers) {
				temporalLayers = tl + 1;
			}
			updateCodecFromMime(frame.getMimeType());
			if (muted || slots.isEmpty() || width == 0) {
				return;
			}
			ByteBuffer data = frame.getData();
			long ts = frame.getTimestamp();
			for (SendSlot slot : slots) {
				slot.onVideoFrame(this, data, ts, key, width, height, tl);
			}
		}
		else if (frame instanceof RTCEncodedAudioFrame af) {
			updateCodecFromMime(frame.getMimeType());
			int level = af.getAudioLevel();
			if (level >= 0 && level <= 127) {
				audioLevel = level;
				audioLevelAtNs = System.nanoTime();
			}
			if (muted || slots.isEmpty()) {
				return;
			}
			ByteBuffer data = frame.getData();
			long ts = frame.getTimestamp();
			Integer lvl = level >= 0 && level <= 127 ? level : null;
			for (SendSlot slot : slots) {
				slot.onAudioFrame(this, data, ts, lvl);
			}
		}
	}

	private void updateCodecFromMime(String mime) {
		if (mime == null) {
			return;
		}
		int i = mime.indexOf('/');
		String name = i >= 0 ? mime.substring(i + 1) : mime;
		String current = codec;
		if (current == null || !current.equalsIgnoreCase(name)) {
			codec = name;
		}
	}

	/** Asks the publisher for a key frame, at most once per configured interval. */
	public void requestKeyFrame() {
		requestKeyFrame(false);
	}

	public void requestKeyFrame(boolean force) {
		if (closed || kind != MediaKind.VIDEO) {
			return;
		}
		long now = System.nanoTime();
		long last = lastKeyFrameRequestNs.get();
		if (!force && now - last < keyFrameMinIntervalNs) {
			return;
		}
		if (lastKeyFrameRequestNs.compareAndSet(last, now)) {
			keyFrameRequests.increment();
			receiver.requestKeyFrame();
		}
	}

	/** Called once per second by the owning room to refresh the bitrate estimate. */
	public void sampleBitrate() {
		long now = System.nanoTime();
		long total = bytes.sum();
		long dt = now - lastSampleNs;
		if (dt > 0) {
			bitrateBps = (total - lastBytes) * 8L * 1_000_000_000L / dt;
		}
		lastBytes = total;
		lastSampleNs = now;
	}

	public void addSlot(SendSlot slot) {
		if (!slots.contains(slot)) {
			slots.add(slot);
		}
	}

	public void removeSlot(SendSlot slot) {
		slots.remove(slot);
	}

	public List<SendSlot> slots() {
		return slots;
	}

	public void setMuted(boolean muted) {
		boolean wasMuted = this.muted;
		this.muted = muted;
		if (wasMuted && !muted) {
			for (SendSlot slot : slots) {
				slot.requireKeyFrame();
			}
			requestKeyFrame(true);
		}
	}

	/**
	 * The track transcoding slots send, released again with {@link #releaseTranscodeTrack}. Remote tracks are not
	 * handed to the encoder directly. Video is restamped, because a remote capture time makes OpenH264 skip frames.
	 * Audio is copied into a local source: a remote track attached to another peer connection does not drive that
	 * connection's encoder, so a SIP leg negotiated as PCMU stays silent.
	 * <p>
	 * The relay sink takes no lock: the track's broadcaster holds its own lock while delivering a frame and while
	 * removing a sink, so once {@code removeSink} returns the sink is never called again.
	 */
	public MediaStreamTrack acquireTranscodeTrack() {
		if (kind == MediaKind.AUDIO && track instanceof AudioTrack remote) {
			return acquireAudioRelay(remote);
		}
		if (kind != MediaKind.VIDEO || !(track instanceof VideoTrack remote)) {
			return track;
		}
		synchronized (relayLock) {
			if (closed) {
				return null;
			}
			if (relayTrack == null) {
				CustomVideoSource src = new CustomVideoSource();
				relaySource = src;
				relayTrack = factory.createVideoTrack(trackId + "-relay", src);
				relaySink = frame -> {
					if (!muted) {
						src.pushFrame(new VideoFrame(frame.buffer, frame.rotation, System.nanoTime()));
					}
				};
				remote.addSink(relaySink);
			}
			relayUsers++;
			return relayTrack;
		}
	}

	private MediaStreamTrack acquireAudioRelay(AudioTrack remote) {
		synchronized (relayLock) {
			if (closed) {
				return null;
			}
			if (relayAudioTrack == null) {
				CustomAudioSource src = new CustomAudioSource();
				relayAudioSource = src;
				relayAudioTrack = factory.createAudioTrack(trackId + "-relay", src);
				relayAudioSink = (data, bits, rate, channels, frames) -> {
					if (!muted && data != null && data.length > 0 && frames > 0) {
						src.pushAudio(Arrays.copyOf(data, data.length), bits, rate, channels, frames);
					}
				};
				remote.addSink(relayAudioSink);
			}
			relayUsers++;
			return relayAudioTrack;
		}
	}

	/** Called after the slot removed the transcode track from its sender. */
	public void releaseTranscodeTrack() {
		synchronized (relayLock) {
			if (relayUsers > 0 && --relayUsers == 0) {
				stopRelay();
				disposeRelayTrack();
			}
		}
	}

	private void stopRelay() {
		if (relaySink != null && track instanceof VideoTrack remote) {
			try {
				remote.removeSink(relaySink);
			}
			catch (Throwable ignored) {
				// The publisher connection already released its track.
			}
		}
		if (relayAudioSink != null && track instanceof AudioTrack remote) {
			try {
				remote.removeSink(relayAudioSink);
			}
			catch (Throwable ignored) {
				// The publisher connection already released its track.
			}
		}
		relaySink = null;
		relaySource = null;
		relayAudioSink = null;
		relayAudioSource = null;
	}

	private void disposeRelayTrack() {
		if (relayTrack != null) {
			try {
				relayTrack.dispose();
			}
			catch (Throwable ignored) {
				// Still referenced by a sender; it is freed with that connection.
			}
			relayTrack = null;
		}
		if (relayAudioTrack != null) {
			try {
				relayAudioTrack.dispose();
			}
			catch (Throwable ignored) {
				// Still referenced by a sender; it is freed with that connection.
			}
			relayAudioTrack = null;
		}
	}

	public void close() {
		closed = true;
		slots.clear();
		synchronized (relayLock) {
			stopRelay();
			if (relayUsers == 0) {
				disposeRelayTrack();
			}
		}
	}

	public boolean isClosed() {
		return closed;
	}

	public boolean codecMatches(String other) {
		String c = codec;
		return c != null && c.equalsIgnoreCase(other);
	}

	/**
	 * Media stream id handed to subscribers.
	 * Camera + mic share one stream (lip sync). Screen and cinema use their own ids so a peer can keep
	 * microphone audio while also publishing movie/screen audio (HTMLMediaElement / client mixers keep
	 * one audio track per MediaStream otherwise).
	 */
	public String streamId() {
		String s = source;
		if (s != null && s.startsWith("screen")) {
			return peerId + "-screen";
		}
		if (s != null && s.startsWith("cinema")) {
			return peerId + "-cinema";
		}
		return peerId;
	}

	/** Current audio level in -dBov, or 127 (silence) if no level arrived recently. */
	public int recentAudioLevel(long maxAgeNs) {
		return System.nanoTime() - audioLevelAtNs <= maxAgeNs ? audioLevel : 127;
	}

	public String trackId() {
		return trackId;
	}

	public String peerId() {
		return peerId;
	}

	public MediaKind kind() {
		return kind;
	}

	public String source() {
		return source;
	}

	public void setSource(String source) {
		if (source != null) {
			this.source = source;
		}
	}

	public String codec() {
		return codec;
	}

	/** The codec this track actually carries, when the receiver parameter list is not the answer's choice. */
	public void setCodec(String codec) {
		if (codec != null && !codec.isBlank()) {
			this.codec = codec;
		}
	}

	public Map<String, String> fmtp() {
		return fmtp;
	}

	public String mid() {
		return mid;
	}

	public RTCRtpTransceiver transceiver() {
		return transceiver;
	}

	public RTCRtpReceiver receiver() {
		return receiver;
	}

	public MediaStreamTrack track() {
		return track;
	}

	public boolean isMuted() {
		return muted;
	}

	public int width() {
		return width;
	}

	public int height() {
		return height;
	}

	public int temporalLayers() {
		return temporalLayers;
	}

	public long bitrateBps() {
		return bitrateBps;
	}

	public Map<String, Object> describe() {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("trackId", trackId);
		m.put("peerId", peerId);
		m.put("kind", kind.id());
		m.put("source", source);
		m.put("codec", codec);
		m.put("muted", muted);
		m.put("streamId", streamId());
		if (kind == MediaKind.VIDEO && width > 0) {
			m.put("width", width);
			m.put("height", height);
		}
		return m;
	}

	public Map<String, Object> stats() {
		Map<String, Object> m = describe();
		m.put("bitrateBps", bitrateBps);
		m.put("frames", frames.sum());
		m.put("bytes", bytes.sum());
		m.put("subscribers", slots.size());
		m.put("createdAt", createdAt);
		if (kind == MediaKind.VIDEO) {
			m.put("keyFrames", keyFrames.sum());
			m.put("keyFrameRequests", keyFrameRequests.sum());
			m.put("temporalLayers", temporalLayers);
		}
		else {
			m.put("audioLevel", recentAudioLevel(1_000_000_000L));
		}
		return m;
	}
}
