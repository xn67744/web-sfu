package com.mti.webrtc.sfu.sdk

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android SFU client for signaling protocol v2 (parity with web `sfu-client.js`).
 *
 * Dual PeerConnections: publisher (client offer) + subscriber (server offer).
 */
class SfuClient(private val options: SfuOptions) {

	companion object {
		private const val TAG = "SfuClient"
	}

	interface Listener {
		fun onJoined(info: JSONObject) {}
		fun onDisconnected(reason: String?) {}
		fun onReconnected() {}
		fun onKicked(data: JSONObject) {}
		fun onTrack(info: RemoteTrackInfo) {}
		fun onTrackRemoved(info: RemoteTrackInfo) {}
		fun onSipState(data: JSONObject) {}
		fun onEvent(method: String, data: JSONObject) {}
		fun onConnectionState(target: String, state: String) {}
		fun onError(error: Throwable) {}
	}

	private data class Pending(val resolve: (JSONObject?) -> Unit, val reject: (Throwable) -> Unit)
	private data class Published(
		val source: String,
		val track: MediaStreamTrack,
		val transceiver: RtpTransceiver,
	)

	var peerId: String? = options.peerId
		private set
	var joinInfo: JSONObject? = null
		private set

	private val main = Handler(Looper.getMainLooper())
	private val listeners = CopyOnWriteArrayList<Listener>()
	private val http = signalingClient()

	private var ws: WebSocket? = null
	private var seq = AtomicInteger(0)
	private val pending = ConcurrentHashMap<Int, Pending>()
	private var pub: PeerConnection? = null
	private var sub: PeerConnection? = null
	private val published = ConcurrentHashMap<MediaStreamTrack, Published>()
	private val remote = ConcurrentHashMap<String, RemoteTrackInfo>()
	private val subCandidates = CopyOnWriteArrayList<IceCandidate>()
	@Volatile private var closed = false
	private var reconnectDelayMs = 1000L
	private var reconnectTask: Runnable? = null
	private var reconnecting = false
	private var keepAlive: Runnable? = null
	private val pubLock = Any()
	private val subLock = Any()
	/** Subscriber offers settle one at a time; while one SDP chain is in flight later offers queue up. */
	private val offerQueue = ArrayDeque<JSONObject>()
	private var offerBusy = false

	fun addListener(listener: Listener) {
		listeners.add(listener)
	}

	fun removeListener(listener: Listener) {
		listeners.remove(listener)
	}

	fun connect(onDone: (Result<JSONObject>) -> Unit) {
		closed = false
		openSocket { openResult ->
			openResult.onFailure {
				onDone(Result.failure(it))
				return@openSocket
			}
			val join = JSONObject()
				.put("room", options.room)
				.putOpt("name", options.name)
				.putOpt("peerId", peerId)
				.putOpt("token", options.token)
				.put("autoSubscribe", options.autoSubscribe)
			// Camera intrinsics / device capabilities travel with the join so the SFU can hand them
			// to the 3D sidecar when reconstruction starts.
			options.metadata?.takeIf { it.isNotEmpty() }?.let { join.put("metadata", JSONObject(it)) }
			request("join", join) { joinResult ->
				joinResult.onSuccess { info ->
					val data = info ?: JSONObject()
					peerId = data.optString("peerId", peerId)
					joinInfo = data
					startKeepAlive()
					emit { it.onJoined(data) }
					onDone(Result.success(data))
				}.onFailure { onDone(Result.failure(it)) }
			}
		}
	}

	fun leave(onDone: (() -> Unit)? = null) {
		closed = true
		cancelReconnect()
		request("leave", JSONObject()) {
			stopKeepAlive()
			closePeerConnections()
			ws?.close(1000, "leave")
			ws = null
			main.post { onDone?.invoke() }
		}
	}

	fun request(method: String, data: JSONObject? = null, onDone: (Result<JSONObject?>) -> Unit) {
		val socket = ws
		if (socket == null) {
			onDone(Result.failure(SfuError("DISCONNECTED", "not connected")))
			return
		}
		val id = seq.incrementAndGet()
		val timer = Runnable {
			val p = pending.remove(id) ?: return@Runnable
			main.post { p.reject(SfuError("TIMEOUT", "$method timed out")) }
		}
		pending[id] = Pending(
			resolve = {
				main.removeCallbacks(timer)
				main.post { onDone(Result.success(it)) }
			},
			reject = { err ->
				main.removeCallbacks(timer)
				main.post { onDone(Result.failure(err)) }
			}
		)
		main.postDelayed(timer, options.requestTimeoutMs)
		val msg = JSONObject().put("id", id).put("method", method).put("data", data ?: JSONObject())
		if (!socket.send(msg.toString())) {
			pending.remove(id)
			main.removeCallbacks(timer)
			main.post { onDone(Result.failure(SfuError("DISCONNECTED", "send failed"))) }
		}
	}

