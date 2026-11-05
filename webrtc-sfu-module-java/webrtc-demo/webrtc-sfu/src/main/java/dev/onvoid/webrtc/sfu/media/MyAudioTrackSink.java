package dev.onvoid.webrtc.sfu.media;

import dev.onvoid.webrtc.media.audio.AudioTrackSink;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import dev.onvoid.webrtc.sfu.utils.AudioStorageService;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class MyAudioTrackSink implements AudioTrackSink {

    private AudioStorageService audioStorageService;

    public MyAudioTrackSink(AudioStorageService audioStorageService) {
        this.audioStorageService = audioStorageService;
    }

    @Override
    public void onData(byte[] data, int bitsPerSample, int sampleRate, int channels, int frames) {
        if(NewPeerConnectionClient.record){
            if (data == null || data.length == 0) {
                log.debug("Received null or empty audio data");
                return;
            }

            // Log received data length and expected frame size
            int expectedDataLength = frames * channels * (bitsPerSample / 8);
            log.debug("Received data length: {}, Expected data length: {}", data.length, expectedDataLength);

            // Check if data length matches the expected length
            if (data.length != expectedDataLength) {
                log.debug("Data length does not match the expected length, skipping...");
                return;
            }

            // 检查数据是否全是0
            boolean allZero = true;
            for (byte b : data) {
                if (b != 0) {
                    allZero = false;
                    break;
                }
            }

            if (allZero) {
                log.debug("Data contains only zeros, skipping...");
                return;
            }

            log.debug("Received audio data: bitsPerSample={}, sampleRate={}, channels={}, frames={}",
                    bitsPerSample, sampleRate, channels, frames);
            try {
                audioStorageService.saveAudioData(data);
            } catch (Exception e) {
                log.error("Failed to save audio data", e);
            }
        }

    }
}
