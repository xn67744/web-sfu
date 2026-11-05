package com.mti.webrtc.sfu.spike;

import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.FourCC;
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
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.mti.webrtc.sfu.spike.ForwardSpikeTest.*;

@Tag("native")
class ModeSwitchSpikeTest {

	private static final Logger log = LoggerFactory.getLogger(ModeSwitchSpikeTest.class);

	@ParameterizedTest
	@ValueSource(strings = {"VP8", "H264"})
	void switchModes(String codec) throws Exception {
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

		AtomicBoolean drop = new AtomicBoolean(true);
		AtomicInteger keyFrames = new AtomicInteger();
		AtomicReference<RTCEncodedVideoFrameInjector> inj = new AtomicReference<>();
		AtomicReference<RTCRtpReceiver> recv = new AtomicReference<>();
		int[] wh = {0, 0};
		Neg recvN = new Neg("sfuRecv") {
			@Override
			public void onTrack(RTCRtpTransceiver transceiver) {
				RTCRtpReceiver r = transceiver.getReceiver();
				recv.set(r);
				r.setTransform(frame -> {
					RTCEncodedVideoFrame vf = (RTCEncodedVideoFrame) frame;
					if (vf.isKeyFrame()) {
						keyFrames.incrementAndGet();
						wh[0] = vf.getWidth();
						wh[1] = vf.getHeight();
					}
					RTCEncodedVideoFrameInjector i = inj.get();
					if (i != null && wh[0] > 0) {
						i.injectFrame(frame.getData(), frame.getTimestamp(), vf.isKeyFrame(), wh[0], wh[1]);
					}
					if (drop.get()) {
						frame.drop();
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
		RTCRtpTransceiver vT = sfuSend.addTransceiver(MediaType.VIDEO, init);
		vT.setCodecPreferences(prefs(sfu, codec));
		RTCEncodedVideoFrameInjectorObserver obs = new RTCEncodedVideoFrameInjectorObserver() {
			@Override
			public void onKeyFrameRequest() {
				recv.get().requestKeyFrame();
			}

			@Override
			public void onBitrateChange(int allocatedBitrate, int availableOutgoingBitrate) {
			}
		};
		inj.set(vT.getSender().createEncodedVideoFrameInjector(obs));
		RTCRtpTransceiver vT2 = sfuSend.addTransceiver(MediaType.VIDEO, init);
		vT2.setCodecPreferences(prefs(sfu, codec));

		AtomicInteger decoded = new AtomicInteger(), decoded2 = new AtomicInteger();
		Neg subN = new Neg("sub") {
			@Override
			public void onTrack(RTCRtpTransceiver transceiver) {
				AtomicInteger c = "0".equals(transceiver.getMid()) ? decoded : decoded2;
				((VideoTrack) transceiver.getReceiver().getTrack()).addSink(f -> c.incrementAndGet());
			}
		};
		RTCPeerConnection subPc = client.createPeerConnection(cfg, subN);
		subN.pc = subPc;

		connect(pubN, recvN);
		connect(sendN, subN);

		ScheduledExecutorService ex = Executors.newScheduledThreadPool(1);
		ex.scheduleAtFixedRate(() -> {
			NativeI420Buffer b = NativeI420Buffer.allocate(640, 360);
			ByteBuffer y = b.getDataY();
			byte v = (byte) (System.nanoTime() >> 20);
			for (int i = 0; i < y.capacity(); i++) {
				y.put(i, (byte) (v + i));
			}
			for (ByteBuffer c : new ByteBuffer[] {b.getDataU(), b.getDataV()}) {
				for (int i = 0; i < c.capacity(); i++) {
					c.put(i, (byte) 128);
				}
			}
			VideoFrame f = new VideoFrame(b, System.nanoTime());
			vsrc.pushFrame(f);
			f.release();
		}, 0, 33, TimeUnit.MILLISECONDS);

		// Phase A: forward with server-side decoding disabled.
		Thread.sleep(1000);
		int kfStart = keyFrames.get(), decStart = decoded.get();
		Thread.sleep(6000);
		log.info("[{}][A forward+drop] keyframes in 6s={} decoded={}", codec, keyFrames.get() - kfStart,
				decoded.get() - decStart);

		// Phase B: transcode the remote track, take a snapshot.
		drop.set(false);
		RTCEncodedVideoFrameInjector old = inj.getAndSet(null);
		VideoTrack remote = (VideoTrack) recv.get().getTrack();
		vT.getSender().replaceTrack(remote);
		RTCRtpSendParameters p = vT.getSender().getParameters();
		p.encodings.get(0).maxBitrate = 300_000;
		p.encodings.get(0).scaleResolutionDownBy = 2.0;
		vT.getSender().setParameters(p);
		vT2.getSender().replaceTrack(remote);
		CompletableFuture<String> snap = new CompletableFuture<>();
		VideoTrackSink sink = frame -> {
			if (snap.isDone()) {
				return;
			}
			I420Buffer i420 = frame.buffer.toI420();
			int w = i420.getWidth(), h = i420.getHeight();
			byte[] rgb = new byte[w * h * 3];
			try {
				VideoBufferConverter.convertFromI420(i420, rgb, FourCC.BG24);
				snap.complete(w + "x" + h + " px0=" + (rgb[0] & 0xff) + "," + (rgb[1] & 0xff) + "," + (rgb[2] & 0xff));
			}
			catch (Exception e) {
				snap.completeExceptionally(e);
			}
			finally {
				i420.release();
			}
		};
		remote.addSink(sink);
		recv.get().requestKeyFrame();
		decStart = decoded.get();
		Thread.sleep(3000);
		log.info("[{}][B transcode] decoded(after injector)={} decoded(fresh)={} snapshot={}", codec,
				(decoded.get() - decStart), decoded2.get(), snap.get(3, TimeUnit.SECONDS));
		remote.removeSink(sink);
		vT2.getSender().replaceTrack(null);
		old.dispose();

		// Phase C: back to forwarding with a fresh injector.
		vT.getSender().replaceTrack(null);
		try {
			inj.set(vT.getSender().createEncodedVideoFrameInjector(obs));
			recv.get().requestKeyFrame();
			decStart = decoded.get();
			Thread.sleep(3000);
			log.info("[{}][C forward again] decoded={}", codec, (decoded.get() - decStart));
		}
		catch (Throwable t) {
			log.warn("[{}][C forward again] failed: {}", codec, t.toString());
		}

		ex.shutdownNow();
		pub.close();
		sfuRecv.close();
		sfuSend.close();
		subPc.close();
	}
}
