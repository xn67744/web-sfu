package dev.onvoid.webrtc.sfu.net;

import lombok.Data;

import javax.websocket.Session;
import java.util.List;
import java.util.Objects;

/**
 * 每个终端的
 */
@Data
public class EndPointClient {

    /**
     * 将流发送给其他的PC -- offer端
     */
    private List<NewPeerConnectionClient> sendPeerConnection;

    /**
     * 接收外部传进来的流 -- answer端
     */
    private NewPeerConnectionClient recivePeerConnection;

    private String clientId;

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        EndPointClient client = (EndPointClient) o;
        return Objects.equals(clientId, client.clientId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(clientId);
    }
}
