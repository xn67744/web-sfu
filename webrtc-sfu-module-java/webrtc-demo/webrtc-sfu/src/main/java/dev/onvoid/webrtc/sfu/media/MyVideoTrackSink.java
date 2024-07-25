package dev.onvoid.webrtc.sfu.media;

import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrackSink;

public class MyVideoTrackSink implements VideoTrackSink {
    @Override
    public void onVideoFrame(VideoFrame frame) {
        System.out.println("获取到frame");
    }
}
