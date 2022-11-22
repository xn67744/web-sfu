'use strict';

// Set up media stream constant and parameters.

// In this codelab, you will be streaming video only: "video: true".
// Audio will not be streamed because it is set to "audio: false" by default.
const mediaStreamConstraints = {
  video: true,
  audio:true
};

// Set up to exchange only video.
const offerOptions = {
  offerToReceiveVideo: 1,
  offerToReceiveAudio: 1
};

// Define initial start time of the call (defined as connection between peers).
let startTime = null;

// Define peer connections, streams and video elements.
const localVideo = document.getElementById('localVideo');
//const remoteVideo = document.getElementById('remoteVideo');

let localStream;
let remoteStream;

let localPeerConnection;
let remotePeerConnections = new Map();

//userId
let userId = null;

// const servers = {
	   // "iceServers": [
            // { "urls": ["turn:124.70.193.179:3478"], 
              // "username": "daoshu", 
              // "credential": "daoshu2017" 
            // }
        // ]
// };

const servers = null;
let ws;

function msg(content, type, userId){
	  this.content = content ;
	  this.type = type;
	  this.userId = userId;
} 
// Define MediaStreams callbacks.

// Sets the MediaStream as the video element src.
function gotLocalMediaStream(btn,mediaStream) {
  localVideo.srcObject = mediaStream;
  localVideo.muted = true;
  localStream = mediaStream;
  trace('Received local stream.');
  callButton.disabled = false;  // Enable call button.
}

// Handles error by logging a message to the console.
function handleLocalMediaStreamError(error) {
  trace(`navigator.getUserMedia error: ${error.toString()}.`);
}

// Handles remote MediaStream success by adding it as the remoteVideo src.
function gotRemoteMediaStream(event,videoId) {
  const mediaStream = event.stream;
  trace('gotRemoteMediaStream ===> stream');
  if('' != videoId){
	let remoteVideo = document.getElementById(videoId);
	remoteVideo.srcObject = mediaStream;
	remoteStream = mediaStream;
	trace('Remote peer connection received remote stream.');
  }
}


// Add behavior for video streams.

// Logs a message with the id and size of a video element.
function logVideoLoaded(event) {
  const video = event.target;
  trace(`${video.id} videoWidth: ${video.videoWidth}px, ` +
        `videoHeight: ${video.videoHeight}px.`);
}

// Logs a message with the id and size of a video element.
// This event is fired when video begins streaming.
function logResizedVideo(event) {
  logVideoLoaded(event);

  if (startTime) {
    const elapsedTime = window.performance.now() - startTime;
    startTime = null;
    trace(`Setup time: ${elapsedTime.toFixed(3)}ms.`);
  }
}



localVideo.addEventListener('loadedmetadata', logVideoLoaded);


// Define RTC peer connection behavior.

// Connects with new peer candidate.
function handleConnection(event) {
  const peerConnection = event.target;
  const iceCandidate = event.candidate;

  if (iceCandidate) {
	const iceCandidateStr = JSON.stringify(iceCandidate);
    trace(`ice candidate content:\n` +
          `${iceCandidateStr}`);
	ws.send(JSON.stringify(new msg(iceCandidate, 'candidate', userId)));
  }
}

// Logs that the connection succeeded.
function handleConnectionSuccess(peerConnection) {
  trace(`${getPeerName(peerConnection)} addIceCandidate success.`);
};

// Logs that the connection failed.
function handleConnectionFailure(peerConnection, error) {
  trace(`${getPeerName(peerConnection)} failed to add ICE Candidate:\n`+
        `${error.toString()}.`);
}

// Logs changes to the connection state.
function handleConnectionChange(event) {
  const peerConnection = event.target;
  console.log('ICE state change event: ', event);
  trace(`${getPeerName(peerConnection)} ICE state: ` +
        `${peerConnection.iceConnectionState}.`);
}

// Logs error when setting session description fails.
function setSessionDescriptionError(error) {
  trace(`Failed to create session description: ${error.toString()}.`);
}

// Logs success when setting session description.
function setDescriptionSuccess(peerConnection, functionName) {
  const peerName = getPeerName(peerConnection);
  trace(`${peerName} ${functionName} complete.`);
}

// Logs success when localDescription is set.
function setLocalDescriptionSuccess(peerConnection) {

  setDescriptionSuccess(peerConnection, 'setLocalDescription');
}

// Logs success when remoteDescription is set.
function setRemoteDescriptionSuccess(peerConnection) {
  setDescriptionSuccess(peerConnection, 'setRemoteDescription');
}

