package dev.onvoid.webrtc.sfu.websocket;

import dev.onvoid.webrtc.sfu.service.DemoParseContextImpl;
import dev.onvoid.webrtc.sfu.service.ParseContextService;
import dev.onvoid.webrtc.sfu.service.SignalHandle;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import javax.websocket.*;
import javax.websocket.server.PathParam;
import javax.websocket.server.ServerEndpoint;
import java.nio.ByteBuffer;
import java.util.Map;


@Slf4j
@ServerEndpoint("/websocket/{singleServerId}")  // 接口路径 ws://localhost:8087/webSocket/userId;
@Component
public class WebSocket {


    private static SignalHandle signalHandle;


    //与某个客户端的连接会话，需要通过它来给客户端发送数据
    //private Session session;

    //concurrent包的线程安全Set，用来存放每个客户端对应的MyWebSocket对象。
    //虽然@Component默认是单例模式的，但springboot还是会为每个websocket连接初始化一个bean，所以可以用一个静态set保存起来。
    //  注：底下WebSocket是当前类名
    //private static CopyOnWriteArraySet<WebSocket> webSockets =new CopyOnWriteArraySet<>();
    // 用来存在线连接数
    //private static Map<String,Session> sessionPool = new HashMap<String,Session>();

    /**
     * 链接成功调用的方法
     */
    @OnOpen
    public void onOpen(Session session, @PathParam(value="singleServerId")String singleServerId) {
        try {

            SignalHandle.sessionMap.put(singleServerId, session);
            log.info("【websocket消息】有新的连接，总数为:"+SignalHandle.sessionMap.size());
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    /**
     * 链接关闭调用的方法
     */
    @OnClose
    public void onClose(Session session, CloseReason closeReason) {
        try {
//            SignalHandle.endPointClients.get(session.getId());
//            if(null != client){
//                if(null != client.getSendPeerConnection()) {
//                    client.getSendPeerConnection().close();
//                }
//                if(null != client.getRecivePeerConnection()) {
//                    client.getRecivePeerConnection().close();
//                }
//                SignalHandle.clientMap.remove(session.getId());
//            }
            log.info("【websocket消息】连接断开"
            );
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
    /**
     * 收到客户端消息后调用的方法
     *
     * @param message
     */
    @OnMessage
    public void onMessage(String message, Session session) {
        if(!"ping".equals(message)) {
            try {
                for (Map.Entry<String, Session> entry : SignalHandle.sessionMap.entrySet()) {
                    if(session.getId().equals(entry.getValue().getId())){
                        signalHandle.handleMsg(message,entry.getKey());
                        break;
                    }
                }
            }catch(Exception e){
                e.printStackTrace();
            }
        }
        //System.out.print("【websocket消息】收到客户端消息:"+message);
    }

    @OnMessage
    public void onBinaryMessage(ByteBuffer message, boolean last, Session session) {
        log.info("【websocket消息】收到二进制消息，大小: {} 字节", message.remaining());

        // 示例：如果 frame 数据是直接传输的 PCM 数据
        byte[] audioData = new byte[message.remaining()];
        message.get(audioData);
    }

    /**
     * 发送错误时的处理
     * @param session
     * @param error
     */
    @OnError
    public void onError(Session session, Throwable error) {
        log.error("用户错误,原因:"+error.getMessage());
        error.printStackTrace();
    }


    // 此为单点消息(多人)
//    public void sendMoreMessage(String[] userIds, String message) {
//        for(String userId:userIds) {
//            //Session session = sessionPool.get(userId);
//            if (session != null && session.isOpen()) {
//                try {
//                    log.info("【websocket消息】 单点消息:"+message);
//                    session.getAsyncRemote().sendText(message);
//                } catch (Exception e) {
//                    e.printStackTrace();
//                }
//            }
//        }
//    }

    public static void setSignalHandle(ApplicationContext applicationContext){
        WebSocket.signalHandle = applicationContext.getBean(SignalHandle.class);
    }

}