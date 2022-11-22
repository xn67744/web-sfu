package dev.onvoid.webrtc.sfu.net;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.google.common.collect.Lists;
import dev.onvoid.webrtc.*;
import dev.onvoid.webrtc.demo.config.Configuration;
import dev.onvoid.webrtc.demo.config.VideoConfiguration;
import dev.onvoid.webrtc.media.MediaStream;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.audio.AudioOptions;
import dev.onvoid.webrtc.media.audio.AudioTrack;
import dev.onvoid.webrtc.media.audio.AudioTrackSource;
import dev.onvoid.webrtc.media.video.*;
import dev.onvoid.webrtc.sfu.enums.MsgType;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.NewRTCIceCandidate;
import dev.onvoid.webrtc.sfu.model.WSMessage;
import dev.onvoid.webrtc.sfu.service.NewCreateSDObserver;
import dev.onvoid.webrtc.sfu.websocket.SignalHandle;
import lombok.extern.slf4j.Slf4j;

import javax.websocket.Session;
import java.lang.System.Logger.Level;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

@Slf4j
public class NewPeerConnectionClient implements PeerConnectionObserver {


    private static final System.Logger LOGGER = System.getLogger(NewPeerConnectionClient.class.getName());

    private final ExecutorService executor;

    private final Configuration config;

    private final NewContact contact;

    private RTCPeerConnection peerConnection;

    private RTCDataChannel dataChannel;

    private RTCDataChannel remoteDataChannel;

    PeerConnectionFactory factory;
    /*
     * Queued remote ICE candidates are consumed only after both local and
     * remote descriptions are set. Similarly local ICE candidates are sent to
     * remote peer after both local and remote description are set.
     */
    private List<RTCIceCandidate> queuedRemoteCandidates;

    private NewPeerConnectionContext peerConnectionContext;

    private VideoDesktopSource desktopSource;

    private VideoDeviceSource videoSource;

    public NewPeerConnectionClient(Configuration config, NewContact contact,
                                NewPeerConnectionContext context,
                                ExecutorService executor) {
        this.config = config;
        this.contact = contact;
        this.peerConnectionContext = context;
        this.executor = executor;
        this.queuedRemoteCandidates = new ArrayList<>();
        executeAndWait(() -> {
            factory = new PeerConnectionFactory();
            peerConnection = factory.createPeerConnection(config.getRTCConfig(), this);
        });
    }

    /**
     * 是否本地有流传输
     * @return
     */
    public boolean hasLocalVideoStream() {
        return nonNull(videoSource);
    }

