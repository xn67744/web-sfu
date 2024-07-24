package dev.onvoid.webrtc;

import dev.onvoid.webrtc.internal.NativeLoader;

public class NativeRtpReceiver {

    private long nativeReceiver;

    public NativeRtpReceiver() {
        nativeReceiver = nativeCreateReceiver();
    }

    private native long nativeCreateReceiver();
    private native void nativeDestroyReceiver(long nativeReceiver);

    public void onRtpPacket(byte[] packetData) {
        // 处理 RTP 数据包
        System.out.println("Received RTP packet in Java, length: " + packetData.length);

        // 在这里添加你需要的处理逻辑
        // ...

        // 示例：打印前 10 个字节
        for (int i = 0; i < Math.min(10, packetData.length); i++) {
            System.out.print(String.format("%02x ", packetData[i]));
        }
        System.out.println();
    }

    @Override
    protected void finalize() throws Throwable {
        nativeDestroyReceiver(nativeReceiver);
        super.finalize();
    }
}
