package dev.onvoid.webrtc.sfu.observers;


import dev.onvoid.webrtc.SetSessionDescriptionObserver;
import dev.onvoid.webrtc.sfu.net.NewPeerConnectionClient;
import java.lang.System.Logger.Level;
import java.util.concurrent.ExecutorService;

/**设置sdp回调**/
public class SetSDObserver implements SetSessionDescriptionObserver {

    private static final System.Logger LOGGER = System.getLogger(SetSDObserver.class.getName());

    private NewPeerConnectionClient client;
    private ExecutorService executor;

    public SetSDObserver(NewPeerConnectionClient client, ExecutorService executor){
        this.client = client;
        this.executor = executor;
    }

    @Override
    public void onSuccess() {
        executor.execute(() -> {
            if (null != client.getRTCPeerConnection().getLocalDescription() &&
                    null != client.getRTCPeerConnection().getRemoteDescription()) {
                client.drainIceCandidates();
            }
        });
    }

    @Override
    public void onFailure(String error) {
        executor.execute(() -> {
            LOGGER.log(Level.ERROR, "Set RTCSessionDescription failed: " + error);
        });
    }
}
