package dev.onvoid.webrtc;

import java.util.concurrent.ExecutorService;

public class MyTestCreateDescObserver extends TestCreateDescObserver{


    @Override
    public void onSuccess(RTCSessionDescription description) {
        super.onSuccess(description);
        //setLocalDescription(description);
    }
}
