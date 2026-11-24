package com.mti.webrtc.sfu.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.onvoid.webrtc.PeerConnectionFactory;
import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone load generator: real WebRTC publishers/viewers against a running SFU.
 * Run from the server module after mvn test-compile; see tools/loadtest for the wrapper scripts.
 */
public final class SfuLoadClient {

	private static final ObjectMapper JSON = new ObjectMapper();
	private static final HttpClient HTTP = HttpClient.newHttpClient();

	private SfuLoadClient() {
	}

	public static void main(String[] args) throws Exception {
		Map<String, String> opt = parse(args);
		int rooms = number(opt, "rooms", 1);
		int publishers = number(opt, "publishers", 4);
		int viewers = number(opt, "viewers", 1);
		int fps = number(opt, "fps", 10);
		int width = number(opt, "width", 320);
		int height = number(opt, "height", 180);
		int duration = number(opt, "duration", 20);
		int poolSize = number(opt, "threads", 8);
		String quality = opt.getOrDefault("quality", "high");
		String subQuality = opt.getOrDefault("sub-quality", "auto");
		String ws = opt.getOrDefault("ws", "ws://127.0.0.1:8092/ws");
		String api = opt.getOrDefault("api", "http://127.0.0.1:8092/api/server");
		String label = opt.getOrDefault("label", "scenario");
		String out = opt.getOrDefault("out", "metrics.json");
		int cap = switch (quality) {
			case "high" -> 2500;
			case "mid" -> 1200;
			case "low" -> 600;
			default -> throw new IllegalArgumentException("quality must be high|mid|low");
		};
		boolean noMedia = opt.containsKey("no-media");

		System.out.printf("LOAD start label=%s rooms=%d publishers/room=%d viewers/room=%d quality=%s(%dkbps) sub=%s fps=%d frame=%dx%d duration=%ds%n",
				label, rooms, publishers, viewers, quality, cap, subQuality, fps, width, height, duration);
		long t0 = System.currentTimeMillis();
		HeadlessAudioDeviceModule adm = new HeadlessAudioDeviceModule();
		adm.initPlayout();
		adm.startPlayout();
		PeerConnectionFactory factory = new PeerConnectionFactory(adm);
		List<TestClient> clients = new CopyOnWriteArrayList<>();
		List<String> errors = new CopyOnWriteArrayList<>();
		ExecutorService pool = Executors.newFixedThreadPool(poolSize);
		try {
			List<CompletableFuture<Void>> setup = new ArrayList<>();
			for (int r = 1; r <= rooms; r++) {
				String room = label + "-r" + r;
				for (int p = 1; p <= publishers; p++) {
					final String name = room + "-pub" + p;
					setup.add(CompletableFuture.runAsync(() -> {
						try {
							TestClient c = new TestClient(name, factory);
							c.connect(ws);
							c.join(room, Map.of("autoSubscribe", false));
							if (!noMedia) {
								c.fps = fps;
								c.frameWidth = width;
								c.frameHeight = height;
								c.maxBitrateKbps = cap;
								c.noise = true;
								c.publish(null, true, false);
							}
							clients.add(c);
						}
						catch (Exception e) {
							errors.add("publisher " + name + ": " + e);
						}
					}, pool));
				}
			}
			CompletableFuture.allOf(setup.toArray(CompletableFuture[]::new)).get(180, TimeUnit.SECONDS);
			System.out.printf("LOAD publishers ready=%d errors=%d elapsed=%ds%n",
					clients.size(), errors.size(), (System.currentTimeMillis() - t0) / 1000);

			List<TestClient> watchers = new CopyOnWriteArrayList<>();
			List<CompletableFuture<Void>> subSetup = new ArrayList<>();
			for (int r = 1; r <= rooms; r++) {
				String room = label + "-r" + r;
				for (int v = 1; v <= viewers; v++) {
					final String name = room + "-view" + v;
					subSetup.add(CompletableFuture.runAsync(() -> {
						try {
							TestClient c = new TestClient(name, factory);
							c.connect(ws);
							c.join(room, Map.of("autoSubscribe", true));
							clients.add(c);
							watchers.add(c);
							if (!"auto".equals(subQuality)) {
								applyQuality(c, subQuality);
							}
						}
						catch (Exception e) {
							errors.add("viewer " + name + ": " + e);
						}
					}, pool));
				}
			}
			CompletableFuture.allOf(subSetup.toArray(CompletableFuture[]::new)).get(180, TimeUnit.SECONDS);
			System.out.printf("LOAD viewers ready=%d errors=%d elapsed=%ds%n",
					watchers.size(), errors.size(), (System.currentTimeMillis() - t0) / 1000);

			long mediaDeadline = System.currentTimeMillis() + 20000;
			for (TestClient viewer : watchers) {
				while (viewer.received.isEmpty() && System.currentTimeMillis() < mediaDeadline) {
					Thread.sleep(100);
				}
			}
			int withMedia = 0;
			long framesAtStart = 0;
			for (TestClient viewer : watchers) {
				if (!viewer.received.isEmpty()) {
					withMedia++;
				}
				for (AtomicInteger n : viewer.received.values()) {
					framesAtStart += n.get();
				}
			}
			System.out.printf("LOAD media viewers=%d/%d errors=%d%n", withMedia, watchers.size(), errors.size());

			System.out.println("t_sec,rooms,peers,tracks,subscriptions,ingress_kbps,heap_used_mb,threads,system_load,decoded_frames_delta");
			ArrayNode samples = JSON.createArrayNode();
			long framesPrev = framesAtStart;
			for (int s = 1; s <= duration; s++) {
				JsonNode stats = JSON.readTree(httpGet(api));
				long frames = 0;
				for (TestClient viewer : watchers) {
					for (AtomicInteger n : viewer.received.values()) {
						frames += n.get();
					}
				}
				ObjectNode row = JSON.createObjectNode();
				row.put("tSec", s);
				copy(stats, row, "rooms");
				copy(stats, row, "peers");
				copy(stats, row, "tracks");
				copy(stats, row, "subscriptions");
				row.put("ingressKbps", Math.round(stats.path("ingressBitrateBps").asLong() / 1000.0));
				copy(stats, row, "heapUsedMb");
				copy(stats, row, "threads");
				copy(stats, row, "systemLoad");
				row.put("decodedFramesDelta", frames - framesPrev);
				framesPrev = frames;
				samples.add(row);
				System.out.printf("%d,%s,%s,%s,%s,%d,%s,%s,%s,%d%n", row.get("tSec").asInt(), row.get("rooms"),
						row.get("peers"), row.get("tracks"), row.get("subscriptions"), row.get("ingressKbps").asInt(),
						row.get("heapUsedMb"), row.get("threads"), row.get("systemLoad"), row.get("decodedFramesDelta").asLong());
				Thread.sleep(1000);
			}

			ObjectNode report = JSON.createObjectNode();
			report.put("label", label);
			report.put("rooms", rooms);
			report.put("publishersPerRoom", publishers);
			report.put("viewersPerRoom", viewers);
			report.put("quality", quality);
			report.put("publisherCapKbps", cap);
			report.put("subQuality", subQuality);
			report.put("noMedia", noMedia);
			report.put("fps", fps);
			report.put("frame", width + "x" + height);
			report.put("durationSec", duration);
			report.put("publishersConnected", clients.size() - watchers.size());
			report.put("viewersWithMedia", withMedia);
			report.put("viewerCount", watchers.size());
			report.put("setupErrors", errors.size());
			report.set("errors", strings(errors));
			report.set("samples", samples);
			Files.createDirectories(Path.of(out).toAbsolutePath().getParent());
			Files.writeString(Path.of(out), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report));
			System.out.println("LOAD done out=" + out + " errors=" + errors.size());
		}
		finally {
			pool.shutdownNow();
			clients.forEach(TestClient::close);
			factory.dispose();
			adm.stopPlayout();
			adm.dispose();
		}
	}

	private static void applyQuality(TestClient viewer, String subQuality) throws Exception {
		JsonNode room = viewer.call("getRoom", Map.of());
		for (JsonNode peer : room.path("peers")) {
			for (JsonNode track : peer.path("tracks")) {
				if (!"video".equals(track.path("kind").asText())) {
					continue;
				}
				Map<String, Object> q = new HashMap<>();
				q.put("trackId", track.path("trackId").asText());
				if ("800".equals(subQuality) || "mid".equals(subQuality)) {
					q.put("mode", "transcode");
					q.put("maxBitrateKbps", 800);
					q.put("scaleResolutionDownBy", 1.5);
				}
				else if ("300".equals(subQuality) || "low".equals(subQuality)) {
					q.put("mode", "transcode");
					q.put("maxBitrateKbps", 300);
					q.put("scaleResolutionDownBy", 3);
				}
				else {
					q.put("mode", "forward");
				}
				try {
					viewer.call("setQuality", q);
				}
				catch (Exception ignored) {
					// Track may not be subscribed yet; the first offer is still on its way.
				}
			}
		}
	}

	private static String httpGet(String url) throws Exception {
		HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(url)).build(),
				HttpResponse.BodyHandlers.ofString());
		if (r.statusCode() != 200) {
			throw new IllegalStateException("GET " + url + " -> " + r.statusCode());
		}
		return r.body();
	}

	private static void copy(JsonNode from, ObjectNode to, String key) {
		JsonNode v = from.get(key);
		if (v != null) {
			to.set(key, v);
		}
	}

	private static ArrayNode strings(List<String> values) {
		ArrayNode a = JSON.createArrayNode();
		values.forEach(a::add);
		return a;
	}

	private static Map<String, String> parse(String[] args) {
		Map<String, String> m = new HashMap<>();
		for (int i = 0; i < args.length; i++) {
			String key = args[i].replaceFirst("^--", "");
			if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
				m.put(key, args[++i]);
			}
			else {
				m.put(key, "true");
			}
		}
		return m;
	}

	private static int number(Map<String, String> opt, String key, int fallback) {
		String v = opt.get(key);
		return v == null ? fallback : Integer.parseInt(v);
	}
}
