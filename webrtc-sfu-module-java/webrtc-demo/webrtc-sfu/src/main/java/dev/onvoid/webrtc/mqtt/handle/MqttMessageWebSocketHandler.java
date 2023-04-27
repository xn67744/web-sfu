package dev.onvoid.webrtc.mqtt.handle;

import com.alibaba.fastjson.JSONObject;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.onvoid.webrtc.mqtt.enums.JanusModel;
import dev.onvoid.webrtc.mqtt.model.JanusSendMessage;
import dev.onvoid.webrtc.sfu.service.Client2PeerConnectionService;
import dev.onvoid.webrtc.sfu.service.ParseContextService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.WebSocketConnectionManager;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import javax.annotation.Resource;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Service
public class MqttMessageWebSocketHandler extends TextWebSocketHandler {

    @Autowired
    private MqttWebSocketClient mqttClient;

    @Autowired
    private Client2PeerConnectionService client2PeerConnectionService;

    @Autowired
    private ParseContextService parseContextService;

    public static String sendTopic = "";

    public static String reciveTopic = "";

    private String fromClient;


    public MqttMessageWebSocketHandler init(String id) {
        mqttClient.init();
        reciveTopic = "target/media/signal/" + id;
        mqttClient.subscribe(reciveTopic);
        return this;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        // 在此处添加连接建立时的处理逻辑，例如向客户端发送消息
        session.sendMessage(new TextMessage("Connected to MQTT over WebSocket."));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        // 在此处添加接收到客户端消息时的处理逻辑，例如解析MQTT消息并发布到代理
        try {
//            JSONObject msg = JSONObject.parseObject(message.getPayload());
            JSONObject msg = JSONObject.parseObject("{\"model\": \"create\", \"body\": {\"cmd\": \"call\",\"to\": \"11804\",\"from\": \"1\",\"name\": \"\",\"sessionId\": \"\",\"timestamp\": 1681872332848,\"data\": {\"calltype\": \"dispatch\",\"server\": \"wss://shdb-media.intcity.com.cn:8088\", \"roomId\": 1158357223502703, \"userId\": 11967,\"audio\": true,\"video\": true,\"videoRatio\": \"640*480\" }}}");
            String model = msg.getString("model");
            if("pull".equals(model)){
                JSONObject body = msg.getJSONObject("body");
                sendTopic = "target/media/signal/" + body.getString("to");
                //mqttClient.subscribe(sendTopic);
                mqttClient.publish(sendTopic, body.toJSONString());
            } else if("create".equals(model)){
                JSONObject body = msg.getJSONObject("body");
                sendTopic = "target/media/signal/" + body.getString("to");
                fromClient = body.getString("from");
                //创建JANUS
                StandardWebSocketClient client = new SslWebSocketClient().createWebSocketClientWithSsl();
                JanusMessageWebSocketHandler janusMessageWebSocketHandler = new JanusMessageWebSocketHandler(client2PeerConnectionService, parseContextService);
                janusMessageWebSocketHandler.init(JanusModel.CREATE);
                WebSocketConnectionManager connectionManager = new WebSocketConnectionManager(client, janusMessageWebSocketHandler, "wss://shdb-media.intcity.com.cn:8088");
                connectionManager.setHeaders(janusMessageWebSocketHandler.getWebSocketHttpHeaders());
                connectionManager.start();
                janusMessageWebSocketHandler.setMqttMessageWebSocketHandler(this);
                //等待启动
                Thread.sleep(1000);
                //消息
                JanusSendMessage sendMessage = new JanusSendMessage();
                sendMessage.setJanus("create");
                sendMessage.setTransaction(JanusMessageWebSocketHandler.generateRandomString(12));
                String sendMSG = JSONObject.toJSONString(sendMessage);
                janusMessageWebSocketHandler.sendMessage(sendMSG);
                janusMessageWebSocketHandler.getCurrentCmd().put(sendMessage.getTransaction(), "create");
                log.info("Send janus Message  (" + janusMessageWebSocketHandler.getModel().name() + ")--->" + sendMSG);
            }
        }catch(Exception e) {
            log.warn("no publish message");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        // 在此处添加连接关闭时的处理逻辑，例如清理资源
    }

    public void setMqttTopic(int type, String id){
        if(0 == type){
            sendTopic = "target/media/signal/" + id;
        }else{
            reciveTopic = "target/media/signal/" + id;
        }
    }


    public MqttWebSocketClient getMqttClient(){
        return this.mqttClient;
    }

    public String getFromClient() {
        return fromClient;
    }
}