    /**
     * 是否有远程的流推送
     * @return
     */
    public boolean hasRemoteVideoStream() {
        RTCRtpReceiver[] receivers = peerConnection.getReceivers();

        if (nonNull(receivers)) {
            for (RTCRtpReceiver receiver : receivers) {
                if (receiver.getTrack().getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 获取当前PC
     * @return
     */
    public RTCPeerConnection getRTCPeerConnection(){
        return peerConnection;
    }

    /**
     * 对onRenegotiationNeeded时间进行监听
     */
    @Override
    public void onRenegotiationNeeded() {
        LOGGER.log(Level.DEBUG, " ===>Renegotiation");
        if (nonNull(peerConnection.getRemoteDescription())) {
            LOGGER.log(Level.INFO, "Renegotiation needed");
        }
    }

    /**
     * 对通道状态进行监听
     * @param state The new connection state.
     */
    @Override
    public void onConnectionChange(RTCPeerConnectionState state) {
        LOGGER.log(Level.DEBUG, " ===>onConnectionChange");
        notify(peerConnectionContext.onPeerConnectionState, state);
    }

    /**
     * 监听远程的通道
     * @param channel
     */
    @Override
    public void onDataChannel(RTCDataChannel channel) {
        remoteDataChannel = channel;

        initDataChannel(channel);
    }

    /**
     * 获取本地生成的candidate并发送给对端
     * @param candidate The new ICE candidate.
     */
    @Override
    public void onIceCandidate(RTCIceCandidate candidate) {
        LOGGER.log(Level.DEBUG, " ===>onIceCandidate");
        if (isNull(peerConnection)) {
            LOGGER.log(Level.ERROR, "PeerConnection was not initialized");
            return;
        }
        try {
            NewRTCIceCandidate newCandidate = new NewRTCIceCandidate(candidate);
            WSMessage wsMsg = new WSMessage(MsgType.candidate, JSONObject.toJSONString(newCandidate), "");
            wsMsg.setPctype(contact.getType());
            sendWSMsgById(wsMsg);
        }
        catch (Exception e) {
            LOGGER.log(Level.ERROR, "Send RTCIceCandidate failed", e);
        }
    }

    /**
     * 移除candidate并发送给对端
     * @param candidates The new ICE candidate.
     */
    @Override
    public void onIceCandidatesRemoved(RTCIceCandidate[] candidates) {
        LOGGER.log(Level.DEBUG, " ===>onIceCandidatesRemoved");
        if (isNull(peerConnection)) {
            LOGGER.log(Level.ERROR, "PeerConnection was not initialized");
            return;
        }

        try {
            List<NewRTCIceCandidate> newCandidates = Lists.newArrayList();
            for(RTCIceCandidate candidate : candidates){
                newCandidates.add(new NewRTCIceCandidate(candidate));
            }

            WSMessage wsMsg = new WSMessage(MsgType.candidates, JSONArray.toJSONString(newCandidates), "");
            wsMsg.setPctype(contact.getType());
            EndPointClient clientEndpoint = SignalHandle.clientMap.get(contact.getWebsockId());
            clientEndpoint.getWebSocketSession().getAsyncRemote().sendText(JSONObject.toJSONString(wsMsg));
        }
        catch (Exception e) {
            LOGGER.log(Level.ERROR, "Send removed RTCIceCandidates failed", e);
        }
    }

    @Override
    public void onSignalingChange(RTCSignalingState state) {
        LOGGER.log(Level.DEBUG, " ===>onSignalingChange " + state.name());
    }

    @Override
    public void onIceConnectionChange(RTCIceConnectionState state) {
        LOGGER.log(Level.DEBUG, " ===>onIceConnectionChange");
    }

    @Override
    public void onStandardizedIceConnectionChange(RTCIceConnectionState state) {
        LOGGER.log(Level.DEBUG, " ===>onIceConnectionChange");
    }

    @Override
    public void onIceConnectionReceivingChange(boolean receiving) {
        LOGGER.log(Level.DEBUG, " ===>onIceConnectionReceivingChange");
    }

    @Override
    public void onIceGatheringChange(RTCIceGatheringState state) {
        LOGGER.log(Level.DEBUG, " ===>onIceGatheringChange");
    }

    @Override
    public void onIceCandidateError(RTCPeerConnectionIceErrorEvent event) {
        LOGGER.log(Level.DEBUG, " ===>onIceCandidateError");
    }

    @Override
    public void onAddStream(MediaStream stream) {
        LOGGER.log(Level.DEBUG, " ===>onAddStream");
    }

    @Override
    public void onRemoveStream(MediaStream stream) {
        LOGGER.log(Level.DEBUG, " ===>onRemoveStream");
    }

    @Override
    public void onAddTrack(RTCRtpReceiver receiver, MediaStream[] mediaStreams) {
        LOGGER.log(Level.DEBUG, " ===>onAddTrack");
    }

    /**
     * 监听新增轨道流事件
     * @param transceiver The RTP transceiver of the created track.
     */
    @Override
    public void onTrack(RTCRtpTransceiver transceiver) {
        MediaStreamTrack track = transceiver.getReceiver().getTrack();
        log.info("add new track ===> " + track.getId());
        if (track.getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
            VideoTrack videoTrack = (VideoTrack) track;
            notify(peerConnectionContext.onRemoteVideoStream, true);
        }
    }

    /**
     * 监听删除轨道流事件
     * @param receiver The RTP transceiver of the created track.
     */
    @Override
    public void onRemoveTrack(RTCRtpReceiver receiver) {
        MediaStreamTrack track = receiver.getTrack();
        log.info("remove track  ===> " + track.getId());
        if (track.getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
            notify(peerConnectionContext.onRemoteVideoStream, false);
        }
    }


    /**
     * 设置推送流的声音
     * @param active
     */
    public void setMicrophoneActive(boolean active) {
        RTCRtpSender[] senders = peerConnection.getSenders();

        if (nonNull(senders)) {
            for (RTCRtpSender sender : senders) {
                MediaStreamTrack track = sender.getTrack();

                if (track.getKind().equals(MediaStreamTrack.AUDIO_TRACK_KIND)) {
                    track.setEnabled(active);

                    LOGGER.log(Level.INFO, "Track \"{0}\" set enabled to \"{1}\"",
                            track.getId(), active);
                }
            }
        }
    }

    /**
     * 设置推送流的画面
     * @param active
     */
    public void setCameraActive(boolean active) {
        RTCRtpSender[] senders = peerConnection.getSenders();

        if (nonNull(senders)) {
            for (RTCRtpSender sender : senders) {
                MediaStreamTrack track = sender.getTrack();

                if (track.getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
                    track.setEnabled(active);

                    LOGGER.log(Level.INFO, "Track \"{0}\" set enabled to \"{1}\"",
                            track.getId(), active);
                }
            }
        }
    }

    /**
     * 关闭当前的pc
     * @return
     */
    public CompletableFuture<Void> close() {
        return CompletableFuture.runAsync(() -> {
            if (nonNull(videoSource)) {
                videoSource.stop();
                videoSource.dispose();
                videoSource = null;
            }
            if (nonNull(dataChannel)) {
                dataChannel.unregisterObserver();
                dataChannel.close();
                dataChannel.dispose();
                dataChannel = null;
            }
            if (nonNull(remoteDataChannel)) {
                remoteDataChannel.unregisterObserver();
                remoteDataChannel.close();
                remoteDataChannel.dispose();
                remoteDataChannel = null;
            }
            if (nonNull(peerConnection)) {
                if(!RTCPeerConnectionState.FAILED.equals(peerConnection.getConnectionState())
                        && !RTCPeerConnectionState.CLOSED.equals(peerConnection.getConnectionState())
                ){
                    log.info("peerConnection " + peerConnection.getLocalDescription().sdpType.name() + " close");
                    peerConnection.close();
                }
                peerConnection = null;
            }
//            if (nonNull(factory)) {
//                factory.dispose();
//                factory = null;
//            }
        }, executor);
    }

    /**
     * 创建呼叫并生成offer发送给对端
     */
    public void initCall() {

        //生成dataChannel
        addDataChannel();
        //创建邀请
        createOffer();
    }

    /**
     * 创建offer
     */
    public void createOffer() {
        RTCOfferOptions options = new RTCOfferOptions();
        options.iceRestart = true;
        peerConnection.createOffer(options, new CreateSDObserver());
    }


    /**
     * 设置远程pc的sdp
     * @param description
     */
    public void setSessionDescription(RTCSessionDescription description) {
        execute(() -> {
            boolean receivingCall = description.sdpType == RTCSdpType.OFFER;

            peerConnection.setRemoteDescription(description, new SetSDObserver() {
                @Override
                public void onSuccess() {
                    super.onSuccess();
                    log.debug("peerConnection "+contact.getType()+" local:" + peerConnection.getLocalDescription() + ", remote:" + peerConnection.getRemoteDescription());
                    if (receivingCall) {
                        addDataChannel();
                        //应答
                        createAnswer();
                    }
                }
            });
        });
    }

    /**
     * 新增远程candidate
     * @param candidate
     */
    public void addIceCandidate(RTCIceCandidate candidate) {
        execute(() -> {
            if (nonNull(queuedRemoteCandidates)) {
                queuedRemoteCandidates.add(candidate);
            }
            else {
                peerConnection.addIceCandidate(candidate);
            }
        });
    }


    /**
     * 删除远程candidate
     * @param candidates
     */
    public void removeIceCandidates(RTCIceCandidate[] candidates) {
        execute(() -> {
            drainIceCandidates();
            peerConnection.removeIceCandidates(candidates);
        });
    }

    public NewContact getNewContact(){
        return contact;
    }

    /**
     * 初始化音视频媒体
     */
    private void initMedia() {
        addAudio(peerConnectionContext.audioDirection);
        addVideo(peerConnectionContext.videoDirection);
    }

    /**
     * 创建音频流
     * @param direction
     */
    private void addAudio(RTCRtpTransceiverDirection direction) {
        if (direction == RTCRtpTransceiverDirection.INACTIVE) {
            return;
        }

        AudioOptions audioOptions = new AudioOptions();

        if (direction != RTCRtpTransceiverDirection.SEND_ONLY) {
            audioOptions.echoCancellation = true;
            audioOptions.noiseSuppression = true;
        }

        AudioTrackSource audioSource = factory.createAudioSource(audioOptions);
        AudioTrack audioTrack = factory.createAudioTrack("audioTrack", audioSource);

        peerConnection.addTrack(audioTrack, List.of("stream"));

        for (RTCRtpTransceiver transceiver : peerConnection.getTransceivers()) {
            MediaStreamTrack track = transceiver.getSender().getTrack();
            if (nonNull(track) && track.getKind().equals(MediaStreamTrack.AUDIO_TRACK_KIND)) {
                transceiver.setDirection(direction);
                break;
            }
        }
    }

    /**
     * 创建视频流
     * @param direction
     */
    private void addVideo(RTCRtpTransceiverDirection direction) {
        if (direction == RTCRtpTransceiverDirection.INACTIVE) {
            return;
        }

        VideoConfiguration videoConfig = config.getVideoConfiguration();
        VideoDevice device = videoConfig.getCaptureDevice();
        VideoCaptureCapability capability = videoConfig.getCaptureCapability();

        videoSource = new VideoDeviceSource();

        if (nonNull(device)) {
            videoSource.setVideoCaptureDevice(device);
        }
        if (nonNull(capability)) {
            videoSource.setVideoCaptureCapability(capability);
        }

        VideoTrack videoTrack = factory.createVideoTrack("videoTrack", videoSource);

        if (direction == RTCRtpTransceiverDirection.SEND_ONLY ||
                direction == RTCRtpTransceiverDirection.SEND_RECV) {
            videoSource.start();
        }

        peerConnection.addTrack(videoTrack, List.of("stream"));

        for (RTCRtpTransceiver transceiver : peerConnection.getTransceivers()) {
            MediaStreamTrack track = transceiver.getSender().getTrack();

            if (nonNull(track) && track.getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
                transceiver.setDirection(direction);
                break;
            }
        }
    }

    /**
     * pc上新增一个通道
     */
    private void addDataChannel() {
        RTCDataChannelInit dict = new RTCDataChannelInit();
        dict.protocol = "demo-messaging";

        dataChannel = peerConnection.createDataChannel("data", dict);
    }

    /**
     * 初始话数据通道,其实是对其组监听
     * @param channel
     */
    private void initDataChannel(final RTCDataChannel channel) {
        channel.registerObserver(new RTCDataChannelObserver() {

            @Override
            public void onBufferedAmountChange(long previousAmount) {
                execute(() -> {
                    LOGGER.log(Level.INFO, "RTCDataChannel \"{0}\" buffered amount changed to {1}",
                            channel.getLabel(),
                            previousAmount);
                });
            }

            @Override
            public void onStateChange() {
                execute(() -> {
                    LOGGER.log(Level.INFO, "RTCDataChannel \"{0}\" state: {1}",
                            channel.getLabel(),
                            channel.getState());
                });
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                execute(() -> {
                    try {
                        System.out.println("有消息来了");
                        //decodeMessage(buffer);
                    }
                    catch (Exception e) {
                        LOGGER.log(Level.ERROR, "Decode data channel message failed", e);
                    }
                });
            }
        });
    }

    /**
     * 获取pc的当前状态
     */
    private void getStats() {
        execute(() -> {
            peerConnection.getStats(report -> {
                if (nonNull(peerConnectionContext.onStatsReport)) {
                    peerConnectionContext.onStatsReport.accept(report);
                }
            });
        });
    }

    /**
     * 新增candidate队列
     */
    private void drainIceCandidates() {
        if (nonNull(queuedRemoteCandidates)) {
            LOGGER.log(Level.INFO, "Add " + queuedRemoteCandidates.size() + " remote candidates");

            queuedRemoteCandidates.forEach(peerConnection::addIceCandidate);
            queuedRemoteCandidates = null;
        }
    }

    /**
     * 创建offer
     */
    private void createAnswer() {
        RTCAnswerOptions options = new RTCAnswerOptions();
        peerConnection.createAnswer(options, new NewCreateSDObserver(peerConnection, this, executor));
    }

    /**
     * 设置本地的sdp
     *
     * @param description
     */
    private void setLocalDescription(RTCSessionDescription description) {
        peerConnection.setLocalDescription(description, new SetSDObserver() {

            @Override
            public void onSuccess() {
                super.onSuccess();
                try {
                    sendWSMsgById(new WSMessage(MsgType.sdp, JSONObject.toJSONString(description), ""));
                }
                catch (Exception e) {
                    LOGGER.log(Level.ERROR, "Send RTCSessionDescription failed", e);
                }
            }
        });
    }

    public void sendWSMsgById(WSMessage wsMsg){
        EndPointClient client = SignalHandle.clientMap.get(contact.getWebsockId());
        if(null == client){
            log.error("wsId:"+contact.getWebsockId()+" no client!");
            return;
        }
        Session session = client.getWebSocketSession();
        if(null == session || !session.isOpen()){
            log.error("wsId:"+contact.getWebsockId()+" websocket is closed!");
            return;
        }
        session.getAsyncRemote().sendText(JSONObject.toJSONString(wsMsg));
    }

    /**
     * 通知其他的
     * @param consumer
     * @param value
     * @param <T>
     */
    private <T> void notify(Consumer<T> consumer, T value) {
        if (nonNull(consumer)) {
            execute(() -> consumer.accept(value));
        }
    }

    private <T> void notify(BiConsumer<NewContact, T> consumer, T value) {
        if (nonNull(consumer)) {
            execute(() -> consumer.accept(contact, value));
        }
    }

    private void execute(Runnable runnable) {
        executor.execute(runnable);
    }

    private void executeAndWait(Runnable runnable) {
        try {
            executor.submit(runnable).get();
        }
        catch (Exception e) {
            LOGGER.log(Level.ERROR, "Execute task failed");
        }
    }

    /**
     * 删除所有的ice
     */
    public void removeAllIceCandidates() {
        if(null != queuedRemoteCandidates) {
            peerConnection.removeIceCandidates(queuedRemoteCandidates.toArray(new RTCIceCandidate[queuedRemoteCandidates.size()]));
        }
    }


    private class CreateSDObserver implements CreateSessionDescriptionObserver {
        @Override
        public void onSuccess(RTCSessionDescription description) {
            log.info(description.sdp);
            execute(() -> {
                setLocalDescription(description);
            });
        }

        @Override
        public void onFailure(String error) {
            execute(() -> {
                LOGGER.log(Level.ERROR, "Create RTCSessionDescription failed: " + error);
            });
        }

    }



    private class SetSDObserver implements SetSessionDescriptionObserver {
        @Override
        public void onSuccess() {
            execute(() -> {
                if (nonNull(peerConnection.getLocalDescription()) &&
                        nonNull(peerConnection.getRemoteDescription())) {
                    drainIceCandidates();
                }
            });
        }
        @Override
        public void onFailure(String error) {
            execute(() -> {
                LOGGER.log(Level.ERROR, "Set RTCSessionDescription failed: " + error);
            });
        }
    }


}
