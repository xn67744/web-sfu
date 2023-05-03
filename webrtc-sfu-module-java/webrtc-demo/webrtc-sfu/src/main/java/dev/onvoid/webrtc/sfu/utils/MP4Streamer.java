package dev.onvoid.webrtc.sfu.utils;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.ffmpeg.global.avcodec;
import org.bytedeco.ffmpeg.global.avformat;
import org.bytedeco.ffmpeg.global.avutil;

import java.io.IOException;
import java.nio.ByteBuffer;

public class MP4Streamer {
    private final String mp4File;
    private FFmpegFrameGrabber grabber;

    public MP4Streamer(String mp4File) {
        this.mp4File = mp4File;
    }

    public void initialize() throws IOException {
        avformat.av_register_all();
        grabber = new FFmpegFrameGrabber(mp4File);
        grabber.start();
    }

    public Frame getNextFrame() throws IOException {
        return grabber.grab();
    }

    public ByteBuffer getRTPPacket(Frame frame, AVCodecContext codecContext, int mtuSize) {
        if (frame == null) {
            return null;
        }

        VideoEncoder videoEncoder = new VideoEncoder();
        AVPacket packet = videoEncoder.encode(frame);
        if (packet == null) {
            return null;
        }

        // 将 AVPacket 转换为 ByteBuffer
        ByteBuffer rtpPacket = packet.data().capacity(packet.size()).asBuffer();

        // 这里可以根据需要对 RTP 包进行进一步处理，例如分片等。
        // 注意，您需要确保分片后的数据符合 RTP 和 WebRTC 的要求。

        // 清理资源
        avcodec.av_packet_unref(packet);
        videoEncoder.close();

        return rtpPacket;
    }

    public AVRational getTimeBase(int type) {
        if (0 == type) {
            return grabber.getFormatContext().streams(grabber.getAudioStream()).time_base();
        } else {
            return grabber.getFormatContext().streams(grabber.getVideoStream()).time_base();
        }
    }

    public void stop() throws IOException {
        grabber.stop();
    }
}