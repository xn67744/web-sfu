package com.mti.webrtc.sfu.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.room.SfuException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Turns a short piece of document text into speech the cinema host can publish.
 * The voice is the speech sidecar (MMS-TTS), and the character times keep the highlight in step.
 */
@RestController
@RequestMapping("/api/reading")
public class DocumentReadingController {

	private static final Logger LOG = LoggerFactory.getLogger(DocumentReadingController.class);
	private static final int MAX_CHARS = 4000;
	private static final int MAX_STREAM_CHARS = 20000;

	private final SfuProperties props;
	private final ObjectMapper mapper = new ObjectMapper();
	private final HttpClient http = HttpClient.newHttpClient();
	private final Object lock = new Object();

	public DocumentReadingController(SfuProperties props) {
		this.props = props;
	}

	public static class SpeakRequest {
		public String text;
	}

	@PostMapping("/speak")
	public Map<String, Object> speak(@RequestBody SpeakRequest body) throws Exception {
		if (body == null || body.text == null || body.text.isBlank()) {
			throw SfuException.badRequest("没有可朗读的文字");
		}
		String text = body.text.strip();
		if (text.length() > MAX_CHARS) {
			throw SfuException.badRequest("这一段太长，请分成 " + MAX_CHARS + " 字以内");
		}
		synchronized (lock) {
			return synthesize(text);
		}
	}

	/**
	 * Streams CosyVoice audio as newline-delimited JSON so playback can start
	 * while the rest of the document is still being synthesized.
	 */
	@PostMapping(value = "/stream", produces = "application/x-ndjson")
	public StreamingResponseBody stream(@RequestBody SpeakRequest body) {
		if (body == null || body.text == null || body.text.isBlank()) {
			throw SfuException.badRequest("没有可朗读的文字");
		}
		String text = body.text.strip();
		if (text.length() > MAX_STREAM_CHARS) {
			throw SfuException.badRequest("文档太长，请分成 " + MAX_STREAM_CHARS + " 字以内");
		}
		String url = props.getTranslation().getSidecarUrl();
		if (url == null || url.isBlank()) {
			throw new SfuException("UNAVAILABLE", "没有配置朗读服务地址");
		}
		return output -> {
			synchronized (lock) {
				try {
					writeStream(url, text, output);
				}
				catch (SfuException e) {
					throw e;
				}
				catch (Exception e) {
					throw new SfuException("UNAVAILABLE", e.getMessage() == null ? "语音合成失败" : e.getMessage());
				}
			}
		};
	}

	private Map<String, Object> synthesize(String text) throws Exception {
		String url = props.getTranslation().getSidecarUrl();
		if (url == null || url.isBlank()) {
			throw new SfuException("UNAVAILABLE", "没有配置朗读服务地址");
		}
		long started = System.nanoTime();
		Gather gather = new Gather();
		WebSocket socket;
		try {
			socket = http.newWebSocketBuilder()
					.connectTimeout(Duration.ofSeconds(3))
					.buildAsync(URI.create(url), gather)
					.get(4, TimeUnit.SECONDS);
		}
		catch (Exception e) {
			throw new SfuException("UNAVAILABLE", "朗读服务未启动（" + url + "）。请先运行 tools/speech-translate");
		}
		try {
			gather.ready.get(4, TimeUnit.SECONDS);
			String lang = mostlyChinese(text) ? "zh" : "en";
			socket.sendText(mapper.writeValueAsString(Map.of("type", "speak", "text", text, "lang", lang)), true).join();
			try {
				gather.done.get(120, TimeUnit.SECONDS);
			}
			catch (ExecutionException e) {
				if (e.getCause() instanceof SfuException s) {
					throw s;
				}
				throw new SfuException("UNAVAILABLE", "语音合成失败");
			}
			if ("mock".equals(gather.engine)) {
				throw new SfuException("UNAVAILABLE", "朗读服务在模拟模式，没有真实语音");
			}
			if (gather.pcm.length == 0) {
				throw new SfuException("UNAVAILABLE", "语音合成没有产生音频");
			}
			byte[] wav = wav(gather.pcm, gather.sampleRate);
			LOG.info("Document speech synthesized, chars={} lang={} wavBytes={} marks={} ms={}",
					text.length(), lang, wav.length, gather.marks.size(), (System.nanoTime() - started) / 1_000_000L);
			return Map.of(
					"wavBase64", Base64.getEncoder().encodeToString(wav),
					"marks", gather.marks);
		}
		finally {
			socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").exceptionally(e -> null);
		}
	}

