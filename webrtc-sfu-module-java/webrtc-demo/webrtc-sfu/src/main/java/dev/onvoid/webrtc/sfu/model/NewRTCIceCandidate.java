package dev.onvoid.webrtc.sfu.model;

import dev.onvoid.webrtc.RTCIceCandidate;
import lombok.Data;
import lombok.experimental.Accessors;


@Data
@Accessors
public class NewRTCIceCandidate extends RTCIceCandidate {

    public final String candidate;


    public NewRTCIceCandidate() {
        super("",0,"");
        candidate = "";
    }

    public NewRTCIceCandidate(RTCIceCandidate rtcIceCandidate) {
        super(rtcIceCandidate.sdpMid, rtcIceCandidate.sdpMLineIndex, rtcIceCandidate.sdp, rtcIceCandidate.serverUrl);
        candidate = rtcIceCandidate.sdp;
    }

    public NewRTCIceCandidate(String sdpMid, int sdpMLineIndex, String sdp) {
        super(sdpMid, sdpMLineIndex, sdp);
        candidate = sdp;
    }

    public NewRTCIceCandidate(String sdpMid, int sdpMLineIndex, String sdp,
                              String serverUrl) {
        super(sdpMid, sdpMLineIndex, sdp, serverUrl);
        candidate = sdp;
    }
}
