package dev.onvoid.webrtc.sfu.utils;

import org.bytedeco.javacv.CanvasFrame;
import org.bytedeco.javacv.Frame;

public class VideoPlayer {
    private CanvasFrame canvas;

    public VideoPlayer() {
        canvas = new CanvasFrame("Video Player", 1);
        canvas.setDefaultCloseOperation(javax.swing.JFrame.EXIT_ON_CLOSE);
    }

    public void showImage(Frame frame) {
        canvas.showImage(frame);
    }

    public void close() {
        canvas.dispose();
    }
}