	private void writeStream(String url, String text, OutputStream output) throws Exception {
		long started = System.nanoTime();
		StreamPump pump = new StreamPump();
		WebSocket socket;
		try {
			socket = http.newWebSocketBuilder()
					.connectTimeout(Duration.ofSeconds(3))
					.buildAsync(URI.create(url), pump)
					.get(4, TimeUnit.SECONDS);
		}
		catch (Exception e) {
			throw new SfuException("UNAVAILABLE", "朗读服务未启动（" + url + "）。请先运行 tools/speech-translate");
		}
		boolean wrote = false;
		int chunks = 0;
		try {
			pump.ready.get(4, TimeUnit.SECONDS);
			String lang = mostlyChinese(text) ? "zh" : "en";
			Map<String, Object> request = new LinkedHashMap<>();
			request.put("type", "speak");
			request.put("text", text);
			request.put("lang", lang);
			request.put("stream", true);
			socket.sendText(mapper.writeValueAsString(request), true).join();
			while (true) {
				StreamPump.Event event = pump.events.poll(wrote ? 120 : 180, TimeUnit.SECONDS);
				if (event == null) {
					throw new SfuException("UNAVAILABLE", "语音合成超时");
				}
				if (event.error != null) {
					if (!wrote) {
						throw event.error;
					}
					writeLine(output, Map.of("type", "error", "message", event.error.getMessage()));
					break;
				}
				if (event.end) {
					writeLine(output, Map.of("type", "end"));
					break;
				}
				Map<String, Object> line = new LinkedHashMap<>();
				line.put("type", "chunk");
				line.put("sampleRate", event.sampleRate);
				line.put("textStart", event.textStart);
				line.put("textEnd", event.textEnd);
				line.put("final", event.finalChunk);
				line.put("pcmBase64", Base64.getEncoder().encodeToString(event.pcm));
				writeLine(output, line);
				wrote = true;
				chunks++;
			}
			LOG.info("Document speech streamed, chars={} chunks={} ms={}",
					text.length(), chunks, (System.nanoTime() - started) / 1_000_000L);
		}
		finally {
			socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").exceptionally(e -> null);
		}
	}

	private void writeLine(OutputStream output, Map<String, ?> line) throws Exception {
		output.write(mapper.writeValueAsString(line).getBytes(StandardCharsets.UTF_8));
		output.write('\n');
		output.flush();
	}

