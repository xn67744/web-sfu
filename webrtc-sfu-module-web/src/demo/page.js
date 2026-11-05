import { SfuClient } from '../sdk/sfu-client.js';
'use strict';
	const $ = id => document.getElementById(id);
	const wsUrl = (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host + '/ws';
	let client = null;
	let camStream = null, micStream = null, screenStream = null;
	const tiles = new Map();         // streamId -> { el, video, info }
	const trackByStream = new Map(); // streamId -> Set of track infos
	let roomRecording = false;

	$('name').value = 'user-' + Math.random().toString(36).slice(2, 6);

	function setStatus(text, cls) {
		$('status').textContent = text;
		$('status').className = 'status ' + (cls || '');
	}

	function log(text, sys) {
		const div = document.createElement('div');
		div.textContent = text;
		if (sys) {
			div.className = 'sys';
		}
		$('chatLog').appendChild(div);
		$('chatLog').scrollTop = 1e9;
	}

	function enable(on) {
		for (const id of ['leave', 'cam', 'mic', 'screen', 'record', 'ingest', 'statsBtn']) {
			$(id).disabled = !on;
		}
		$('join').disabled = on;
	}

	// ---------------------------------------------------------------- tiles

	function tileFor(streamId, label, local) {
		let t = tiles.get(streamId);
		if (t) {
			return t;
		}
		const el = document.createElement('div');
		el.className = 'tile';
		el.innerHTML = '<video autoplay playsinline></video><div class="label"></div><div class="info"></div><div class="bar"></div>';
		const video = el.querySelector('video');
		video.muted = !!local;
		el.querySelector('.label').textContent = label;
		$('grid').appendChild(el);
		t = { el, video, info: el.querySelector('.info'), bar: el.querySelector('.bar'), local };
		tiles.set(streamId, t);
		if (!local) {
			buildControls(streamId, t);
		}
		return t;
	}

	function removeTile(streamId) {
		const t = tiles.get(streamId);
		if (t) {
			t.el.remove();
			tiles.delete(streamId);
		}
	}

	function videoTrackOf(streamId) {
		const set = trackByStream.get(streamId);
		return set ? Array.from(set).find(i => i.kind === 'video') : null;
	}

	function buildControls(streamId, t) {
		const pause = document.createElement('button');
		pause.textContent = '暂停';
		pause.onclick = async () => {
			const ids = Array.from(trackByStream.get(streamId) || []).map(i => i.trackId);
			const paused = pause.classList.toggle('on');
			await (paused ? client.pause(ids) : client.resume(ids));
			pause.textContent = paused ? '继续' : '暂停';
		};
		const quality = document.createElement('select');
		quality.innerHTML = '<option value="auto">自适应</option><option value="forward">原画转发</option>'
			+ '<option value="mid">转码 720p/800k</option><option value="low">转码 360p/300k</option><option value="tl0">仅基础层(低帧率)</option>';
		quality.onchange = async () => {
			const v = videoTrackOf(streamId);
			if (!v) {
				return;
			}
			const presets = {
				auto: { mode: 'auto' },
				forward: { mode: 'forward' },
				mid: { mode: 'transcode', maxBitrateKbps: 800, scaleResolutionDownBy: 1.5 },
				low: { mode: 'transcode', maxBitrateKbps: 300, scaleResolutionDownBy: 3 },
				tl0: { mode: 'forward', maxTemporalLayer: 0 }
			};
			try {
				await client.setQuality(v.trackId, presets[quality.value]);
			}
			catch (e) {
				log('设置画质失败：' + e.message, true);
			}
		};
		const snap = document.createElement('button');
		snap.textContent = '快照';
		snap.onclick = async () => {
			const v = videoTrackOf(streamId);
			if (v) {
				$('snap').src = await client.snapshot(v.trackId, 640);
				$('snap').style.display = 'block';
			}
		};
		const rec = document.createElement('button');
		rec.textContent = '录制';
		rec.onclick = async () => {
			const v = videoTrackOf(streamId) || Array.from(trackByStream.get(streamId) || [])[0];
			if (!v) {
				return;
			}
			const on = rec.classList.toggle('on');
			try {
				await (on ? client.startRecording('peer', v.peerId) : client.stopRecording('peer', v.peerId));
			}
			catch (e) {
				rec.classList.toggle('on');
				log('录制失败：' + e.message, true);
			}
		};
		t.bar.append(pause, quality, snap, rec);
	}

	async function updateTileInfo() {
		if (!client || !client._sub) {
			return;
		}
		const report = await client._sub.getStats();
		const byMid = {};
		report.forEach(s => {
			if (s.type === 'inbound-rtp' && s.kind === 'video') {
				byMid[s.mid] = s;
			}
		});
		for (const info of client.remoteTracks()) {
			const s = byMid[info.mid];
			const t = tiles.get(info.streamId);
			if (s && t) {
				const prev = t.prev || { bytes: s.bytesReceived, ts: s.timestamp };
				const kbps = Math.round((s.bytesReceived - prev.bytes) * 8 / Math.max(1, s.timestamp - prev.ts));
				t.prev = { bytes: s.bytesReceived, ts: s.timestamp };
				t.info.textContent = (s.frameWidth || 0) + 'x' + (s.frameHeight || 0) + ' ' + Math.round(s.framesPerSecond || 0)
					+ 'fps ' + kbps + 'kbps ' + (info.codec || '');
			}
		}
	}

	setInterval(() => updateTileInfo().catch(() => {}), 1000);

	// ---------------------------------------------------------------- room

	async function refreshPeers() {
		const room = await client.getRoom();
		const box = $('peers');
		box.innerHTML = '';
		for (const p of room.peers) {
			const div = document.createElement('div');
			const name = document.createElement('span');
			name.textContent = (p.peerId === client.peerId ? '★ ' : '') + (p.name || p.peerId);
			const kind = document.createElement('span');
			kind.className = 'kind';
			kind.textContent = p.kind + ' · ' + p.tracks.map(t => t.source || t.kind).join(',');
			div.append(name, kind);
			if (p.kind === 'INGEST' || p.kind === 'SIP') {
				const stop = document.createElement('button');
				stop.textContent = '挂断';
				stop.style.padding = '0 6px';
				stop.onclick = () => (p.kind === 'SIP' ? client.sipHangup(p.peerId) : client.stopIngest(p.peerId)).catch(e => log(e.message, true));
				div.append(stop);
			}
			box.appendChild(div);
		}
	}

	$('join').onclick = async () => {
		client = new SfuClient({ url: wsUrl, room: $('room').value.trim(), name: $('name').value.trim(), token: $('token').value.trim() || undefined });
		client.on('track', info => {
			const label = info.source && info.source.startsWith('screen') ? info.peerId + ' 的屏幕' : info.peerId;
			const t = tileFor(info.streamId, label);
			t.video.srcObject = info.stream;
			if (!trackByStream.has(info.streamId)) {
				trackByStream.set(info.streamId, new Set());
			}
			trackByStream.get(info.streamId).add(info);
		});
		client.on('trackRemoved', info => {
			const set = trackByStream.get(info.streamId);
			if (set) {
				set.delete(info);
				if (!set.size) {
					trackByStream.delete(info.streamId);
					removeTile(info.streamId);
				}
			}
		});
		client.on('peerJoined', p => { log((p.name || p.peerId) + ' 加入了房间', true); refreshPeers(); });
		client.on('peerLeft', p => { log(p.peerId + ' 离开了（' + p.reason + '）', true); refreshPeers(); });
		client.on('trackPublished', () => refreshPeers());
		client.on('trackUnpublished', () => refreshPeers());
		client.on('activeSpeaker', s => {
			for (const [id, t] of tiles) {
				t.el.classList.toggle('speaking', id === s.peerId);
			}
		});
		client.on('message', m => log(m.from + '：' + (typeof m.data === 'string' ? m.data : JSON.stringify(m.data))));
		client.on('qualityChanged', q => log('画质调整：' + q.trackId + ' → ' + q.mode + (q.congestion ? '（网络拥塞）' : ''), true));
		client.on('recordingStarted', r => { log('开始录制 ' + (r.scope === 'room' ? '整个房间' : r.peerId), true); if (r.scope === 'room') { roomRecording = true; $('record').classList.add('on'); } });
		client.on('recordingStopped', r => { log('停止录制 ' + (r.scope === 'room' ? '整个房间' : r.peerId), true); if (r.scope === 'room') { roomRecording = false; $('record').classList.remove('on'); } });
		client.on('motion', m => log('检测到运动：' + m.peerId + '（' + Math.round(m.score) + '）', true));
		client.on('sipState', s => { log('SIP ' + s.number + '：' + s.state, true); refreshPeers(); });
		client.on('connectionState', s => setStatus(s.target + ' ' + s.state, s.state === 'connected' ? 'ok' : s.state === 'failed' ? 'bad' : ''));
		client.on('disconnected', () => setStatus('信令断开，正在重连…', 'bad'));
		client.on('reconnected', () => { setStatus('已重连', 'ok'); refreshPeers(); });
		client.on('kicked', k => { setStatus('被移出：' + k.reason, 'bad'); cleanup(); });
		try {
			const info = await client.connect();
			setStatus('已加入 ' + info.room.roomId, 'ok');
			enable(true);
			$('sipBox').style.display = info.features && info.features.sip ? '' : 'none';
			roomRecording = !!info.recording;
			$('record').classList.toggle('on', roomRecording);
			refreshPeers();
		}
		catch (e) {
			setStatus('加入失败：' + e.message, 'bad');
		}
	};

	function cleanup() {
		for (const s of [camStream, micStream, screenStream]) {
			if (s) {
				s.getTracks().forEach(t => t.stop());
			}
		}
		camStream = micStream = screenStream = null;
		for (const id of Array.from(tiles.keys())) {
			removeTile(id);
		}
		trackByStream.clear();
		for (const id of ['cam', 'mic', 'screen']) {
			$(id).classList.remove('on');
		}
		enable(false);
	}

	$('leave').onclick = async () => {
		await client.leave();
		cleanup();
		setStatus('已离开');
	};

	$('cam').onclick = async () => {
		if (camStream) {
			await client.unpublish(camStream.getVideoTracks()[0]);
			camStream.getTracks().forEach(t => t.stop());
			camStream = null;
			removeTile('local-cam');
			$('cam').classList.remove('on');
			return;
		}
		camStream = await navigator.mediaDevices.getUserMedia({ video: { width: 1280, height: 720, frameRate: 30 } });
		tileFor('local-cam', '我（摄像头）', true).video.srcObject = camStream;
		await client.publish(camStream, { source: 'camera', maxBitrateKbps: Number($('codecHint').value), contentHint: 'motion' });
		$('cam').classList.add('on');
	};

	$('mic').onclick = async () => {
		if (micStream) {
			await client.unpublish(micStream.getAudioTracks()[0]);
			micStream.getTracks().forEach(t => t.stop());
			micStream = null;
			$('mic').classList.remove('on');
			return;
		}
		micStream = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true } });
		await client.publish(micStream, { source: 'mic' });
		$('mic').classList.add('on');
	};

	$('screen').onclick = async () => {
		if (screenStream) {
			await client.unpublish('screen');
			screenStream.getTracks().forEach(t => t.stop());
			screenStream = null;
			removeTile('local-screen');
			$('screen').classList.remove('on');
			return;
		}
		screenStream = await navigator.mediaDevices.getDisplayMedia({ video: { frameRate: 15 }, audio: true });
		tileFor('local-screen', '我（屏幕）', true).video.srcObject = screenStream;
		screenStream.getVideoTracks()[0].addEventListener('ended', () => {
			if (screenStream) {
				$('screen').click();
			}
		});
		await client.publish(screenStream, { source: 'screen', maxBitrateKbps: 1500, contentHint: 'detail', temporalLayers: false });
		$('screen').classList.add('on');
	};

	$('record').onclick = async () => {
		try {
			await (roomRecording ? client.stopRecording('room') : client.startRecording('room'));
		}
		catch (e) {
			log('录制失败：' + e.message, true);
		}
	};

	$('ingest').onclick = async () => {
		const url = $('ingestUrl').value.trim();
		if (!url) {
			return;
		}
		try {
			await client.startIngest(url, url.split('/').pop(), true);
			log('已接入 ' + url, true);
		}
		catch (e) {
			log('接入失败：' + e.message, true);
		}
	};

	$('sipCall').onclick = async () => {
		const number = $('sipNumber').value.trim();
		if (!number) {
			return;
		}
		try {
			await client.sipCall(number, { follow: $('sipFollow').value });
		}
		catch (e) {
			log('呼叫失败：' + e.message, true);
		}
	};

	$('statsBtn').onclick = async () => {
		const s = await client.getStats();
		$('stats').textContent = JSON.stringify(s, null, 1);
	};

	$('chatInput').addEventListener('keydown', async e => {
		if (e.key === 'Enter' && client && e.target.value.trim()) {
			const text = e.target.value.trim();
			e.target.value = '';
			await client.sendMessage(text);
			log('我：' + text);
		}
	});