	/** SDP observer callbacks run on the WebRTC signaling thread. A pending Java exception there aborts the process. */
	private fun finish(onDone: (Result<Unit>) -> Unit, result: Result<Unit>) {
		main.post {
			try {
				onDone(result)
			} catch (t: Throwable) {
				Log.e(TAG, "callback failed", t)
			}
		}
	}

	fun publish(tracks: List<Pair<MediaStreamTrack, String>>, onDone: (Result<Unit>) -> Unit) {
		synchronized(pubLock) {
			ensurePublisher()
			for ((track, source) in tracks) {
				if (published.containsKey(track)) continue
				val pc = pub ?: continue
				val init = RtpTransceiver.RtpTransceiverInit(
					RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
				)
				val transceiver = pc.addTransceiver(track, init)
				published[track] = Published(sourceFor(track.kind(), source), track, transceiver)
			}
			negotiatePublisher(iceRestart = false) { onDone(it) }
		}
	}

	fun unpublish(track: MediaStreamTrack, onDone: (Result<Unit>) -> Unit = {}) {
		synchronized(pubLock) {
			val p = published.remove(track) ?: run {
				onDone(Result.success(Unit))
				return
			}
			try {
				pub?.removeTrack(p.transceiver.sender)
			} catch (_: Exception) {
			}
			negotiatePublisher(false, onDone)
		}
	}

	fun sipCall(number: String, follow: String? = "me", video: Boolean = false, onDone: (Result<JSONObject?>) -> Unit = {}) {
		val data = JSONObject().put("number", number).put("video", video)
		if (follow != null) data.put("follow", follow)
		request("sipCall", data, onDone)
	}

	fun sipHangup(peerId: String, onDone: (Result<JSONObject?>) -> Unit = {}) {
		request("sipHangup", JSONObject().put("peerId", peerId), onDone)
	}

	/** sourceLang is zh or en (the language that peer speaks); "off" restores the original audio. */
	fun setTranslation(peerId: String, sourceLang: String, targetLang: String? = null, onDone: (Result<JSONObject?>) -> Unit = {}) {
		val data = JSONObject().put("peerId", peerId).put("sourceLang", sourceLang)
		if (!targetLang.isNullOrEmpty()) data.put("targetLang", targetLang)
		request("setTranslation", data, onDone)
	}

	fun remoteTracks(): List<RemoteTrackInfo> = remote.values.toList()

	private fun sourceFor(kind: String, source: String?): String {
		if (kind != "audio") return source ?: "camera"
		if (source.isNullOrEmpty() || source == "camera") return "mic"
		return if (source == "screen") "screen-audio" else source
	}

