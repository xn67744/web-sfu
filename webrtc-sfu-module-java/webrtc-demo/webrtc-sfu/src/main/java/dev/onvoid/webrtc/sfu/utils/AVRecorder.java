package dev.onvoid.webrtc.sfu.utils;

import lombok.extern.slf4j.Slf4j;
import org.bytedeco.javacv.FFmpegFrameRecorder;
import org.bytedeco.javacv.Frame;

@Slf4j
public class AVRecorder {
    private FFmpegFrameRecorder videoRecorder;
    private FFmpegFrameRecorder audioRecorder;

    public AVRecorder(String videoOutputPath, String audioOutputPath, int width, int height, int frameRate, int audioChannels) throws Exception {
        try {
//            FFmpegLogCallback.set();
//            avutil.av_log_set_level(avutil.AV_LOG_DEBUG);
            // Initialize video recorder
//            videoRecorder = new FFmpegFrameRecorder(videoOutputPath, width, height, audioChannels);
//            videoRecorder.setVideoCodec(AV_CODEC_ID_H264);
//            videoRecorder.setFormat("mp4");
//            videoRecorder.setFrameRate(frameRate);
//            videoRecorder.setSampleRate(44100);
//            videoRecorder.setAudioBitrate(192000);
//            videoRecorder.setPixelFormat(AV_PIX_FMT_YUV420P);
//            videoRecorder.start();
//            log.info("Video FFmpegFrameRecorder started successfully");

            // Initialize audio recorder
//            audioRecorder = new FFmpegFrameRecorder(audioOutputPath,  1);
//            audioRecorder.setAudioCodec(AV_CODEC_ID_MP3);
//            audioRecorder.setFormat("mp3");
//            audioRecorder.setSampleRate(16000);
//            audioRecorder.setAudioBitrate(192000);
//            audioRecorder.start();
//            log.info("Audio FFmpegFrameRecorder started successfully");
        } catch (Exception e) {
            log.error("Failed to start FFmpegFrameRecorder", e);
            throw new RuntimeException("Failed to start FFmpegFrameRecorder", e);
        }
    }

    public void recordVideo(Frame frame) throws Exception {
        try {
            if (frame != null) {
                videoRecorder.record(frame);
            }
        } catch (Exception e) {
            log.error("Failed to record video frame", e);
            throw new RuntimeException("Failed to record video frame", e);
        }
    }

    public void recordAudio(Frame frame) throws Exception {
        try {
            if (frame != null) {
                audioRecorder.record(frame);
            }
        } catch (Exception e) {
            log.error("Failed to record audio frame", e);
            throw new RuntimeException("Failed to record audio frame", e);
        }
    }

    public void finish() throws Exception {
        try {
            if (videoRecorder != null) {
                videoRecorder.stop();
                videoRecorder.release();
                log.info("Video FFmpegFrameRecorder stopped and released successfully");
            }
            if (audioRecorder != null) {
                audioRecorder.stop();
                audioRecorder.release();
                log.info("Audio FFmpegFrameRecorder stopped and released successfully");
            }
        } catch (Exception e) {
            log.error("Failed to stop and release FFmpegFrameRecorder", e);
            throw new RuntimeException("Failed to stop and release FFmpegFrameRecorder", e);
        }
    }
}
