package dev.onvoid.webrtc.sfu;

import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.FFmpegFrameRecorder;
import org.bytedeco.ffmpeg.global.avcodec;
import org.bytedeco.javacv.Frame;

public class TestJavaCV {
    public static void main(String[] args) {
        String inputFilePath = "D:\\图像视频素材\\car.mp4"; // 输入MP4文件路径
        String outputFilePath = "D:\\图像视频素材\\car.flv"; // 输出FLV文件路径

        FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(inputFilePath);
        FFmpegFrameRecorder recorder = new FFmpegFrameRecorder(outputFilePath, grabber.getImageWidth(), grabber.getImageHeight());

        try {
            grabber.start();

            recorder.setVideoCodec(avcodec.AV_CODEC_ID_H264); // 设置视频编解码器
            recorder.setFormat("flv"); // 设置输出格式
            recorder.setFrameRate(grabber.getFrameRate()); // 设置帧率
            recorder.setSampleRate(grabber.getSampleRate()); // 设置采样率
            recorder.setAudioCodec(avcodec.AV_CODEC_ID_AAC); // 设置音频编解码器
            recorder.setAudioChannels(grabber.getAudioChannels()); // 设置音频通道

            recorder.start();

            Frame frame;
            while ((frame = grabber.grab()) != null) {
                recorder.record(frame);
            }

            recorder.stop();
            grabber.stop();
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            try {
                recorder.release();
                grabber.release();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
    }
}