	private fun openSocket(onDone: (Result<Unit>) -> Unit) {
		ws?.cancel()
		val req = Request.Builder().url(options.url).build()
		var settled = false
		val settle: (Result<Unit>) -> Unit = { r ->
			if (!settled) {
				settled = true
				onDone(r)
			}
		}
		ws = http.newWebSocket(req, object : WebSocketListener() {
			override fun onOpen(webSocket: WebSocket, response: Response) {
				main.post { if (ws === webSocket) settle(Result.success(Unit)) }
			}

			override fun onMessage(webSocket: WebSocket, text: String) {
				if (ws === webSocket) onMessage(text)
			}

			override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
				Log.w(TAG, "websocket failure", t)
				val reason = t.message ?: "WebSocket failed"
				main.post {
					if (ws === webSocket) {
						settle(Result.failure(SfuError("NETWORK", reason)))
						onSocketClosed(reason)
					}
				}
			}

			override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
				main.post {
					if (ws === webSocket) {
						settle(Result.failure(SfuError("NETWORK", "WebSocket closed")))
						onSocketClosed(reason.ifBlank { null })
					}
				}
			}
		})
	}

	private fun onSocketClosed(reason: String? = null) {
		stopKeepAlive()
		pending.values.forEach { it.reject(SfuError("DISCONNECTED", reason ?: "signaling connection closed")) }
		pending.clear()
		if (closed) return
		emit { it.onDisconnected(reason) }
		scheduleReconnect()
	}

	/** One reconnect loop at a time: a failed attempt and its socket close must not start two. */
	private fun scheduleReconnect() {
		if (!options.reconnect || closed || reconnecting || reconnectTask != null) return
		val task = Runnable {
			reconnectTask = null
			reconnect()
		}
		reconnectTask = task
		main.postDelayed(task, reconnectDelayMs)
	}

	private fun cancelReconnect() {
		reconnectTask?.let { main.removeCallbacks(it) }
		reconnectTask = null
	}

	private fun reconnect() {
		if (closed || reconnecting) return
		reconnecting = true
		closePeerConnections()
		connect { result ->
			reconnecting = false
			result.onSuccess {
				reconnectDelayMs = 1000L
				val snapshot = published.entries.map { it.key to it.value.source }
				published.clear()
				if (snapshot.isNotEmpty()) {
					publish(snapshot) { }
				}
				emit { it.onReconnected() }
			}.onFailure {
				if (closed) return@onFailure
				reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(15_000L)
				Log.w(TAG, "reconnect failed, retry in ${reconnectDelayMs}ms", it)
				scheduleReconnect()
			}
		}
	}

	private fun notify(method: String, data: JSONObject) {
		ws?.send(JSONObject().put("method", method).put("data", data).toString())
	}

	private fun onMessage(raw: String) {
		val msg = try {
			JSONObject(raw)
		} catch (_: Exception) {
			return
		}
		if (msg.has("id") && !msg.isNull("id")) {
			val id = msg.getInt("id")
			val p = pending.remove(id) ?: return
			if (msg.optBoolean("ok", true) && !msg.has("error")) {
				p.resolve(msg.optJSONObject("data"))
			} else {
				val err = msg.optJSONObject("error")
				p.reject(SfuError(err?.optString("code") ?: "ERROR", err?.optString("message")))
			}
			return
		}
		val method = msg.optString("method", "")
		if (method.isEmpty()) return
		val data = msg.optJSONObject("data") ?: JSONObject()
		when (method) {
			"offer" -> main.post { onOffer(data) }
			"trickle" -> main.post { onRemoteCandidate(data) }
			"iceRestart" -> main.post { negotiatePublisher(true) {} }
			"kicked" -> {
				closed = true
				main.post { cancelReconnect() }
				emit { it.onKicked(data) }
			}
			"sipState" -> emit { it.onSipState(data); it.onEvent(method, data) }
			else -> emit { it.onEvent(method, data) }
		}
	}

	private fun rtcConfig(): PeerConnection.RTCConfiguration {
		val servers = ArrayList<PeerConnection.IceServer>()
		val ice = joinInfo?.optJSONArray("iceServers")
		if (ice != null) {
			for (i in 0 until ice.length()) {
				val s = ice.getJSONObject(i)
				val urls = s.opt("urls")
				val urlList = when (urls) {
					is JSONArray -> (0 until urls.length()).map { urls.getString(it) }
					is String -> listOf(urls)
					else -> emptyList()
				}
				if (urlList.isEmpty()) continue
				val b = PeerConnection.IceServer.builder(urlList)
				s.optString("username").takeIf { it.isNotEmpty() }?.let { b.setUsername(it) }
				s.optString("credential").takeIf { it.isNotEmpty() }?.let { b.setPassword(it) }
				servers.add(b.createIceServer())
			}
		}
		return PeerConnection.RTCConfiguration(servers).apply {
			sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
			bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
			rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
			continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
		}
	}

	private fun ensurePublisher() {
		if (pub != null) return
		val observer = object : PeerConnection.Observer {
			override fun onIceCandidate(candidate: IceCandidate) {
				val c = JSONObject()
					.put("candidate", candidate.sdp)
					.put("sdpMid", candidate.sdpMid)
					.put("sdpMLineIndex", candidate.sdpMLineIndex)
				notify("trickle", JSONObject().put("target", "publisher").put("candidate", c))
			}
			override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
				emit { it.onConnectionState("publisher", newState.name) }
			}
			override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
			override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
			override fun onIceConnectionReceivingChange(p0: Boolean) {}
			override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
			override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
			override fun onAddStream(p0: org.webrtc.MediaStream?) {}
			override fun onRemoveStream(p0: org.webrtc.MediaStream?) {}
			override fun onDataChannel(p0: org.webrtc.DataChannel?) {}
			override fun onRenegotiationNeeded() {}
			override fun onAddTrack(p0: org.webrtc.RtpReceiver?, p1: Array<out org.webrtc.MediaStream>?) {}
		}
		pub = WebRtcFactory.factory.createPeerConnection(rtcConfig(), observer)
	}

	private fun negotiatePublisher(iceRestart: Boolean, onDone: (Result<Unit>) -> Unit) {
		val pc = pub
		if (pc == null) {
			finish(onDone, Result.success(Unit))
			return
		}
		val constraints = MediaConstraints().apply {
			if (iceRestart) mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
		}
		pc.createOffer(object : SdpObserverAdapter() {
			override fun onCreateSuccess(desc: SessionDescription) {
				pc.setLocalDescription(object : SdpObserverAdapter() {
					override fun onSetSuccess() {
						try {
							val tracks = JSONObject()
							for (t in pc.transceivers) {
								val track = t.sender.track() ?: continue
								val p = published[track] ?: continue
								val mid = t.mid ?: continue
								tracks.put(mid, p.source)
							}
							val body = JSONObject().put("sdp", pc.localDescription?.description).put("tracks", tracks)
							request("publish", body) { result ->
								result.onSuccess { data ->
									val sdp = data?.optString("sdp")
									if (sdp.isNullOrEmpty() || pc !== pub) {
										finish(onDone, Result.success(Unit))
										return@onSuccess
									}
									pc.setRemoteDescription(object : SdpObserverAdapter() {
										override fun onSetSuccess() = finish(onDone, Result.success(Unit))
										override fun onSetFailure(error: String) =
											finish(onDone, Result.failure(SfuError("SDP", error)))
									}, SessionDescription(SessionDescription.Type.ANSWER, sdp))
								}.onFailure { finish(onDone, Result.failure(it)) }
							}
						} catch (t: Throwable) {
							Log.e(TAG, "publisher negotiation failed", t)
							finish(onDone, Result.failure(t))
						}
					}
					override fun onSetFailure(error: String) =
						finish(onDone, Result.failure(SfuError("SDP", error)))
				}, desc)
			}
			override fun onCreateFailure(error: String) =
				finish(onDone, Result.failure(SfuError("SDP", error)))
		}, constraints)
	}

	private fun onOffer(data: JSONObject) {
		// Parity with the web SDK (_subChain): overlapping SDP operations on the subscriber PC abort the
		// whole negotiation chain, so each offer runs its full chain (setRemote -> answer -> setLocal ->
		// sync) before the next one starts. The server sends the next offer only after our answer anyway;
		// the queue only matters for rollback/retry offers after a slow or failed round.
		offerQueue.addLast(data)
		drainOffers()
	}

	private fun drainOffers() {
		if (offerBusy) return
		val next = offerQueue.removeFirstOrNull() ?: return
		offerBusy = true
		processOffer(next)
	}

	private fun processOffer(data: JSONObject) {
		synchronized(subLock) {
			ensureSubscriber()
			val pc = sub
			if (pc == null || closed) {
				finishOffer()
				return
			}
			val offerSdp = data.optString("sdp")
			pc.setRemoteDescription(object : SdpObserverAdapter() {
				override fun onSetSuccess() {
					if (sub !== pc || closed) {
						finishOffer()
						return
					}
					for (c in subCandidates.toList()) {
						pc.addIceCandidate(c)
					}
					subCandidates.clear()
					pc.createAnswer(object : SdpObserverAdapter() {
						override fun onCreateSuccess(desc: SessionDescription) {
							if (sub !== pc || closed) {
								finishOffer()
								return
							}
							pc.setLocalDescription(object : SdpObserverAdapter() {
								override fun onSetSuccess() {
									try {
										request("answer", JSONObject().put("sdp", pc.localDescription?.description)) { result ->
											result.onFailure { Log.w(TAG, "subscriber answer rejected: ${it.message}") }
										}
										syncRemoteTracks(data.optJSONArray("tracks"))
									} catch (t: Throwable) {
										Log.e(TAG, "subscriber answer failed", t)
									}
									finishOffer()
								}
								override fun onSetFailure(error: String) {
									Log.e(TAG, "subscriber setLocal failed: $error")
									finishOffer()
								}
							}, desc)
						}
						override fun onCreateFailure(error: String) {
							Log.e(TAG, "subscriber createAnswer failed: $error")
							finishOffer()
						}
					}, MediaConstraints())
				}
				override fun onSetFailure(error: String) {
					Log.e(TAG, "subscriber setRemote failed: $error")
					finishOffer()
				}
			}, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
		}
	}

	private fun finishOffer() {
		main.post {
			offerBusy = false
			drainOffers()
		}
	}

	private fun ensureSubscriber() {
		if (sub != null) return
		val observer = object : PeerConnection.Observer {
			override fun onIceCandidate(candidate: IceCandidate) {
				val c = JSONObject()
					.put("candidate", candidate.sdp)
					.put("sdpMid", candidate.sdpMid)
					.put("sdpMLineIndex", candidate.sdpMLineIndex)
				notify("trickle", JSONObject().put("target", "subscriber").put("candidate", c))
			}
			override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
				emit { it.onConnectionState("subscriber", newState.name) }
			}
			override fun onTrack(transceiver: RtpTransceiver) {
				// Tracks are bound via mid map from the offer payload (_syncRemoteTracks).
			}
			override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
			override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
			override fun onIceConnectionReceivingChange(p0: Boolean) {}
			override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
			override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
			override fun onAddStream(p0: org.webrtc.MediaStream?) {}
			override fun onRemoveStream(p0: org.webrtc.MediaStream?) {}
			override fun onDataChannel(p0: org.webrtc.DataChannel?) {}
			override fun onRenegotiationNeeded() {}

			override fun onAddTrack(receiver: org.webrtc.RtpReceiver?, streams: Array<out org.webrtc.MediaStream>?) {
				// Safety net: bind the media the SDP actually delivered, even before/without the offer metadata.
				// syncRemoteTracks fills in trackId/source/peerId afterwards and re-emits.
				val track = receiver?.track() ?: return
				val transceiver = sub?.transceivers?.firstOrNull { it.receiver === receiver }
				val mid = transceiver?.mid
				Log.d(TAG, "onAddTrack ${track.kind()} ${track.id()} mid=$mid")
				if (mid.isNullOrEmpty() || remote.containsKey(mid)) return
				val info = RemoteTrackInfo(
					mid = mid,
					track = track,
					receiver = receiver,
					raw = emptyMap(),
				)
				remote[mid] = info
				if (track is VideoTrack) {
					track.setEnabled(true)
				}
				emit { it.onTrack(info) }
			}
		}
		sub = WebRtcFactory.factory.createPeerConnection(rtcConfig(), observer)
	}

	private fun syncRemoteTracks(list: JSONArray?) {
		val pc = sub ?: return
		val next = LinkedHashMap<String, JSONObject>()
		val order = ArrayList<JSONObject>()
		if (list != null) {
			for (i in 0 until list.length()) {
				val info = list.getJSONObject(i)
				next[info.optString("mid")] = info
				order.add(info)
			}
		}
		for ((mid, old) in remote.toMap()) {
			val now = next[mid]
			// A peer that rejoins under the same id republishes the same track ids; createdAt tells them apart.
			// Placeholders from onAddTrack carry no track id yet, so only a real id mismatch means a new track.
			val rebind = old.trackId != null && now != null && now.optString("trackId") != old.trackId
			val createdAtChanged = now != null && old.trackId != null
					&& now.optLong("createdAt") != ((old.raw["createdAt"] as? Number)?.toLong() ?: 0L)
			if (now == null || rebind || createdAtChanged) {
				remote.remove(mid)
				emit { it.onTrackRemoved(old) }
			}
		}
		val transceivers = pc.transceivers
		if (order.isNotEmpty()) {
			Log.d(TAG, "offer tracks=${order.size} mds=${next.keys} transceivers=${transceivers.map { it.mid }}")
		}
		for ((index, info) in order.withIndex()) {
			val mid = info.optString("mid")
			// mid is the contract, but if the client object lags behind the SDP the m-line order still maps
			// 1:1 onto the transceiver list (the server builds both in the same order).
			val t = transceivers.firstOrNull { it.mid == mid } ?: transceivers.getOrNull(index)?.also {
				Log.w(TAG, "mid $mid missing on subscriber pc, matched by order to ${it.mid}")
			} ?: continue
			val track = t.receiver.track() ?: continue
			val key = mid.ifEmpty { t.mid ?: index.toString() }
			val source = info.optStringOrNull("source")
			val bound = remote[key]
			// Already bound with the same label: nothing changed, keep the previous emission from repeating.
			if (bound != null && bound.track === track && bound.source == source) continue
			val streamId = info.optString("streamId").ifEmpty { info.optString("peerId") }
			val raw = jsonToMap(info)
			val full = RemoteTrackInfo(
				mid = key,
				trackId = info.optStringOrNull("trackId"),
				peerId = info.optStringOrNull("peerId"),
				source = source,
				streamId = streamId,
				track = track,
				receiver = t.receiver,
				raw = raw,
			)
			remote[key] = full
			if (track is VideoTrack) {
				track.setEnabled(true)
			}
			Log.d(TAG, "track mid=$key trackId=${full.trackId} source=${full.source} peer=${full.peerId} " +
					"kind=${track.kind()}")
			emit { it.onTrack(full) }
		}
		if (order.isNotEmpty() && remote.isEmpty()) {
			Log.w(TAG, "offer carried ${order.size} tracks but none could be bound to the subscriber pc")
		}
	}

	private fun onRemoteCandidate(data: JSONObject) {
		val c = data.optJSONObject("candidate") ?: return
		val sdp = c.optString("candidate")
		if (sdp.isEmpty()) return
		val ice = IceCandidate(c.optString("sdpMid", null), c.optInt("sdpMLineIndex", 0), sdp)
		when (data.optString("target")) {
			"subscriber" -> {
				val pc = sub
				if (pc?.remoteDescription != null) {
					pc.addIceCandidate(ice)
				} else {
					subCandidates.add(ice)
				}
			}
			else -> pub?.addIceCandidate(ice)
		}
	}

	private fun closePeerConnections() {
		pub?.close()
		pub = null
		sub?.close()
		sub = null
		offerQueue.clear()
		offerBusy = false
		for (info in remote.values) {
			emit { it.onTrackRemoved(info) }
		}
		remote.clear()
		subCandidates.clear()
	}

	private fun startKeepAlive() {
		stopKeepAlive()
		val r = object : Runnable {
			override fun run() {
				request("ping", JSONObject()) { }
				main.postDelayed(this, 15_000L)
			}
		}
		keepAlive = r
		main.postDelayed(r, 15_000L)
	}

	private fun stopKeepAlive() {
		keepAlive?.let { main.removeCallbacks(it) }
		keepAlive = null
	}

	/**
	 * The LAN nginx certificate is self-signed and issued for a name, while phones connect by IP.
	 * Browsers show a warning the user can accept; OkHttp has no such prompt and drops the socket.
	 * Media still uses the platform WebRTC stack. This only applies to the signaling WebSocket.
	 */
	private fun signalingClient(): OkHttpClient {
		val trust = object : X509TrustManager {
			override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
			override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
			override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
		}
		val context = SSLContext.getInstance("TLS")
		context.init(null, arrayOf(trust), SecureRandom())
		return OkHttpClient.Builder()
			.sslSocketFactory(context.socketFactory, trust)
			.hostnameVerifier { _, _ -> true }
			.pingInterval(20, TimeUnit.SECONDS)
			.build()
	}

	private fun emit(block: (Listener) -> Unit) {
		main.post {
			for (l in listeners) {
				try {
					block(l)
				} catch (e: Exception) {
					Log.e(TAG, "listener failed", e)
				}
			}
		}
	}

	private fun jsonToMap(obj: JSONObject): Map<String, Any?> {
		val out = LinkedHashMap<String, Any?>()
		val keys = obj.keys()
		while (keys.hasNext()) {
			val k = keys.next()
			out[k] = obj.opt(k)
		}
		return out
	}

	private fun JSONObject.optStringOrNull(key: String): String? =
		if (has(key) && !isNull(key)) optString(key) else null

	private open class SdpObserverAdapter : org.webrtc.SdpObserver {
		override fun onCreateSuccess(desc: SessionDescription) {}
		override fun onSetSuccess() {}
		override fun onCreateFailure(error: String) {}
		override fun onSetFailure(error: String) {}
	}
}
