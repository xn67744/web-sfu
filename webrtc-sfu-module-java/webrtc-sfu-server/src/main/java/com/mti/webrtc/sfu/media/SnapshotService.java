package com.mti.webrtc.sfu.media;

import com.mti.webrtc.sfu.forward.TrackForwarder;
import com.mti.webrtc.sfu.rtc.Frames;
import com.mti.webrtc.sfu.rtc.MediaKind;
import com.mti.webrtc.sfu.rtc.WebRtcEngine;
import com.mti.webrtc.sfu.room.SfuException;
import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.I420Buffer;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoTrack;
import dev.onvoid.webrtc.media.video.VideoTrackSink;
import org.springframework.stereotype.Service;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** JPEG still images of published video, taken from the server-side decoder output. */
@Service
public class SnapshotService {

	private final WebRtcEngine engine;

	public SnapshotService(WebRtcEngine engine) {
		this.engine = engine;
	}

	public CompletableFuture<byte[]> capture(TrackForwarder track, int maxWidth, float quality) {
		if (track.kind() != MediaKind.VIDEO || !(track.track() instanceof VideoTrack video)) {
			return CompletableFuture.failedFuture(SfuException.badRequest("not a video track: " + track.trackId()));
		}
		CompletableFuture<BufferedImage> frame = new CompletableFuture<>();
		AtomicBoolean taken = new AtomicBoolean();
		VideoTrackSink sink = new VideoTrackSink() {
			@Override
			public void onVideoFrame(dev.onvoid.webrtc.media.video.VideoFrame f) {
				if (!taken.compareAndSet(false, true)) {
					return;
				}
				I420Buffer i420 = Frames.ownedI420(f.buffer);
				try {
					frame.complete(toImage(i420));
				}
				catch (Throwable t) {
					frame.completeExceptionally(t);
				}
				finally {
					i420.release();
				}
			}
		};
		video.addSink(sink);
		track.requestKeyFrame();
		return frame.orTimeout(3, TimeUnit.SECONDS)
				.whenCompleteAsync((img, e) -> video.removeSink(sink), engine.workers())
				.thenApplyAsync(img -> encode(scale(img, maxWidth), quality), engine.workers())
				.exceptionally(e -> {
					Throwable cause = e.getCause() != null ? e.getCause() : e;
					if (cause instanceof java.util.concurrent.TimeoutException) {
						throw new SfuException("TIMEOUT", "no video frame from " + track.trackId());
					}
					throw cause instanceof RuntimeException r ? r : new SfuException("SNAPSHOT", cause.toString());
				});
	}

	/** libyuv's 24BG layout is B,G,R in memory, which is exactly TYPE_3BYTE_BGR. */
	static BufferedImage toImage(I420Buffer i420) {
		BufferedImage img = new BufferedImage(i420.getWidth(), i420.getHeight(), BufferedImage.TYPE_3BYTE_BGR);
		byte[] pixels = ((DataBufferByte) img.getRaster().getDataBuffer()).getData();
		try {
			VideoBufferConverter.convertFromI420(i420, pixels, FourCC.BG24);
		}
		catch (Exception e) {
			throw new IllegalStateException("frame conversion failed", e);
		}
		return img;
	}

	private static BufferedImage scale(BufferedImage img, int maxWidth) {
		if (maxWidth <= 0 || img.getWidth() <= maxWidth) {
			return img;
		}
		int h = Math.max(1, img.getHeight() * maxWidth / img.getWidth());
		BufferedImage out = new BufferedImage(maxWidth, h, BufferedImage.TYPE_3BYTE_BGR);
		Graphics2D g = out.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.drawImage(img, 0, 0, maxWidth, h, null);
		g.dispose();
		return out;
	}

	private static byte[] encode(BufferedImage img, float quality) {
		ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (MemoryCacheImageOutputStream out = new MemoryCacheImageOutputStream(bytes)) {
			writer.setOutput(out);
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(quality <= 0 || quality > 1 ? 0.85f : quality);
			writer.write(null, new IIOImage(img, null, null), param);
		}
		catch (IOException e) {
			throw new SfuException("SNAPSHOT", "JPEG encoding failed: " + e.getMessage());
		}
		finally {
			writer.dispose();
		}
		return bytes.toByteArray();
	}
}
