package com.mti.webrtc.sfu.spike;

import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaType;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.CustomAudioSource;
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule;
import dev.onvoid.webrtc.media.video.CustomVideoSource;
import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrack;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Tag("native")
class ForwardSpikeTest {

	private static final Logger log = LoggerFactory.getLogger(ForwardSpikeTest.class);

	@ParameterizedTest
	@ValueSource(strings = {"VP8", "H264"})
	void forward(String codec) throws Exception {
		HeadlessAudioDeviceModule admC = new HeadlessAudioDeviceModule();
		admC.initPlayout();
		admC.startPlayout();
		HeadlessAudioDeviceModule admS = new HeadlessAudioDeviceModule();
		admS.initPlayout();
		admS.startPlayout();
		PeerConnectionFactory client = new PeerConnectionFactory(admC);
		PeerConnectionFactory sfu = new PeerConnectionFactory(admS);

		RTCConfiguration cfg = new RTCConfiguration();

		// publisher
		Neg pubN = new Neg("pub");
		RTCPeerConnection pub = client.createPeerConnection(cfg, pubN);
		pubN.pc = pub;
		CustomVideoSource vsrc = new CustomVideoSource();
		CustomAudioSource asrc = new CustomAudioSource();
		VideoTrack vt = client.createVideoTrack("v", vsrc);
		AudioTrack at = client.createAudioTrack("a", asrc);
		pub.addTrack(vt, List.of("s"));
		pub.addTrack(at, List.of("s"));
		for (RTCRtpTransceiver t : pub.getTransceivers()) {
			if (t.getSender().getTrack().getKind().equals("video")) {
				t.setCodecPreferences(prefs(client, codec));
			}
		}

		// sfu receive
		AtomicReference<ByteBuffer> dummy = new AtomicReference<>();
		CopyOnWriteArrayList<RTCEncodedVideoFrameInjector> vInj = new CopyOnWriteArrayList<>();
		CopyOnWriteArrayList<RTCEncodedAudioFrameInjector> aInj = new CopyOnWriteArrayList<>();
		AtomicInteger audioPt = new AtomicInteger(-1);
		AtomicInteger fwdV = new AtomicInteger(), fwdA = new AtomicInteger(), keyFrames = new AtomicInteger();
		AtomicReference<String> mime = new AtomicReference<>();
		AtomicReference<RTCRtpReceiver> videoReceiver = new AtomicReference<>();
		int[] wh = {0, 0};
		Neg recvN = new Neg("sfuRecv") {
			@Override
			public void onTrack(RTCRtpTransceiver transceiver) {
				RTCRtpReceiver r = transceiver.getReceiver();
				String kind = r.getTrack().getKind();
				if (kind.equals("video")) {
					videoReceiver.set(r);
				}
				r.setTransform(frame -> {
					if (frame instanceof RTCEncodedVideoFrame) {
						RTCEncodedVideoFrame vf = (RTCEncodedVideoFrame) frame;
						mime.set(vf.getMimeType());
						if (vf.isKeyFrame()) {
							keyFrames.incrementAndGet();
							if (vf.getWidth() > 0) {
								wh[0] = vf.getWidth();
								wh[1] = vf.getHeight();
							}
						}
						if (wh[0] == 0) {
							return;
						}
						ByteBuffer d = frame.getData();
						for (RTCEncodedVideoFrameInjector inj : vInj) {
							inj.injectFrame(d, frame.getTimestamp(), vf.isKeyFrame(), wh[0], wh[1]);
						}
						fwdV.incrementAndGet();
					}
					else {
						RTCEncodedAudioFrame af = (RTCEncodedAudioFrame) frame;
						if (audioPt.get() < 0) {
							return;
						}
						ByteBuffer d = frame.getData();
						int lvl = af.getAudioLevel();
						for (RTCEncodedAudioFrameInjector inj : aInj) {
							inj.injectFrame(d, audioPt.get(), frame.getTimestamp(),
									lvl >= 0 && lvl <= 127 ? lvl : null, null);
						}
						fwdA.incrementAndGet();
					}
				});
			}
		};
		RTCPeerConnection sfuRecv = sfu.createPeerConnection(cfg, recvN);
		recvN.pc = sfuRecv;

		// sfu send
		Neg sendN = new Neg("sfuSend");
		RTCPeerConnection sfuSend = sfu.createPeerConnection(cfg, sendN);
		sendN.pc = sfuSend;
		RTCRtpTransceiverInit init = new RTCRtpTransceiverInit();
		init.direction = RTCRtpTransceiverDirection.SEND_ONLY;
		init.streamIds = List.of("pubA");
		RTCRtpTransceiver vT = sfuSend.addTransceiver(MediaType.VIDEO, init);
		vT.setCodecPreferences(prefs(sfu, codec));
		RTCRtpTransceiver aT = sfuSend.addTransceiver(MediaType.AUDIO, init);
		AtomicInteger pli = new AtomicInteger();
		vInj.add(vT.getSender().createEncodedVideoFrameInjector(new RTCEncodedVideoFrameInjectorObserver() {
			@Override
			public void onKeyFrameRequest() {
				pli.incrementAndGet();
				RTCRtpReceiver r = videoReceiver.get();
				if (r != null) {
					r.requestKeyFrame();
				}
			}

			@Override
			public void onBitrateChange(int allocatedBitrate, int availableOutgoingBitrate) {
				log.debug("bitrate {} / {}", allocatedBitrate, availableOutgoingBitrate);
			}
		}));
		aInj.add(aT.getSender().createEncodedAudioFrameInjector(null));

		// subscriber
		AtomicInteger decoded = new AtomicInteger(), audioSamples = new AtomicInteger();
		int[] sub = {0, 0};
		Neg subN = new Neg("sub") {
			@Override
			public void onTrack(RTCRtpTransceiver transceiver) {
				var t = transceiver.getReceiver().getTrack();
				if (t instanceof VideoTrack) {
					((VideoTrack) t).addSink(f -> {
						sub[0] = f.buffer.getWidth();
						sub[1] = f.buffer.getHeight();
						decoded.incrementAndGet();
					});
				}
				else if (t instanceof AudioTrack) {
					((AudioTrack) t).addSink((data, bits, rate, ch, frames) -> audioSamples.addAndGet(frames));
				}
			}
		};
		RTCPeerConnection subPc = client.createPeerConnection(cfg, subN);
		subN.pc = subPc;

		connect(pubN, recvN);
		connect(sendN, subN);

		for (RTCRtpCodecParameters c : aT.getSender().getParameters().codecs) {
			if (c.codecName.equalsIgnoreCase("opus")) {
				audioPt.set(c.payloadType);
				break;
			}
		}
		log.info("sub video send codecs: {}", vT.getSender().getParameters().codecs.stream()
				.map(c -> c.codecName + "/" + c.payloadType).collect(Collectors.toList()));
		log.info("audio pt {}", audioPt.get());

		// push media for 4 s
		ScheduledExecutorService ex = Executors.newScheduledThreadPool(2);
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
		byte[] pcm = new byte[480 * 2];
		ex.scheduleAtFixedRate(() -> {
			for (int i = 0; i < 480; i++) {
				short s = (short) (Math.sin(i / 10.0) * 8000);
				pcm[2 * i] = (byte) s;
				pcm[2 * i + 1] = (byte) (s >> 8);
			}
			asrc.pushAudio(pcm, 16, 48000, 1, 480);
		}, 0, 10, TimeUnit.MILLISECONDS);

		Thread.sleep(5000);
		ex.shutdownNow();

		log.info("[{}] mime={} keyframes={} fwdV={} fwdA={} decoded={} ({}x{}) audioSamples={} pli={}",
				codec, mime.get(), keyFrames.get(), fwdV.get(), fwdA.get(), decoded.get(), sub[0], sub[1],
				audioSamples.get(), pli.get());

		pub.close();
		sfuRecv.close();
		sfuSend.close();
		subPc.close();
		org.junit.jupiter.api.Assertions.assertTrue(decoded.get() > 30, "subscriber decoded frames");
		org.junit.jupiter.api.Assertions.assertTrue(audioSamples.get() > 48000, "subscriber audio");
	}

