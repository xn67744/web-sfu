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

let localPeerConnection;
let remotePeerConnectionMap = new Map();;

//userId
let clientId = null;

let maxVideoId = 2;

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

let coder = ['G722','PCMU','PCMA','VP8','VP9','H264'];

let audioCoderNumber = [9,0,8]
let videoCoderNumber = [96,97,102,103,104,105,106,107,108,109,127,125,39,40,112,113,98,99,100,101];


// Define and add behavior to buttons.

// Define action buttons.
const wsButton = document.getElementById('wsButton');
const memberButton = document.getElementById('memberButton');
const startButton = document.getElementById('startButton');
const sendButton = document.getElementById('sendButton');
const reciveButton = document.getElementById('reciveButton');
const pushButton = document.getElementById('pushButton');
const pullButton = document.getElementById('pullButton');
const closeButton = document.getElementById('closeButton');
const openVideoButton = document.getElementById('openVideoButton');
const closeVideoButton = document.getElementById('closeVideoButton');
const openAudioButton = document.getElementById('openAudioButton');
const closeAudioButton = document.getElementById('closeAudioButton');
const definitionButton = document.getElementById('definitionButton');
const recordstreamButton = document.getElementById('recordstream');
const stopRecordstreamButton = document.getElementById('stopRecordstream');
const shareVideoButton = document.getElementById('shareVideo');
const playVideoButton = document.getElementById('playVideo');
const sipCallButton = document.getElementById('sipCallButton');


// Add click event handlers for buttons.
wsButton.addEventListener('click', wsConnection);
memberButton.addEventListener('click', getOnlineMembers);
startButton.addEventListener('click', startAction);
sendButton.addEventListener('click', callAction);
reciveButton.addEventListener('click', createRecive);
pushButton.addEventListener('click', pushStream);
pullButton.addEventListener('click', pullStream);
closeButton.addEventListener('click', closeStream);
openVideoButton.addEventListener('click', openVideo);
closeVideoButton.addEventListener('click', closeVideo);
openAudioButton.addEventListener('click', openAudio);
closeAudioButton.addEventListener('click', closeAudio);
definitionButton.addEventListener('click', adjustDefinition);
recordstreamButton.addEventListener('click', () => recordstream(1));
stopRecordstreamButton.addEventListener('click', () => recordstream(0));
shareVideoButton.addEventListener('click', shareVideo);
playVideoButton.addEventListener('click', playVideo);
sipCallButton.addEventListener('click', sipCall);


