package dev.onvoid.webrtc.mqtt.handle;

import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import dev.onvoid.webrtc.RTCIceCandidate;
import dev.onvoid.webrtc.mqtt.enums.JanusModel;
import dev.onvoid.webrtc.mqtt.model.*;
import dev.onvoid.webrtc.sfu.enums.MsgType;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.WSMessage;
import dev.onvoid.webrtc.sfu.service.Client2PeerConnectionService;
import dev.onvoid.webrtc.sfu.service.ParseContextService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.WebSocketConnectionManager;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import javax.json.Json;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Slf4j
public class JanusMessageWebSocketHandler extends TextWebSocketHandler {

    private Client2PeerConnectionService client2PeerConnectionService;

    private ParseContextService parseContextService;

    private WebSocketSession session;

    private WebSocketHttpHeaders webSocketHttpHeaders;

    private MqttMessageWebSocketHandler mqttMessageWebSocketHandler;

//    private Map<String, JanusResponseMessage> messageMap;

    public static String answerSdp = "";

    public static List<RTCIceCandidate> answerIces = new ArrayList();

    public static String offerSdp = "";

    public static List<RTCIceCandidate> offerIces = new ArrayList();

    public Map<String, String> currentCmd = new HashMap<>();

    private JanusModel model;


    public JanusMessageWebSocketHandler(){

    }


    public JanusMessageWebSocketHandler(Client2PeerConnectionService client2PeerConnectionService, ParseContextService parseContextService){
        this.client2PeerConnectionService = client2PeerConnectionService;
        this.parseContextService = parseContextService;
    }


