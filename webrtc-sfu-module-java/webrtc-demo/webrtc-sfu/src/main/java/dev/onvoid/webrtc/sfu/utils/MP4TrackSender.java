package dev.onvoid.webrtc.sfu.utils;

import dev.onvoid.webrtc.media.video.*;
import org.bytedeco.javacv.Frame;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

public class MP4TrackSender {
    private MP4Streamer mp4Streamer;
    private List<VideoTrack> videoTrack;
    private final int mtuSize = 1200; // 根据您的网络环境设置 MTU 大小
    private boolean isSending = false;

    public MP4TrackSender(String mp4File, List<VideoTrack> videoTrack) {
        this.mp4Streamer = new MP4Streamer(mp4File);
        this.videoTrack = videoTrack;
    }

    public void start() throws IOException {
        mp4Streamer.initialize();
        isSending = true;
        sendNextFrame();
    }

    private void sendNextFrame() {
//        if (!isSending) {
//            return;
//        }
//        try {
//            Frame frame = mp4Streamer.getNextFrame();
//            if (frame != null) {
//                ByteBuffer rtpPacket = mp4Streamer.getRTPPacket(frame, new VideoEncoder().getCodecContext(), mtuSize);
//                if (rtpPacket != null) {
//                    // TODO: 将 RTP 包发送到 vid eoTrack
//                    int width = frame.imageWidth;
//                    int height = frame.imageHeight;
//                    I420Buffer buffer =  NativeI420Buffer.wrap(width, height, rtpPacket, width, rtpPacket, width/2, rtpPacket, width/2);
//                    VideoFrame videoFrame = new VideoFrame(buffer, 0, frame.timestamp);
//                    VideoTrackSink videoTrackSink = new VideoTrackSink() {
//                        @Override
//                        public void onVideoFrame(VideoFrame frame) {
//
//                        }
//                    };
//                    for(VideoTrack videoTrack : videoTrack){
//                        videoTrack.addSink(videoTrackSink);
//                    }
//                    videoTrackSink.onVideoFrame(videoFrame);
//                }
//            }
//            long delay = (long) (1000.0 / 30); // 假设帧率为 30 fps
//            Thread.sleep(delay);
//            sendNextFrame();
//        } catch (IOException | InterruptedException e) {
//            System.err.println("Error getting next frame: " + e.getMessage());
//        }
    }

    public void stop() throws IOException {
        isSending = false;
        mp4Streamer.stop();
    }
}