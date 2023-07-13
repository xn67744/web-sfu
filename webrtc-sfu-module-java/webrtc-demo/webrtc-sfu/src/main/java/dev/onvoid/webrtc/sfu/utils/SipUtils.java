package dev.onvoid.webrtc.sfu.utils;

import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.RTCSdpType;
import dev.onvoid.webrtc.RTCSessionDescription;
import dev.onvoid.webrtc.sfu.model.NewRTCIceCandidate;
import dev.onvoid.webrtc.sfu.model.SdpRTCIceCandidate;

import javax.sdp.SessionDescription;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SipUtils {

    public static String generateSipSdp(RTCSessionDescription offerSdp, List<RTCIceCandidate> iceCandidates) {
        return generateSipSdp(offerSdp.sdp, iceCandidates);
    }

    public static String generateSipSdp(String offerSdp, List<RTCIceCandidate> iceCandidates){
        String audioCandidates = "";
        String videoCandidates = "";
        boolean isVideo = false;
        if(null != iceCandidates){
            for (RTCIceCandidate candidate : iceCandidates) {
                if (candidate.sdpMid.equals("audio") || candidate.sdpMid.equals("sdparta_0")) {
                    audioCandidates += "a=" + candidate.sdp + "\r\n";
                }
                if (candidate.sdpMid.equals("video") || candidate.sdpMid.equals("sdparta_1")) {
                    videoCandidates += "a=" + candidate.sdp + "\r\n";
                    isVideo = true;
                }
            }
        }

        Matcher matcher = Pattern.compile("(a=rtcp:.*?\\r\\n)").matcher(offerSdp);
        int index = 0;
        StringBuffer stringBuffer = new StringBuffer();
        while (matcher.find()) {
            if (index == 0) {
                // audio
                matcher.appendReplacement(stringBuffer, "$1" + audioCandidates);
            } else {
                // video
                matcher.appendReplacement(stringBuffer, "$1" + videoCandidates);
            }
            index++;
        }
        matcher.appendTail(stringBuffer);

        return stringBuffer.toString();
    }


    public static SdpRTCIceCandidate extractCandidates(String sdp) {
        Matcher matcher = Pattern.compile("m=audio|m=video|a=(candidate.*)\\r\\n").matcher(sdp);
        String collectionState = "none";
        List<RTCIceCandidate> candidateList = new ArrayList<>();
        while (matcher.find()) {
            if (matcher.group(0).equals("m=audio")) {
                collectionState = "audio";
                continue;
            }
            if (matcher.group(0).equals("m=video")) {
                collectionState = "video";
                continue;
            }
            RTCIceCandidate iceCandidate = new RTCIceCandidate(collectionState, 0, matcher.group(1));
            candidateList.add(iceCandidate);
        }

        // remove candidates from SDP
        return new SdpRTCIceCandidate(sdp.replaceAll("a=candidate.*?\\r\\n", ""), candidateList);
    }
}
