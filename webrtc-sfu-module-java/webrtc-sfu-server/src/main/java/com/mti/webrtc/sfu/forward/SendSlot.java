package com.mti.webrtc.sfu.forward;

import com.mti.webrtc.sfu.rtc.MediaKind;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * One sending transceiver towards a subscriber, bound to at most one {@link TrackForwarder} at a time.
 * <p>
 * FORWARD mode injects the publisher's encoded frames through an encoded frame injector: no decoding, no
 * encoding, one copy per subscriber. TRANSCODE mode attaches the publisher's decoded remote track to the sender
 * instead, so the server encodes a dedicated stream with its own codec, bitrate, resolution and frame rate. A slot
 * switches between the two without renegotiation.
 * <p>
 * Frame callbacks arrive on publisher transform threads; mode changes happen on the subscriber's executor. The
 * injector is only used under {@link #lock}.
 */
public final class SendSlot {

	private static final Logger LOG = LoggerFactory.getLogger(SendSlot.class);

	public interface Owner {
		/** The forwarded codec no longer matches what this slot negotiated; re-evaluate the slot. */
		void onSlotCodecMismatch(SendSlot slot);
	}

	public enum Mode {
		FORWARD,
		TRANSCODE
	}

	private final RTCRtpTransceiver transceiver;
	private final RTCRtpSender sender;
	private final MediaKind kind;
	private final Owner owner;
	/**
	 * The owner attached a track before the offer and feeds it. The answer picks the codec; this slot must not
	 * replace that track or inject the publisher's original payload.
	 */
	private final boolean holdTrack;
	private final Object lock = new Object();

	private RTCEncodedVideoFrameInjector videoInjector;
	private RTCEncodedAudioFrameInjector audioInjector;
	/** An injector that ended when a track was attached; it must outlive that track on the sender. */
	private DisposableHolder retired;
	/** The forwarder whose transcode track this slot's sender carries. */
	private TrackForwarder transcodeFrom;

	private volatile TrackForwarder source;
	private volatile Mode mode = Mode.FORWARD;
	private volatile boolean ready;
	private volatile boolean paused;
	private volatile boolean awaitingKeyFrame = true;
	private volatile boolean closed;
	private volatile boolean mismatchReported;
	private volatile String negotiatedCodec;
	private volatile int payloadType = -1;
	/** Incremented on every attach, so a negotiation can tell whether it covered the current attachment. */
	private int attachSeq;
	private volatile int maxTemporalLayer = Integer.MAX_VALUE;
	private volatile int availableBitrate;
	private volatile int allocatedBitrate;

	private QualityRequest quality = QualityRequest.DEFAULT;
	/** Transcoding because the link could not carry the forwarded stream. */
	private boolean congestionTranscode;
	private Integer adaptiveBitrateBps;

	private final LongAdder forwardedFrames = new LongAdder();
	private final LongAdder forwardedBytes = new LongAdder();
	private final LongAdder skippedFrames = new LongAdder();

	public SendSlot(RTCRtpTransceiver transceiver, MediaKind kind, Owner owner) {
		this(transceiver, kind, owner, false);
	}

	public SendSlot(RTCRtpTransceiver transceiver, MediaKind kind, Owner owner, boolean holdTrack) {
		this.transceiver = transceiver;
		this.sender = transceiver.getSender();
		this.kind = kind;
		this.owner = owner;
		this.holdTrack = holdTrack;
		if (!holdTrack) {
			createInjector();
		}
	}

	private void createInjector() {
		if (kind == MediaKind.VIDEO) {
			videoInjector = sender.createEncodedVideoFrameInjector(new RTCEncodedVideoFrameInjectorObserver() {
				@Override
				public void onKeyFrameRequest() {
					TrackForwarder s = source;
					if (s != null) {
						s.requestKeyFrame();
					}
				}

				@Override
				public void onBitrateChange(int allocated, int available) {
					allocatedBitrate = allocated;
					availableBitrate = available;
				}
			});
		}
		else {
			audioInjector = sender.createEncodedAudioFrameInjector(null);
		}
	}

	// ---- frame path (publisher transform threads) ----

	void onVideoFrame(TrackForwarder src, ByteBuffer data, long rtpTimestamp, boolean key, int width, int height,
			int temporalIndex) {
		if (holdTrack || !ready || paused || mode != Mode.FORWARD || src != source) {
			return;
		}
		if (!src.codecMatches(negotiatedCodec)) {
			reportMismatch();
			return;
		}
		if (temporalIndex > maxTemporalLayer) {
			skippedFrames.increment();
			return;
		}
		if (awaitingKeyFrame) {
			if (!key) {
				skippedFrames.increment();
				src.requestKeyFrame();
				return;
			}
			awaitingKeyFrame = false;
		}
		synchronized (lock) {
			if (closed || videoInjector == null || mode != Mode.FORWARD) {
				return;
			}
			videoInjector.injectFrame(data.duplicate(), rtpTimestamp, key, width, height);
		}
		forwardedFrames.increment();
		forwardedBytes.add(data.remaining());
	}

	void onAudioFrame(TrackForwarder src, ByteBuffer data, long rtpTimestamp, Integer audioLevel) {
		if (holdTrack || !ready || paused || mode != Mode.FORWARD || src != source || payloadType < 0) {
			return;
		}
		if (!src.codecMatches(negotiatedCodec)) {
			reportMismatch();
			return;
		}
		synchronized (lock) {
			if (closed || audioInjector == null || mode != Mode.FORWARD) {
				return;
			}
			audioInjector.injectFrame(data.duplicate(), payloadType, rtpTimestamp, audioLevel, null);
		}
		forwardedFrames.increment();
		forwardedBytes.add(data.remaining());
	}

	private void reportMismatch() {
		if (!mismatchReported) {
			mismatchReported = true;
			owner.onSlotCodecMismatch(this);
		}
	}

	// ---- control path (subscriber executor) ----

	/** Binds the slot to a new source. It becomes active after the next negotiation ({@link #onNegotiated}). */
	public void attach(TrackForwarder forwarder, QualityRequest quality) {
		if (mode == Mode.TRANSCODE && !holdTrack) {
			switchToForward();
		}
		this.source = forwarder;
		this.attachSeq++;
		this.quality = quality == null ? QualityRequest.DEFAULT : quality;
		this.maxTemporalLayer = this.quality.maxTemporalLayer() == null ? Integer.MAX_VALUE : this.quality.maxTemporalLayer();
		this.ready = false;
		this.paused = false;
		this.congestionTranscode = false;
		this.adaptiveBitrateBps = null;
		this.mismatchReported = false;
		this.awaitingKeyFrame = true;
		forwarder.addSlot(this);
		// New subscribers (e.g. cinema play while peers already in room) need a keyframe or they
		// decode audio-only / black until the next natural IDR — often only after rejoin.
		if (forwarder.kind() == MediaKind.VIDEO) {
			forwarder.requestKeyFrame(true);
		}
	}

	public TrackForwarder detach() {
		TrackForwarder s = source;
		ready = false;
		if (s != null) {
			s.removeSlot(this);
		}
		if (mode == Mode.TRANSCODE && !holdTrack) {
			switchToForward();
		}
		source = null;
		return s;
	}

	/** Reads what the subscriber accepted and picks forwarding or transcoding accordingly. */
	public void onNegotiated() {
		String previous = negotiatedCodec;
		negotiatedCodec = null;
		payloadType = -1;
		RTCRtpSendParameters params = sender.getParameters();
		if (params != null && params.codecs != null) {
			for (RTCRtpCodecParameters c : params.codecs) {
				if (isMediaCodec(c.codecName)) {
					negotiatedCodec = c.codecName;
					payloadType = c.payloadType;
					break;
				}
			}
		}
		if (holdTrack) {
			if (!closed && (previous == null || !previous.equalsIgnoreCase(negotiatedCodec == null ? "" : negotiatedCodec))) {
				LOG.info("Slot {} negotiated {} payload {}, attached track kept", mid(), negotiatedCodec, payloadType);
			}
			activateEncoding();
			ready = source != null && !closed;
			return;
		}
		TrackForwarder s = source;
		if (s == null || closed) {
			return;
		}
		mismatchReported = false;
		reevaluate();
		ready = true;
		if (kind == MediaKind.VIDEO && awaitingKeyFrame && s != null) {
			s.requestKeyFrame(true);
		}
	}

	/** Telephone-event and comfort noise ride along; they are not the codec the sender encodes. */
	private static boolean isMediaCodec(String name) {
		if (name == null || WebRtcEngine.isAuxiliaryCodec(name)) {
			return false;
		}
		String n = name.toLowerCase();
		return !n.equals("telephone-event") && !n.equals("cn");
	}

	/** Chooses the mode from codec compatibility, the quality request and congestion state. */
	public void reevaluate() {
		if (holdTrack) {
			return;
		}
		TrackForwarder s = source;
		if (s == null || closed) {
			return;
		}
		boolean compatible = negotiatedCodec != null && s.codecMatches(negotiatedCodec);
		boolean transcode = !compatible || quality.needsTranscode() || congestionTranscode;
		if (quality.mode() == QualityRequest.Mode.FORWARD && compatible) {
			transcode = false;
		}
		if (transcode) {
			if (!compatible && mode == Mode.FORWARD) {
				LOG.info("Slot {} transcodes {} {} -> {}", mid(), s.trackId(), s.codec(), negotiatedCodec);
			}
			switchToTranscode();
			applyEncodingParameters();
		}
		else {
			switchToForward();
		}
		mismatchReported = false;
	}

	public void setQuality(QualityRequest quality) {
		this.quality = quality == null ? QualityRequest.DEFAULT : quality;
		this.maxTemporalLayer = this.quality.maxTemporalLayer() == null ? Integer.MAX_VALUE : this.quality.maxTemporalLayer();
		if (this.quality.mode() == QualityRequest.Mode.FORWARD) {
			congestionTranscode = false;
		}
		if (ready) {
			reevaluate();
		}
	}

	/** Congestion control: transcode this slot at the given bitrate (null returns to forwarding). */
	public void setCongestionBitrate(Integer bitrateBps) {
		if (bitrateBps == null) {
			congestionTranscode = false;
			adaptiveBitrateBps = null;
		}
		else {
			congestionTranscode = true;
			adaptiveBitrateBps = bitrateBps;
		}
		if (ready) {
			reevaluate();
		}
	}

	public void setMaxTemporalLayer(int layer) {
		this.maxTemporalLayer = layer;
	}

	private void activateEncoding() {
		RTCRtpSendParameters params = sender.getParameters();
		if (params == null || params.encodings == null || params.encodings.isEmpty()) {
			return;
		}
		params.encodings.get(0).active = true;
		try {
			sender.setParameters(params);
		}
		catch (Throwable t) {
			LOG.warn("Slot {} setParameters failed: {}", mid(), t.toString());
		}
	}

	private void switchToTranscode() {
		TrackForwarder s = source;
		if (mode == Mode.TRANSCODE || s == null) {
			return;
		}
		MediaStreamTrack track = s.acquireTranscodeTrack();
		if (track == null) {
			return;
		}
		synchronized (lock) {
			mode = Mode.TRANSCODE;
			retired = new DisposableHolder(videoInjector, audioInjector);
			videoInjector = null;
			audioInjector = null;
		}
		transcodeFrom = s;
		sender.replaceTrack(track);
	}

	private void releaseTranscodeTrack() {
		TrackForwarder from = transcodeFrom;
		transcodeFrom = null;
		if (from != null) {
			from.releaseTranscodeTrack();
		}
	}

	private void switchToForward() {
		if (mode == Mode.FORWARD) {
			return;
		}
		sender.replaceTrack(null);
		releaseTranscodeTrack();
		resetEncodingParameters();
		synchronized (lock) {
			if (retired != null) {
				retired.dispose();
				retired = null;
			}
			createInjector();
			awaitingKeyFrame = true;
			mode = Mode.FORWARD;
		}
		TrackForwarder s = source;
		if (s != null) {
			s.requestKeyFrame(true);
		}
	}

	private void applyEncodingParameters() {
		RTCRtpSendParameters params = sender.getParameters();
		if (params == null || params.encodings == null || params.encodings.isEmpty()) {
			return;
		}
		RTCRtpEncodingParameters e = params.encodings.get(0);
		Integer max = quality.maxBitrateKbps() == null ? null : quality.maxBitrateKbps() * 1000;
		if (adaptiveBitrateBps != null) {
			max = max == null ? adaptiveBitrateBps : Math.min(max, adaptiveBitrateBps);
		}
		e.maxBitrate = max;
		e.maxFramerate = quality.maxFramerate();
		if (kind == MediaKind.VIDEO) {
			e.scaleResolutionDownBy = quality.scaleResolutionDownBy();
		}
		e.active = true;
		try {
			sender.setParameters(params);
		}
		catch (Throwable t) {
			LOG.warn("Slot {} setParameters failed: {}", mid(), t.toString());
		}
	}

	private void resetEncodingParameters() {
		RTCRtpSendParameters params = sender.getParameters();
		if (params == null || params.encodings == null || params.encodings.isEmpty()) {
			return;
		}
		RTCRtpEncodingParameters e = params.encodings.get(0);
		e.maxBitrate = null;
		e.maxFramerate = null;
		e.scaleResolutionDownBy = null;
		try {
			sender.setParameters(params);
		}
		catch (Throwable t) {
			LOG.debug("Slot {} parameter reset failed: {}", mid(), t.toString());
		}
	}

	public void requireKeyFrame() {
		awaitingKeyFrame = true;
	}

	public void setPaused(boolean paused) {
		boolean resumed = this.paused && !paused;
		this.paused = paused;
		if (mode == Mode.TRANSCODE) {
			RTCRtpSendParameters params = sender.getParameters();
			if (params != null && params.encodings != null && !params.encodings.isEmpty()) {
				params.encodings.get(0).active = !paused;
				try {
					sender.setParameters(params);
				}
				catch (Throwable t) {
					LOG.warn("Slot {} pause failed: {}", mid(), t.toString());
				}
			}
		}
		if (resumed) {
			awaitingKeyFrame = true;
			TrackForwarder s = source;
			if (s != null) {
				s.requestKeyFrame(true);
			}
		}
	}

	public void close() {
		synchronized (lock) {
			closed = true;
		}
		TrackForwarder s = source;
		if (s != null) {
			s.removeSlot(this);
		}
		source = null;
		try {
			if (mode == Mode.TRANSCODE) {
				sender.replaceTrack(null);
			}
		}
		catch (Throwable t) {
			LOG.debug("Slot {} replaceTrack on close failed: {}", mid(), t.toString());
		}
		releaseTranscodeTrack();
		synchronized (lock) {
			new DisposableHolder(videoInjector, audioInjector).dispose();
			videoInjector = null;
			audioInjector = null;
			if (retired != null) {
				retired.dispose();
				retired = null;
			}
		}
	}

	public RTCRtpTransceiver transceiver() {
		return transceiver;
	}

	public RTCRtpSender sender() {
		return sender;
	}

	public MediaKind kind() {
		return kind;
	}

	public TrackForwarder source() {
		return source;
	}

	public Mode mode() {
		return mode;
	}

	public boolean holdsTrack() {
		return holdTrack;
	}

	public boolean isReady() {
		return ready;
	}

	public int attachSeq() {
		return attachSeq;
	}

	public boolean isPaused() {
		return paused;
	}

	public boolean isCongestionTranscode() {
		return congestionTranscode;
	}

	public Integer adaptiveBitrateBps() {
		return adaptiveBitrateBps;
	}

	public QualityRequest quality() {
		return quality;
	}

	public int maxTemporalLayer() {
		return maxTemporalLayer;
	}

	public int availableBitrate() {
		return availableBitrate;
	}

	public String negotiatedCodec() {
		return negotiatedCodec;
	}

	public String mid() {
		return transceiver.getMid();
	}

	public Map<String, Object> stats() {
		Map<String, Object> m = new LinkedHashMap<>();
		TrackForwarder s = source;
		m.put("mid", mid());
		m.put("kind", kind.id());
		m.put("trackId", s == null ? null : s.trackId());
		m.put("mode", mode.name());
		m.put("codec", negotiatedCodec);
		if (holdTrack) {
			m.put("holdTrack", true);
		}
		m.put("paused", paused);
		m.put("congestionTranscode", congestionTranscode);
		if (adaptiveBitrateBps != null) {
			m.put("targetBitrateBps", adaptiveBitrateBps);
		}
		if (maxTemporalLayer != Integer.MAX_VALUE) {
			m.put("maxTemporalLayer", maxTemporalLayer);
		}
		m.put("forwardedFrames", forwardedFrames.sum());
		m.put("forwardedBytes", forwardedBytes.sum());
		m.put("skippedFrames", skippedFrames.sum());
		if (kind == MediaKind.VIDEO) {
			m.put("allocatedBitrate", allocatedBitrate);
			m.put("availableBitrate", availableBitrate);
		}
		return m;
	}

	private record DisposableHolder(RTCEncodedVideoFrameInjector video, RTCEncodedAudioFrameInjector audio) {
		void dispose() {
			try {
				if (video != null) {
					video.dispose();
				}
				if (audio != null) {
					audio.dispose();
				}
			}
			catch (Throwable t) {
				LOG.debug("Injector dispose failed: {}", t.toString());
			}
		}
	}
}
