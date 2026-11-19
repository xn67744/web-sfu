package com.mti.webrtc.sfu.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mti.webrtc.sfu.app.databinding.ActivityRoomBinding
import com.mti.webrtc.sfu.sdk.RemoteTrackInfo
import com.mti.webrtc.sfu.sdk.SfuClient
import com.mti.webrtc.sfu.sdk.SfuOptions
import com.mti.webrtc.sfu.sdk.WebRtcFactory
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * 房间页：整屏默认画面。底部「人员」是名单，点一个人切到主画面。
 * 「功能」默认收起，里面放切换摄像头、呼叫和退出。
 */
class RoomActivity : AppCompatActivity(), SfuClient.Listener {

	private lateinit var binding: ActivityRoomBinding
	private var client: SfuClient? = null
	private var egl: EglBase? = null
	private var videoCapturer: VideoCapturer? = null
	private var videoSource: VideoSource? = null
	private var audioSource: AudioSource? = null
	private var localVideo: VideoTrack? = null
	private var localAudio: AudioTrack? = null
	private var surfaceHelper: SurfaceTextureHelper? = null
	private var stageTrack: VideoTrack? = null
	private var useFront = true
	private var published = false
	private var leaving = false
	private var userPinned = false
	private var stageId = "local"
	private var selfId = ""
	private var displayName = "我"
	private var sipNumber = ""
	private var lastSipPeerId: String? = null
	private val ui = Handler(Looper.getMainLooper())
	private val remoteVideos = LinkedHashMap<String, RemoteTrackInfo>()
	private val members = LinkedHashMap<String, Member>()
	private var docCursor: Runnable? = null
	private val cinema = Cinema()

	private class Member(val id: String, var name: String, var kind: String)
	private class Cinema {
		var active = false
		var hostPeerId = ""
		var playSource = ""
		var movieName = ""
		var ingestPeerId = ""
		var moviePeerId = ""
		var docText = ""
		var docIndex = 0
		var docLen = 0
	}

