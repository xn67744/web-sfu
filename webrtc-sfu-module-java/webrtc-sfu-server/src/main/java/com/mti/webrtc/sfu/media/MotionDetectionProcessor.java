package com.mti.webrtc.sfu.media;

import com.mti.webrtc.sfu.config.SfuProperties;
import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.room.Peer;
import com.mti.webrtc.sfu.room.RoomManager;
import dev.onvoid.webrtc.media.video.I420Buffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Built-in analysis example: compares the luma of consecutive sampled frames on a coarse grid and notifies the
 * room ("motion") when the scene changes, e.g. for ingested surveillance cameras.
 */
@Component
@ConditionalOnProperty(prefix = "sfu.motion", name = "enabled", havingValue = "true")
public class MotionDetectionProcessor implements VideoFrameProcessor {

	private static final Logger LOG = LoggerFactory.getLogger(MotionDetectionProcessor.class);
	private static final int GRID_W = 32;
	private static final int GRID_H = 18;

	private final SfuProperties.Motion cfg;
	private final RoomManager manager;
	private final Map<String, State> states = new ConcurrentHashMap<>();

	private static final class State {
		float[] previous;
		long lastEventMs;
	}

	public MotionDetectionProcessor(SfuProperties props, RoomManager manager) {
		this.cfg = props.getMotion();
		this.manager = manager;
	}

	@Override
	public boolean accepts(TrackForwarder track) {
		return true;
	}

	@Override
	public double maxFps() {
		return cfg.getSampleFps();
	}

	@Override
	public void process(TrackForwarder track, I420Buffer frame) {
		float[] grid = lumaGrid(frame);
		State state = states.computeIfAbsent(track.trackId(), k -> new State());
		float[] prev = state.previous;
		state.previous = grid;
		if (prev == null) {
			return;
		}
		double diff = 0;
		for (int i = 0; i < grid.length; i++) {
			diff += Math.abs(grid[i] - prev[i]);
		}
		double score = diff / grid.length;
		long now = System.currentTimeMillis();
		if (score >= cfg.getThreshold() && now - state.lastEventMs >= cfg.getCooldown().toMillis()) {
			state.lastEventMs = now;
			LOG.info("Motion on {} (score {})", track.trackId(), String.format("%.1f", score));
			Peer peer = manager.peer(track.peerId());
			if (peer != null) {
				peer.room().broadcast("motion", Map.of("trackId", track.trackId(), "peerId", track.peerId(),
						"score", Math.round(score * 10) / 10.0, "time", now), null);
			}
		}
	}

	static float[] lumaGrid(I420Buffer frame) {
		int w = frame.getWidth();
		int h = frame.getHeight();
		int stride = frame.getStrideY();
		ByteBuffer y = frame.getDataY();
		float[] grid = new float[GRID_W * GRID_H];
		int stepX = Math.max(1, w / (GRID_W * 4));
		int stepY = Math.max(1, h / (GRID_H * 4));
		for (int gy = 0; gy < GRID_H; gy++) {
			int y0 = gy * h / GRID_H;
			int y1 = (gy + 1) * h / GRID_H;
			for (int gx = 0; gx < GRID_W; gx++) {
				int x0 = gx * w / GRID_W;
				int x1 = (gx + 1) * w / GRID_W;
				long sum = 0;
				int n = 0;
				for (int py = y0; py < y1; py += stepY) {
					int row = py * stride;
					for (int px = x0; px < x1; px += stepX) {
						sum += y.get(row + px) & 0xff;
						n++;
					}
				}
				grid[gy * GRID_W + gx] = n == 0 ? 0 : (float) sum / n;
			}
		}
		return grid;
	}

	@Override
	public void onTrackEnded(TrackForwarder track) {
		states.remove(track.trackId());
	}
}
