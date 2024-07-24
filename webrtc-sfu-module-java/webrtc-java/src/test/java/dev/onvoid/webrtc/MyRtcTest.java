package dev.onvoid.webrtc;

import com.alibaba.fastjson.JSONObject;
import dev.onvoid.webrtc.media.MediaStreamTrack;
import dev.onvoid.webrtc.media.audio.AudioDeviceModule;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;
import java.util.concurrent.ExecutionException;

import static java.util.Objects.nonNull;

public class MyRtcTest extends TestBase{

    private RTCPeerConnection peerConnection;

    private PeerConnectionObserver observer;

    @BeforeEach
    void init() {
        RTCConfiguration config = new RTCConfiguration();
        observer = candidate -> {
            RTCIceConnectionState state = this.peerConnection.getIceConnectionState();
            System.out.println(this.peerConnection.getIceConnectionState());
        };

        peerConnection = factory.createPeerConnection(config, observer);
    }

    @Test
    void reciverVideoStream() {
        TestSetDescObserver offerObserver = new TestSetDescObserver();
        String localSdp = "";
        peerConnection.setRemoteDescription(new RTCSessionDescription(RTCSdpType.OFFER, localSdp), offerObserver);
        RTCDataChannel channel = peerConnection.createDataChannel("xn", new RTCDataChannelInit());
        TestCreateDescObserver answerObserver = new TestCreateDescObserver();
        peerConnection.createAnswer(new RTCAnswerOptions(), answerObserver);
        try {
            System.out.println(answerObserver.get().sdp);
        } catch (InterruptedException e) {
            e.printStackTrace();
        } catch (ExecutionException e) {
            e.printStackTrace();
        }

        channel.registerObserver(new RTCDataChannelObserver() {

            @Override
            public void onBufferedAmountChange(long previousAmount) { }

            @Override
            public void onStateChange() { }

            @Override
            public void onMessage(RTCDataChannelBuffer buffer) {
                try {
                    decodeMessage(buffer);
                }
                catch (Exception e) {
                    Assertions.fail(e);
                }
            }
        });

        //factory.dispose();
        while(1 > 0){

        }
    }

    static Object lock = new Object();

