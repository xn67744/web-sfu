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
import android.util.Log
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
	/** Room host from server: creator by default, or transferred by previous host. */
	private var roomHostPeerId = ""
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
		var paused = false
		var movieName = ""
		var ingestPeerId = ""
		var moviePeerId = ""
		var docText = ""
		var docIndex = 0
		var docLen = 0
	}

	private fun cinemaHostId(): String = roomHostPeerId.ifEmpty { cinema.hostPeerId }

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
		binding.pip.init(egl!!.eglBaseContext, null)
		binding.pipBox.clipToOutline = true

		binding.btnMic.setOnClickListener { toggleMic() }
		binding.btnCam.setOnClickListener { toggleCam() }
		binding.btnPeople.setOnClickListener { togglePeople() }
		binding.btnPeopleCount.setOnClickListener { togglePeople() }
		binding.btnMenu.setOnClickListener { toggleMenu() }
		binding.pipBox.setOnClickListener {
			userPinned = true
			stageId = "local"
			refreshStage()
		}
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
		setStatus("正在加入…", STATUS_PENDING)
		refreshMode()
		refreshControls()
		c.connect { result ->
			result.onSuccess {
				setStatus("已连接", STATUS_OK)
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
		if (room == null) return
		roomHostPeerId = room.optString("hostPeerId")
		val list = room.optJSONArray("peers") ?: return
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
		refreshControls()
		c.publish(tracks) { result ->
			result.onSuccess { refreshStage() }
				.onFailure {
					published = false
					toast("打开摄像头失败：${it.message}")
				}
		}
	}

	private fun toggleMic() {
		val track = localAudio
		if (track == null) {
			toast("没有可用的麦克风")
			return
		}
		track.setEnabled(!track.enabled())
		refreshControls()
	}

	private fun toggleCam() {
		val track = localVideo
		if (track == null) {
			toast("没有可用的摄像头")
			return
		}
		val on = !track.enabled()
		track.setEnabled(on)
		try {
			if (on) videoCapturer?.startCapture(1280, 720, 30) else videoCapturer?.stopCapture()
		} catch (_: Exception) {
		}
		refreshControls()
		refreshStage()
	}

	private fun camOn() = localVideo?.enabled() == true

	private fun refreshControls() {
		val micOn = localAudio?.enabled() == true
		val camOn = camOn()
		binding.btnMic.setImageResource(if (micOn) R.drawable.ic_mic else R.drawable.ic_mic_off)
		binding.btnMic.isActivated = !micOn
		binding.labelMic.text = if (micOn) "静音" else "解除静音"
		binding.btnCam.setImageResource(if (camOn) R.drawable.ic_cam else R.drawable.ic_cam_off)
		binding.btnCam.isActivated = !camOn
		binding.labelCam.text = if (camOn) "关闭视频" else "开启视频"
	}

	private fun setStatus(text: String, kind: Int) {
		binding.statusText.text = text
		val color = when (kind) {
			STATUS_OK -> 0xFF2FD07F.toInt()
			STATUS_BAD -> 0xFFF0A83A.toInt()
			else -> 0xFF84909F.toInt()
		}
		binding.statusDot.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
	}

	/** Meeting and cinema get different accents so the mode is obvious at a glance. */
	private fun refreshMode() {
		val playing = cinema.active
		val accent = if (playing) ACCENT_CINEMA else ACCENT_MEETING
		binding.modeIcon.setImageResource(if (playing) R.drawable.ic_film else R.drawable.ic_grid)
		binding.modeIcon.backgroundTintList = android.content.res.ColorStateList.valueOf(accent)
		binding.modeIcon.imageTintList = android.content.res.ColorStateList.valueOf(if (playing) 0xFF1D1404.toInt() else Color.WHITE)
		binding.modeLabel.text = when {
			!playing -> "会议"
			cinema.paused && cinema.playSource == "doc" -> "影院 · 朗读已暂停"
			cinema.paused && cinema.playSource.isNotEmpty() -> "影院 · 已暂停"
			cinema.playSource == "doc" -> "影院 · 文档朗读"
			cinema.playSource.isNotEmpty() -> "影院 · 正在放映"
			else -> "影院 · 等待放映"
		}
		binding.modeLabel.setTextColor(accent)
		binding.dock.setBackgroundColor(if (playing) 0xF2050608.toInt() else 0xE60A0E13.toInt())
		binding.roomRoot.setBackgroundColor(Color.BLACK)
		binding.peopleCount.text = (members.size + 1).toString()
	}

	private fun avatarColor(key: String): Int {
		var h = 0L
		for (ch in key) h = (h * 31 + ch.code) and 0xFFFFFFFFL
		val hue = ((h * 137.508) % 360).toFloat()
		return Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.78f))
	}

	private fun initialOf(name: String): String = name.trim().take(1).uppercase().ifEmpty { "?" }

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
		binding.btnPeople.isSelected = open
		binding.btnMenu.isSelected = false
		if (open) {
			refreshPeople()
			binding.peopleList.getChildAt(0)?.requestFocus()
		}
	}

	private fun toggleMenu() {
		val open = binding.menuPanel.visibility != View.VISIBLE
		binding.menuPanel.visibility = if (open) View.VISIBLE else View.GONE
		binding.peoplePanel.visibility = View.GONE
		binding.btnMenu.isSelected = open
		binding.btnPeople.isSelected = false
		if (open) binding.btnSwitchCamera.requestFocus()
	}

	private class Row(val id: String, val name: String, val meta: String, val avatar: String, val color: Int)

	private fun refreshPeople() {
		binding.peopleList.removeAllViews()
		val rows = ArrayList<Row>()
		if (cinema.active && cinema.playSource.isNotEmpty()) {
			val title = cinema.movieName.ifEmpty { if (cinema.playSource == "doc") "阅读文档" else "影院画面" }
			val meta = when {
				cinema.paused -> "已暂停"
				cinema.playSource == "doc" -> "文档朗读中"
				else -> "正在放映"
			}
			rows.add(Row("cinema", title, meta, "影", ACCENT_CINEMA))
		}
		val hostId = cinemaHostId()
		val selfRole = when {
			selfId.isNotEmpty() && selfId == hostId -> "我 · 房主"
			else -> "我 · 本机"
		}
		rows.add(Row("local", displayName, selfRole, initialOf(displayName), avatarColor(selfId.ifEmpty { displayName })))
		for (member in members.values) {
			val role = if (member.id == hostId) "房主" else kindLabel(member.kind)
			rows.add(Row(member.id, member.name, role, initialOf(member.name), avatarColor(member.id)))
		}
		binding.peopleTitle.text = "成员 · ${members.size + 1}"
		for (row in rows) {
			val view = layoutInflater.inflate(R.layout.item_person, binding.peopleList, false)
			val avatar = view.findViewById<android.widget.TextView>(R.id.personAvatar)
			avatar.text = row.avatar
			avatar.backgroundTintList = android.content.res.ColorStateList.valueOf(row.color)
			view.findViewById<android.widget.TextView>(R.id.personName).text = row.name
			view.findViewById<android.widget.TextView>(R.id.personMeta).text = row.meta
			val badge = view.findViewById<android.widget.TextView>(R.id.personBadge)
			val current = row.id == stageId
			badge.visibility = if (current) View.VISIBLE else View.GONE
			badge.backgroundTintList = android.content.res.ColorStateList.valueOf(if (cinema.active) ACCENT_CINEMA else ACCENT_MEETING)
			badge.setTextColor(if (cinema.active) 0xFF1D1404.toInt() else Color.WHITE)
			view.isSelected = current
			view.setOnClickListener {
				userPinned = true
				stageId = row.id
				togglePeople()
				refreshStage()
			}
			binding.peopleList.addView(view)
		}
	}

	private fun kindLabel(kind: String) = when (kind) {
		"SIP" -> "电话"
		"INGEST" -> "网络流"
		else -> if (cinema.active) "观众" else "参会者"
	}

	private fun defaultStage(): String {
		if (cinema.active && cinema.playSource.isNotEmpty()) return "cinema"
		val other = members.keys.firstOrNull()
		if (other != null) return other
		return "local"
	}

	private fun refreshStage() {
		if (!userPinned) stageId = defaultStage()
		refreshMode()
		refreshPip()
		val document = stageId == "cinema" && cinema.playSource == "doc"
		binding.docScroll.visibility = if (document) View.VISIBLE else View.GONE
		binding.stage.visibility = if (document) View.GONE else View.VISIBLE
		if (document) {
			bindStage(null, false)
			binding.stageEmptyBox.visibility = View.GONE
			renderDocument()
			binding.stageLabel.text = cinema.movieName.ifEmpty { "阅读文档" }
			return
		}
		val track = when (stageId) {
			"cinema" -> pickCinemaVideo()?.track as? VideoTrack
			"local" -> localVideo?.takeIf { camOn() }
			else -> remoteVideos.values.firstOrNull { it.peerId == stageId && !isCinemaVideo(it) }?.track as? VideoTrack
				?: remoteVideos.values.firstOrNull { it.peerId == stageId }?.track as? VideoTrack
		}
		bindStage(track, stageId == "local" && useFront)
		val waiting = track == null
		if (waiting && stageId == "cinema") {
			Log.w(TAG, "cinema stage waits: remoteVideos=${remoteVideos.size} " +
					"labels=${remoteVideos.values.map { "${it.mid}:${it.source}@${it.peerId}" }} " +
					"playSource=${cinema.playSource} moviePeer=${cinema.moviePeerId} host=${cinemaHostId()}")
		}
		binding.stageEmptyBox.visibility = if (waiting) View.VISIBLE else View.GONE
		val title = stageTitle()
		if (stageId == "cinema") {
			binding.stageAvatar.text = ""
			binding.stageAvatar.backgroundTintList = android.content.res.ColorStateList.valueOf(0x33F2B544)
			binding.stageEmpty.text = getString(R.string.cinema_wait)
		} else {
			binding.stageAvatar.text = initialOf(title)
			val key = if (stageId == "local") selfId.ifEmpty { displayName } else stageId
			binding.stageAvatar.backgroundTintList = android.content.res.ColorStateList.valueOf(avatarColor(key))
			binding.stageEmpty.text = if (stageId == "local") "摄像头已关闭" else "对方未开启摄像头"
		}
		binding.stageLabel.text = title
	}

	/** Own camera in a corner window whenever something else is on the stage. */
	private var pipTrack: VideoTrack? = null

	private fun refreshPip() {
		val want = localVideo?.takeIf { camOn() && stageId != "local" }
		if (pipTrack !== want) {
			pipTrack?.removeSink(binding.pip)
			pipTrack = want
			want?.addSink(binding.pip)
		}
		binding.pip.setMirror(useFront)
		binding.pipBox.visibility = if (want != null) View.VISIBLE else View.GONE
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
			Log.d(TAG, "onTrack mid=${info.mid} source=${info.source} peer=${info.peerId} stream=${info.streamId}")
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
			"hostChanged" -> {
				roomHostPeerId = data.optString("hostPeerId")
				if (cinema.active) {
					cinema.hostPeerId = roomHostPeerId
					if (roomHostPeerId.isEmpty()) {
						clearCinema()
						toast("房主已离开，影院结束")
					}
				}
				refreshPeople()
				refreshMode()
			}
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
				if (cinema.active && left.isNotEmpty() && left == cinemaHostId()) {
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
		if (state.isNotEmpty()) toast("通话：$state")
	}

	override fun onDisconnected(reason: String?) {
		if (!leaving) setStatus("连接中断，正在重连…", STATUS_BAD)
	}

	override fun onReconnected() {
		setStatus("已连接", STATUS_OK)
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
			"pause" -> {
				cinema.paused = true
				refreshPeople()
				refreshMode()
				toast("房主已暂停放映")
			}
			"resume" -> {
				cinema.paused = false
				refreshPeople()
				refreshMode()
				toast("房主继续放映")
			}
			"docAt" -> {
				if (!cinema.paused) {
					scheduleDocCursor(payload.optInt("docIndex"), payload.optInt("docLen"))
				}
			}
			"stop" -> {
				cinema.playSource = ""
				cinema.paused = false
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
		val host = payload.optString("hostPeerId").ifEmpty { roomHostPeerId.ifEmpty { from } }
		cinema.hostPeerId = host
		if (host.isNotEmpty()) roomHostPeerId = host
		cinema.playSource = payload.optString("playSource")
		cinema.paused = payload.optBoolean("paused")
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

	private fun pickCinemaVideo(): RemoteTrackInfo? {
		remoteVideos.values.firstOrNull { isCinemaVideo(it) }?.let { return it }
		// 兜底：影院正在播放，但轨道没带 source 标记（或标记丢失）时：
		// 先认房主那一路视频，再退化为“房间里唯一的一路视频”（影院模式下房主只发影院画面）。
		if (!cinema.active || cinema.playSource.isEmpty() || cinema.playSource == "doc") return null
		val host = cinema.moviePeerId.ifEmpty { cinemaHostId() }
		remoteVideos.values.filter { host.isNotEmpty() && it.peerId == host }.singleOrNull()?.let {
			Log.w(TAG, "cinema track unlabelled, using host video mid=${it.mid} stream=${it.streamId}")
			return it
		}
		return remoteVideos.values.singleOrNull()?.also {
			Log.w(TAG, "cinema track unlabelled, using the only remote video mid=${it.mid} peer=${it.peerId}")
		}
	}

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
		cinema.paused = false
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
		pipTrack?.removeSink(binding.pip)
		pipTrack = null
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
		if (::binding.isInitialized) {
			binding.stage.release()
			binding.pip.release()
		}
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
		private const val TAG = "RoomActivity"
		private const val STATUS_PENDING = 0
		private const val STATUS_OK = 1
		private const val STATUS_BAD = 2
		private const val ACCENT_MEETING = 0xFF4C8DFF.toInt()
		private const val ACCENT_CINEMA = 0xFFF2B544.toInt()
	}
}
