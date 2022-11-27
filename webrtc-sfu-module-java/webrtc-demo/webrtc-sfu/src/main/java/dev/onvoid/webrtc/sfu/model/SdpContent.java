package dev.onvoid.webrtc.sfu.model;

import dev.onvoid.webrtc.RTCSdpType;
import lombok.Data;

@Data
public class SdpContent {

    private String content;

    private RTCSdpType sdpType;
}
