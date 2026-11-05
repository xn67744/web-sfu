package com.mti.webrtc.sfu.spike;

import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaType;
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule;
import dev.onvoid.webrtc.media.video.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.mti.webrtc.sfu.spike.ForwardSpikeTest.*;

/**
 * Which way of switching an injector-backed sender to a real track (transcoding) reliably delivers frames?
 * Every variant runs on its own transceiver of the same connection.
 */
@Tag("native")
class TranscodeSwitchSpikeTest {

	private static final Logger log = LoggerFactory.getLogger(TranscodeSwitchSpikeTest.class);

	enum Variant {
		KEEP_INJECTOR,
		DISPOSE_BEFORE,
		PASSTHROUGH_TRANSFORM,
		NULL_FIRST_PASSTHROUGH
	}

	@ParameterizedTest
	@ValueSource(strings = {"VP8", "H264", "VP8", "H264"})
	void variants(String codec) throws Exception {
		HeadlessAudioDeviceModule admC = new HeadlessAudioDeviceModule();
		admC.initPlayout();
		admC.startPlayout();
		HeadlessAudioDeviceModule admS = new HeadlessAudioDeviceModule();
		admS.initPlayout();
		admS.startPlayout();
		PeerConnectionFactory client = new PeerConnectionFactory(admC);
		PeerConnectionFactory sfu = new PeerConnectionFactory(admS);
		RTCConfiguration cfg = new RTCConfiguration();

		Neg pubN = new Neg("pub");
		RTCPeerConnection pub = client.createPeerConnection(cfg, pubN);
		pubN.pc = pub;
		CustomVideoSource vsrc = new CustomVideoSource();
		pub.addTrack(client.createVideoTrack("v", vsrc), List.of("s"));
		pub.getTransceivers()[0].setCodecPreferences(prefs(client, codec));

		Variant[] variants = java.util.Arrays.copyOf(Variant.values(), Integer.getInteger("spike.n", 4));
		RTCRtpTransceiver[] ts = new RTCRtpTransceiver[variants.length];
		CopyOnWriteArrayList<RTCEncodedVideoFrameInjector> injectors = new CopyOnWriteArrayList<>();
		RTCEncodedVideoFrameInjector[] inj = new RTCEncodedVideoFrameInjector[variants.length];
		AtomicReference<RTCRtpReceiver> recv = new AtomicReference<>();
		int[] wh = {0, 0};
		AtomicInteger serverDecoded = new AtomicInteger();
		AtomicInteger serverFrames = new AtomicInteger();
		Neg recvN = new Neg("sfuRecv") {
			@Override
			public void onTrack(RTCRtpTransceiver transceiver) {
				RTCRtpReceiver r = transceiver.getReceiver();
				recv.set(r);
				((VideoTrack) r.getTrack()).addSink(f -> serverDecoded.incrementAndGet());
				r.setTransform(frame -> {
					RTCEncodedVideoFrame vf = (RTCEncodedVideoFrame) frame;
					serverFrames.incrementAndGet();
					if (vf.isKeyFrame()) {
						wh[0] = vf.getWidth();
						wh[1] = vf.getHeight();
					}
					if (wh[0] > 0) {
						ByteBuffer d = frame.getData();
						for (RTCEncodedVideoFrameInjector i : injectors) {
							i.injectFrame(d.duplicate(), frame.getTimestamp(), vf.isKeyFrame(), wh[0], wh[1]);
						}
					}
				});
			}
		};
		RTCPeerConnection sfuRecv = sfu.createPeerConnection(cfg, recvN);
		recvN.pc = sfuRecv;

		Neg sendN = new Neg("sfuSend");
		RTCPeerConnection sfuSend = sfu.createPeerConnection(cfg, sendN);
		sendN.pc = sfuSend;
		RTCRtpTransceiverInit init = new RTCRtpTransceiverInit();
		init.direction = RTCRtpTransceiverDirection.SEND_ONLY;
		init.streamIds = List.of("pubA");
		RTCEncodedVideoFrameInjectorObserver obs = new RTCEncodedVideoFrameInjectorObserver() {
			@Override
			public void onKeyFrameRequest() {
				RTCRtpReceiver r = recv.get();
				if (r != null) {
					r.requestKeyFrame();
				}
			}

			@Override
			public void onBitrateChange(int allocatedBitrate, int availableOutgoingBitrate) {
			}
		};
		for (int i = 0; i < variants.length; i++) {
			ts[i] = sfuSend.addTransceiver(MediaType.VIDEO, init);
			ts[i].setCodecPreferences(prefs(sfu, codec));
			if (Boolean.getBoolean("spike.late")) {
				continue;
			}
			inj[i] = ts[i].getSender().createEncodedVideoFrameInjector(obs);
			if (!Boolean.getBoolean("spike.gate")) {
				injectors.add(inj[i]);
			}
		}

		Map<String, AtomicInteger> decoded = new ConcurrentHashMap<>();
		Neg subN = new Neg("sub") {
			@Override
			public void onTrack(RTCRtpTransceiver transceiver) {
				try {
					AtomicInteger c = decoded.computeIfAbsent(String.valueOf(transceiver.getMid()), k -> new AtomicInteger());
					((VideoTrack) transceiver.getReceiver().getTrack()).addSink(f -> c.incrementAndGet());
				}
				catch (Throwable t) {
					log.error("onTrack failed", t);
				}
			}
		};
		RTCPeerConnection subPc = client.createPeerConnection(cfg, subN);
		subN.pc = subPc;

		connect(pubN, recvN);
		try {
			connect(sendN, subN);
		}
		catch (TimeoutException e) {
			log.warn("TIMEOUT send={}/{} sub={}/{} sendIce={} subIce={}",
					sfuSend.getSignalingState(), sfuSend.getConnectionState(),
					subPc.getSignalingState(), subPc.getConnectionState(),
					sfuSend.getIceConnectionState(), subPc.getIceConnectionState());
			log.warn("answer: {}", subPc.getLocalDescription().sdp.replace("\r\n", " | "));
			throw e;
		}
		if (Boolean.getBoolean("spike.late")) {
			for (int i = 0; i < variants.length; i++) {
				inj[i] = ts[i].getSender().createEncodedVideoFrameInjector(obs);
			}
		}
		if (Boolean.getBoolean("spike.gate") || Boolean.getBoolean("spike.late")) {
			for (RTCEncodedVideoFrameInjector i : inj) {
				injectors.add(i);
			}
			recv.get().requestKeyFrame();
		}

		ScheduledExecutorService ex = Executors.newScheduledThreadPool(1);
		ex.scheduleAtFixedRate(() -> {
			NativeI420Buffer b = NativeI420Buffer.allocate(640, 360);
			ByteBuffer y = b.getDataY();
			byte v = (byte) (System.nanoTime() >> 20);
			for (int i = 0; i < y.capacity(); i++) {
				y.put(i, (byte) (v + i));
			}
			VideoFrame f = new VideoFrame(b, System.nanoTime());
			vsrc.pushFrame(f);
			f.release();
		}, 0, 33, TimeUnit.MILLISECONDS);

		Thread.sleep(2500);
		StringBuilder forward = new StringBuilder();
		for (int i = 0; i < variants.length; i++) {
			forward.append(variants[i]).append('=').append(decoded.get(ts[i].getMid())).append(' ');
		}

		VideoTrack remote = (VideoTrack) recv.get().getTrack();
		if (Boolean.getBoolean("spike.relay")) {
			CustomVideoSource relay = new CustomVideoSource();
			remote.addSink(f -> relay.pushFrame(new VideoFrame(f.buffer, System.nanoTime())));
			remote = sfu.createVideoTrack("relay", relay);
		}
		for (int i = 0; i < variants.length; i++) {
			RTCRtpSender s = ts[i].getSender();
			injectors.remove(inj[i]);
			switch (variants[i]) {
				case KEEP_INJECTOR -> s.replaceTrack(remote);
				case DISPOSE_BEFORE -> {
					inj[i].dispose();
					s.replaceTrack(remote);
				}
				case PASSTHROUGH_TRANSFORM -> {
					s.replaceTrack(remote);
					s.setTransform(frame -> {
					});
				}
				case NULL_FIRST_PASSTHROUGH -> {
					s.setTransform(frame -> {
					});
					s.replaceTrack(remote);
				}
			}
			RTCRtpSendParameters p = s.getParameters();
			p.encodings.get(0).maxBitrate = 300_000;
			p.encodings.get(0).scaleResolutionDownBy = 2.0;
			s.setParameters(p);
		}
		int[] start = new int[variants.length];
		for (int i = 0; i < variants.length; i++) {
			start[i] = decoded.get(ts[i].getMid()).get();
		}
		Thread.sleep(4000);
		StringBuilder transcode = new StringBuilder();
		for (int i = 0; i < variants.length; i++) {
			transcode.append(variants[i]).append('=').append(decoded.get(ts[i].getMid()).get() - start[i]).append(' ');
		}
		log.info("[{}] forward: {}", codec, forward);
		log.info("[{}] transcode 4s: {}", codec, transcode);
		log.info("[{}] server received={} decoded={}", codec, serverFrames.get(), serverDecoded.get());

		ex.shutdownNow();
		pub.close();
		sfuRecv.close();
		sfuSend.close();
		subPc.close();
	}
}
