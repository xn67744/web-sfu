package com.mti.webrtc.sfu.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.mti.webrtc.sfu.rtc.Rtc;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.CustomAudioSource;
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import javax.sip.*;
import javax.sip.address.AddressFactory;
import javax.sip.header.ContactHeader;
import javax.sip.header.HeaderFactory;
import javax.sip.header.ToHeader;
import javax.sip.message.MessageFactory;
import javax.sip.message.Request;
import javax.sip.message.Response;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SIP bridge against a loopback user agent: a JAIN-SIP UAS in the test plays the PBX and answers INVITEs with a
 * local WebRTC peer connection, so both media directions and the BYE are verified without a real SIP server.
 */
@Tag("native")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"sfu.sip.enabled=true",
		"sfu.sip.local-ip=127.0.0.1",
		"sfu.sip.local-port=" + SipBridgeIntegrationTest.SFU_SIP_PORT,
		"sfu.sip.domain=",
		"sfu.sip.log-dir=target/sip-log",
		"sfu.sip.video=false" })
@ActiveProfiles("test")
class SipBridgeIntegrationTest {

	static final int SFU_SIP_PORT = 15090;
	private static final String UAS_IP = "127.0.0.2";
	private static final int UAS_PORT = 15092;

	private static HeadlessAudioDeviceModule adm;
	private static PeerConnectionFactory factory;
	private static Uas uas;

	@LocalServerPort
	int port;

	private final List<TestClient> clients = new ArrayList<>();

	@BeforeAll
	static void setUp() throws Exception {
		adm = new HeadlessAudioDeviceModule();
		adm.initPlayout();
		adm.startPlayout();
		factory = new PeerConnectionFactory(adm);
		uas = new Uas();
	}

	@AfterAll
	static void tearDown() {
		uas.close();
		factory.dispose();
		adm.stopPlayout();
		adm.dispose();
	}

	@AfterEach
	void closeClients() throws InterruptedException {
		clients.forEach(TestClient::close);
		clients.clear();
		Thread.sleep(500);
	}

	private TestClient client(String name, String room) throws Exception {
		TestClient c = new TestClient(name, factory);
		c.connect("ws://localhost:" + port + "/ws");
		c.join(room, Map.of());
		clients.add(c);
		return c;
	}

	@Test
	void dialsOutBridgesAudioBothWaysAndHangsUp() throws Exception {
		TestClient alice = client("alice", "sip1");
		alice.publish("VP8", true, true);
		TestClient bob = client("bob", "sip1");

		JsonNode call = alice.call("sipCall", Map.of("number", "sip:1001@" + UAS_IP + ":" + UAS_PORT));
		String sipPeer = call.get("peerId").asText();

		assertTrue(uas.answered.await(15, TimeUnit.SECONDS), "UAS receives and answers the INVITE");
		assertTrue(uas.offer.contains("m=audio"), uas.offer);
		assertFalse(uas.offer.contains("m=video"), "audio-only call when video is off");

		JsonNode state = awaitSipState(alice, "connected", 15000);
		assertNotNull(state, "caller sees the call connected");
		assertEquals(sipPeer, state.get("peerId").asText());

		assertTrue(awaitMore(uas.receivedSamples, 48000, 15000), "SIP side receives alice's audio");

		String sipAudio = awaitTrackOf(bob, sipPeer, 15000);
		assertNotNull(sipAudio, "SIP leg is published into the room");
		assertTrue(bob.awaitMore(sipAudio, 48000, 15000), "bob hears the SIP leg");

		JsonNode calls = alice.call("sipStatus", Map.of()).get("calls");
		assertEquals(1, calls.size(), calls.toString());

		alice.call("sipHangup", Map.of("peerId", sipPeer));
		assertTrue(uas.bye.await(10, TimeUnit.SECONDS), "hangup sends BYE");
		assertTrue(awaitPeerLeft(bob, sipPeer, 10000), "SIP peer leaves the room");
		assertEquals(0, alice.call("sipStatus", Map.of()).get("calls").size());
	}

