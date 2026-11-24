/*
 * Browser SDK for the 图云 SFU (signaling protocol v2).
 *
 *   const client = new SfuClient({ url: 'wss://host/ws', room: 'demo', name: 'alice' });
 *   client.on('track', e => attach(e.stream));
 *   await client.connect();
 *   await client.publish(await navigator.mediaDevices.getUserMedia({ video: true, audio: true }));
 *
 * One publisher connection (client offers) and one subscriber connection (server offers). The server reuses
 * subscriber m-lines, so tracks are resolved from the mid -> track map that comes with every offer rather than
 * from 'ontrack'.
 */

	class Emitter {
		constructor() {
			this._handlers = {};
		}

		on(event, fn) {
			(this._handlers[event] = this._handlers[event] || []).push(fn);
			return this;
		}

		off(event, fn) {
			this._handlers[event] = (this._handlers[event] || []).filter(h => h !== fn);
			return this;
		}

		emit(event, data) {
			for (const h of (this._handlers[event] || []).slice()) {
				try {
					h(data);
				}
				catch (e) {
					console.error('[sfu] handler for ' + event + ' failed', e);
				}
			}
			for (const h of (this._handlers['*'] || []).slice()) {
				try {
					h({ event, data });
				}
				catch (e) {
					console.error('[sfu] wildcard handler failed', e);
				}
			}
		}
	}

	export class SfuError extends Error {
		constructor(code, message) {
			super(message || code);
			this.code = code;
		}
	}

	export class SfuClient extends Emitter {
		/**
		 * @param {object} opts
		 * @param {string} opts.url          WebSocket URL, e.g. wss://host:8092/ws
		 * @param {string} opts.room
		 * @param {string} [opts.name]
		 * @param {string} [opts.peerId]     stable identity; rejoining with it replaces the old session
		 * @param {string} [opts.token]      join token when the server requires authentication
		 * @param {object} [opts.metadata]
		 * @param {boolean} [opts.autoSubscribe=true]
		 * @param {boolean} [opts.reconnect=true] reconnect, rejoin and republish after a signaling drop
		 * @param {number} [opts.requestTimeout=15000]
		 */
		constructor(opts) {
			super();
			this.opts = Object.assign({ autoSubscribe: true, reconnect: true, requestTimeout: 15000 }, opts);
			this.peerId = this.opts.peerId || null;
			this.joinInfo = null;
			this.ws = null;
			this._seq = 0;
			this._pending = new Map();
			this._pub = null;
			this._sub = null;
			this._subCandidates = [];
			this._published = new Map();   // MediaStreamTrack -> { source, sender, stream, options }
			this._remote = new Map();      // mid -> track info
			this._streams = new Map();     // streamId -> MediaStream
			this._pubChain = Promise.resolve();
			this._subChain = Promise.resolve();
			this._closed = false;
			this._reconnectDelay = 1000;
			this._reconnectTimer = null;
			this._reconnecting = false;
			// Bumped whenever the peer connections are rebuilt; queued work from an older generation is dropped.
			this._gen = 0;
		}

		// ---------------------------------------------------------------- connection

		async connect() {
			this._closed = false;
			await this._openSocket();
			const info = await this.request('join', {
				room: this.opts.room,
				name: this.opts.name,
				peerId: this.peerId,
				token: this.opts.token,
				metadata: this.opts.metadata,
				autoSubscribe: this.opts.autoSubscribe
			});
			this.peerId = info.peerId;
			this.joinInfo = info;
			clearInterval(this._keepAlive);
			this._keepAlive = setInterval(() => this.request('ping').catch(() => {}), 15000);
			this.emit('joined', info);
			return info;
		}

		_openSocket() {
			const old = this.ws;
			if (old) {
				old.onopen = old.onerror = old.onmessage = old.onclose = null;
				try {
					old.close();
				}
				catch (e) {
					// already closed
				}
			}
			return new Promise((resolve, reject) => {
				const ws = new WebSocket(this.opts.url);
				this.ws = ws;
				ws.onopen = () => resolve();
				ws.onerror = () => reject(new SfuError('NETWORK', 'WebSocket connection failed'));
				ws.onmessage = e => {
					if (ws === this.ws) {
						this._onMessage(e.data);
					}
				};
				ws.onclose = () => {
					reject(new SfuError('NETWORK', 'WebSocket closed'));
					this._onSocketClosed(ws);
				};
			});
		}

		_onSocketClosed(ws) {
			if (ws !== this.ws) {
				return;
			}
			clearInterval(this._keepAlive);
			for (const p of this._pending.values()) {
				clearTimeout(p.timer);
				p.reject(new SfuError('DISCONNECTED', 'signaling connection closed'));
			}
			this._pending.clear();
			if (this._closed) {
				return;
			}
			this.emit('disconnected', {});
			this._scheduleReconnect();
		}

		/** One reconnect loop at a time: a failed attempt and its socket close must not start two. */
		_scheduleReconnect() {
			if (!this.opts.reconnect || this._closed || this._reconnecting || this._reconnectTimer) {
				return;
			}
			this._reconnectTimer = setTimeout(() => {
				this._reconnectTimer = null;
				this._reconnect();
			}, this._reconnectDelay);
		}

		async _reconnect() {
			if (this._closed || this._reconnecting) {
				return;
			}
			this._reconnecting = true;
			try {
				this._closePeerConnections();
				await this.connect();
				this._reconnectDelay = 1000;
				const tracks = Array.from(this._published.entries());
				this._published.clear();
				for (const [track, p] of tracks) {
					if (track.readyState === 'live') {
						await this._addTrack(track, p.stream, p.source, p.options);
					}
				}
				if (this._published.size) {
					await this._negotiatePublisher();
				}
				this._reconnecting = false;
				this.emit('reconnected', {});
			}
			catch (e) {
				this._reconnecting = false;
				if (this._closed) {
					return;
				}
				this._reconnectDelay = Math.min(this._reconnectDelay * 2, 15000);
				console.warn('[sfu] reconnect failed, retrying in ' + this._reconnectDelay + ' ms', e);
				this._scheduleReconnect();
			}
		}

		/** Leaves the room and closes everything. */
		async leave() {
			this._closed = true;
			clearTimeout(this._reconnectTimer);
			this._reconnectTimer = null;
			try {
				await this.request('leave');
			}
			catch (e) {
				// already gone
			}
			clearInterval(this._keepAlive);
			this._closePeerConnections();
			this._published.clear();
			if (this.ws) {
				this.ws.close();
			}
		}

		_closePeerConnections() {
			this._gen++;
			this._pubChain = Promise.resolve();
			this._subChain = Promise.resolve();
			if (this._pub) {
				this._pub.close();
				this._pub = null;
			}
			if (this._sub) {
				this._sub.close();
				this._sub = null;
			}
			for (const info of this._remote.values()) {
				this.emit('trackRemoved', info);
			}
			this._remote.clear();
			this._streams.clear();
			this._subCandidates = [];
		}

		// ---------------------------------------------------------------- requests

		/**
		 * Sends any protocol method; resolves with its data or rejects with an SfuError.
		 * @param {number} [timeoutMs] overrides the default timeout for slow calls such as startIngest.
		 */
		request(method, data, timeoutMs) {
			return new Promise((resolve, reject) => {
				if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
					reject(new SfuError('DISCONNECTED', 'not connected'));
					return;
				}
				const id = ++this._seq;
				const timer = setTimeout(() => {
					this._pending.delete(id);
					reject(new SfuError('TIMEOUT', method + ' timed out'));
				}, timeoutMs || this.opts.requestTimeout);
				this._pending.set(id, { resolve, reject, timer });
				this.ws.send(JSON.stringify({ id, method, data: data || {} }));
			});
		}

		_notify(method, data) {
			if (this.ws && this.ws.readyState === WebSocket.OPEN) {
				this.ws.send(JSON.stringify({ method, data: data || {} }));
			}
		}

		_onMessage(raw) {
			let msg;
			try {
				msg = JSON.parse(raw);
			}
			catch (e) {
				return;
			}
			if (msg.id !== undefined && msg.id !== null && this._pending.has(msg.id)) {
				const p = this._pending.get(msg.id);
				this._pending.delete(msg.id);
				clearTimeout(p.timer);
				if (msg.ok === false || msg.error) {
					const err = msg.error || {};
					p.reject(new SfuError(err.code || 'ERROR', err.message));
				}
				else {
					p.resolve(msg.data);
				}
				return;
			}
			if (!msg.method) {
				if (msg.ok === false) {
					console.warn('[sfu] notification rejected', msg.error);
				}
				return;
			}
			const data = msg.data || {};
			switch (msg.method) {
				case 'offer': {
					const gen = this._gen;
					this._subChain = this._subChain.then(() => this._onOffer(data, gen))
						.catch(e => console.error('[sfu] subscriber negotiation failed', e));
					break;
				}
				case 'trickle':
					this._onRemoteCandidate(data);
					break;
				case 'iceRestart':
					this._pubChain = this._pubChain.then(() => this._negotiatePublisher(true))
						.catch(e => console.error('[sfu] publisher ICE restart failed', e));
					break;
				case 'kicked':
					this._closed = true;
					clearTimeout(this._reconnectTimer);
					this._reconnectTimer = null;
					this.emit('kicked', data);
					break;
				case 'trackUnpublished': {
					// The publisher stopped sending: drop the receiver track now. Waiting for the follow-up
					// offer (which may never come) leaves the element painting the last frame, and keeping
					// the entry in _remote would hide the track when the publisher comes back on the same mid.
					const pair = this._remoteByTrackId(data.trackId);
					if (pair) {
						this._remote.delete(pair.mid);
						this._detachRemote(pair.info);
					}
					this.emit('trackUnpublished', data);
					break;
				}
				default:
					this.emit(msg.method, data);
			}
		}

		_rtcConfig() {
			const servers = (this.joinInfo && this.joinInfo.iceServers) || [];
			return { iceServers: servers, bundlePolicy: 'max-bundle', rtcpMuxPolicy: 'require' };
		}

		// ---------------------------------------------------------------- publishing

		/**
		 * Publishes the tracks of a stream.
		 * @param {MediaStream} stream
		 * @param {object} [options]
		 * @param {string} [options.source]          'camera' | 'mic' | 'screen' | 'screen-audio' (default by kind)
		 * @param {number} [options.maxBitrateKbps]  video encoder cap
		 * @param {boolean} [options.temporalLayers=true] VP8/AV1 L1T3, lets the server thin out frames per subscriber
		 * @param {string} [options.contentHint]      'motion' | 'detail' | 'text'
		 */
		async publish(stream, options) {
			options = options || {};
			for (const track of stream.getTracks()) {
				if (this._published.has(track)) {
					continue;
				}
				await this._addTrack(track, stream, SfuClient._sourceFor(track.kind, options.source), options);
				track.addEventListener('ended', () => this.unpublish(track).catch(() => {}));
			}
			return this._negotiatePublisher();
		}

		/** 'camera' and 'screen' name a capture; its audio track is 'mic' and 'screen-audio'. */
		static _sourceFor(kind, source) {
			if (kind !== 'audio') {
				return source || 'camera';
			}
			if (!source || source === 'camera') {
				return 'mic';
			}
			return source === 'screen' ? 'screen-audio' : source;
		}

		async _addTrack(track, stream, source, options) {
			if (!this._pub) {
				this._createPublisher();
			}
			if (options.contentHint && 'contentHint' in track) {
				track.contentHint = options.contentHint;
			}
			const init = { direction: 'sendonly', streams: [stream] };
			if (track.kind === 'video') {
				const enc = {};
				if (options.maxBitrateKbps) {
					enc.maxBitrate = options.maxBitrateKbps * 1000;
				}
				if (options.temporalLayers !== false) {
					enc.scalabilityMode = 'L1T3';
				}
				init.sendEncodings = [enc];
			}
			let transceiver;
			try {
				transceiver = this._pub.addTransceiver(track, init);
			}
			catch (e) {
				// Browsers without scalabilityMode support reject the whole encoding.
				delete init.sendEncodings;
				transceiver = this._pub.addTransceiver(track, init);
			}
			this._published.set(track, { source, sender: transceiver.sender, transceiver, stream, options });
		}

		/** Stops publishing a track (or every track of a source, e.g. 'screen'). */
		async unpublish(trackOrSource) {
			const matches = [];
			for (const [track, p] of this._published) {
				if (track === trackOrSource || p.source === trackOrSource
					|| (trackOrSource === 'screen' && p.source === 'screen-audio')) {
					matches.push(track);
				}
			}
			if (!matches.length || !this._pub) {
				return;
			}
			for (const track of matches) {
				const p = this._published.get(track);
				this._published.delete(track);
				try {
					this._pub.removeTrack(p.sender);
				}
				catch (e) {
					// connection already closed
				}
			}
			return this._negotiatePublisher();
		}

		/** Changes the encoder cap of a published video track without renegotiation. */
		async setMaxBitrate(track, kbps) {
			const p = this._published.get(track);
			if (!p) {
				throw new SfuError('NOT_FOUND', 'track is not published');
			}
			const params = p.sender.getParameters();
			if (!params.encodings || !params.encodings.length) {
				params.encodings = [{}];
			}
			params.encodings[0].maxBitrate = kbps ? kbps * 1000 : undefined;
			await p.sender.setParameters(params);
		}

		/** Swaps the device of a published track without renegotiation (camera switch, mic change). */
		async replaceTrack(oldTrack, newTrack) {
			const p = this._published.get(oldTrack);
			if (!p) {
				throw new SfuError('NOT_FOUND', 'track is not published');
			}
			await p.sender.replaceTrack(newTrack);
			this._published.delete(oldTrack);
			this._published.set(newTrack, p);
		}

		/** Server-side mute of one of my tracks: subscribers stop receiving it and get 'trackMuted'. */
		setMuted(trackId, muted) {
			return this.request('mute', { trackId, muted });
		}

		_createPublisher() {
			const pc = new RTCPeerConnection(this._rtcConfig());
			this._pub = pc;
			pc.onicecandidate = e => {
				if (e.candidate && e.candidate.candidate) {
					this._notify('trickle', { target: 'publisher', candidate: e.candidate.toJSON() });
				}
			};
			pc.onconnectionstatechange = () => this.emit('connectionState', { target: 'publisher', state: pc.connectionState });
		}

		_negotiatePublisher(iceRestart) {
			const run = async () => {
				const pc = this._pub;
				if (!pc) {
					return;
				}
				const offer = await pc.createOffer({ iceRestart: !!iceRestart });
				await pc.setLocalDescription(offer);
				const tracks = {};
				for (const t of pc.getTransceivers()) {
					const p = t.sender.track ? this._published.get(t.sender.track) : null;
					if (t.mid !== null && p) {
						tracks[t.mid] = p.source;
					}
				}
				const r = await this.request('publish', { sdp: pc.localDescription.sdp, tracks });
				if (pc === this._pub) {
					await pc.setRemoteDescription({ type: 'answer', sdp: r.sdp });
				}
			};
			if (iceRestart) {
				return run();
			}
			this._pubChain = this._pubChain.then(run, run);
			return this._pubChain;
		}

		// ---------------------------------------------------------------- subscribing

		async _onOffer(data, gen) {
			if (gen !== undefined && gen !== this._gen) {
				return;
			}
			if (!this._sub) {
				const pc = new RTCPeerConnection(this._rtcConfig());
				this._sub = pc;
				pc.onicecandidate = e => {
					if (e.candidate && e.candidate.candidate) {
						this._notify('trickle', { target: 'subscriber', candidate: e.candidate.toJSON() });
					}
				};
				pc.onconnectionstatechange = () => this.emit('connectionState', { target: 'subscriber', state: pc.connectionState });
			}
			const pc = this._sub;
			await pc.setRemoteDescription({ type: 'offer', sdp: data.sdp });
			for (const c of this._subCandidates.splice(0)) {
				await pc.addIceCandidate(c).catch(() => {});
			}
			const answer = await pc.createAnswer();
			await pc.setLocalDescription(answer);
			if (pc !== this._sub) {
				return;
			}
			await this.request('answer', { sdp: pc.localDescription.sdp });
			if (pc === this._sub) {
				this._syncRemoteTracks(data.tracks || []);
			}
		}

		_syncRemoteTracks(list) {
			const pc = this._sub;
			const next = new Map();
			for (const info of list) {
				next.set(String(info.mid), info);
			}
			for (const [mid, old] of this._remote) {
				const now = next.get(mid);
				// A peer that rejoins under the same id republishes the same track ids; createdAt tells them apart.
				if (!now || now.trackId !== old.trackId || now.createdAt !== old.createdAt) {
					this._detachRemote(old);
					this._remote.delete(mid);
				}
			}
			for (const [mid, info] of next) {
				if (this._remote.has(mid)) {
					continue;
				}
				const t = pc.getTransceivers().find(x => x.mid === mid);
				if (!t || !t.receiver.track) {
					continue;
				}
				const streamId = info.streamId || info.peerId;
				let stream = this._streams.get(streamId);
				if (!stream) {
					stream = new MediaStream();
					this._streams.set(streamId, stream);
				}
				const track = t.receiver.track;
				// Keep at most one video track per stream (camera replace). Keep ALL audio tracks:
				// mic + cinema/screen-audio may share a streamId on older servers; dropping one mutes a speaker.
				if (track.kind === 'video') {
					for (const other of stream.getVideoTracks()) {
						if (other !== track) {
							stream.removeTrack(other);
						}
					}
				}
				if (!stream.getTracks().includes(track)) {
					stream.addTrack(track);
				}
				const full = Object.assign({}, info, { mid, track, stream, streamId, receiver: t.receiver });
				this._remote.set(mid, full);
				this.emit('track', full);
			}
		}

		_remoteByTrackId(trackId) {
			if (!trackId) {
				return null;
			}
			for (const [mid, info] of this._remote) {
				if (info.trackId === trackId) {
					return { mid, info };
				}
			}
			return null;
		}

		_detachRemote(info) {
			const stream = this._streams.get(info.streamId);
			if (stream) {
				stream.removeTrack(info.track);
				if (!stream.getTracks().length) {
					this._streams.delete(info.streamId);
				}
			}
			this.emit('trackRemoved', info);
		}

		_onRemoteCandidate(data) {
			const candidate = data.candidate;
			if (!candidate) {
				return;
			}
			if (data.target === 'subscriber') {
				if (this._sub && this._sub.remoteDescription) {
					this._sub.addIceCandidate(candidate).catch(() => {});
				}
				else {
					this._subCandidates.push(candidate);
				}
			}
			else if (this._pub) {
				this._pubChain.then(() => this._pub && this._pub.addIceCandidate(candidate)).catch(() => {});
			}
		}

		/** Subscriber peer connection, for inbound stats. Null before the first offer. */
		get subscriber() {
			return this._sub;
		}

		/** Remote tracks currently received, keyed by mid. */
		remoteTracks() {
			return Array.from(this._remote.values());
		}

		/** MediaStream (audio + video) of a remote peer or screen share. */
		streamOf(streamId) {
			return this._streams.get(streamId) || null;
		}

		subscribe(trackIds, quality) {
			return this.request('subscribe', Object.assign({ trackIds: [].concat(trackIds) }, quality ? { quality } : {}));
		}

		subscribePeer(peerId, quality) {
			return this.request('subscribe', Object.assign({ peerId }, quality ? { quality } : {}));
		}

		unsubscribe(trackIds) {
			return this.request('unsubscribe', { trackIds: [].concat(trackIds) });
		}

		pause(trackIds) {
			return this.request('pause', { trackIds: [].concat(trackIds) });
		}

		resume(trackIds) {
			return this.request('resume', { trackIds: [].concat(trackIds) });
		}

		/**
		 * Quality of one received track.
		 * @param {string} trackId
		 * @param {object} q { mode: 'auto'|'forward'|'transcode', maxBitrateKbps, maxFramerate, scaleResolutionDownBy, maxTemporalLayer }
		 */
		setQuality(trackId, q) {
			return this.request('setQuality', Object.assign({ trackId }, q));
		}

		// ---------------------------------------------------------------- room features

		getRoom() {
			return this.request('getRoom');
		}

		getStats() {
			return this.request('getStats');
		}

		sendMessage(data, to) {
			return this.request('message', to ? { data, to } : { data });
		}

		startRecording(scope, peerId) {
			return this.request('startRecording', { scope: scope || 'peer', peerId });
		}

		stopRecording(scope, peerId) {
			return this.request('stopRecording', { scope: scope || 'peer', peerId });
		}

		startIngest(url, name, loop) {
			// Opening a camera is slow: the server pulls the RTSP stream, transcodes it and primes the first GOP,
			// which easily passes the 15 s default. 60 s matches the server-side open timeout.
			return this.request('startIngest', { url, name, loop: !!loop }, 60000);
		}

		stopIngest(peerId) {
			return this.request('stopIngest', { peerId });
		}

		/** JPEG of a track as a data URL, taken from the server's decoded stream. */
		async snapshot(trackId, maxWidth, quality) {
			const r = await this.request('snapshot', { trackId, maxWidth: maxWidth || 0, quality: quality || 0.85 });
			return 'data:' + r.mimeType + ';base64,' + r.data;
		}

		kick(peerId) {
			return this.request('kick', { peerId });
		}

		sipCall(number, options) {
			return this.request('sipCall', Object.assign({ number }, options));
		}

		sipHangup(peerId) {
			return this.request('sipHangup', { peerId });
		}

		/**
		 * Hear `peerId` translated. sourceLang is the language they speak (`zh` or `en`);
		 * pass `off` to restore their original audio.
		 */
		setTranslation(peerId, sourceLang, targetLang) {
			const data = { peerId, sourceLang: sourceLang || 'off' };
			if (targetLang) {
				data.targetLang = targetLang;
			}
			return this.request('setTranslation', data);
		}

		// ---------------------------------------------------------------- 3D reconstruction

		/**
		 * Starts the GPU sidecar's real-time 3D reconstruction for one publisher.
		 * @param {string} peerId publisher whose video becomes the reconstruction input
		 * @param {'phone'|'drone'} mode scene preset
		 * @param {boolean} [autoPin] pin the 3D track as soon as it appears
		 */
		startReconstruction(peerId, mode, autoPin) {
			const data = { peerId, mode: mode || 'phone' };
			if (typeof autoPin === 'boolean') {
				data.autoPin = autoPin;
			}
			return this.request('startReconstruction', data);
		}

		stopReconstruction(sessionId) {
			return this.request('stopReconstruction', { sessionId });
		}

		reconstructionStatus(sessionId) {
			return this.request('reconstructionStatus', { sessionId });
		}
	}

	SfuClient.SfuError = SfuError;
