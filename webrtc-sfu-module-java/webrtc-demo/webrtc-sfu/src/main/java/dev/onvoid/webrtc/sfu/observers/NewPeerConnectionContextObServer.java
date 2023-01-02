package dev.onvoid.webrtc.sfu.observers;

import dev.onvoid.webrtc.RTCPeerConnectionState;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.sfu.model.NewContact;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@Slf4j
public class NewPeerConnectionContextObServer {

    public void onRemoteVideoStream(NewContact contact, Boolean open) {
        log.debug("stream from : " + contact.getSrcClientId() + ", state : " + open);
    }

    public void onPeerConnectionState(NewContact contact, RTCPeerConnectionState state) {
        log.debug("peerConnection : " + contact.getSrcClientId() + ", type : " + contact.getType()+", state : " + state.name());
    }

    public void onRemoteFrame(NewContact contact, VideoFrame videoFrame) {
        log.debug("videoFrame : " + contact.getSrcClientId() + ", frame : " + videoFrame.buffer.toString());
    }

}