	static List<RTCRtpCodecCapability> prefs(PeerConnectionFactory f, String codec) {
		return f.getRtpSenderCapabilities(MediaType.VIDEO).getCodecs().stream()
				.filter(c -> c.getName().equalsIgnoreCase(codec) || c.getName().equalsIgnoreCase("rtx"))
				.collect(Collectors.toList());
	}

	static void connect(Neg a, Neg b) throws Exception {
		a.peer = b;
		b.peer = a;
		CompletableFuture<Void> done = new CompletableFuture<>();
		a.pc.createOffer(new RTCOfferOptions(), new CreateSessionDescriptionObserver() {
			public void onSuccess(RTCSessionDescription offer) {
				CompletableFuture.runAsync(() -> a.pc.setLocalDescription(offer, obs(() -> b.pc.setRemoteDescription(offer, obs(() ->
						b.pc.createAnswer(new RTCAnswerOptions(), new CreateSessionDescriptionObserver() {
							public void onSuccess(RTCSessionDescription answer) {
								CompletableFuture.runAsync(() -> b.pc.setLocalDescription(answer, obs(() ->
										a.pc.setRemoteDescription(answer, obs(() -> done.complete(null), done)), done)));
							}

							public void onFailure(String e) {
								done.completeExceptionally(new RuntimeException(e));
							}
						}), done)), done)));
			}

			public void onFailure(String e) {
				done.completeExceptionally(new RuntimeException(e));
			}
		});
		done.get(10, TimeUnit.SECONDS);
		a.connected.get(10, TimeUnit.SECONDS);
		b.connected.get(10, TimeUnit.SECONDS);
	}

	static SetSessionDescriptionObserver obs(Runnable r, CompletableFuture<?> f) {
		return new SetSessionDescriptionObserver() {
			public void onSuccess() {
				CompletableFuture.runAsync(r);
			}

			public void onFailure(String e) {
				f.completeExceptionally(new RuntimeException(e));
			}
		};
	}

	static class Neg implements PeerConnectionObserver {
		final String name;
		RTCPeerConnection pc;
		Neg peer;
		final CompletableFuture<Void> connected = new CompletableFuture<>();

		Neg(String name) {
			this.name = name;
		}

		@Override
		public void onIceCandidate(RTCIceCandidate c) {
			// Never call into another factory's PC from a native callback: two signaling threads deadlock.
			CompletableFuture.runAsync(() -> peer.pc.addIceCandidate(c, new AddIceCandidateObserver() {
				public void onSuccess() {
				}

				public void onFailure(String e) {
					log.warn("{} ice fail {}", name, e);
				}
			}));
		}

		@Override
		public void onConnectionChange(RTCPeerConnectionState s) {
			log.info("{} -> {}", name, s);
			if (s == RTCPeerConnectionState.CONNECTED) {
				connected.complete(null);
			}
		}

		@Override
		public void onAddStream(MediaStream stream) {
		}
	}
}
