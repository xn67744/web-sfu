package dev.onvoid.webrtc.sfu.service;

import java.util.List;

public interface Client2PeerConnectionService {

    void setSdpOffer(String sclientId, String content);

    void setSdpAnswer(String sClientId, String tclientId, String content);

    void parseCandidate(String sClientId, String tClientId, String content, int type);

    void closePeerConnection(String userId, int type);

    void pushStream(String sUserId, List<String> tUserIds);

    void openTrack(String tUserId, String srcUserId, int type);

    void closeTrack(String tUserId, String srcUserId, int type);

    void closePeerConnection(String srcUserId, String tUserId, int type);

    void pullStream(String tUserId, List<String> srcUserIds);
}
