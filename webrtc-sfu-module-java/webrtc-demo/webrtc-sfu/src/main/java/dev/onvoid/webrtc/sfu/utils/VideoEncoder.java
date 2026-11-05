package dev.onvoid.webrtc.sfu.utils;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.PointerPointer;
import org.bytedeco.javacv.Frame;
import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.global.avcodec;
import org.bytedeco.ffmpeg.global.avutil;

import java.nio.ByteBuffer;

@Slf4j
@Data
public class VideoEncoder {
    private AVCodec codec;
    private AVCodecContext codecContext;

    public VideoEncoder() {
        codec = avcodec.avcodec_find_encoder(avcodec.AV_CODEC_ID_VP8);
        codecContext = avcodec.avcodec_alloc_context3(codec);

        // 设置编码器参数
        codecContext.width(640);
        codecContext.height(480);
        codecContext.pix_fmt(avutil.AV_PIX_FMT_YUV420P);
        codecContext.time_base(avutil.av_make_q(1, 30));
        PointerPointer<AVDictionary> codecOptions = new PointerPointer<>(1);
        codecOptions.put(0, null);
        avcodec.avcodec_open2(codecContext, codec, codecOptions);
    }

    public AVPacket encode(Frame frame) {
        AVFrame avFrame = new AVFrame();
        avutil.av_frame_unref(avFrame);
        avFrame.data(0, new BytePointer((ByteBuffer)frame.image[0]));
        avFrame.linesize(0, frame.imageStride);
        avFrame.data(1, new BytePointer((ByteBuffer)frame.image[1]));
        avFrame.linesize(1, frame.imageStride);
        avFrame.data(2, new BytePointer((ByteBuffer)frame.image[2]));
        avFrame.linesize(2, frame.imageStride);

        int ret = avcodec.avcodec_send_frame(codecContext, avFrame);
        if (ret < 0) {
            log.error("Error sending frame for encoding, ret={}", ret);
            return null;
        }

        AVPacket packet = new AVPacket();
        avcodec.av_init_packet(packet);
        ret = avcodec.avcodec_receive_packet(codecContext, packet);
        if (ret == avutil.AVERROR_EAGAIN() || ret == avutil.AVERROR_EOF) {
            return null;
        } else if (ret < 0) {
            log.error("Error during encoding, ret={}", ret);
            return null;
        }

        avutil.av_frame_unref(avFrame);
        return packet;
    }

    public void close() {
        avcodec.avcodec_free_context(codecContext);
    }
}



