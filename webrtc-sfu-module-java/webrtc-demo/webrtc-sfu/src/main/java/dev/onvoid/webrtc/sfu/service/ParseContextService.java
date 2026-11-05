package dev.onvoid.webrtc.sfu.service;


import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.WSMessage;

import java.util.List;
import java.util.Map;

public interface ParseContextService {

    WSMessage parse(String context);

    void parseCreate(WSMessage wsMessage, String singleServerId);

    void parseSdp(WSMessage context);

    void parseCandidate(WSMessage wsMessage);

    void parseClose(WSMessage wsMessage);

    void parsePullStream(WSMessage wsMessage);

    void parsePushStream(WSMessage wsMessage);

    void parseOpenTrack(WSMessage wsMessage, String trackType);

    void parseCloseTrack(WSMessage wsMessage, String trackType);

    void definition(WSMessage wsMessage);

    Map<String, List<String>> getServerClientIds(String wsId);

    List<String> getPushClientIds(WSMessage wsMessage);

    List<String> getReciveLocalClientIds(WSMessage wsMessage);

    void recordStream(WSMessage wsMessage);

    void stopRecordStream(WSMessage wsMessage);

    void playVideo(WSMessage wsMessage);

    void dispatch(WSMessage wsMessage);

    void sipCall(WSMessage wsMessage, String singleServerId);
}