    @Test
    void reciverVideoStream2() {
        String localSdp = "v=0\n" +
                "o=- 572489625961687520 2 IN IP4 127.0.0.1\n" +
                "s=-\n" +
                "t=0 0\n" +
                "a=group:BUNDLE 0\n" +
                "a=extmap-allow-mixed\n" +
                "a=msid-semantic: WMS DsO3LLEVjZWg6vDeNHt83RCLNA45egLqNhP5\n" +
                "m=video 9 UDP/TLS/RTP/SAVPF 96 97 98 99 100 101 127 121 125 107 108 109 124 120 123 119 35 36 41 42 114 115 116 117 118\n" +
                "c=IN IP4 0.0.0.0\n" +
                "a=rtcp:9 IN IP4 0.0.0.0\n" +
                "a=ice-ufrag:vIvz\n" +
                "a=ice-pwd:W92yUbGG3YESiSsu0lA5zyej\n" +
                "a=ice-options:trickle\n" +
                "a=fingerprint:sha-256 08:7C:7D:B5:99:1C:63:C0:E0:9E:10:6E:6C:25:50:C9:6B:6A:F5:EC:FE:80:1B:BB:B1:87:0A:8C:94:BF:1B:C6\n" +
                "a=setup:actpass\n" +
                "a=mid:0\n" +
                "a=extmap:1 urn:ietf:params:rtp-hdrext:toffset\n" +
                "a=extmap:2 http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time\n" +
                "a=extmap:3 urn:3gpp:video-orientation\n" +
                "a=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\n" +
                "a=extmap:5 http://www.webrtc.org/experiments/rtp-hdrext/playout-delay\n" +
                "a=extmap:6 http://www.webrtc.org/experiments/rtp-hdrext/video-content-type\n" +
                "a=extmap:7 http://www.webrtc.org/experiments/rtp-hdrext/video-timing\n" +
                "a=extmap:8 http://www.webrtc.org/experiments/rtp-hdrext/color-space\n" +
                "a=extmap:9 urn:ietf:params:rtp-hdrext:sdes:mid\n" +
                "a=extmap:10 urn:ietf:params:rtp-hdrext:sdes:rtp-stream-id\n" +
                "a=extmap:11 urn:ietf:params:rtp-hdrext:sdes:repaired-rtp-stream-id\n" +
                "a=sendrecv\n" +
                "a=msid:DsO3LLEVjZWg6vDeNHt83RCLNA45egLqNhP5 f0af4516-83c4-4c6c-9090-a210f795a440\n" +
                "a=rtcp-mux\n" +
                "a=rtcp-rsize\n" +
                "a=rtpmap:96 VP8/90000\n" +
                "a=rtcp-fb:96 goog-remb\n" +
                "a=rtcp-fb:96 transport-cc\n" +
                "a=rtcp-fb:96 ccm fir\n" +
                "a=rtcp-fb:96 nack\n" +
                "a=rtcp-fb:96 nack pli\n" +
                "a=rtpmap:97 rtx/90000\n" +
                "a=fmtp:97 apt=96\n" +
                "a=rtpmap:98 VP9/90000\n" +
                "a=rtcp-fb:98 goog-remb\n" +
                "a=rtcp-fb:98 transport-cc\n" +
                "a=rtcp-fb:98 ccm fir\n" +
                "a=rtcp-fb:98 nack\n" +
                "a=rtcp-fb:98 nack pli\n" +
                "a=fmtp:98 profile-id=0\n" +
                "a=rtpmap:99 rtx/90000\n" +
                "a=fmtp:99 apt=98\n" +
                "a=rtpmap:100 VP9/90000\n" +
                "a=rtcp-fb:100 goog-remb\n" +
                "a=rtcp-fb:100 transport-cc\n" +
                "a=rtcp-fb:100 ccm fir\n" +
                "a=rtcp-fb:100 nack\n" +
                "a=rtcp-fb:100 nack pli\n" +
                "a=fmtp:100 profile-id=2\n" +
                "a=rtpmap:101 rtx/90000\n" +
                "a=fmtp:101 apt=100\n" +
                "a=rtpmap:127 H264/90000\n" +
                "a=rtcp-fb:127 goog-remb\n" +
                "a=rtcp-fb:127 transport-cc\n" +
                "a=rtcp-fb:127 ccm fir\n" +
                "a=rtcp-fb:127 nack\n" +
                "a=rtcp-fb:127 nack pli\n" +
                "a=fmtp:127 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42001f\n" +
                "a=rtpmap:121 rtx/90000\n" +
                "a=fmtp:121 apt=127\n" +
                "a=rtpmap:125 H264/90000\n" +
                "a=rtcp-fb:125 goog-remb\n" +
                "a=rtcp-fb:125 transport-cc\n" +
                "a=rtcp-fb:125 ccm fir\n" +
                "a=rtcp-fb:125 nack\n" +
                "a=rtcp-fb:125 nack pli\n" +
                "a=fmtp:125 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=42001f\n" +
                "a=rtpmap:107 rtx/90000\n" +
                "a=fmtp:107 apt=125\n" +
                "a=rtpmap:108 H264/90000\n" +
                "a=rtcp-fb:108 goog-remb\n" +
                "a=rtcp-fb:108 transport-cc\n" +
                "a=rtcp-fb:108 ccm fir\n" +
                "a=rtcp-fb:108 nack\n" +
                "a=rtcp-fb:108 nack pli\n" +
                "a=fmtp:108 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f\n" +
                "a=rtpmap:109 rtx/90000\n" +
                "a=fmtp:109 apt=108\n" +
                "a=rtpmap:124 H264/90000\n" +
                "a=rtcp-fb:124 goog-remb\n" +
                "a=rtcp-fb:124 transport-cc\n" +
                "a=rtcp-fb:124 ccm fir\n" +
                "a=rtcp-fb:124 nack\n" +
                "a=rtcp-fb:124 nack pli\n" +
                "a=fmtp:124 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=42e01f\n" +
                "a=rtpmap:120 rtx/90000\n" +
                "a=fmtp:120 apt=124\n" +
                "a=rtpmap:123 H264/90000\n" +
                "a=rtcp-fb:123 goog-remb\n" +
                "a=rtcp-fb:123 transport-cc\n" +
                "a=rtcp-fb:123 ccm fir\n" +
                "a=rtcp-fb:123 nack\n" +
                "a=rtcp-fb:123 nack pli\n" +
                "a=fmtp:123 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=4d001f\n" +
                "a=rtpmap:119 rtx/90000\n" +
                "a=fmtp:119 apt=123\n" +
                "a=rtpmap:35 H264/90000\n" +
                "a=rtcp-fb:35 goog-remb\n" +
                "a=rtcp-fb:35 transport-cc\n" +
                "a=rtcp-fb:35 ccm fir\n" +
                "a=rtcp-fb:35 nack\n" +
                "a=rtcp-fb:35 nack pli\n" +
                "a=fmtp:35 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=4d001f\n" +
                "a=rtpmap:36 rtx/90000\n" +
                "a=fmtp:36 apt=35\n" +
                "a=rtpmap:41 AV1/90000\n" +
                "a=rtcp-fb:41 goog-remb\n" +
                "a=rtcp-fb:41 transport-cc\n" +
                "a=rtcp-fb:41 ccm fir\n" +
                "a=rtcp-fb:41 nack\n" +
                "a=rtcp-fb:41 nack pli\n" +
                "a=rtpmap:42 rtx/90000\n" +
                "a=fmtp:42 apt=41\n" +
                "a=rtpmap:114 H264/90000\n" +
                "a=rtcp-fb:114 goog-remb\n" +
                "a=rtcp-fb:114 transport-cc\n" +
                "a=rtcp-fb:114 ccm fir\n" +
                "a=rtcp-fb:114 nack\n" +
                "a=rtcp-fb:114 nack pli\n" +
                "a=fmtp:114 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=64001f\n" +
                "a=rtpmap:115 rtx/90000\n" +
                "a=fmtp:115 apt=114\n" +
                "a=rtpmap:116 red/90000\n" +
                "a=rtpmap:117 rtx/90000\n" +
                "a=fmtp:117 apt=116\n" +
                "a=rtpmap:118 ulpfec/90000\n" +
                "a=ssrc-group:FID 3657728897 3049822674\n" +
                "a=ssrc:3657728897 cname:WRL8+4Ynud8iJGUy\n" +
                "a=ssrc:3657728897 msid:DsO3LLEVjZWg6vDeNHt83RCLNA45egLqNhP5 f0af4516-83c4-4c6c-9090-a210f795a440\n" +
                "a=ssrc:3049822674 cname:WRL8+4Ynud8iJGUy\n" +
                "a=ssrc:3049822674 msid:DsO3LLEVjZWg6vDeNHt83RCLNA45egLqNhP5 f0af4516-83c4-4c6c-9090-a210f795a440\n";
        try {
            TestPeerConnection callee = new TestPeerConnection(factory);
            RTCPeerConnection peerConnection = callee.getPeerConnection();
//            RTCIceServer iceServer = new RTCIceServer();
//            RTCConfiguration iceServers = new RTCConfiguration();
//            iceServer.urls.add("turn:124.70.193.179:3478");
//            iceServer.username = "daoshu";
//            iceServer.password = "daoshu2017";
//            iceServers.iceServers.add(iceServer);
//            peerConnection.setConfiguration(iceServers);
            //caller.setRemotePeerConnection();
            //peerConnection.addIceCandidate();
            TestSetDescObserver sdObserver = new TestSetDescObserver();
            peerConnection.setRemoteDescription(new RTCSessionDescription(RTCSdpType.OFFER, localSdp), sdObserver);


            TestCreateDescObserver createObserver = new TestCreateDescObserver();

            callee.createAnswer();

//            peerConnection.createAnswer(new RTCAnswerOptions(), createObserver);
//
//            RTCSessionDescription answerDesc = createObserver.get();
//
//            TestSetDescObserver setLocalObserver = new TestSetDescObserver();
//            peerConnection.setLocalDescription(answerDesc, setLocalObserver);


            callee.waitUntilConnected();

            //peerConnection.restartIce();
            //System.out.println(answerDesc.sdp);
            //System.out.println(setLocalObserver.get());

//        System.out.println("Connnection:"+ peerConnection.getConnectionState());
//        System.out.println("Ice:"+ peerConnection.getIceGatheringState());
//        System.out.println("Signal:"+ peerConnection.getSignalingState());
    //factory.dispose();
        RTCRtpReceiver[] receivers = peerConnection.getReceivers();

        if (null != receivers) {
            for (RTCRtpReceiver receiver : receivers) {
                if (receiver.getTrack().getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
                    System.out.println(receiver.getTrack().getId()+","+receiver.getTrack().getState());
                    //System.out.println(receiver.getContributingSources());
                }
            }
        }
        while(true){
            synchronized(lock){
                System.out.println( "无限期等待中..." );
                lock.wait(); //等待，直到其它线程调用 lock.notify()
            }
        }
        } catch (Exception e) {
            e.printStackTrace();
        }

    }