// Logs offer creation and sets peer connection session descriptions.
function createdOffer(description) {
  //description.sdp = 'v=0\r\no=- 583794921208087412 2 IN IP4 10.168.7.160\r\ns=-\r\nt=0 0\r\na=group:BUNDLE 0\r\na=extmap-allow-mixed\r\na=msid-semantic: WMS pBuXV8FFv2hqBj8pvwBM7mUS80WRBRTkPElY\r\nm=video 9 UDP/TLS/RTP/SAVPF 96 97 98 99 100 101 127 121 125 107 108 109 124 120 123 119 35 36 41 42 114 115 116 117 118\r\nc=IN IP4 10.168.7.160\r\na=rtcp:9 IN IP4 10.168.7.160\r\na=ice-ufrag:CSGr\r\na=ice-pwd:RhOS5eDZsVUEDPrgEP7jOr30\r\na=ice-options:trickle\r\na=fingerprint:sha-256 CE:EB:54:F9:BC:F1:13:9B:80:90:B4:B8:51:9B:E4:51:67:FD:56:AC:E8:51:3C:2E:AB:EC:B4:D0:85:3B:27:C4\r\na=setup:actpass\r\na=mid:0\r\na=extmap:1 urn:ietf:params:rtp-hdrext:toffset\r\na=extmap:2 http://www.webrtc.org/experiments/rtp-hdrext/abs-send-time\r\na=extmap:3 urn:3gpp:video-orientation\r\na=extmap:4 http://www.ietf.org/id/draft-holmer-rmcat-transport-wide-cc-extensions-01\r\na=extmap:5 http://www.webrtc.org/experiments/rtp-hdrext/playout-delay\r\na=extmap:6 http://www.webrtc.org/experiments/rtp-hdrext/video-content-type\r\na=extmap:7 http://www.webrtc.org/experiments/rtp-hdrext/video-timing\r\na=extmap:8 http://www.webrtc.org/experiments/rtp-hdrext/color-space\r\na=extmap:9 urn:ietf:params:rtp-hdrext:sdes:mid\r\na=extmap:10 urn:ietf:params:rtp-hdrext:sdes:rtp-stream-id\r\na=extmap:11 urn:ietf:params:rtp-hdrext:sdes:repaired-rtp-stream-id\r\na=sendrecv\r\na=msid:pBuXV8FFv2hqBj8pvwBM7mUS80WRBRTkPElY eabedacd-2124-4cc1-84b0-3bf90afcdc9c\r\na=rtcp-mux\r\na=rtcp-rsize\r\na=rtpmap:96 VP8/90000\r\na=rtcp-fb:96 goog-remb\r\na=rtcp-fb:96 transport-cc\r\na=rtcp-fb:96 ccm fir\r\na=rtcp-fb:96 nack\r\na=rtcp-fb:96 nack pli\r\na=rtpmap:97 rtx/90000\r\na=fmtp:97 apt=96\r\na=rtpmap:98 VP9/90000\r\na=rtcp-fb:98 goog-remb\r\na=rtcp-fb:98 transport-cc\r\na=rtcp-fb:98 ccm fir\r\na=rtcp-fb:98 nack\r\na=rtcp-fb:98 nack pli\r\na=fmtp:98 profile-id=0\r\na=rtpmap:99 rtx/90000\r\na=fmtp:99 apt=98\r\na=rtpmap:100 VP9/90000\r\na=rtcp-fb:100 goog-remb\r\na=rtcp-fb:100 transport-cc\r\na=rtcp-fb:100 ccm fir\r\na=rtcp-fb:100 nack\r\na=rtcp-fb:100 nack pli\r\na=fmtp:100 profile-id=2\r\na=rtpmap:101 rtx/90000\r\na=fmtp:101 apt=100\r\na=rtpmap:127 H264/90000\r\na=rtcp-fb:127 goog-remb\r\na=rtcp-fb:127 transport-cc\r\na=rtcp-fb:127 ccm fir\r\na=rtcp-fb:127 nack\r\na=rtcp-fb:127 nack pli\r\na=fmtp:127 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42001f\r\na=rtpmap:121 rtx/90000\r\na=fmtp:121 apt=127\r\na=rtpmap:125 H264/90000\r\na=rtcp-fb:125 goog-remb\r\na=rtcp-fb:125 transport-cc\r\na=rtcp-fb:125 ccm fir\r\na=rtcp-fb:125 nack\r\na=rtcp-fb:125 nack pli\r\na=fmtp:125 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=42001f\r\na=rtpmap:107 rtx/90000\r\na=fmtp:107 apt=125\r\na=rtpmap:108 H264/90000\r\na=rtcp-fb:108 goog-remb\r\na=rtcp-fb:108 transport-cc\r\na=rtcp-fb:108 ccm fir\r\na=rtcp-fb:108 nack\r\na=rtcp-fb:108 nack pli\r\na=fmtp:108 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f\r\na=rtpmap:109 rtx/90000\r\na=fmtp:109 apt=108\r\na=rtpmap:124 H264/90000\r\na=rtcp-fb:124 goog-remb\r\na=rtcp-fb:124 transport-cc\r\na=rtcp-fb:124 ccm fir\r\na=rtcp-fb:124 nack\r\na=rtcp-fb:124 nack pli\r\na=fmtp:124 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=42e01f\r\na=rtpmap:120 rtx/90000\r\na=fmtp:120 apt=124\r\na=rtpmap:123 H264/90000\r\na=rtcp-fb:123 goog-remb\r\na=rtcp-fb:123 transport-cc\r\na=rtcp-fb:123 ccm fir\r\na=rtcp-fb:123 nack\r\na=rtcp-fb:123 nack pli\r\na=fmtp:123 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=4d001f\r\na=rtpmap:119 rtx/90000\r\na=fmtp:119 apt=123\r\na=rtpmap:35 H264/90000\r\na=rtcp-fb:35 goog-remb\r\na=rtcp-fb:35 transport-cc\r\na=rtcp-fb:35 ccm fir\r\na=rtcp-fb:35 nack\r\na=rtcp-fb:35 nack pli\r\na=fmtp:35 level-asymmetry-allowed=1;packetization-mode=0;profile-level-id=4d001f\r\na=rtpmap:36 rtx/90000\r\na=fmtp:36 apt=35\r\na=rtpmap:41 AV1/90000\r\na=rtcp-fb:41 goog-remb\r\na=rtcp-fb:41 transport-cc\r\na=rtcp-fb:41 ccm fir\r\na=rtcp-fb:41 nack\r\na=rtcp-fb:41 nack pli\r\na=rtpmap:42 rtx/90000\r\na=fmtp:42 apt=41\r\na=rtpmap:114 H264/90000\r\na=rtcp-fb:114 goog-remb\r\na=rtcp-fb:114 transport-cc\r\na=rtcp-fb:114 ccm fir\r\na=rtcp-fb:114 nack\r\na=rtcp-fb:114 nack pli\r\na=fmtp:114 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=64001f\r\na=rtpmap:115 rtx/90000\r\na=fmtp:115 apt=114\r\na=rtpmap:116 red/90000\r\na=rtpmap:117 rtx/90000\r\na=fmtp:117 apt=116\r\na=rtpmap:118 ulpfec/90000\r\na=ssrc-group:FID 4180294458 2651347980\r\na=ssrc:4180294458 cname:neJhOrFeKFGe++ye\r\na=ssrc:4180294458 msid:pBuXV8FFv2hqBj8pvwBM7mUS80WRBRTkPElY eabedacd-2124-4cc1-84b0-3bf90afcdc9c\r\na=ssrc:2651347980 cname:neJhOrFeKFGe++ye\r\na=ssrc:2651347980 msid:pBuXV8FFv2hqBj8pvwBM7mUS80WRBRTkPElY eabedacd-2124-4cc1-84b0-3bf90afcdc9c\r\n'

  trace(`Offer from localPeerConnection===>\n${description.sdp}`);

  trace('localPeerConnection setLocalDescription start.');
  localPeerConnection.setLocalDescription(description)
    .then(() => {
      setLocalDescriptionSuccess(localPeerConnection);
	  ws.send(JSON.stringify(new msg(description, 'sdp', userId)));
    }).catch(setSessionDescriptionError);

}

