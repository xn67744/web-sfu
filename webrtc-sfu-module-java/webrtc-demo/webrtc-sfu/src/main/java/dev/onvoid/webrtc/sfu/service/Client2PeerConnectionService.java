package dev.onvoid.webrtc.sfu.service;

import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.sfu.model.NewContact;

import java.util.List;

public interface Client2PeerConnectionService {

    void setSdpOffer(String sClientId, String content);

    void setSdpAnswer(String sClientId, String tClientId, String content);

    void parseCandidate(String sClientId, String tClientId, RTCIceCandidate candidate, int type);

    void pushStream(String sClientId, List<String> tClientIds);

    void openTrack(String sClientId, String tClientId, String type);

    void closeTrack(String sClientId, String tClientId, String type);

    void closePeerConnection(String sClientId, String tClientId, int type);

    void pullStream(String tClientId, List<String> sClientIds);

    void definition(String sClientId, String tClientId, int maxBitrate);

    void createNewPeerConnectionClient(String sClientId, String tClientId, NewContact.PeerConnectionDirect type, String singleServerId);

    void createNoOfferPeerConnectionClient(String sClientId, String tClientId, NewContact.PeerConnectionDirect type, String singleServerId);

    void createNewPeerConnectionClient(String sClientId, String tClientId, NewContact.PeerConnectionDirect type, String singleServerId, int model);

    void PlayVideo(String toC);

    void parseSip(String sClientId, String tClientId, String sipNo, String singleServerId);
}
