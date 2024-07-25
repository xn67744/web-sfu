package dev.onvoid.webrtc.sfu.media;

import dev.onvoid.webrtc.media.audio.AudioTrackSink;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrackSink;

public class MyAudioTrackSink implements AudioTrackSink {

    @Override
    public void onData(byte[] data, int bitsPerSample, int sampleRate, int channels, int frames) {
        System.out.println("获取到音频");
    }
}