	private static JsonNode awaitSipState(TestClient c, String wanted, long timeoutMs) throws InterruptedException {
		long end = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < end) {
			JsonNode n = c.awaitNotification("sipState", end - System.currentTimeMillis());
			if (n != null && wanted.equals(n.path("state").asText())) {
				return n;
			}
		}
		return null;
	}

	private static String awaitTrackOf(TestClient observer, String peerId, long timeoutMs) throws Exception {
		long end = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < end) {
			for (JsonNode p : observer.call("getRoom", Map.of()).get("peers")) {
				if (p.get("peerId").asText().equals(peerId)) {
					for (JsonNode t : p.get("tracks")) {
						if ("audio".equals(t.get("kind").asText())) {
							return t.get("trackId").asText();
						}
					}
				}
			}
			Thread.sleep(200);
		}
		return null;
	}

	private static boolean awaitPeerLeft(TestClient c, String peerId, long timeoutMs) throws InterruptedException {
		long end = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < end) {
			JsonNode n = c.awaitNotification("peerLeft", end - System.currentTimeMillis());
			if (n != null && peerId.equals(n.path("peerId").asText())) {
				return true;
			}
		}
		return false;
	}

	private static boolean awaitMore(AtomicInteger counter, int count, long timeoutMs) throws InterruptedException {
		int start = counter.get();
		long end = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < end) {
			if (counter.get() - start >= count) {
				return true;
			}
			Thread.sleep(50);
		}
		return false;
	}

	/** Minimal SIP user agent server: answers every INVITE with a local peer connection that also sends a tone. */
	static final class Uas implements SipListener {

		final CountDownLatch answered = new CountDownLatch(1);
		final CountDownLatch bye = new CountDownLatch(1);
		final AtomicInteger receivedSamples = new AtomicInteger();
		volatile String offer = "";

		private final SipStack stack;
		private final SipProvider provider;
		private final MessageFactory messages;
		private final HeaderFactory headers;
		private final AddressFactory addresses;
		private final ExecutorService worker = Executors.newSingleThreadExecutor();
		private final ScheduledExecutorService pump = Executors.newSingleThreadScheduledExecutor();
		private RTCPeerConnection pc;

		Uas() throws Exception {
			SipFactory sf = SipFactory.getInstance();
			sf.setPathName("gov.nist");
			Properties p = new Properties();
			// SipFactory hands out one stack per IP_ADDRESS, so the UAS must not share the bridge's address
			p.setProperty("javax.sip.STACK_NAME", "loopback-uas");
			p.setProperty("javax.sip.IP_ADDRESS", UAS_IP);
			stack = sf.createSipStack(p);
			provider = stack.createSipProvider(stack.createListeningPoint(UAS_IP, UAS_PORT, "udp"));
			provider.addSipListener(this);
			messages = sf.createMessageFactory();
			headers = sf.createHeaderFactory();
			addresses = sf.createAddressFactory();
		}

		@Override
		public void processRequest(RequestEvent evt) {
			Request req = evt.getRequest();
			try {
				ServerTransaction st = evt.getServerTransaction() != null ? evt.getServerTransaction()
						: provider.getNewServerTransaction(req);
				switch (req.getMethod()) {
					case Request.INVITE -> {
						Response ringing = messages.createResponse(Response.RINGING, req);
						((ToHeader) ringing.getHeader(ToHeader.NAME)).setTag("uas");
						st.sendResponse(ringing);
						offer = new String(req.getRawContent(), StandardCharsets.UTF_8);
						worker.execute(() -> answer(st, req));
					}
					case Request.BYE -> {
						st.sendResponse(messages.createResponse(Response.OK, req));
						bye.countDown();
					}
					case Request.ACK -> {
					}
					default -> st.sendResponse(messages.createResponse(Response.OK, req));
				}
			}
			catch (Exception e) {
				e.printStackTrace();
			}
		}

		private void answer(ServerTransaction st, Request req) {
			try {
				CompletableFuture<Void> gathered = new CompletableFuture<>();
				pc = factory.createPeerConnection(new RTCConfiguration(), new PeerConnectionObserver() {
					@Override
					public void onIceCandidate(RTCIceCandidate candidate) {
					}

					@Override
					public void onIceGatheringChange(RTCIceGatheringState state) {
						if (state == RTCIceGatheringState.COMPLETE) {
							gathered.complete(null);
						}
					}

					@Override
					public void onTrack(RTCRtpTransceiver transceiver) {
						if (transceiver.getReceiver().getTrack() instanceof AudioTrack a) {
							a.addSink((data, bits, rate, channels, frames) -> receivedSamples.addAndGet(frames));
						}
					}

					@Override
					public void onAddStream(MediaStream stream) {
					}
				});
				CustomAudioSource source = new CustomAudioSource();
				pc.addTrack(factory.createAudioTrack("uas-a", source), List.of("uas"));
				Rtc.setRemote(pc, new RTCSessionDescription(RTCSdpType.OFFER, offer)).get(5, TimeUnit.SECONDS);
				Rtc.setLocal(pc, Rtc.createAnswer(pc).get(5, TimeUnit.SECONDS)).get(5, TimeUnit.SECONDS);
				gathered.get(5, TimeUnit.SECONDS);

				Response ok = messages.createResponse(Response.OK, req);
				((ToHeader) ok.getHeader(ToHeader.NAME)).setTag("uas");
				ContactHeader contact = headers.createContactHeader(
						addresses.createAddress("sip:1001@" + UAS_IP + ":" + UAS_PORT));
				ok.addHeader(contact);
				ok.setContent(pc.getLocalDescription().sdp, headers.createContentTypeHeader("application", "sdp"));
				st.sendResponse(ok);
				startTone(source);
				answered.countDown();
			}
			catch (Exception e) {
				e.printStackTrace();
			}
		}

		private void startTone(CustomAudioSource source) {
			byte[] pcm = new byte[480 * 2];
			int[] phase = {0};
			pump.scheduleAtFixedRate(() -> {
				for (int i = 0; i < 480; i++) {
					short s = (short) (Math.sin((phase[0]++) / 6.0) * 12000);
					pcm[2 * i] = (byte) s;
					pcm[2 * i + 1] = (byte) (s >> 8);
				}
				source.pushAudio(pcm, 16, 48000, 1, 480);
			}, 0, 10, TimeUnit.MILLISECONDS);
		}

		void close() {
			pump.shutdownNow();
			worker.shutdownNow();
			if (pc != null) {
				pc.close();
			}
			stack.stop();
		}

		@Override
		public void processResponse(ResponseEvent evt) {
		}

		@Override
		public void processTimeout(TimeoutEvent evt) {
		}

		@Override
		public void processIOException(IOExceptionEvent evt) {
		}

		@Override
		public void processTransactionTerminated(TransactionTerminatedEvent evt) {
		}

		@Override
		public void processDialogTerminated(DialogTerminatedEvent evt) {
		}
	}
}