function getVideo(){
  trace('Created remote peer connection object remotePeerConnection.');

  //const videoTracks = localStream.getVideoTracks();
  //const audioTracks = localStream.getAudioTracks();
  //if (videoTracks.length > 0) {
  //  trace(`Using video device: ${videoTracks[0].label}.`);
  //}
  //if (audioTracks.length > 0) {
  //  trace(`Using audio device: ${audioTracks[0].label}.`);
  //}
  // Allows for RTC server configuration.
  

  // Create peer connections and add behavior.
  localPeerConnection = new RTCPeerConnection(servers);
  trace('Created local peer connection object localPeerConnection.');

  // Add local stream to connection and create offer to connect.
  //localPeerConnection.addStream(localStream);
  localPeerConnection.addEventListener('icecandidate', handleConnection);
  localPeerConnection.addEventListener('iceconnectionstatechange', handleConnectionChange);
  localPeerConnection.addEventListener('addstream', (e) => {gotRemoteMediaStream(e,'')});
  ws.send(JSON.stringify(new msg('', 'create', userId)));
  //setSdp2Remote('offer');
  //localPeerConnection.createAnswer().then(createdAnswer).catch(setSessionDescriptionError);
}

// Logs answer to offer creation and sets peer connection session descriptions.
function createdAnswer(description, videoId) {
  //trace(`Answer from remotePeerConnection===>\n${description.sdp}`);
  trace(`createdAnswer ===> remotePeerConnection setLocalDescription start.`);
  let remotePeerConnection = remotePeerConnections.get(videoId);
  remotePeerConnection.setLocalDescription(description)
    .then(() => {
	  trace(`remotePeerConnection localDescription ===> ${remotePeerConnection.localDescription.sdp}` );
      trace(`remotePeerConnection remoteDescription ===> ${remotePeerConnection.remoteDescription.sdp}` );
	  setLocalDescriptionSuccess(remotePeerConnection);
	}).catch(setSessionDescriptionError);
    ws.send(JSON.stringify(new msg(description, 'sdp', videoId)));
}


