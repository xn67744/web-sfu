package com.mti.webrtc.sfu.media;

import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.rtc.Frames;
import com.mti.webrtc.sfu.rtc.MediaKind;
import com.mti.webrtc.sfu.room.Room;
import com.mti.webrtc.sfu.room.RoomEventListener;
import com.mti.webrtc.sfu.room.RoomManager;
import dev.onvoid.webrtc.media.video.I420Buffer;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrack;
import dev.onvoid.webrtc.media.video.VideoTrackSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/** Attaches the {@link VideoFrameProcessor} beans to published video tracks. */
@Service
public class MediaProcessingService implements RoomEventListener {

	private static final Logger LOG = LoggerFactory.getLogger(MediaProcessingService.class);

	private final List<VideoFrameProcessor> processors;
	private final Executor workers;
	private final Map<String, List<Tap>> taps = new ConcurrentHashMap<>();

	public MediaProcessingService(RoomManager manager, ObjectProvider<VideoFrameProcessor> processors) {
		this.processors = processors.orderedStream().toList();
		this.workers = manager.engine().workers();
		if (!this.processors.isEmpty()) {
			manager.addListener(this);
			LOG.info("Video processors: {}", this.processors.stream().map(p -> p.getClass().getSimpleName()).toList());
		}
	}

	private final class Tap implements VideoTrackSink {
		final TrackForwarder track;
		final VideoFrameProcessor processor;
		final long intervalNs;
		final AtomicBoolean busy = new AtomicBoolean();
		volatile long lastNs;

		Tap(TrackForwarder track, VideoFrameProcessor processor) {
			this.track = track;
			this.processor = processor;
			this.intervalNs = (long) (1_000_000_000L / Math.max(0.01, processor.maxFps()));
		}

		@Override
		public void onVideoFrame(VideoFrame frame) {
			long now = System.nanoTime();
			if (now - lastNs < intervalNs || !busy.compareAndSet(false, true)) {
				return;
			}
			lastNs = now;
			I420Buffer copy = Frames.ownedI420(frame.buffer);
			workers.execute(() -> {
				try {
					processor.process(track, copy);
				}
				catch (Throwable t) {
					LOG.warn("{} failed on {}: {}", processor.getClass().getSimpleName(), track.trackId(), t.toString());
				}
				finally {
					copy.release();
					busy.set(false);
				}
			});
		}
	}

	@Override
	public void onTrackPublished(Room room, TrackForwarder track) {
		if (track.kind() != MediaKind.VIDEO || !(track.track() instanceof VideoTrack video)) {
			return;
		}
		List<Tap> list = new ArrayList<>();
		for (VideoFrameProcessor p : processors) {
			if (p.accepts(track)) {
				Tap tap = new Tap(track, p);
				video.addSink(tap);
				list.add(tap);
			}
		}
		if (!list.isEmpty()) {
			taps.put(track.trackId(), list);
		}
	}

	@Override
	public void onTrackUnpublished(Room room, TrackForwarder track) {
		List<Tap> list = taps.remove(track.trackId());
		if (list == null || !(track.track() instanceof VideoTrack video)) {
			return;
		}
		for (Tap tap : list) {
			video.removeSink(tap);
			tap.processor.onTrackEnded(track);
		}
	}
}
