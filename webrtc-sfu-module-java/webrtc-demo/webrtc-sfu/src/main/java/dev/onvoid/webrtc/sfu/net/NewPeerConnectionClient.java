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
import dev.onvoid.webrtc.mqtt.handle.JanusMessageWebSocketHandler;
import dev.onvoid.webrtc.sfu.enums.MsgType;
import dev.onvoid.webrtc.sfu.media.MyAudioTrackSink;
import dev.onvoid.webrtc.sfu.media.MyVideoTrackSink;
import dev.onvoid.webrtc.sfu.model.NewContact;
import dev.onvoid.webrtc.sfu.model.NewRTCIceCandidate;
import dev.onvoid.webrtc.sfu.model.WSMessage;
import dev.onvoid.webrtc.sfu.observers.CreateSDObserver;
import dev.onvoid.webrtc.sfu.observers.SetSDObserver;
import dev.onvoid.webrtc.sfu.service.SignalHandle;
import dev.onvoid.webrtc.sfu.utils.AVRecorder;
import dev.onvoid.webrtc.sfu.utils.AudioStorageService;
import dev.onvoid.webrtc.sfu.utils.VideoStorageService;
import javazoom.jl.converter.Converter;
import javazoom.jl.decoder.JavaLayerException;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;

import static java.util.Objects.isNull;
import static java.util.Objects.nonNull;

@Slf4j
public class NewPeerConnectionClient implements PeerConnectionObserver {


    //private static final System.Logger LOGGER = System.getLogger(NewPeerConnectionClient.class.getName());

    private final ExecutorService executor;

    private final Configuration config;

    public RTCRtpTransceiverDirection audioDirection;

    public RTCRtpTransceiverDirection videoDirection;

    private final NewContact contact;

    private RTCPeerConnection peerConnection;

    private RTCDataChannel localDataChannel;

    private RTCDataChannel remoteDataChannel;

    private PeerConnectionFactory factory;
    /*
     * Queued remote ICE candidates are consumed only after both local and
     * remote descriptions are set. Similarly local ICE candidates are sent to
     * remote peer after both local and remote description are set.
     */
    private List<RTCIceCandidate> queuedRemoteCandidates;

    private VideoDeviceSource videoSource;

    private SignalHandle signalHandle;

    public static AVRecorder avRecorder;

    private static AudioStorageService audioStorageService;

    private static VideoStorageService videoStorageService;

