package dev.onvoid.webrtc.media;

import dev.onvoid.webrtc.internal.NativeLoader;

public class CustomFrameTransformer {

    static {
        try {
            NativeLoader.loadLibrary("webrtc-java");
        }
        catch (Exception e) {
            throw new RuntimeException("Load library 'webrtc-java' failed", e);
        }
    }

    private long nativeTransformer;

    public CustomFrameTransformer() {
        nativeInit();
    }

    private native void nativeInit();
    private native void nativeDispose();

    public void onTransformFrame(byte[] frame) {
        // 处理帧的逻辑
        System.out.println("获取流");
        if(null != frame) System.out.println("流大小："+frame.length);
    }

    @Override
    protected void finalize() throws Throwable {
        nativeDispose();
        super.finalize();
    }
}