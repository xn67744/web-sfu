package dev.onvoid.webrtc.sfu.model;

import dev.onvoid.webrtc.sfu.websocket.WebSocket;
import lombok.Data;
import lombok.experimental.Accessors;

import javax.websocket.Session;

@Data
@Accessors(chain = true)
public class NewContact {
    /**
     * 推流的视频来源;
     */
    private String srcClientId;

    /**
     * 当前EndPoint的userId
     */
    private String toClientId;

    /**
     * 通道类型 1:发送，2：接收
     */
    private int type;


    public enum PeerConnectionDirect {
        SEND(1, "发送流"),

        RECIVE(2, "接收流");

        private int type;

        private String name;


        PeerConnectionDirect(int type, String name) {
            this.type = type;
            this.name = name;
        }

        public int getType() {
            return this.type;
        }

        public String getName() {
            return this.name;
        }

        public static PeerConnectionDirect get(int type) {
            for(PeerConnectionDirect direct : values()) {
                if (direct.type == type) {
                    return direct;
                }
            }
            return null;
        }
    }

}