// Define and add behavior to buttons.

// Define action buttons.
const startButton = document.getElementById('startButton');
const callButton = document.getElementById('callButton');
const sdp2LocalButton = document.getElementById('sdp2Local');
const ice2RemoteButton = document.getElementById('ice2Remote');
const getVideoButton = document.getElementById('getVideoButton');
const hangupButton = document.getElementById('hangupButton');
const wsButton = document.getElementById('wsButton');
const closeButton = document.getElementById('closeButton');
const openButton = document.getElementById('openButton');

// Set up initial action buttons status: disable call and hangup.
callButton.disabled = true;
hangupButton.disabled = true;

// Handles start button action: creates local MediaStream.
function startAction() {
  startButton.disabled = true;
  navigator.mediaDevices.getUserMedia(mediaStreamConstraints)
    .then((e) => {
		gotLocalMediaStream(startButton,e);
	}).catch(handleLocalMediaStreamError);
  trace('Requesting local stream.');
}

// Handles call button action: creates peer connection.
function callAction() {
  callButton.disabled = true;
  hangupButton.disabled = false;

  trace('Starting call.');
  startTime = window.performance.now();

  // Get local media stream tracks.
  const videoTracks = localStream.getVideoTracks();
  const audioTracks = localStream.getAudioTracks();
  if (videoTracks.length > 0) {
    trace(`Using video device: ${videoTracks[0].label}.`);
  }
  if (audioTracks.length > 0) {
    trace(`Using audio device: ${audioTracks[0].label}.`);
  }
  // Allows for RTC server configuration.
  

  // Create peer connections and add behavior.
  localPeerConnection = new RTCPeerConnection(servers);
  trace('Created local peer connection object localPeerConnection.');

  // Add local stream to connection and create offer to connect.
  localPeerConnection.addStream(localStream);
  trace('Added local stream to localPeerConnection.');
  localPeerConnection.addEventListener('icecandidate', handleConnection);
  localPeerConnection.addEventListener('iceconnectionstatechange', handleConnectionChange);
  localPeerConnection.addEventListener('addstream', gotRemoteMediaStream);
  trace('localPeerConnection createOffer start.');
  localPeerConnection.createOffer(offerOptions)
    .then(createdOffer).catch(setSessionDescriptionError);
}


//function localDescCreated(desc) {
//  pc.setLocalDescription(desc, function () {
//    signalingChannel.send(JSON.stringify({
//      'sdp': pc.localDescription
//    }));
//  }, logError);
//}


// Handles hangup action: ends up call, closes connections and resets peers.
function hangupAction() {
  localPeerConnection.close();
  localPeerConnection = null;
  hangupButton.disabled = true;
  callButton.disabled = false;
  trace('Ending call.');
}

// Add click event handlers for buttons.
startButton.addEventListener('click', startAction);
callButton.addEventListener('click', callAction);
getVideoButton.addEventListener('click', getVideo);
sdp2LocalButton.addEventListener('click', (e) => {setSdp2Remote(e, '')});
ice2RemoteButton.addEventListener('click', setIce2Remote);
wsButton.addEventListener('click', wsConnection);
closeButton.addEventListener('click', closeStream);
openButton.addEventListener('click', openStream);


function closeStream(){
	ws.send(JSON.stringify(new msg('close', 'control', userId)));
}

function openStream(){
	ws.send(JSON.stringify(new msg('open', 'control', userId)));
}