	private static boolean mostlyChinese(String text) {
		int cjk = 0;
		int letters = 0;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (c >= 0x4E00 && c <= 0x9FFF) {
				cjk++;
			}
			else if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')) {
				letters++;
			}
		}
		return cjk > 0 && cjk >= letters;
	}

	private static byte[] wav(byte[] pcm, int sampleRate) {
		int rate = sampleRate > 0 ? sampleRate : 16000;
		int data = pcm.length;
		byte[] out = new byte[44 + data];
		out[0] = 'R';
		out[1] = 'I';
		out[2] = 'F';
		out[3] = 'F';
		writeInt(out, 4, 36 + data);
		out[8] = 'W';
		out[9] = 'A';
		out[10] = 'V';
		out[11] = 'E';
		out[12] = 'f';
		out[13] = 'm';
		out[14] = 't';
		out[15] = ' ';
		writeInt(out, 16, 16);
		writeShort(out, 20, 1);
		writeShort(out, 22, 1);
		writeInt(out, 24, rate);
		writeInt(out, 28, rate * 2);
		writeShort(out, 32, 2);
		writeShort(out, 34, 16);
		out[36] = 'd';
		out[37] = 'a';
		out[38] = 't';
		out[39] = 'a';
		writeInt(out, 40, data);
		System.arraycopy(pcm, 0, out, 44, data);
		return out;
	}

	private static void writeInt(byte[] out, int offset, int value) {
		out[offset] = (byte) value;
		out[offset + 1] = (byte) (value >> 8);
		out[offset + 2] = (byte) (value >> 16);
		out[offset + 3] = (byte) (value >> 24);
	}

	private static void writeShort(byte[] out, int offset, int value) {
		out[offset] = (byte) value;
		out[offset + 1] = (byte) (value >> 8);
	}

	private final class Gather implements WebSocket.Listener {
		private final StringBuilder text = new StringBuilder();
		private final CompletableFuture<Void> ready = new CompletableFuture<>();
		private final CompletableFuture<Void> done = new CompletableFuture<>();
		private byte[] pending = new byte[0];
		private byte[] pcm = new byte[0];
		private int sampleRate = 16000;
		private String engine = "";
		private List<Map<String, Integer>> marks = List.of();

		@Override
		public void onOpen(WebSocket webSocket) {
			webSocket.request(1);
		}

		@Override
		public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
			text.append(data);
			if (last) {
				String message = text.toString();
				text.setLength(0);
				readText(message);
			}
			webSocket.request(1);
			return null;
		}

		@Override
		public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
			byte[] chunk = new byte[data.remaining()];
			data.get(chunk);
			byte[] joined = new byte[pending.length + chunk.length];
			System.arraycopy(pending, 0, joined, 0, pending.length);
			System.arraycopy(chunk, 0, joined, pending.length, chunk.length);
			pending = joined;
			if (last) {
				pcm = pending;
				pending = new byte[0];
				done.complete(null);
			}
			webSocket.request(1);
			return null;
		}

		@Override
		public void onError(WebSocket webSocket, Throwable error) {
			done.completeExceptionally(new SfuException("UNAVAILABLE", "朗读服务中断"));
			ready.completeExceptionally(error);
		}

		private void readText(String message) {
			try {
				JsonNode node = mapper.readTree(message);
				String type = node.path("type").asText();
				if ("ready".equals(type)) {
					ready.complete(null);
					return;
				}
				if ("error".equals(type)) {
					done.completeExceptionally(new SfuException("UNAVAILABLE",
							node.path("message").asText("语音合成失败")));
					return;
				}
				if ("speech".equals(type)) {
					sampleRate = node.path("sampleRate").asInt(16000);
					engine = node.path("engine").asText("");
					List<Map<String, Integer>> parsed = new ArrayList<>();
					for (JsonNode mark : node.path("marks")) {
						int pos = mark.path("pos").asInt(-1);
						int len = mark.path("len").asInt(0);
						int ms = mark.path("ms").asInt(-1);
						if (pos >= 0 && len > 0 && ms >= 0) {
							parsed.add(Map.of("pos", pos, "len", len, "ms", ms));
						}
					}
					marks = parsed;
				}
			}
			catch (Exception e) {
				done.completeExceptionally(new SfuException("UNAVAILABLE", "朗读服务返回了无法解析的内容"));
			}
		}
	}

	private final class StreamPump implements WebSocket.Listener {
		private final StringBuilder text = new StringBuilder();
		private final CompletableFuture<Void> ready = new CompletableFuture<>();
		private final BlockingQueue<Event> events = new LinkedBlockingQueue<>();
		private byte[] pending = new byte[0];
		private int sampleRate = 22050;
		private int textStart;
		private int textEnd;
		private boolean finalChunk;

		@Override
		public void onOpen(WebSocket webSocket) {
			webSocket.request(1);
		}

		@Override
		public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
			text.append(data);
			if (last) {
				String message = text.toString();
				text.setLength(0);
				readText(message);
			}
			webSocket.request(1);
			return null;
		}

		@Override
		public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
			byte[] chunk = new byte[data.remaining()];
			data.get(chunk);
			byte[] joined = new byte[pending.length + chunk.length];
			System.arraycopy(pending, 0, joined, 0, pending.length);
			System.arraycopy(chunk, 0, joined, pending.length, chunk.length);
			pending = joined;
			if (last) {
				Event event = new Event();
				event.sampleRate = sampleRate;
				event.textStart = textStart;
				event.textEnd = textEnd;
				event.finalChunk = finalChunk;
				event.pcm = pending;
				pending = new byte[0];
				events.add(event);
			}
			webSocket.request(1);
			return null;
		}

		@Override
		public void onError(WebSocket webSocket, Throwable error) {
			Event event = new Event();
			event.error = new SfuException("UNAVAILABLE", "朗读服务中断");
			events.add(event);
			ready.completeExceptionally(error);
		}

		private void readText(String message) {
			try {
				JsonNode node = mapper.readTree(message);
				String type = node.path("type").asText();
				if ("ready".equals(type)) {
					ready.complete(null);
					return;
				}
				if ("error".equals(type)) {
					Event event = new Event();
					event.error = new SfuException("UNAVAILABLE", node.path("message").asText("语音合成失败"));
					events.add(event);
					return;
				}
				if ("speech-end".equals(type)) {
					Event event = new Event();
					event.end = true;
					events.add(event);
					return;
				}
				if ("speech-chunk".equals(type)) {
					sampleRate = node.path("sampleRate").asInt(22050);
					textStart = node.path("textStart").asInt(0);
					textEnd = node.path("textEnd").asInt(0);
					finalChunk = node.path("final").asBoolean(false);
				}
			}
			catch (Exception e) {
				Event event = new Event();
				event.error = new SfuException("UNAVAILABLE", "朗读服务返回了无法解析的内容");
				events.add(event);
			}
		}

		private static final class Event {
			private boolean end;
			private boolean finalChunk;
			private int sampleRate;
			private int textStart;
			private int textEnd;
			private byte[] pcm = new byte[0];
			private SfuException error;
		}
	}
}