    @Test
    void sendVideoStream2() {
        try {
            TestPeerConnection caller = new TestPeerConnection(factory);
            RTCPeerConnection peerConnection = caller.getPeerConnection();
            RTCSessionDescription localDescription = caller.createOffer();
            String sdp = FileUtils.readFileToString(new File("E:\\sdp.txt"), "utf-8");
            RTCSessionDescription remoteDesc = new RTCSessionDescription(RTCSdpType.ANSWER, sdp);
            peerConnection.setRemoteDescription(remoteDesc, new TestSetDescObserver());
            System.out.println("sdpMid:");
            String sdpMid = FileUtils.readFileToString(new File("E:\\sdpMid.txt"), "utf-8");
            System.out.println("candidate:");
            String candidate = FileUtils.readFileToString(new File("E:\\candidate.txt"), "utf-8");

            int sdpMLineIndex = 0;
            RTCIceCandidate iceCandidate = new RTCIceCandidate(sdpMid, sdpMLineIndex, candidate);
            caller.onIceCandidate(iceCandidate);
            caller.waitUntilConnected();
            while(true){
                synchronized(lock){
                    System.out.println( "无限期等待中..." );
                    lock.wait(); //等待，直到其它线程调用 lock.notify()
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

    }

    @Test
    void videoC2C() {
        /*
         * 1、创建接收端的连接
         * 2、创建推送端的连接
         * 3、将流转发到接收端
         */
        try {
            String localSdp = FileUtils.readFileToString(new File("E:\\sfu-content\\offersdp.txt"), "utf-8");
            TestPeerConnection callee = new TestPeerConnection(factory);
            RTCPeerConnection calleePeerConnection = callee.getPeerConnection();
            TestSetDescObserver sdObserver = new TestSetDescObserver();
            calleePeerConnection.setRemoteDescription(new RTCSessionDescription(RTCSdpType.OFFER, localSdp), sdObserver);
            callee.createAnswer();
            String offerCandidate = FileUtils.readFileToString(new File("E:\\sfu-content\\candidate.txt"), "utf-8");
            JSONObject json = JSONObject.parseObject(offerCandidate);
            RTCIceCandidate candidate = new RTCIceCandidate(json.getString("sdpMid"),json.getInteger("sdpMLineIndex"),json.getString("candidate"));
            calleePeerConnection.addIceCandidate(candidate);
            /***********************************************************************/

            /*************************创建第一个webrtcClient*************************/
            TestPeerConnection callerOne = new TestPeerConnection(factory);
            RTCPeerConnection callerOnePeerConnection = callerOne.getPeerConnection();

            /*************************创建第二个webrtcClient*************************/
//            TestPeerConnection callerTwo = new TestPeerConnection(factory);
//            RTCPeerConnection callerTwoPeerConnection = callerTwo.getPeerConnection();


            //callee.waitUntilConnected();

            for(RTCRtpReceiver receiver : calleePeerConnection.getReceivers()){
                callerOnePeerConnection.addTrack(receiver.getTrack(), List.of("stream"));
            }

            for (RTCRtpTransceiver transceiver : callerOnePeerConnection.getTransceivers()) {
                MediaStreamTrack track = transceiver.getSender().getTrack();
                if (nonNull(track) && track.getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
                    transceiver.setDirection(RTCRtpTransceiverDirection.SEND_ONLY);
                    break;
                }
            }

            callerOne.createOffer();
            String sdp1 = FileUtils.readFileToString(new File("E:\\sfu-content\\a\\sdp.txt"), "utf-8");
            RTCSessionDescription remoteDesc1 = new RTCSessionDescription(RTCSdpType.ANSWER, sdp1);
            callerOnePeerConnection.setRemoteDescription(remoteDesc1, new TestSetDescObserver());
            String sdpMid1 = FileUtils.readFileToString(new File("E:\\sfu-content\\a\\sdpMid.txt"), "utf-8");
            String candidate1 = FileUtils.readFileToString(new File("E:\\sfu-content\\a\\candidate.txt"), "utf-8");
            int sdpMLineIndex1 = 0;
            RTCIceCandidate iceCandidate1 = new RTCIceCandidate(sdpMid1, sdpMLineIndex1, candidate1);
            callerOne.onIceCandidate(iceCandidate1);


//            callerTwo.createOffer();
//            String sdp2 = FileUtils.readFileToString(new File("E:\\sfu-content\\b\\sdp.txt"), "utf-8");
//            RTCSessionDescription remoteDesc2 = new RTCSessionDescription(RTCSdpType.ANSWER, sdp2);
//            callerTwoPeerConnection.setRemoteDescription(remoteDesc2, new TestSetDescObserver());
//            String sdpMid2 = FileUtils.readFileToString(new File("E:\\sfu-content\\b\\sdpMid.txt"), "utf-8");
//            String candidate2 = FileUtils.readFileToString(new File("E:\\sfu-content\\b\\candidate.txt"), "utf-8");
//            int sdpMLineIndex2 = 0;
//            RTCIceCandidate iceCandidate = new RTCIceCandidate(sdpMid2, sdpMLineIndex2, candidate2);
//            callerTwo.onIceCandidate(iceCandidate);
//            callerTwo.waitUntilConnected();


//            for(RTCRtpReceiver receiver : calleePeerConnection.getReceivers()){
//                callerTwoPeerConnection.addTrack(receiver.getTrack(), List.of("stream"));
//            }
//
//            for (RTCRtpTransceiver transceiver : callerTwoPeerConnection.getTransceivers()) {
//                MediaStreamTrack track = transceiver.getSender().getTrack();
//                if (nonNull(track) && track.getKind().equals(MediaStreamTrack.VIDEO_TRACK_KIND)) {
//                    transceiver.setDirection(RTCRtpTransceiverDirection.SEND_ONLY);
//                    break;
//                }
//            }

            callerOne.waitUntilConnected();

            while(true){
                synchronized(lock){
                    System.out.println( "无限期等待中..." );
                    lock.wait(); //等待，直到其它线程调用 lock.notify()
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }



    private void decodeMessage(RTCDataChannelBuffer buffer) {
        ByteBuffer byteBuffer = buffer.data;
        byte[] payload;

        if (byteBuffer.hasArray()) {
            payload = byteBuffer.array();
        }
        else {
            payload = new byte[byteBuffer.limit()];

            byteBuffer.get(payload);
        }

        String text = new String(payload, StandardCharsets.UTF_8);

        System.out.println(text);
        //receivedTexts.add(text);
    }
}