function setSdp2Remote(type, remoteSdpText, videoId){
  trace('localPeerConnection setRemoteDescription start.');
  if(remoteSdpText.length == 0){
	  remoteSdpText = document.getElementById("remoteSdpText").value.replaceAll("\n","\r\n");
  }
  const remoteSessionDescription = new RTCSessionDescription();
  if(type.toLowerCase() === 'offer'){
	  const remotePeerConnection = new RTCPeerConnection(servers); 
	  remoteSessionDescription.type = 'offer';
	  remoteSessionDescription.sdp = remoteSdpText;
	  createVideo(videoId);
	  remotePeerConnections.set(videoId, remotePeerConnection);
	  remotePeerConnection.addEventListener('icecandidate', handleConnection);
	  remotePeerConnection.addEventListener('iceconnectionstatechange', handleConnectionChange);
	  remotePeerConnection.addEventListener('addstream', (e) => {
		  console.log("来流了");
		  gotRemoteMediaStream(e,videoId);
		 });
	  remotePeerConnection.setRemoteDescription(remoteSessionDescription).then(() => {
		setRemoteDescriptionSuccess(remotePeerConnection);
	  }).catch(setSessionDescriptionError);
	  remotePeerConnection.createAnswer().then((e) => {createdAnswer(e, videoId)}).catch(setSessionDescriptionError);
  }else if(type.toLowerCase() === 'answer'){
	 remoteSessionDescription.type = 'answer'
	 remoteSessionDescription.sdp = remoteSdpText;
	 localPeerConnection.setRemoteDescription(remoteSessionDescription)
    .then(() => {
      setRemoteDescriptionSuccess(localPeerConnection);
    }).catch(setSessionDescriptionError);
  }
}

function createVideo(videoId){
	let videos = document.querySelector('#videos');
	let video = document.createElement('video');
	video.id = videoId;
	video.autoplay = true;
	video.playsinline = true;
	video.addEventListener('loadedmetadata', logVideoLoaded);
	video.addEventListener('onresize', logResizedVideo);
	videos.appendChild(video);
}

function setIce2Remote(iceText, videoId){
  if(iceText.length == 0){
	 iceText = document.getElementById("iceText").value;
  }
  if (iceText) {
    const newIceCandidate = new RTCIceCandidate(JSON.parse(iceText));
	if('' == videoId || userId == videoId){
		localPeerConnection.addIceCandidate(newIceCandidate)
		  .then(() => {
			trace('setLocalRTPPeerConnectionIceCandition start.');
		  }).catch((error) => {
			trace('setLocalRTPPeerConnectionIceCandition error.');
		  });
	}else{
		let remotePeerConnection = remotePeerConnections.get(videoId);
		//if(typeof(remotePeerConnections) == 'undefined'){
			remotePeerConnection.addIceCandidate(newIceCandidate)
			  .then(() => {
				trace('setLocalRTPPeerConnectionIceCandition start.');
			  }).catch((error) => {
				trace('setLocalRTPPeerConnectionIceCandition error.');
			  });
		//}else{
		//	setTimeout(() => {		
		//	 remotePeerConnection.addIceCandidate(newIceCandidate)
		//	  .then(() => {
		//		trace('setLocalRTPPeerConnectionIceCandition start.');
		//	  }).catch((error) => {
		//		trace('setLocalRTPPeerConnectionIceCandition error.');
		//	  });
		//	}, 500);
		//}

	}
  }
}


// Gets the name of a certain peer connection.
function getPeerName(peerConnection) {
  return (peerConnection === localPeerConnection) ?
      'localPeerConnection' : 'remotePeerConnection';
}

// Logs an action (text) and the time when it happened on the console.
function trace(text) {
  text = text.trim();
  const now = (window.performance.now() / 1000).toFixed(3);

  console.log(now, text);
}

function wsConnection(){
	const addr = document.getElementById('wsaddr').value;
	userId = addr.substr(-1);
	ws = new WebSocket(addr);
	ws.onopen = function(evt) {
		console.log("Connection open ...");
		setInterval(function(){ws.send("ping");}, 10000);
	};
	 
	ws.onmessage = function(evt) {
		console.log("Received Message: " + evt.data);
		const msg = JSON.parse(evt.data)
		if(msg.type == 'sdp'){
			const sdpInfo = JSON.parse(msg.content);
			setSdp2Remote(sdpInfo.sdpType, sdpInfo.sdp, msg.userId);
		}else if(msg.type == 'candidate'){
			setIce2Remote(msg.content, msg.userId);
		}
		//ws.close();
	};
	 
	ws.onclose = function(evt) {
		console.log("Connection closed.");
	};
	
	
	ws.onerror = function(event) {
		console.log("Connection error.");
	};
}

