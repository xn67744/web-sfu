package dev.onvoid.webrtc.sfu.model;

import dev.onvoid.webrtc.RTCIceCandidate;
import lombok.Data;

import java.util.List;

@Data
public class SdpRTCIceCandidate {

    private String sdp;

    private List<RTCIceCandidate> candidateList;

    public SdpRTCIceCandidate(){

    }

    public SdpRTCIceCandidate(String sdp, List<RTCIceCandidate> candidateList){
        this.sdp = sdp;
        this.candidateList = candidateList;
    }
}