function wsConnection(){
	const addr = document.getElementById('wsaddr').value;
	clientId = document.getElementById('clientId').value;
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
			setSdp2Remote(sdpInfo.sdpType, sdpInfo.sdp, msg.sClientId);
		}else if(msg.type == 'candidate'){
			setIce2Remote(msg.content, msg.sClientId, msg.pctype);
		}else if(msg.type == 'getClients'){
			const ids = JSON.parse(msg.content);
			let idsText = '';
			ids.forEach((e) => {idsText += e + ";"});
			document.getElementById("getMembers").innerHTML = idsText;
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
function getOnlineMembers(){
	ws.send(JSON.stringify(new msg('','getClients')));
}

// Handles start button action: creates local MediaStream.
function startAction() {
 // startButton.disabled = true;
  navigator.mediaDevices.getUserMedia(mediaStreamConstraints)
    .then((e) => {
		gotLocalMediaStream(startButton,e);
	}).catch(handleLocalMediaStreamError);
  trace('Requesting local stream.');
}

// Handles call button action: creates peer connection.
function callAction() {
  //callButton.disabled = true;
  //hangupButton.disabled = false;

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
  localPeerConnection.addEventListener('icecandidate', (e) => {handleConnection(e, 2)});
  localPeerConnection.addEventListener('iceconnectionstatechange', handleConnectionChange);
  localPeerConnection.addEventListener('negotiationneeded', (e) => { console.log("negotiationneeded!");});
  trace('localPeerConnection createOffer start.');
  localPeerConnection.createOffer(offerOptions).then(createdOffer).catch(setSessionDescriptionError);
}

function createRecive(){
    let reciverId = document.getElementById("reciverId").value;
    ws.send(JSON.stringify(new msg(1, 'create', reciverId, clientId)));
}

function pushStream(){
	let ids = document.getElementById("videoNO").value;
	let content = {to: ids.split(";")};
	ws.send(JSON.stringify(new msg(content, 'push', clientId)));
}

function pullStream(){
  let ids = document.getElementById("videoNO").value;
  let content = {src: ids.split(";")};
  ws.send(JSON.stringify(new msg(content,'pull', '', clientId)));
}

function closeStream(){
  let ids = document.getElementById("videoNO").value;
  let content = {type: 1};
  ws.send(JSON.stringify(new msg(content,'close', ids, clientId)));
  remotePeerConnectionMap.delete(ids);
  let videos = document.getElementsByTagName("video");
  for(let i=0; i<videos.length; i++){
    let vpcid = videos[i].id.split("@")[0];
    if(ids == vpcid){//当前PC
      document.getElementById("videos").removeChild(videos[i]);
    }
  }
}

function openVideo(){
	let ids = document.getElementById("videoNO").value;
    let clientId = document.getElementById("clientId").value;
	ws.send(JSON.stringify(new msg('','openVideo', ids, clientId)));
}

function closeVideo(){
	let ids = document.getElementById("videoNO").value;
    let clientId = document.getElementById("clientId").value;
	ws.send(JSON.stringify(new msg('','closeVideo', ids, clientId)));
}

function openAudio(){
	let ids = document.getElementById("videoNO").value;
    let clientId = document.getElementById("clientId").value;
	ws.send(JSON.stringify(new msg('','openAudio', ids, clientId)));
}

function closeAudio(){
	let ids = document.getElementById("videoNO").value;
    let clientId = document.getElementById("clientId").value;
	ws.send(JSON.stringify(new msg('','closeAudio', ids, clientId)));
}

function adjustDefinition(){
	let ids = document.getElementById("videoNO").value;
	let definitionValue = document.getElementById("definitionValue").value;
	ws.send(JSON.stringify(new msg(definitionValue,'definition', ids, ids)));
}

function recordstream(state){
	let ids = document.getElementById("videoNO").value;
	ws.send(JSON.stringify(new msg(state,'recordStream', ids, ids)));
}

function shareVideo(){
	let filevideo = document.getElementById('videoFile');
	localStream = filevideo.captureStream(0);
}

function playVideo(){
	ws.send(JSON.stringify(new msg('','playVideo', '', '')));
}

function msg(content, type, sClientId, tClientId){
	  this.content = content ;
	  this.type = type;
	  this.sClientId = sClientId;
	  this.tClientId = tClientId;
} 
// Define MediaStreams callbacks.

// Sets the MediaStream as the video element src.
function gotLocalMediaStream(btn,mediaStream) {
  localVideo.srcObject = mediaStream;
  localVideo.muted = true;
  localStream = mediaStream;
  localVideo.name = mediaStream.id;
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
  trace('gotRemoteMediaStream ===> stream:' + mediaStream.id);
  let media = mediaStream.id.split("@");
  let videos = document.getElementsByTagName("video");
  let existPC = new Boolean(false);
  for(let i=0; i<videos.length; i++){
    let vpcid = videos[i].id.split("@")[0];
    if(media[0] == vpcid){//当前PC
      for(let index in mediaStream.getTracks()){
        //非以前的视频
        let currentTrack = videos[i].captureStream().getTrackById(media[1]);
        if(null == currentTrack){
          videos[i].captureStream().addTrack(mediaStream.getTracks()[index]);
        }else{
          console.log(videos[i].captureStream().active);
          videos[i].captureStream().removeTrack(currentTrack);
          videos[i].captureStream().addTrack(mediaStream.getTracks()[index]);
        }
        
      }
      //videos[i].play();
      videos[i].srcObject = mediaStream
      existPC = true;
    }
  }
  if(existPC == false){
      let remoteVideo = createVideo(mediaStream.id);
      // for(let index in mediaStream.getTracks()){
      //  remoteVideo.captureStream().addTrack(mediaStream.getTracks()[index]);
      // }
      //remoteVideo.play();
      let newMediaStream = new MediaStream(mediaStream.getTracks());
      remoteVideo.srcObject = mediaStream;
      trace(`Remote peer connection create new ${mediaStream.id}.`);
  }
  trace('Remote peer connection received remote stream.');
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
function handleConnection(event, type) {
  const peerConnection = event.target;
  const iceCandidate = event.candidate;

  if (iceCandidate) {
	const iceCandidateStr = JSON.stringify(iceCandidate);
    trace(`ice candidate content:\n` +
          `${iceCandidateStr}`);
  let ice = {
    "iceContext":iceCandidate,
    "type":type
  }
	ws.send(JSON.stringify(new msg(ice, 'candidate', clientId, '')));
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
  //this.restartIce();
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
  description.sdp = setSdp(description.sdp);
  trace(`Offer from localPeerConnection===>\n${description.sdp}`);
  trace('localPeerConnection setLocalDescription start.');
  ws.send(JSON.stringify(new msg(2, 'create', clientId, '')));
  localPeerConnection.setLocalDescription(description)
    .then(() => {
      setLocalDescriptionSuccess(localPeerConnection);
	    ws.send(JSON.stringify(new msg(description, 'sdp', clientId, '')));
    }).catch(setSessionDescriptionError);

}

function setSdp(description){
	let sdpLines = description.split('\r\n');
	let audio = false;
	let video = false;
	//let codernum = null;
    // 过滤掉不想要的编解码器
    sdpLines = sdpLines.filter(line => {
        // 如果 line 描述了一个你不想要的编解码器，返回 false
        // 否则，返回 true
		if(line.indexOf('m=audio') > -1){
			audio = true;
		}
		if(line.indexOf('m=video') > -1){
			video = true;
			audio = false;
		}
		if(line.indexOf('a=rtpmap') > -1 || line.indexOf('a=fmtp') > -1 || line.indexOf('a=rtcp-fb') >-1){
			if(audio){
				for(let i=0; i<audioCoderNumber.length; i++){
					if(line.indexOf('a=rtpmap:'+audioCoderNumber[i]) > -1
					|| line.indexOf('a=fmtp:'+audioCoderNumber[i]) > -1 
					|| line.indexOf('a=rtcp-fb:'+audioCoderNumber[i]) >-1){
						return true;
					}
				}
			}
			if(video){
				for(let i=0; i<videoCoderNumber.length; i++){
					if(line.indexOf('a=rtpmap:'+videoCoderNumber[i]) > -1
					|| line.indexOf('a=fmtp:'+videoCoderNumber[i]) > -1 
					|| line.indexOf('a=rtcp-fb:'+videoCoderNumber[i]) >-1){
						return true;
					}
				}
			}
		}else{
			return true;
		}
		return false;
		
    });
	
	let result = sdpLines.map(line => {
		if(line.indexOf('m=audio') > -1){
			return 'm=audio 9 UDP/TLS/RTP/SAVPF ' + audioCoderNumber.join(' ')
		}
		if(line.indexOf('m=video') > -1){
			return 'm=video 9 UDP/TLS/RTP/SAVPF ' + videoCoderNumber.join(' ')
		}
		return line;
	})

    // 用过滤后的行重新构造 sdp
    return result.join('\r\n');
}

function getVideo(){
  trace('Created remote peer connection object remotePeerConnection.');
  // Create peer connections and add behavior.
  localPeerConnection = new RTCPeerConnection(servers);
  trace('Created local peer connection object localPeerConnection.');
  // Add local stream to connection and create offer to connect.
  // localPeerConnection.addStream(localStream);
  localPeerConnection.addEventListener('icecandidate',  (e) => {handleConnection(e, 2)});
  localPeerConnectionx.addEventListener('iceconnectionstatechange', handleConnectionChange);
  let videoId = document.getElementById("videoNO").value;
  ws.send(JSON.stringify(new msg('', 'create', videoId)));
}

// Logs answer to offer creation and sets peer connection session descriptions.
function createdAnswer(description, videoId) {
  let sClientId = document.getElementById("videoNO").value;
  //trace(`Answer from remotePeerConnection===>\n${description.sdp}`);
  trace(`createdAnswer ===> remotePeerConnection setLocalDescription start.`);
  let remotePeerConnection = remotePeerConnectionMap.get(videoId);
  remotePeerConnection.addEventListener('iceconnectionstatechange', handleConnectionChange);
  remotePeerConnection.setLocalDescription(description)
    .then(() => {
	    trace(`remotePeerConnection localDescription ===> ${remotePeerConnection.localDescription.sdp}` );
      trace(`remotePeerConnection remoteDescription ===> ${remotePeerConnection.remoteDescription.sdp}` );
	    setLocalDescriptionSuccess(remotePeerConnection);
	}).catch(setSessionDescriptionError);
  ws.send(JSON.stringify(new msg(description, 'sdp', sClientId, clientId)));
}


// Set up initial action buttons status: disable call and hangup.
// callButton.disabled = true;
// hangupButton.disabled = true;



function getLocalPeerConnection(){
 trace('get local peer connection object localPeerConnection.');
 trace(`Answer from remotePeerConnection===>\n${localPeerConnection.sdp}`);
}


// Handles hangup action: ends up call, closes connections and resets peers.
function hangupAction() {
  localPeerConnection.close();
  localPeerConnection = null;
  hangupButton.disabled = true;
  callButton.disabled = false;
  trace('Ending call.');
}


function openStream(){
	ws.send(JSON.stringify(new msg('open', 'control', userId)));
}

function shareStream(){
	//createVideo(maxVideoId);
	let videoId = document.getElementById("videoNO").value;
	ws.send(JSON.stringify(new msg('open', 'control', videoId)));
}

function setSdp2Remote(type, remoteSdpText, videoId){
  if(remoteSdpText.length == 0){
	  remoteSdpText = document.getElementById("remoteSdpText").value.replaceAll("\n","\r\n");
  }
  const remoteSessionDescription = new RTCSessionDescription();
  if(type.toLowerCase() === 'offer'){
    let remotePeerConnection = remotePeerConnectionMap.get(videoId);
    if(null == remotePeerConnection){
      remotePeerConnection = new RTCPeerConnection(servers); 
      remotePeerConnection.addEventListener('icecandidate',  (e) => {handleConnection(e, 1)});
      remotePeerConnection.addEventListener('iceconnectionstatechange', handleConnectionChange);
      remotePeerConnection.addEventListener('addstream', (e) => {
        console.log("remotePeerConnection! 来流了");
        gotRemoteMediaStream(e,videoId);
      });
      remotePeerConnectionMap.set(videoId, remotePeerConnection);
    }
	  remoteSessionDescription.type = 'offer';
	  remoteSessionDescription.sdp = remoteSdpText;
	  remotePeerConnection.setRemoteDescription(remoteSessionDescription).then(() => {
      setRemoteDescriptionSuccess(remotePeerConnection);
    }).catch(setSessionDescriptionError);
    remotePeerConnection.createAnswer().then((e) => {createdAnswer(e, videoId)}).catch(setSessionDescriptionError);
  } else if(type.toLowerCase() === 'answer'){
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
	return video;
}

function setIce2Remote(iceText, videoId, pctype){
    if(iceText.length == 0){
		iceText = document.getElementById("iceText").value;
    }
    if (iceText) {
      const newIceCandidate = new RTCIceCandidate(JSON.parse(iceText));
    if(2 != pctype){
      let remotePeerConnection = remotePeerConnectionMap.get(videoId);
      remotePeerConnection.addIceCandidate(newIceCandidate)
        .then(() => {
          trace('setRemotelRTPPeerConnectionIceCandition start.');
        }).catch((error) => {
          trace('setRemotelRTPPeerConnectionIceCandition error.');
        });
    }else{
        localPeerConnection.addIceCandidate(newIceCandidate)
          .then(() => {
            trace('setLocalRTPPeerConnectionIceCandition start.');
          }).catch((error) => {
            trace('setLocalRTPPeerConnectionIceCandition error.');
          });
    }
  }
}

function sipCall(){
	let sipNo = document.getElementById("sipNo").value;
	let clientId = document.getElementById("clientId").value;
	ws.send(JSON.stringify(new msg('', 'sipCall', clientId, sipNo)));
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