    public static boolean record = false;
    static {
        try {
            avRecorder = new AVRecorder("E://webrtc-video.mp4", "E://webrtc-audio.mp3", 640, 480, 30, 2);
            audioStorageService = new AudioStorageService("E://webrtc-audio.pcm");
            videoStorageService = new VideoStorageService("E://webrtc-video.yuv");
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public NewPeerConnectionClient(Configuration config,
                                   NewContact contact,
                                   SignalHandle signalHandle,
                                   ExecutorService executor
    ) {
        this.config = config;
        this.contact = contact;
        this.executor = executor;
        this.queuedRemoteCandidates = new ArrayList<>();
        this.signalHandle = signalHandle;
        executeAndWait(() -> {
            factory = new PeerConnectionFactory();
            peerConnection = factory.createPeerConnection(config.getRTCConfig(), this);
            //factory.createPeerConnection()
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

                    log.info("Track \"{0}\" set enabled to \"{1}\"",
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

                    log.info("Track \"{0}\" set enabled to \"{1}\"",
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
        peerConnection.createOffer(options, new CreateSDObserver(this, executor));
    }


    /**
     * 设置远程pc的sdp
     * @param description
     */
    public void setSessionDescription(RTCSessionDescription description) {
        execute(() -> {
            boolean receivingCall = description.sdpType == RTCSdpType.OFFER;

            peerConnection.setRemoteDescription(description, new SetSDObserver(this, executor) {
                @Override
                public void onSuccess() {
                    super.onSuccess();
                    //log.info("peerConnection "+contact.getType()+" local:\n" + peerConnection.getLocalDescription().sdp + "\nremote:\n" + peerConnection.getRemoteDescription().sdp);
                    if (receivingCall) {
                        //创建数据通道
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
            if (candidates != null) {
                for (RTCIceCandidate c : candidates) {
                    peerConnection.removeIceCandidate(c);
                }
            }
        });
    }

    public NewContact getNewContact(){
        return contact;
    }

    /**
     * 初始化音视频媒体
     */
    private void initMedia() {
        addAudio(audioDirection);
        addVideo(videoDirection);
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

        localDataChannel = peerConnection.createDataChannel("data", dict);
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
                    log.info("RTCDataChannel \"{0}\" buffered amount changed to {1}",
                            channel.getLabel(),
                            previousAmount);
                });
            }

            @Override
            public void onStateChange() {
                execute(() -> {
                    log.info("RTCDataChannel \"{0}\" state: {1}",
                            channel.getLabel(),
                            channel.getState());
                });
            }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                execute(() -> {
                    try {
                        log.info("有消息来了");
                        //decodeMessage(buffer);
                    }
                    catch (Exception e) {
                        log.error("Decode data channel message failed", e);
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
//                if (nonNull(peerConnectionContext.onStatsReport)) {
//                    peerConnectionContext.onStatsReport.accept(report);
//                }
//                System.out.println(report);
            });
        });
        execute(() -> {
            peerConnection.getStats(report -> {

            });
        });
    }

    /**
     * 新增candidate队列
     */
    public void drainIceCandidates() {
        if (nonNull(queuedRemoteCandidates)) {
            log.info("Add " + queuedRemoteCandidates.size() + " remote candidates");
            queuedRemoteCandidates.forEach(peerConnection::addIceCandidate);
            queuedRemoteCandidates = null;
        }
    }

    /**
     * 创建answer
     */
    private void createAnswer() {
        peerConnection.createAnswer(new RTCAnswerOptions(), new CreateSDObserver(this, executor));
    }

    /**
     * 设置本地的sdp
     *
     * @param description
     */
    public void setLocalDescription(RTCSessionDescription description) {
        peerConnection.setLocalDescription(description, new SetSDObserver(this, executor));
    }


    private void execute(Runnable runnable) {
        executor.execute(runnable);
    }

    private void executeAndWait(Runnable runnable) {
        try {
            executor.submit(runnable).get();
        }
        catch (Exception e) {
            log.error( "Execute task failed");
        }
    }

    /**
     * 删除所有的ice
     */
    public void removeAllIceCandidates() {
        if (null != queuedRemoteCandidates) {
            for (RTCIceCandidate c : queuedRemoteCandidates) {
                peerConnection.removeIceCandidate(c);
            }
        }
    }

    public SignalHandle getSignalHandle() {
        return signalHandle;
    }



    /******************************************************************监听*****************************************************/
    /**
     * 对onRenegotiationNeeded时间进行监听
     */
    @Override
    public void onRenegotiationNeeded() {
        log.debug( " ===>Renegotiation");
        if (nonNull(peerConnection.getRemoteDescription())) {
            log.info("Renegotiation needed");
        }
    }

    /**
     * 对通道状态进行监听
     * @param state The new connection state.
     */
    @Override
    public void onConnectionChange(RTCPeerConnectionState state) {
        //log.debug( " ===>onConnectionChange");
        log.debug("peerConnection : " + contact.getSrcClientId() + ", type : " + contact.getType()+", state : " + state.name());
        //notify(onPeerConnectionState, state);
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
        log.debug( " ===>onIceCandidate");
        if (isNull(peerConnection)) {
            log.error( "PeerConnection was not initialized");
            return;
        }
        try {
            if(contact.getType() == NewContact.PeerConnectionDirect.RECIVE.getType()){
                if(contact.getSrcClientId().equals("11804")){
                    JanusMessageWebSocketHandler.answerIces.add(candidate);
                }
                NewRTCIceCandidate newCandidate = new NewRTCIceCandidate(candidate);
                WSMessage wsMsg = new WSMessage(MsgType.candidate, JSONObject.toJSONString(newCandidate), "", contact.getSrcClientId());
                wsMsg.setPctype(contact.getType());
                signalHandle.sendOneMessage(contact.getSrcClientId(), JSONObject.toJSONString(wsMsg));
            }else{
                if(contact.getToClientId().equals("11804")){
                    if(JanusMessageWebSocketHandler.offerIces.size() == 3){
                        JanusMessageWebSocketHandler.offerIces.clear();
                    }
                    JanusMessageWebSocketHandler.offerIces.add(candidate);
                }
                NewRTCIceCandidate newCandidate = new NewRTCIceCandidate(candidate);
                WSMessage wsMsg = new WSMessage(MsgType.candidate, JSONObject.toJSONString(newCandidate), contact.getSrcClientId(), contact.getToClientId());
                wsMsg.setPctype(contact.getType());
                signalHandle.sendOneMessage(contact.getToClientId(), JSONObject.toJSONString(wsMsg));
            }
        }
        catch (Exception e) {
            log.error( "Send RTCIceCandidate failed", e);
        }
    }

    /**
     * 移除 candidate 并发送给对端（0.20.0：单条 onIceCandidateRemoved）。
     */
    @Override
    public void onIceCandidateRemoved(RTCIceCandidate candidate) {
        log.debug( " ===>onIceCandidateRemoved");
        if (isNull(peerConnection)) {
            log.error( "PeerConnection was not initialized");
            return;
        }

        try {
            List<NewRTCIceCandidate> newCandidates = Lists.newArrayList(new NewRTCIceCandidate(candidate));
            if(contact.getType() == NewContact.PeerConnectionDirect.RECIVE.getType()){
                WSMessage wsMsg = new WSMessage(MsgType.candidates, JSONArray.toJSONString(newCandidates), contact.getToClientId(), contact.getSrcClientId());
                wsMsg.setPctype(contact.getType());
                signalHandle.sendOneMessage(contact.getSrcClientId(), JSONObject.toJSONString(wsMsg));
            }else{
                WSMessage wsMsg = new WSMessage(MsgType.candidates, JSONArray.toJSONString(newCandidates), contact.getToClientId(), contact.getToClientId());
                wsMsg.setPctype(contact.getType());
                signalHandle.sendOneMessage(contact.getToClientId(), JSONObject.toJSONString(wsMsg));
            }
        }
        catch (Exception e) {
            log.error( "Send removed RTCIceCandidates failed", e);
        }
    }

    @Override
    public void onSignalingChange(RTCSignalingState state) {
        log.debug( " ===>onSignalingChange " + state.name());
    }

    @Override
    public void onIceConnectionChange(RTCIceConnectionState state) {
        log.debug( " ===>onIceConnectionChange");
    }

    @Override
    public void onStandardizedIceConnectionChange(RTCIceConnectionState state) {
        log.debug( " ===>onIceConnectionChange");
    }

    @Override
    public void onIceConnectionReceivingChange(boolean receiving) {
        log.debug( " ===>onIceConnectionReceivingChange");
    }

    @Override
    public void onIceGatheringChange(RTCIceGatheringState state) {
        log.debug( " ===>onIceGatheringChange");
    }

    @Override
    public void onIceCandidateError(RTCPeerConnectionIceErrorEvent event) {
        log.debug( " ===>onIceCandidateError");
    }

    @Override
    public void onAddStream(MediaStream stream) {
        log.debug( " ===>onAddStream");
    }

    @Override
    public void onRemoveStream(MediaStream stream) {
        log.debug( " ===>onRemoveStream");
    }

    @Override
    public void onAddTrack(RTCRtpReceiver receiver, MediaStream[] mediaStreams) {
        log.debug( " ===>onAddTrack");
    }

    /**
     * 监听新增轨道流事件
     * @param transceiver The RTP transceiver of the created track.
     */
    @Override
    public void onTrack(RTCRtpTransceiver transceiver) {
        MediaStreamTrack track = transceiver.getReceiver().getTrack();
        log.info("reciver client add new track ===> " + track.getId());
        //if (track.getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
            //VideoTrack videoTrack = (VideoTrack) track;
            //notify(peerConnectionContext.onRemoteVideoStream, true);
        //}
        RTCRtpReceiver receiver = transceiver.getReceiver();
        if (receiver.getTrack().getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
            VideoTrack remoteVideoTrack = (VideoTrack) receiver.getTrack();
            remoteVideoTrack.addSink(new MyVideoTrackSink(NewPeerConnectionClient.videoStorageService));
        } else if (receiver.getTrack().getKind().equals(MediaStreamTrack.AUDIO_TRACK_KIND)) {
            AudioTrack remoteAudioTrack = (AudioTrack) receiver.getTrack();
            remoteAudioTrack.addSink(new MyAudioTrackSink(NewPeerConnectionClient.audioStorageService));
            // Handle audio track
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
        //if (track.getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
            //notify(peerConnectionContext.onRemoteVideoStream, false);
        //}
    }

    public PeerConnectionFactory getPeerConnectionFactory(){
        return this.factory;
    }


    public ExecutorService getExecutor(){
        return this.executor;
    }

}