    public void init(JanusModel model){
        this.model = model;
        webSocketHttpHeaders = new WebSocketHttpHeaders();
        webSocketHttpHeaders.add("Sec-WebSocket-Protocol", "janus-protocol"); // 替换 your_protocol_value 为实际协议值
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        this.session = session;
        log.info("Connected to Janus over WebSocket.");
        //this.messageMap = new LinkedHashMap<>();
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        log.info("Recive janus Message (" + model.name() + ") <---" + message.getPayload());
        JanusResponseMessage janusMessage = JSONObject.parseObject(message.getPayload(), JanusResponseMessage.class);
        switch (model) {
            case CREATE: createModelMsg(janusMessage);break;
            case PULL: pullModelMsg(janusMessage);break;
            case PUSH: pushModelMsg(janusMessage);break;
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {

    }

    public void sendMessage(String payload) throws IOException {
        if (session != null && session.isOpen()) {
            TextMessage message = new TextMessage(payload);
            session.sendMessage(message);
            log.debug("Send janus Message  (" + getModel().name() + ")--->" + payload);
        } else {
            log.error(model.name() + " WebSocket session is not open");
        }
    }

    public WebSocketHttpHeaders getWebSocketHttpHeaders() {
        return webSocketHttpHeaders;
    }


    public static String generateRandomString(int length) {
        String characters = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
        StringBuilder stringBuilder = new StringBuilder(length);
        Random random = new Random();
        for (int i = 0; i < length; i++) {
            stringBuilder.append(characters.charAt(random.nextInt(characters.length())));
        }
        return stringBuilder.toString();
    }

    private void createModelMsg(JanusResponseMessage janusMessage){
        try {
            if (null != janusMessage && null != currentCmd) {
                String command = currentCmd.get(janusMessage.getTransaction());
                log.info("command (" + command + ")");
                if (!StringUtils.isEmpty(command)) {
                    if ("create".equals(command)) {
                        // Example: Join the video room
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("attach");
                        janusSendMessage.setPlugin("janus.plugin.videoroom");
                        JSONObject data = (JSONObject) janusMessage.getData();
                        janusSendMessage.setSession_id(data.getLong("id"));
                        janusSendMessage.setTransaction(generateRandomString(12));
                        currentCmd.put(janusSendMessage.getTransaction(), janusSendMessage.getJanus());
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        this.sendMessage(jsonStr);
                    }
                    // 1. Join the video room
                    else if ("attach".equals(command)) {
                        JSONObject jsonObject = (JSONObject) janusMessage.getData();
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("message");
                        janusSendMessage.setSession_id(janusMessage.getSession_id());
                        janusSendMessage.setTransaction(generateRandomString(12));
                        janusSendMessage.setHandle_id(jsonObject.getLong("id"));
                        JSONObject body = new JSONObject();
                        body.put("request", "create");
                        body.put("audiocodec", "opus");
                        body.put("videocodec", "vp8,vp9");
                        body.put("bitrate", 1024000);
                        body.put("description", "videoroom");
                        body.put("fir_freq", 10);
                        body.put("notify_joining", true);
                        body.put("opus_fec", true);
                        body.put("permanent", false);
                        body.put("publishers", 2);
                        body.put("record", false);
                        body.put("video_svc", false);
                        janusSendMessage.setBody(body);
                        currentCmd.put(janusSendMessage.getTransaction(), "createMeeting");
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        this.sendMessage(jsonStr);
                    }
                    // 2. Configure and publish
                    else if ("createMeeting".equals(command)) {
                        //创建push的janus
                        JanusMessageWebSocketHandler janusMessageWebSocketHandler = new JanusMessageWebSocketHandler(client2PeerConnectionService, parseContextService);
                        janusMessageWebSocketHandler.init(JanusModel.PUSH);
                        WebSocketConnectionManager connectionManager = new WebSocketConnectionManager(new SslWebSocketClient().createWebSocketClientWithSsl(), janusMessageWebSocketHandler, "wss://shdb-media.intcity.com.cn:8088");
                        connectionManager.setHeaders(janusMessageWebSocketHandler.getWebSocketHttpHeaders());
                        connectionManager.start();
                        janusMessageWebSocketHandler.setMqttMessageWebSocketHandler(mqttMessageWebSocketHandler);
                        //等待启动
                        Thread.sleep(1000);
                        PluginData pluginData = janusMessage.getPlugindata();
                        MqttWebSocketClient.roomId = pluginData.getData().getRoom();
                        //消息
                        JanusSendMessage sendMessage = new JanusSendMessage();
                        sendMessage.setJanus("create");
                        sendMessage.setTransaction(JanusMessageWebSocketHandler.generateRandomString(12));
                        String sendMessageStr = JSONObject.toJSONString(sendMessage);
                        janusMessageWebSocketHandler.sendMessage(sendMessageStr);
                        log.info("Send janus Message (" + janusMessageWebSocketHandler.getModel().name() + ")--->" + sendMessageStr);
                        janusMessageWebSocketHandler.getCurrentCmd().put(sendMessage.getTransaction(), "create");
                        //发送结束信令
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("detach");
                        janusSendMessage.setSession_id(janusMessage.getSession_id());
                        janusSendMessage.setTransaction(generateRandomString(12));
                        janusSendMessage.setHandle_id(janusMessage.getSender());
                        currentCmd.put(janusSendMessage.getTransaction(), "join");
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        this.sendMessage(jsonStr);

                        JanusSendMessage janusSendEndMessage = new JanusSendMessage();
                        janusSendEndMessage.setJanus("destroy");
                        janusSendEndMessage.setSession_id(janusMessage.getSession_id());
                        janusSendEndMessage.setTransaction(generateRandomString(12));
                        String jsonStr1 = JSONObject.toJSONString(janusSendEndMessage);
                        this.sendMessage(jsonStr1);

                        JanusSendMessage janusSendEndMessage2 = new JanusSendMessage();
                        janusSendEndMessage2.setJanus("destroy");
                        janusSendEndMessage2.setSession_id(janusMessage.getSession_id());
                        janusSendEndMessage2.setTransaction(generateRandomString(12));
                        janusSendEndMessage2.setHandle_id(janusMessage.getSender());
                        String jsonStr2 = JSONObject.toJSONString(janusSendEndMessage2);
                        this.sendMessage(jsonStr2);
                    }
                }
            }
        }catch (Exception e){
            e.printStackTrace();
        }
    }


    private void pushModelMsg(JanusResponseMessage janusMessage){
        try {
            if (null != janusMessage && null != currentCmd) {
                String command = currentCmd.get(janusMessage.getTransaction());
                if (!StringUtils.isEmpty(command)) {
                    //attach
                    if ("create".equals(command)) {
                        // Example: Join the video room
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("attach");
                        janusSendMessage.setPlugin("janus.plugin.videoroom");
                        JSONObject data = (JSONObject) janusMessage.getData();
                        janusSendMessage.setSession_id(data.getLong("id"));
                        janusSendMessage.setTransaction(generateRandomString(12));
                        currentCmd.put(janusSendMessage.getTransaction(), janusSendMessage.getJanus());
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        this.sendMessage(jsonStr);
                    }
                    // 1. Join the video room
                    else if ("attach".equals(command)) {
                        JSONObject jsonObject = (JSONObject) janusMessage.getData();
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("message");
                        janusSendMessage.setSession_id(janusMessage.getSession_id());
                        janusSendMessage.setTransaction(generateRandomString(12));
                        janusSendMessage.setHandle_id(jsonObject.getLong("id"));
                        JSONObject body = new JSONObject();
                        body.put("request", "join");
                        body.put("display", "");
                        body.put("ptype", "publisher");
                        String temp[] = MqttMessageWebSocketHandler.reciveTopic.split("/");
                        body.put("id", Long.valueOf(temp[temp.length-1]));
                        body.put("room", MqttWebSocketClient.roomId);
                        janusSendMessage.setBody(body);
                        currentCmd.put(janusSendMessage.getTransaction(), "join");
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        this.sendMessage(jsonStr);
                    }
                    // 2. sdp
                    else if ("join".equals(command) && "event".equals(janusMessage.getJanus())) {
                        String sendTemp[] = MqttMessageWebSocketHandler.sendTopic.split("/");
                        client2PeerConnectionService.createNewPeerConnectionClient(mqttMessageWebSocketHandler.getFromClient(), sendTemp[sendTemp.length-1], NewContact.PeerConnectionDirect.SEND, sendTemp[sendTemp.length-1], 1);
                        Thread.sleep(500);//等待创建PC
                        client2PeerConnectionService.setSdpAnswer(mqttMessageWebSocketHandler.getFromClient(), sendTemp[sendTemp.length-1],  "v=0\r\no=- 3164150485415006168 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=extmap-allow-mixed\r\na=msid-semantic: WMS\r\n");
                        Thread.sleep(500);//等待创建PC
                        client2PeerConnectionService.pullStream(sendTemp[sendTemp.length-1], Lists.newArrayList(mqttMessageWebSocketHandler.getFromClient()));
                        Thread.sleep(2000);//等待往PC上推流
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("message");
                        janusSendMessage.setSession_id(janusMessage.getSession_id());
                        janusSendMessage.setTransaction(generateRandomString(12));
                        janusSendMessage.setHandle_id(janusMessage.getSender());
                        JSONObject body = new JSONObject();
                        body.put("audio", true);
                        body.put("audiocodec", "opus");
                        body.put("filename", "");
                        body.put("record", false);
                        body.put("request", "configure");
                        body.put("video", true);
                        body.put("videocodec", "vp8");
                        janusSendMessage.setBody(body);
                        JSONObject sdpJson = JSONObject.parseObject(JanusMessageWebSocketHandler.offerSdp);
                        Jsep jsep = new Jsep();
                        jsep.setSdp(sdpJson.getString("sdp"));
                        jsep.setType(sdpJson.getString("sdpType").toLowerCase());
                        janusSendMessage.setJsep(jsep);
                        currentCmd.put(janusSendMessage.getTransaction(), "configure");
                        this.sendMessage(JSONObject.toJSONString(janusSendMessage));
                        JanusMessageWebSocketHandler.offerSdp = "";
                        Thread.sleep(100);//等待ICE生成
                        for(RTCIceCandidate office : offerIces){
                            JanusSendMessage iceMessage = new JanusSendMessage();
                            iceMessage.setJanus("trickle");
                            iceMessage.setSession_id(janusMessage.getSession_id());
                            iceMessage.setTransaction(generateRandomString(12));
                            iceMessage.setHandle_id(janusMessage.getSender());
                            Candidate candidate = new Candidate();
                            candidate.setCandidate(office.sdp);
                            candidate.setSdpMid(office.sdpMid);
                            candidate.setSdpMLineIndex(office.sdpMLineIndex);
                            iceMessage.setCandidate(candidate);
                            String iceStr = JSONObject.toJSONString(iceMessage);
                            this.sendMessage(iceStr);
                        }
                        offerIces.clear();
                    }
                    else if ("configure".equals(command) && "event".equals(janusMessage.getJanus()) && null != janusMessage.getJsep()) {
                        //发送answer
                        String sendTemp[] = MqttMessageWebSocketHandler.sendTopic.split("/");
                        client2PeerConnectionService.setSdpAnswer(mqttMessageWebSocketHandler.getFromClient(), sendTemp[sendTemp.length-1], janusMessage.getJsep().getSdp());
                        //Thread.sleep(1000);//等待往PC上推流
                        //创建completed
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("trickle");
                        janusSendMessage.setSession_id(janusMessage.getSession_id());
                        janusSendMessage.setTransaction(generateRandomString(12));
                        janusSendMessage.setHandle_id(janusMessage.getSender());
                        janusSendMessage.setCandidate(new Candidate().setCompleted(true));
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        log.info("Send janus  Message  (" + getModel().name() + ")--->" + jsonStr);
                        this.sendMessage(jsonStr);
//                        currentCmd.put(janusSendMessage.getTransaction(), "candidate");

                        //多加一个房间验证
                    }
                }
                else if ("media".equals(janusMessage.getJanus())){
                    //创建mqtt创会信令
                    ZlMqttRequest request = new ZlMqttRequest();
                    ZlMqttRequestData requestData = new ZlMqttRequestData();
                    requestData.setAudio(true);
                    requestData.setVideo(true);
                    requestData.setVideoRatio("640 * 480");
                    String[] temp = MqttMessageWebSocketHandler.reciveTopic.split("/");
                    requestData.setUserId(Long.valueOf(temp[temp.length - 1]));
                    //PluginData pluginData = janusMessage.getPlugindata();
                    requestData.setRoomId(MqttWebSocketClient.roomId);
                    requestData.setServer("wss://shdb-media.intcity.com.cn:8088");
                    requestData.setCalltype("dispatch");
                    request.setCmd("call");
                    request.setTo("11804");
                    request.setFrom(Long.valueOf(temp[temp.length - 1]));
                    request.setSessionId("");
                    request.setName("");
                    request.setTimestamp(new Date().getTime());
                    request.setData(requestData);
                    mqttMessageWebSocketHandler.getMqttClient().publish(MqttMessageWebSocketHandler.sendTopic, JSONObject.toJSONString(request));
                    ScheduledExecutorService scheduledExecutorService = Executors.newScheduledThreadPool(1);
                    scheduledExecutorService.scheduleAtFixedRate(() -> {
                        JanusSendMessage heartMessage = new JanusSendMessage();
                        heartMessage.setJanus("keepalive");
                        heartMessage.setSession_id(janusMessage.getSession_id());
                        heartMessage.setTransaction(generateRandomString(12));
                        try {
                            sendMessage(JSONObject.toJSONString(heartMessage));
                        } catch (IOException e) {
                            e.printStackTrace();
                        }
                    }, 0, 10, TimeUnit.SECONDS);
                    System.out.println("启动 push 的线程");
                }
            }
        }catch (Exception e){
            e.printStackTrace();
        }
    }



    private void pullModelMsg(JanusResponseMessage janusMessage){
        try {
            if (null != janusMessage && null != currentCmd) {
                String command = currentCmd.get(janusMessage.getTransaction());
                if (!StringUtils.isEmpty(command)) {
                    if ("create".equals(command)) {
                        // Example: Join the video room
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("attach");
                        janusSendMessage.setPlugin("janus.plugin.videoroom");
                        JSONObject data = (JSONObject) janusMessage.getData();
                        janusSendMessage.setSession_id(data.getLong("id"));
                        janusSendMessage.setTransaction(generateRandomString(12));
                        currentCmd.put(janusSendMessage.getTransaction(), janusSendMessage.getJanus());
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        this.sendMessage(jsonStr);
                    }
                    // 1. Join the video room
                    else if ("attach".equals(command)) {
                        JSONObject jsonObject = (JSONObject) janusMessage.getData();
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("message");
                        janusSendMessage.setSession_id(janusMessage.getSession_id());
                        janusSendMessage.setTransaction(generateRandomString(12));
                        janusSendMessage.setHandle_id(jsonObject.getLong("id"));
                        JSONObject body = new JSONObject();
                        body.put("request", "listparticipants");
                        body.put("room", MqttWebSocketClient.roomId);
                        janusSendMessage.setBody(body);
                        currentCmd.put(janusSendMessage.getTransaction(), "listparticipants");
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        this.sendMessage(jsonStr);
                    }
                    // 2. Configure and publish
                    else if ("listparticipants".equals(command)) {
                        JanusSendMessage janusSendMessage = new JanusSendMessage();
                        janusSendMessage.setJanus("message");
                        janusSendMessage.setSession_id(janusMessage.getSession_id());
                        janusSendMessage.setTransaction(generateRandomString(12));
                        janusSendMessage.setHandle_id(janusMessage.getSender());
                        PluginData pluginData = janusMessage.getPlugindata();
                        JSONObject body = new JSONObject();
                        body.put("feed", pluginData.getData().getParticipants().get(0).getId());
                        body.put("id", null);
                        body.put("name", "");
                        body.put("offer_audio", true);
                        body.put("offer_video", true);
                        body.put("ptype", "subscriber");
                        body.put("request", "join");
                        body.put("room", pluginData.getData().getRoom());
                        janusSendMessage.setBody(body);
                        currentCmd.put(janusSendMessage.getTransaction(), "join");
                        String jsonStr = JSONObject.toJSONString(janusSendMessage);
                        this.sendMessage(jsonStr);
                    }
                    // 3. Subscribe to published feed
                    else if ("join".equals(command)) {
                        //获取远程sdp，创建服务端发送pc
                        PluginData pluginData = janusMessage.getPlugindata();
                        if(null == pluginData){
                            return;
                        }
                        String[] singleServerIds = MqttMessageWebSocketHandler.sendTopic.split("/");
                        client2PeerConnectionService.createNewPeerConnectionClient("11804", "", NewContact.PeerConnectionDirect.RECIVE, singleServerIds[singleServerIds.length-1]);
                        WSMessage wsMessage = new WSMessage();
                        wsMessage.setType(MsgType.sdp);
                        wsMessage.setSClientId(pluginData.getData().getId()+"");
                        wsMessage.setContent(JSONObject.toJSONString(janusMessage.getJsep()));
                        Thread.sleep(2000);
                        parseContextService.parseSdp(wsMessage);
                        //监听本地的answer的
                        int i = 0;
                        while(i < 5) {
                            if(!StringUtils.isEmpty(JanusMessageWebSocketHandler.answerSdp)){
                                //拼装send消息
                                JanusSendMessage janusSendMessage = new JanusSendMessage();
                                janusSendMessage.setJanus("message");
                                janusSendMessage.setSession_id(janusMessage.getSession_id());
                                janusSendMessage.setTransaction(generateRandomString(12));
                                janusSendMessage.setHandle_id(janusMessage.getSender());
                                JSONObject body = new JSONObject();
                                body.put("request", "start");
                                body.put("id", null);
                                body.put("room", janusMessage.getPlugindata().getData().getRoom());
                                janusSendMessage.setBody(body);
                                JSONObject sdpJson = JSONObject.parseObject(JanusMessageWebSocketHandler.answerSdp);
                                Jsep jsep = new Jsep();
                                jsep.setSdp(sdpJson.getString("sdp"));
                                jsep.setType(sdpJson.getString("sdpType"));
                                janusSendMessage.setJsep(jsep);
                                currentCmd.put(janusSendMessage.getTransaction(), "start");
                                String jsonStr = JSONObject.toJSONString(janusSendMessage);
                                this.sendMessage(jsonStr);
                                break;
                            }
                            Thread.sleep(500);
                            i++;
                        }
                        //清空answerSdp缓存区
                        JanusMessageWebSocketHandler.answerSdp = "";
                        for(RTCIceCandidate answerIce : answerIces){
                            JanusSendMessage iceMessage = new JanusSendMessage();
                            iceMessage.setJanus("trickle");
                            iceMessage.setSession_id(janusMessage.getSession_id());
                            iceMessage.setTransaction(generateRandomString(12));
                            iceMessage.setHandle_id(janusMessage.getSender());
                            Candidate candidate = new Candidate();
                            candidate.setCandidate(answerIce.sdp);
                            candidate.setSdpMid(answerIce.sdpMid);
                            candidate.setSdpMLineIndex(answerIce.sdpMLineIndex);
                            iceMessage.setCandidate(candidate);
                            String iceStr = JSONObject.toJSONString(iceMessage);
                            this.sendMessage(iceStr);
                        }
                        answerIces.clear();
                    }
                    // 4. Start receiving the published feed
                } else if ("event".equals(janusMessage.getJanus())) {
                    //创建completed
                    JanusSendMessage janusSendMessage = new JanusSendMessage();
                    janusSendMessage.setJanus("trickle");
                    janusSendMessage.setSession_id(janusMessage.getSession_id());
                    janusSendMessage.setTransaction(generateRandomString(12));
                    janusSendMessage.setHandle_id(janusMessage.getSender());
                    janusSendMessage.setCandidate(new Candidate().setCompleted(true));
                    String jsonStr = JSONObject.toJSONString(janusSendMessage);
                    currentCmd.put(janusSendMessage.getTransaction(), "completed");
                    this.sendMessage(jsonStr);
                } else if ("webrtcup".equals(janusMessage.getJanus())) {
                    ScheduledExecutorService scheduledExecutorService = Executors.newScheduledThreadPool(1);
                    // 创建一个Runnable任务
                    scheduledExecutorService.scheduleAtFixedRate(() -> {
                        JanusSendMessage heartMessage = new JanusSendMessage();
                        heartMessage.setJanus("keepalive");
                        heartMessage.setSession_id(janusMessage.getSession_id());
                        heartMessage.setTransaction(generateRandomString(12));
                        try {
                            sendMessage(JSONObject.toJSONString(heartMessage));
                        } catch (IOException e) {
                            e.printStackTrace();
                        }
                    }, 0, 10, TimeUnit.SECONDS);

                    //多加一个房间验证
//                        new Thread(() -> {
//                            while(true) {
//                                JanusSendMessage heartMessage = new JanusSendMessage();
//                                heartMessage.setJanus("keepalive");
//                                heartMessage.setSession_id(janusMessage.getSession_id());
//                                heartMessage.setTransaction(generateRandomString(12));
//                                try {
//                                    this.sendMessage(JSONObject.toJSONString(heartMessage));
//                                    Thread.sleep(24000);
//                                } catch (Exception e) {
//                                    e.printStackTrace();
//                                }
//                            }
//                        }).start();
                    System.out.println("启动 push 的线程");
                }
            }
        }catch (Exception e){
            e.printStackTrace();
        }
    }


    public Map<String, String> getCurrentCmd() {
        return currentCmd;
    }

    public void setMqttMessageWebSocketHandler(MqttMessageWebSocketHandler mqttMessageWebSocketHandler){
        this.mqttMessageWebSocketHandler = mqttMessageWebSocketHandler;
    }

    public JanusModel getModel() {
        return model;
    }
}