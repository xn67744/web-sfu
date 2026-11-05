package com.mti.webrtc.sfu.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mti.webrtc.sfu.rtc.Rtc;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaType;
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule;
import dev.onvoid.webrtc.media.video.VideoTrack;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests against the running server with real WebRTC connections: Java clients play browsers, media is
 * synthetic, every assertion is on decoded output at the receiving client.
 */
@Tag("native")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SfuIntegrationTest {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static HeadlessAudioDeviceModule adm;
	private static PeerConnectionFactory factory;
	private static String recordedFile;

	@LocalServerPort
	int port;

	private final List<TestClient> clients = new ArrayList<>();
	private final HttpClient http = HttpClient.newHttpClient();

	@BeforeAll
	static void setUpFactory() {
		adm = new HeadlessAudioDeviceModule();
		adm.initPlayout();
		adm.startPlayout();
		factory = new PeerConnectionFactory(adm);
	}

	@AfterAll
	static void tearDownFactory() {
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

	private TestClient client(String name, String room, Map<String, Object> join) throws Exception {
		TestClient c = new TestClient(name, factory);
		c.connect("ws://localhost:" + port + "/ws");
		c.join(room, join);
		clients.add(c);
		return c;
	}

	private String trackOf(TestClient publisher, String kind, TestClient observer) throws Exception {
		JsonNode room = observer.call("getRoom", Map.of());
		for (JsonNode p : room.get("peers")) {
			if (p.get("peerId").asText().equals(publisher.peerId)) {
				for (JsonNode t : p.get("tracks")) {
					if (t.get("kind").asText().equals(kind)) {
						return t.get("trackId").asText();
					}
				}
			}
		}
		throw new AssertionError("no " + kind + " track of " + publisher.peerId);
	}

	private JsonNode slotOf(TestClient subscriber, String trackId) throws Exception {
		JsonNode stats = subscriber.call("getStats", Map.of());
		for (JsonNode s : stats.path("subscriber").path("slots")) {
			if (trackId.equals(s.path("trackId").asText())) {
				return s;
			}
		}
		throw new AssertionError("no slot for " + trackId + " in " + stats);
	}

	private JsonNode get(String path) throws Exception {
		HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
				HttpResponse.BodyHandlers.ofString());
		assertEquals(200, r.statusCode(), r.body());
		return JSON.readTree(r.body());
	}

	private HttpResponse<String> send(String method, String path, String contentType, String body) throws Exception {
		HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
		b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (contentType != null) {
			b.header("Content-Type", contentType);
		}
		return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
	}

	@Test
	@Order(1)
	void forwardsVp8AndOpusWithoutTranscoding() throws Exception {
		TestClient alice = client("alice", "r1", Map.of());
		alice.publish("VP8", true, true);
		TestClient bob = client("bob", "r1", Map.of());

		String video = trackOf(alice, "video", bob);
		String audio = trackOf(alice, "audio", bob);
		assertTrue(bob.awaitMore(video, 60, 15000), "bob decodes alice's video");
		assertTrue(bob.awaitMore(audio, 48000, 10000), "bob receives alice's audio");
		assertArrayEquals(new int[] {640, 360}, bob.resolutionOf(video));

		JsonNode slot = slotOf(bob, video);
		assertEquals("FORWARD", slot.get("mode").asText());
		assertEquals("VP8", slot.get("codec").asText());
		assertEquals("FORWARD", slotOf(bob, audio).get("mode").asText());

		JsonNode joined = alice.awaitNotification("peerJoined", 2000);
		assertNotNull(joined);
		assertEquals("bob", joined.get("name").asText());
	}

	@Test
	@Order(2)
	void forwardsH264AndSwitchesToTranscodeAndBack() throws Exception {
		TestClient alice = client("alice", "r2", Map.of());
		String codec = System.getProperty("it.codec", "H264");
		alice.publish(codec, true, false);
		TestClient bob = client("bob", "r2", Map.of());
		String video = trackOf(alice, "video", bob);
		assertTrue(bob.awaitMore(video, 60, 15000), codec + " forwarded");
		assertEquals("FORWARD", slotOf(bob, video).get("mode").asText());
		assertEquals(codec, slotOf(bob, video).get("codec").asText());

		bob.call("setQuality", Map.of("trackId", video, "mode", "transcode", "maxBitrateKbps", 300,
				"scaleResolutionDownBy", 2.0));
		assertEquals("TRANSCODE", slotOf(bob, video).get("mode").asText());
		int before = bob.receivedFor(video);
		boolean flowing = bob.awaitMore(video, 45, 15000);
		assertTrue(flowing, "video continues while transcoding: " + (bob.receivedFor(video) - before) + " frames, "
				+ get("/api/rooms/r2/peers/" + bob.peerId + "/stats"));
		Thread.sleep(1500);
		int[] res = bob.resolutionOf(video);
		assertTrue(res[0] <= 320, "transcoded stream is downscaled, got " + res[0] + "x" + res[1]);

		bob.call("setQuality", Map.of("trackId", video, "mode", "auto"));
		assertEquals("FORWARD", slotOf(bob, video).get("mode").asText());
		assertTrue(bob.awaitMore(video, 45, 15000), "video continues after returning to forwarding");
	}

	@Test
	@Order(3)
	void pauseResumeUnpublishAndLeave() throws Exception {
		TestClient alice = client("alice", "r3", Map.of());
		alice.publish("VP8", true, true);
		TestClient bob = client("bob", "r3", Map.of());
		String video = trackOf(alice, "video", bob);
		assertTrue(bob.awaitMore(video, 30, 15000));

		bob.call("pause", Map.of("trackIds", List.of(video)));
		Thread.sleep(500);
		int before = bob.receivedFor(video);
		Thread.sleep(1500);
		assertTrue(bob.receivedFor(video) - before < 5, "paused track stops");
		bob.call("resume", Map.of("trackIds", List.of(video)));
		assertTrue(bob.awaitMore(video, 30, 10000), "resumed track flows again");

		alice.call("mute", Map.of("trackId", video, "muted", true));
		assertNotNull(bob.awaitNotification("trackMuted", 2000));
		alice.call("mute", Map.of("trackId", video, "muted", false));
		assertTrue(bob.awaitMore(video, 30, 10000), "unmuted track flows again");

		alice.call("leave", Map.of());
		assertNotNull(bob.awaitNotification("trackUnpublished", 3000));
		JsonNode left = bob.awaitNotification("peerLeft", 3000);
		assertEquals(alice.peerId, left.get("peerId").asText());
		JsonNode room = get("/api/rooms/r3");
		assertEquals(1, room.get("peers").size());
	}

	@Test
	@Order(4)
	void recordsSnapshotsAndDetectsMotion() throws Exception {
		TestClient alice = client("alice", "r4", Map.of("autoSubscribe", false));
		alice.publish("VP8", true, true);
		TestClient bob = client("bob", "r4", Map.of());
		String video = trackOf(alice, "video", bob);
		assertTrue(bob.awaitMore(video, 30, 15000));

		JsonNode started = bob.call("startRecording", Map.of("peerId", alice.peerId));
		assertTrue(started.get("recording").asBoolean());
		Thread.sleep(4000);
		JsonNode stopped = bob.call("stopRecording", Map.of("peerId", alice.peerId));
		recordedFile = stopped.get("files").get(0).asText();
		Path file = Paths.get("target/test-recordings").resolve(recordedFile);
		assertTrue(Files.size(file) > 20_000, "recording has content: " + Files.size(file));

		HttpResponse<byte[]> jpeg = http.send(HttpRequest.newBuilder(
				URI.create("http://localhost:" + port + "/api/tracks/" + video + "/snapshot?maxWidth=320")).build(),
				HttpResponse.BodyHandlers.ofByteArray());
		assertEquals(200, jpeg.statusCode());
		assertEquals((byte) 0xFF, jpeg.body()[0]);
		assertEquals((byte) 0xD8, jpeg.body()[1]);

		JsonNode snap = bob.call("snapshot", Map.of("trackId", video));
		assertEquals("image/jpeg", snap.get("mimeType").asText());

		// The synthetic picture scrolls continuously, which the motion detector must notice.
		assertNotNull(bob.awaitNotification("motion", 8000), "motion event");
	}

	@Test
	@Order(5)
	void ingestsRecordedFileIntoRoom() throws Exception {
		Assumptions.assumeTrue(recordedFile != null, "needs the recording of the previous test");
		TestClient bob = client("bob", "r5", Map.of());
		JsonNode ingest = bob.call("startIngest", Map.of("url", recordedFile, "loop", true, "name", "replay"));
		String ingestPeer = ingest.get("peerId").asText();
		JsonNode published = null;
		for (int i = 0; i < 4 && (published == null || !"video".equals(published.get("kind").asText())); i++) {
			published = bob.awaitNotification("trackPublished", 5000);
		}
		assertNotNull(published, "ingest publishes");
		String video = published.get("trackId").asText();
		assertTrue(bob.awaitMore(video, 30, 15000), "bob decodes the ingested file");

		JsonNode list = get("/api/ingest");
		assertEquals(1, list.size());
		bob.call("stopIngest", Map.of("peerId", ingestPeer));
		assertNotNull(bob.awaitNotification("peerLeft", 3000));
	}

	@Test
	@Order(6)
	void whepViewerFollowsPublisher() throws Exception {
		TestClient alice = client("alice", "r6", Map.of());
		alice.publish("VP8", true, true);
		Thread.sleep(1000);

		AtomicInteger frames = new AtomicInteger();
		RTCPeerConnection viewer = factory.createPeerConnection(new RTCConfiguration(), new PeerConnectionObserver() {
			@Override
			public void onIceCandidate(RTCIceCandidate candidate) {
			}

			@Override
			public void onTrack(RTCRtpTransceiver transceiver) {
				if (transceiver.getReceiver().getTrack() instanceof VideoTrack v) {
					v.addSink(f -> frames.incrementAndGet());
				}
			}

			@Override
			public void onAddStream(MediaStream stream) {
			}
		});
		try {
			RTCRtpTransceiverInit init = new RTCRtpTransceiverInit();
			init.direction = RTCRtpTransceiverDirection.RECV_ONLY;
			viewer.addTransceiver(MediaType.VIDEO, init);
			viewer.addTransceiver(MediaType.AUDIO, init);
			RTCSessionDescription offer = Rtc.createOffer(viewer, new RTCOfferOptions()).get(5, TimeUnit.SECONDS);
			Rtc.setLocal(viewer, offer).get(5, TimeUnit.SECONDS);
			Thread.sleep(500);
			HttpResponse<String> r = send("POST", "/whep/r6", "application/sdp", viewer.getLocalDescription().sdp);
			assertEquals(201, r.statusCode(), r.body());
			String location = r.headers().firstValue("Location").orElseThrow();
			Rtc.setRemote(viewer, new RTCSessionDescription(RTCSdpType.ANSWER, r.body())).get(5, TimeUnit.SECONDS);

			long end = System.currentTimeMillis() + 15000;
			while (frames.get() < 30 && System.currentTimeMillis() < end) {
				Thread.sleep(100);
			}
			assertTrue(frames.get() >= 30, "WHEP viewer decodes video, got " + frames.get());
			assertEquals(200, send("DELETE", location, null, null).statusCode());
		}
		finally {
			viewer.close();
		}
	}

	@Test
	@Order(7)
	void whipPublisherIsForwarded() throws Exception {
		TestClient bob = client("bob", "r7", Map.of());
		TestClient obs = new TestClient("obs", factory);
		RTCPeerConnection pc = factory.createPeerConnection(new RTCConfiguration(), new PeerConnectionObserver() {
			@Override
			public void onIceCandidate(RTCIceCandidate candidate) {
			}

			@Override
			public void onAddStream(MediaStream stream) {
			}
		});
		var source = new dev.onvoid.webrtc.media.video.CustomVideoSource();
		pc.addTrack(factory.createVideoTrack("whip-v", source), List.of("whip"));
		var pump = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
		pump.scheduleAtFixedRate(() -> {
			var b = dev.onvoid.webrtc.media.video.NativeI420Buffer.allocate(320, 240);
			var f = new dev.onvoid.webrtc.media.video.VideoFrame(b, System.nanoTime());
			source.pushFrame(f);
			f.release();
		}, 0, 33, TimeUnit.MILLISECONDS);
		try {
			RTCSessionDescription offer = Rtc.createOffer(pc, new RTCOfferOptions()).get(5, TimeUnit.SECONDS);
			Rtc.setLocal(pc, offer).get(5, TimeUnit.SECONDS);
			Thread.sleep(500);
			HttpResponse<String> r = send("POST", "/whip/r7?name=obs", "application/sdp", pc.getLocalDescription().sdp);
			assertEquals(201, r.statusCode(), r.body());
			Rtc.setRemote(pc, new RTCSessionDescription(RTCSdpType.ANSWER, r.body())).get(5, TimeUnit.SECONDS);
			JsonNode published = bob.awaitNotification("trackPublished", 5000);
			assertNotNull(published);
			assertTrue(bob.awaitMore(published.get("trackId").asText(), 30, 15000), "WHIP stream forwarded");
			String location = r.headers().firstValue("Location").orElseThrow();
			assertEquals(200, send("DELETE", location, null, null).statusCode());
			assertNotNull(bob.awaitNotification("peerLeft", 3000));
		}
		finally {
			pump.shutdownNow();
			pc.close();
			obs.close();
		}
	}

	@Test
	@Order(8)
	void restApiReportsState() throws Exception {
		TestClient alice = client("alice", "r8", Map.of());
		alice.publish("VP8", true, true);
		TestClient bob = client("bob", "r8", Map.of());
		assertTrue(bob.awaitMore(trackOf(alice, "video", bob), 30, 15000));

		JsonNode server = get("/api/server");
		assertTrue(server.get("tracks").asInt() >= 2);
		JsonNode room = get("/api/rooms/r8");
		assertEquals(2, room.get("peers").size());
		JsonNode stats = get("/api/rooms/r8/peers/" + bob.peerId + "/stats");
		assertTrue(stats.path("subscriberTransport").path("candidatePair").has("currentRoundTripTime"), stats.toString());

		assertEquals(200, send("DELETE", "/api/rooms/r8/peers/" + alice.peerId, null, null).statusCode());
		assertNotNull(bob.awaitNotification("peerLeft", 3000));
		assertEquals(404, send("GET", "/api/rooms/nope", null, null).statusCode());
	}

	@Test
	@Order(9)
	void meshOfFourPublishersWithMixedCodecs() throws Exception {
		String[] codecs = {"VP8", "H264", "VP8", "H264"};
		List<TestClient> pubs = new ArrayList<>();
		for (int i = 0; i < codecs.length; i++) {
			TestClient c = client("p" + i, "r9", Map.of());
			c.publish(codecs[i], true, true);
			pubs.add(c);
		}
		TestClient viewer = client("viewer", "r9", Map.of());
		for (TestClient p : pubs) {
			String v = trackOf(p, "video", viewer);
			assertTrue(viewer.awaitMore(v, 45, 20000), "viewer decodes video of " + p.name);
			assertTrue(viewer.awaitMore(trackOf(p, "audio", viewer), 24000, 10000), "viewer hears " + p.name);
			assertEquals("FORWARD", slotOf(viewer, v).get("mode").asText());
		}
		for (TestClient p : pubs) {
			for (TestClient other : pubs) {
				if (other != p) {
					assertTrue(p.awaitMore(trackOf(other, "video", p), 30, 20000), p.name + " sees " + other.name);
				}
			}
		}

		TestClient gone = pubs.remove(0);
		gone.close();
		clients.remove(gone);
		assertNotNull(viewer.awaitNotification("peerLeft", 5000));
		for (TestClient p : pubs) {
			assertTrue(viewer.awaitMore(trackOf(p, "video", viewer), 30, 10000), "others continue after a leave");
		}

		TestClient late = client("late", "r9", Map.of());
		late.publish("VP8", true, false);
		assertTrue(viewer.awaitMore(trackOf(late, "video", viewer), 30, 15000), "late publisher reuses a free slot");
	}

	@Test
	@Order(10)
	void transcodesOpusIntoPcmu() throws Exception {
		TestClient alice = client("alice", "r10", Map.of());
		alice.publish("VP8", false, true);

		TestClient bob = new TestClient("bob", factory);
		bob.answerAudioCodec = "PCMU";
		bob.connect("ws://localhost:" + port + "/ws");
		bob.join("r10", Map.of());
		clients.add(bob);

		String audio = trackOf(alice, "audio", bob);
		assertTrue(bob.awaitMore(audio, 48000, 15000), "bob decodes alice's audio transcoded to PCMU: "
				+ get("/api/rooms/r10/peers/" + bob.peerId + "/stats"));
		JsonNode slot = slotOf(bob, audio);
		assertEquals("TRANSCODE", slot.get("mode").asText(), slot.toString());
		assertEquals("PCMU", slot.get("codec").asText());
	}
}
