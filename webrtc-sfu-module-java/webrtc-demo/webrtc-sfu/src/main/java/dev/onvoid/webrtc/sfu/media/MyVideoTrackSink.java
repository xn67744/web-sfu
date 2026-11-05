package dev.onvoid.webrtc.sfu.media;

import dev.onvoid.webrtc.media.video.NativeI420Buffer;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoTrackSink;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import dev.onvoid.webrtc.sfu.utils.AVRecorder;
import dev.onvoid.webrtc.sfu.utils.VideoStorageService;
import lombok.extern.slf4j.Slf4j;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.OpenCVFrameConverter;

import java.nio.ByteBuffer;

@Slf4j
public class MyVideoTrackSink implements VideoTrackSink {
    private AVRecorder avRecorder;
    private OpenCVFrameConverter.ToIplImage converter;
    private VideoStorageService videoStorageService;

    public MyVideoTrackSink(VideoStorageService videoStorageService) {
        this.videoStorageService = videoStorageService;
    }

    @Override
    public void onVideoFrame(VideoFrame frame) {
        if(NewPeerConnectionClient.record) {
            if (frame == null) {
                return;
            }
            log.debug("Received video data width={} height={}", frame.buffer.getWidth(), frame.buffer.getHeight());
            NativeI420Buffer i420Buffer = (NativeI420Buffer) frame.buffer.toI420();
            int width = i420Buffer.getWidth();
            int height = i420Buffer.getHeight();
            int ySize = width * height;
            int uvSize = width / 2 * height / 2;

            byte[] dataY = new byte[ySize];
            byte[] dataU = new byte[uvSize];
            byte[] dataV = new byte[uvSize];

            i420Buffer.getDataY().get(dataY);
            i420Buffer.getDataU().get(dataU);
            i420Buffer.getDataV().get(dataV);

            byte[] videoData = new byte[dataY.length + dataU.length + dataV.length];
            System.arraycopy(dataY, 0, videoData, 0, dataY.length);
            System.arraycopy(dataU, 0, videoData, dataY.length, dataU.length);
            System.arraycopy(dataV, 0, videoData, dataY.length + dataU.length, dataV.length);
            videoStorageService.saveVideoData(videoData);
        }
    }

    private Frame convertI420ToFrame(NativeI420Buffer i420Buffer) {
        int width = i420Buffer.getWidth();
        int height = i420Buffer.getHeight();

        Frame yuvFrame = new Frame(width, height, Frame.DEPTH_UBYTE, 3);

        ByteBuffer[] planes = new ByteBuffer[3];
        planes[0] = i420Buffer.getDataY();
        planes[1] = i420Buffer.getDataU();
        planes[2] = i420Buffer.getDataV();

        yuvFrame.image[0] = planes[0];
        yuvFrame.image[1] = planes[1];
        yuvFrame.image[2] = planes[2];

        yuvFrame.imageStride = i420Buffer.getStrideY();


        return yuvFrame;
    }

}