	private val permissionLauncher = registerForActivityResult(
		ActivityResultContracts.RequestMultiplePermissions()
	) { grants ->
		if (grants[Manifest.permission.CAMERA] == true || grants[Manifest.permission.RECORD_AUDIO] == true) {
			doPublish()
		} else {
			toast("未授予摄像头或麦克风，以观看方式进入")
			refreshStage()
		}
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		binding = ActivityRoomBinding.inflate(layoutInflater)
		setContentView(binding.root)
		displayName = intent.getStringExtra(EXTRA_NAME) ?: "我"
		sipNumber = intent.getStringExtra(EXTRA_SIP).orEmpty()
		binding.roomTitle.text = intent.getStringExtra(EXTRA_ROOM).orEmpty()
		binding.stageLabel.text = displayName

		WebRtcFactory.init(this)
		egl = WebRtcFactory.eglBase
		binding.stage.init(egl!!.eglBaseContext, null)
		binding.stage.setMirror(false)

		binding.btnPeople.setOnClickListener { togglePeople() }
		binding.btnMenu.setOnClickListener { toggleMenu() }
		binding.btnSwitchCamera.setOnClickListener { switchCamera() }
		binding.btnSipCall.setOnClickListener { sipCall() }
		binding.btnSipHangup.setOnClickListener { sipHangup() }
		binding.btnLeave.setOnClickListener { leave() }
		onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
			override fun handleOnBackPressed() {
				when {
					binding.peoplePanel.visibility == View.VISIBLE -> togglePeople()
					binding.menuPanel.visibility == View.VISIBLE -> toggleMenu()
					else -> leave()
				}
			}
		})
		connect()
	}

	private fun connect() {
		val url = intent.getStringExtra(EXTRA_URL).orEmpty()
		val room = intent.getStringExtra(EXTRA_ROOM).orEmpty()
		val c = SfuClient(SfuOptions(url = url, room = room, name = displayName))
		c.addListener(this)
		client = c
		binding.stageLabel.text = "正在加入…"
		c.connect { result ->
			result.onSuccess {
				selfId = c.peerId.orEmpty()
				readMembers(it.optJSONObject("room"))
				refreshPeople()
				refreshStage()
				ensurePermsAndPublish()
			}.onFailure {
				toast("加入失败：${it.message}")
				finish()
			}
		}
	}

	private fun readMembers(room: JSONObject?) {
		val list = room?.optJSONArray("peers") ?: return
		for (i in 0 until list.length()) {
			val item = list.optJSONObject(i) ?: continue
			val id = item.optString("peerId")
			if (id.isEmpty() || id == selfId) continue
			members[id] = Member(id, item.optString("name").ifEmpty { id }, item.optString("kind"))
		}
	}

	private fun ensurePermsAndPublish() {
		val need = ArrayList<String>()
		if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
			&& ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
		) {
			need.add(Manifest.permission.CAMERA)
		}
		if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
			need.add(Manifest.permission.RECORD_AUDIO)
		}
		if (need.isNotEmpty()) {
			permissionLauncher.launch(need.toTypedArray())
		} else {
			doPublish()
		}
	}

	private fun doPublish() {
		if (published) {
			refreshStage()
			return
		}
		val c = client ?: return
		val factory = WebRtcFactory.factory
		val tracks = ArrayList<Pair<org.webrtc.MediaStreamTrack, String>>()
		if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
			audioSource = factory.createAudioSource(MediaConstraints())
			localAudio = factory.createAudioTrack("audio0", audioSource).also { it.setEnabled(true) }
			tracks.add(localAudio!! to "mic")
		}
		if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
			&& ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
		) {
			val enumerator = Camera2Enumerator(this)
			val device = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
				?: enumerator.deviceNames.firstOrNull()
			if (device != null) {
				useFront = enumerator.isFrontFacing(device)
				val capturer = enumerator.createCapturer(device, null)
				if (capturer != null) {
					videoCapturer = capturer
					surfaceHelper = SurfaceTextureHelper.create("CaptureThread", egl!!.eglBaseContext)
					videoSource = factory.createVideoSource(capturer.isScreencast)
					capturer.initialize(surfaceHelper, this, videoSource!!.capturerObserver)
					capturer.startCapture(1280, 720, 30)
					localVideo = factory.createVideoTrack("video0", videoSource).also { it.setEnabled(true) }
					tracks.add(localVideo!! to "camera")
				}
			}
		}
		if (tracks.isEmpty()) {
			toast("没有摄像头和麦克风，以观看方式进入")
			refreshStage()
			return
		}
		published = true
		c.publish(tracks) { result ->
			result.onSuccess { refreshStage() }
				.onFailure {
					published = false
					toast("打开摄像头失败：${it.message}")
				}
		}
	}

	private fun switchCamera() {
		val capturer = videoCapturer as? CameraVideoCapturer
		if (capturer == null) {
			toast("当前没有可切换的摄像头")
			return
		}
		if (Camera2Enumerator(this).deviceNames.size < 2) {
			toast("这台设备只有一个摄像头")
			return
		}
		capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
			override fun onCameraSwitchDone(isFrontFacing: Boolean) {
				useFront = isFrontFacing
				runOnUiThread { refreshStage() }
			}

			override fun onCameraSwitchError(errorDescription: String?) {
				runOnUiThread { toast("切换摄像头失败") }
			}
		})
		toggleMenu()
	}

	private fun sipCall() {
		val c = client ?: return
		if (sipNumber.isEmpty()) {
			toast("请先在首页填写 SIP 号码")
			return
		}
		c.sipCall(sipNumber, follow = "me") { result ->
			result.onSuccess {
				lastSipPeerId = it?.optString("peerId")?.takeIf { id -> id.isNotEmpty() }
				toast("正在呼叫 $sipNumber")
			}.onFailure { toast("呼叫失败：${it.message}") }
		}
	}

	private fun sipHangup() {
		val c = client
		val id = lastSipPeerId
		if (c == null || id.isNullOrEmpty()) {
			toast("当前没有通话")
			return
		}
		c.sipHangup(id) { result ->
			result.onSuccess { toast("已挂断") }
				.onFailure { toast("挂断失败：${it.message}") }
		}
	}

	private fun togglePeople() {
		val open = binding.peoplePanel.visibility != View.VISIBLE
		binding.peoplePanel.visibility = if (open) View.VISIBLE else View.GONE
		binding.menuPanel.visibility = View.GONE
		binding.btnPeople.text = if (open) "收起人员" else "人员"
		binding.btnMenu.text = "功能"
		if (open) refreshPeople()
	}

	private fun toggleMenu() {
		val open = binding.menuPanel.visibility != View.VISIBLE
		binding.menuPanel.visibility = if (open) View.VISIBLE else View.GONE
		binding.peoplePanel.visibility = View.GONE
		binding.btnMenu.text = if (open) "收起功能" else "功能"
		binding.btnPeople.text = "人员"
	}

	private fun refreshPeople() {
		binding.peopleList.removeAllViews()
		val rows = ArrayList<Pair<String, String>>()
		if (cinema.active && cinema.playSource.isNotEmpty()) {
			val title = cinema.movieName.ifEmpty { if (cinema.playSource == "doc") "阅读文档" else "影院画面" }
			rows.add("cinema" to "$title    正在播放")
		}
		rows.add("local" to "$displayName    我")
		for (member in members.values) {
			rows.add(member.id to "${member.name}    ${kindLabel(member.kind)}")
		}
		for ((id, label) in rows) {
			val view = layoutInflater.inflate(R.layout.item_person, binding.peopleList, false) as android.widget.TextView
			view.text = label
			if (id == stageId) view.setBackgroundColor(0x331F6FEB)
			view.setOnClickListener {
				userPinned = true
				stageId = id
				togglePeople()
				refreshStage()
			}
			binding.peopleList.addView(view)
		}
	}

	private fun kindLabel(kind: String) = when (kind) {
		"SIP" -> "话机"
		"INGEST" -> "网络流"
		else -> "参会者"
	}

	private fun defaultStage(): String {
		if (cinema.active && cinema.playSource.isNotEmpty()) return "cinema"
		val other = members.keys.firstOrNull()
		if (other != null) return other
		return "local"
	}

	private fun refreshStage() {
		if (!userPinned) stageId = defaultStage()
		val document = stageId == "cinema" && cinema.playSource == "doc"
		binding.docScroll.visibility = if (document) View.VISIBLE else View.GONE
		binding.stage.visibility = if (document) View.GONE else View.VISIBLE
		if (document) {
			bindStage(null, false)
			binding.stageEmpty.visibility = View.GONE
			renderDocument()
			binding.stageLabel.text = cinema.movieName.ifEmpty { "阅读文档" }
			return
		}
		val track = when (stageId) {
			"cinema" -> pickCinemaVideo()?.track as? VideoTrack
			"local" -> localVideo
			else -> remoteVideos.values.firstOrNull { it.peerId == stageId && !isCinemaVideo(it) }?.track as? VideoTrack
				?: remoteVideos.values.firstOrNull { it.peerId == stageId }?.track as? VideoTrack
		}
		bindStage(track, stageId == "local" && useFront)
		val waiting = track == null
		binding.stageEmpty.visibility = if (waiting) View.VISIBLE else View.GONE
		binding.stageEmpty.text = if (stageId == "cinema") getString(R.string.cinema_wait) else "等待画面"
		binding.stageLabel.text = stageTitle()
	}

	private fun stageTitle(): String = when (stageId) {
		"cinema" -> cinema.movieName.ifEmpty { "影院画面" }
		"local" -> displayName
		else -> members[stageId]?.name ?: stageId
	}

	private fun bindStage(track: VideoTrack?, mirror: Boolean) {
		if (stageTrack !== track) {
			stageTrack?.removeSink(binding.stage)
			stageTrack = track
			track?.addSink(binding.stage)
		}
		binding.stage.setMirror(mirror)
	}

	override fun onTrack(info: RemoteTrackInfo) {
		info.track.setEnabled(true)
		if (info.track is VideoTrack) {
			remoteVideos[info.mid] = info
			refreshStage()
		}
	}

	override fun onTrackRemoved(info: RemoteTrackInfo) {
		if (info.track is VideoTrack) {
			remoteVideos.remove(info.mid)
			if (stageTrack === info.track) stageTrack = null
			refreshStage()
		}
	}

	override fun onEvent(method: String, data: JSONObject) {
		when (method) {
			"message" -> onRoomMessage(data)
			"peerJoined" -> {
				val id = data.optString("peerId")
				if (id.isNotEmpty() && id != selfId) {
					members[id] = Member(id, data.optString("name").ifEmpty { id }, data.optString("kind"))
					refreshPeople()
					refreshStage()
				}
			}
			"peerLeft" -> {
				val left = data.optString("peerId")
				members.remove(left)
				if (stageId == left) {
					userPinned = false
					stageId = defaultStage()
				}
				if (cinema.active && left.isNotEmpty() && left == cinema.hostPeerId) {
					clearCinema()
					toast("房主已离开，影院结束")
				}
				refreshPeople()
				refreshStage()
			}
		}
	}

	override fun onSipState(data: JSONObject) {
		val peer = data.optString("peerId")
		if (peer.isNotEmpty()) lastSipPeerId = peer
		val state = data.optString("state")
		if (state.isNotEmpty()) binding.stageLabel.text = "通话：$state"
	}

	override fun onDisconnected(reason: String?) {
		if (!leaving) binding.stageLabel.text = "连接中断，正在重连"
	}

	override fun onReconnected() {
		refreshStage()
	}

	override fun onKicked(data: JSONObject) {
		toast("已被移出房间")
		leave()
	}

	private fun onRoomMessage(data: JSONObject) {
		val payload = data.optJSONObject("data") ?: return
		if (!payload.optBoolean("__cinema__")) return
		when (payload.optString("action")) {
			"enter", "sync" -> {
				if (!payload.optBoolean("active") && payload.optString("action") == "sync") {
					clearCinema()
					return
				}
				applyCinema(payload, data.optString("from"))
			}
			"play" -> applyCinema(payload, data.optString("from"))
			"docAt" -> scheduleDocCursor(payload.optInt("docIndex"), payload.optInt("docLen"))
			"stop" -> {
				cinema.playSource = ""
				cinema.movieName = ""
				cinema.docText = ""
				cinema.docIndex = 0
				cinema.docLen = 0
				if (stageId == "cinema") userPinned = false
				refreshPeople()
				refreshStage()
			}
			"exit" -> clearCinema()
		}
	}

	private fun applyCinema(payload: JSONObject, from: String) {
		cinema.active = true
		cinema.hostPeerId = payload.optString("hostPeerId").ifEmpty { from }
		cinema.playSource = payload.optString("playSource")
		cinema.movieName = payload.optString("movieName").ifEmpty { payload.optString("docName") }
		cinema.ingestPeerId = payload.optString("ingestPeerId")
		cinema.moviePeerId = payload.optString("moviePeerId").ifEmpty { cinema.hostPeerId }
		if (cinema.playSource == "doc") {
			cinema.docText = payload.optString("docText")
			cinema.docIndex = payload.optInt("docIndex")
			cinema.docLen = payload.optInt("docLen")
		} else {
			cinema.docText = ""
			cinema.docIndex = 0
			cinema.docLen = 0
		}
		if (!userPinned) stageId = "cinema"
		refreshPeople()
		refreshStage()
	}

	private fun scheduleDocCursor(index: Int, len: Int) {
		docCursor?.let { ui.removeCallbacks(it) }
		val task = Runnable {
			if (!cinema.active || cinema.playSource != "doc") return@Runnable
			if (index >= cinema.docIndex) {
				cinema.docIndex = index
				cinema.docLen = len
				if (stageId == "cinema") renderDocument()
			}
		}
		docCursor = task
		ui.postDelayed(task, 220)
	}

	private fun renderDocument() {
		val text = cinema.docText
		if (text.isEmpty()) {
			binding.docText.text = getString(R.string.cinema_wait)
			return
		}
		val index = cinema.docIndex.coerceIn(0, text.length)
		val end = (index + cinema.docLen.coerceAtLeast(0)).coerceIn(index, text.length)
		val styled = SpannableString(text)
		if (index > 0) {
			styled.setSpan(ForegroundColorSpan(0xFFF0C14A.toInt()), 0, index, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
		}
		if (end > index) {
			styled.setSpan(BackgroundColorSpan(0xFFF5D76A.toInt()), index, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
			styled.setSpan(ForegroundColorSpan(Color.BLACK), index, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
		}
		binding.docText.text = styled
		binding.docText.post {
			val layout = binding.docText.layout ?: return@post
			if (index < layout.text.length) {
				binding.docScroll.smoothScrollTo(0, layout.getLineTop(layout.getLineForOffset(index)))
			}
		}
	}

	private fun pickCinemaVideo(): RemoteTrackInfo? = remoteVideos.values.firstOrNull { isCinemaVideo(it) }

	private fun isCinemaVideo(info: RemoteTrackInfo): Boolean {
		val source = info.source.orEmpty()
		if (source.startsWith("cinema") || info.streamId.endsWith("-cinema")) return true
		return cinema.playSource == "stream"
			&& cinema.ingestPeerId.isNotEmpty()
			&& info.peerId == cinema.ingestPeerId
	}

	private fun clearCinema() {
		docCursor?.let { ui.removeCallbacks(it) }
		docCursor = null
		cinema.active = false
		cinema.hostPeerId = ""
		cinema.playSource = ""
		cinema.movieName = ""
		cinema.ingestPeerId = ""
		cinema.moviePeerId = ""
		cinema.docText = ""
		cinema.docIndex = 0
		cinema.docLen = 0
		if (stageId == "cinema") {
			userPinned = false
			stageId = defaultStage()
		}
		refreshPeople()
		refreshStage()
	}

	private fun leave() {
		if (leaving) return
		leaving = true
		stopCapture()
		client?.removeListener(this)
		client?.leave { }
		client = null
		finish()
	}

	private fun stopCapture() {
		try {
			videoCapturer?.stopCapture()
		} catch (_: Exception) {
		}
		videoCapturer?.dispose()
		videoCapturer = null
		stageTrack?.removeSink(binding.stage)
		stageTrack = null
		localVideo?.dispose()
		localVideo = null
		localAudio?.dispose()
		localAudio = null
		videoSource?.dispose()
		videoSource = null
		audioSource?.dispose()
		audioSource = null
		surfaceHelper?.dispose()
		surfaceHelper = null
	}

	override fun onDestroy() {
		if (!leaving) {
			leaving = true
			stopCapture()
			client?.removeListener(this)
			client?.leave { }
			client = null
		}
		if (::binding.isInitialized) binding.stage.release()
		super.onDestroy()
	}

	private fun toast(msg: String) {
		Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
	}

	companion object {
		const val EXTRA_URL = "url"
		const val EXTRA_ROOM = "room"
		const val EXTRA_NAME = "name"
		const val EXTRA_SIP = "sip"
	}
}
