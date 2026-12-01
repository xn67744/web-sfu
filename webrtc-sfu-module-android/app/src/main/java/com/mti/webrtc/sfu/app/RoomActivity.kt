package com.mti.webrtc.sfu.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mti.webrtc.sfu.app.camera.CameraIntrinsics
import com.mti.webrtc.sfu.app.screen.AppAudioCapture
import com.mti.webrtc.sfu.app.screen.ScreenSharer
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
import org.webrtc.MediaStreamTrack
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
	/** 屏幕共享：采集器、已发布的屏幕轨，以及当前是否处于共享中。 */
	private var screenSharer: ScreenSharer? = null
	private var localScreen: VideoTrack? = null
	private var sharingScreen = false
	/** 应用内音频采集（验证阶段只打日志，不进流）。 */
	private var appAudio: AppAudioCapture? = null
	private var stageTrack: VideoTrack? = null
	private var useFront = true
	private var published = false
	private var leaving = false
	private var userPinned = false
	private var stageId = "local"
	/** Peer id of the 3D sidecar's current 3D track, empty when no reconstruction is running. */
	private var reconPublisher = ""
	private var selfId = ""
	private var displayName = "我"
	private var sipNumber = ""
	private var lastSipPeerId: String? = null
	/** Room host from server: creator by default, or transferred by previous host. */
	private var roomHostPeerId = ""
	private val ui = Handler(Looper.getMainLooper())
	private val remoteVideos = LinkedHashMap<String, RemoteTrackInfo>()
	/** Remote audio tracks: the peer's own mic plus the private translation track we asked for. */
	private val remoteAudios = LinkedHashMap<String, RemoteTrackInfo>()
	/** peerId → the language we told the SFU that peer speaks, plus the caption we got back. */
	private val translations = LinkedHashMap<String, Translation>()
	/** peerId → the row currently in the member sheet, so captions can refresh without rebuilding it. */
	private val rowViews = HashMap<String, View>()
	private val members = LinkedHashMap<String, Member>()
	private var docCursor: Runnable? = null
	private val cinema = Cinema()
	/** Join response `features.translation`: hide the language picker when the SFU has no sidecar. */
	private var translationEnabled = false
	private lateinit var audioManager: AudioManager
	/**
	 * 手机在通话音频模式下默认走听筒，音量很小。会议场景一律先开外放，用户可在「更多」里切回听筒。
	 * 这里存的是期望状态：AudioDeviceModule 启停可能把 AudioManager 的状态改回听筒，需要再刷一次。
	 */
	private var speakerOn = true

	private class Member(val id: String, var name: String, var kind: String)

	private class Translation(val sourceLang: String, val targetLang: String) {
		var caption: String = ""
		var sourceText: String = ""
	}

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

	/** 系统屏幕共享授权。Android 14 起每次共享都必须重新征得同意，不能复用上次的结果。 */
	private val screenLauncher = registerForActivityResult(
		ActivityResultContracts.StartActivityForResult()
	) { result ->
		val data = result.data
		if (result.resultCode != Activity.RESULT_OK || data == null) {
			toast("已取消共享")
			return@registerForActivityResult
		}
		startScreenShare(result.resultCode, data)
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

		audioManager = getSystemService(AudioManager::class.java)
		applySpeaker()
		refreshSpeaker()

		binding.btnMic.setOnClickListener { toggleMic() }
		binding.btnCam.setOnClickListener { toggleCam() }
		binding.btnShareScreen.setOnClickListener { toggleScreenShare() }
		binding.btnSpeaker.setOnClickListener { toggleSpeaker() }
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
		val c = SfuClient(
			SfuOptions(
				url = url,
				room = room,
				name = displayName,
				// Camera intrinsics let the 3D sidecar turn depth into metric points; the SFU stores
				// them on the peer until a host starts reconstruction.
				metadata = cameraIntrinsics()?.let { mapOf("intrinsics" to it) }
			)
		)
		c.addListener(this)
		client = c
		setStatus("正在加入…", STATUS_PENDING)
		refreshMode()
		refreshControls()
		c.connect { result ->
			result.onSuccess {
				setStatus("已连接", STATUS_OK)
				selfId = c.peerId.orEmpty()
				translationEnabled = it.optJSONObject("features")?.optBoolean("translation") == true
				readMembers(it.optJSONObject("room"))
				refreshPeople()
				refreshStage()
				applySpeaker()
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
			// The 3D sidecar is a machine publisher: never show it in the member list.
			if (item.optJSONObject("metadata")?.optString("kind") == "reconstruction") continue
			members[id] = Member(id, item.optString("name").ifEmpty { id }, item.optString("kind"))
		}
	}

	/** Intrinsics at the capture resolution; null until CAMERA permission is granted. */
	private fun cameraIntrinsics(cameraId: String? = null): Map<String, Any>? {
		if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
			return null
		}
		return CameraIntrinsics.read(this, cameraId, CAPTURE_WIDTH, CAPTURE_HEIGHT)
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
			// Default to the back camera: it is what the 3D sidecar reconstructs (sharper, no mirror,
			// wider baseline). The front sensor is only the fallback for single-camera devices.
			val device = enumerator.deviceNames.firstOrNull { !enumerator.isFrontFacing(it) }
				?: enumerator.deviceNames.firstOrNull()
			if (device != null) {
				useFront = enumerator.isFrontFacing(device)
				val capturer = enumerator.createCapturer(device, null)
				if (capturer != null) {
					videoCapturer = capturer
					surfaceHelper = SurfaceTextureHelper.create("CaptureThread", egl!!.eglBaseContext)
					videoSource = factory.createVideoSource(capturer.isScreencast)
					capturer.initialize(surfaceHelper, this, videoSource!!.capturerObserver)
					capturer.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)
					CameraIntrinsics.report(c, cameraIntrinsics(device))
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
			result.onSuccess {
				// 发布后 ADM 才真正 start（切到通话音频模式），这时再确认一次外放。
				applySpeaker()
				refreshStage()
			}
				.onFailure {
					published = false
					toast("打开摄像头失败：${it.message}")
				}
		}
	}

	/**
	 * 共享整个屏幕。授权后由前台服务保活，用户按 Home 去操作别的应用（比如全屏播 bilibili），
	 * 屏幕内容会作为 source=screen 的视频轨发给房间里的所有人。
	 */
	private fun toggleScreenShare() {
		if (sharingScreen) {
			stopScreenShare()
			toast("已停止共享")
			return
		}
		if (client == null) {
			toast("还没连上房间")
			return
		}
		try {
			screenLauncher.launch(ScreenSharer.requestIntent(this))
		} catch (t: Throwable) {
			Log.w(TAG, "screen capture intent failed", t)
			toast("无法发起屏幕共享")
		}
	}

	private fun startScreenShare(resultCode: Int, data: Intent) {
		val c = client ?: return
		// Android 14+ 要求 getMediaProjection 之前 mediaProjection 类型的前台服务已在运行，
		// 而 ScreenCapturerAndroid 是在构造时去取投影的，所以顺序不能反。
		ScreenShareService.start(this) onReady@{ ready ->
			if (!ready) {
				toast("无法启动屏幕共享服务")
				return@onReady
			}
			if (isFinishing || isDestroyed) {
				ScreenShareService.stop(this)
				return@onReady
			}
			val sharer = ScreenSharer(this)
			// 用户从系统状态栏点「停止共享」时，系统会回调这里。
			sharer.onStopped = {
				if (!leaving && sharingScreen) {
					toast("屏幕共享已结束")
					stopScreenShare(notifyPeer = true)
				}
			}
			sharer.start(resultCode, data) { result ->
				result.onSuccess { track ->
					screenSharer = sharer
					localScreen = track
					sharingScreen = true
					refreshControls()
					refreshStage()
					c.publish(listOf<Pair<MediaStreamTrack, String>>(track to "screen")) { pub ->
						if (pub.isFailure) {
							toast("发布屏幕画面失败：${pub.exceptionOrNull()?.message}")
							stopScreenShare(notifyPeer = false)
						}
					}
					toast("已开始共享屏幕，切到其他应用即可演示")
					startAppAudioCapture(sharer.mediaProjection)
				}.onFailure {
					sharer.stop()
					ScreenShareService.stop(this)
					toast("无法采集屏幕：${it.message}")
				}
			}
		}
	}

	/**
	 * 验证用：跟着屏幕共享一起采集其他应用正在播放的声音。
	 * 现在只统计音量写日志；确认设备与目标应用允许回放捕获之后，再接编码和推流。
	 */
	@Suppress("NewApi")
	private fun startAppAudioCapture(projection: android.media.projection.MediaProjection?) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
			Log.w(TAG, "app audio capture needs API 29+, skip")
			return
		}
		if (projection == null) {
			Log.w(TAG, "no media projection, skip app audio capture")
			return
		}
		val capture = AppAudioCapture(projection)
		val started = capture.start()
		Log.i(TAG, "app audio capture start=$started")
		if (started) {
			appAudio = capture
		}
	}

	/**
	 * [notifyPeer] 为 true 时走 unpublish，让服务端真正删掉这一路；
	 * 退出房间时连接马上就要关，直接释放更省事。
	 */
	private fun stopScreenShare(notifyPeer: Boolean = true) {
		val track = localScreen
		val wasSharing = sharingScreen
		localScreen = null
		sharingScreen = false
		if (track != null && notifyPeer && !leaving) {
			client?.unpublish(track) { }
		}
		// 音频采集依赖同一个投影，先停它再收投影。
		appAudio?.stop()
		appAudio = null
		screenSharer?.stop()
		screenSharer = null
		ScreenShareService.stop(this)
		if (wasSharing && ::binding.isInitialized && !isFinishing && !isDestroyed) {
			refreshControls()
			refreshStage()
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
			if (on) videoCapturer?.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS) else videoCapturer?.stopCapture()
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
		binding.btnShareScreen.isActivated = sharingScreen
		binding.btnShareScreen.contentDescription = if (sharingScreen) "停止共享屏幕" else "共享屏幕"
		binding.labelShareScreen.text = if (sharingScreen) "停止共享" else "共享屏幕"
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

	/** 外放 / 听筒。会议里大部分时间要外放，所以默认开，点一下切回听筒。 */
	private fun toggleSpeaker() {
		speakerOn = !speakerOn
		applySpeaker()
		refreshSpeaker()
		toast(if (speakerOn) "已切到外放" else "已切到听筒")
		toggleMenu()
	}

	/**
	 * 通话音频模式下听筒是默认路由，音量很小。AudioDeviceModule 启停、来电、耳机插拔都可能把
	 * AudioManager 改回听筒，所以这里只在状态不一致时重设一次，避免反复重路由造成卡顿。
	 */
	@Suppress("DEPRECATION")
	private fun applySpeaker() {
		try {
			// API 31 起推荐 setCommunicationDevice，但旧接口在各版本仍然有效，
			// 且不会被 WebRTC 的 AudioDeviceModule 抢路由，这里继续用它。
			if (audioManager.isSpeakerphoneOn != speakerOn) {
				audioManager.isSpeakerphoneOn = speakerOn
			}
		} catch (e: Exception) {
			Log.w(TAG, "speakerphone unavailable", e)
		}
	}

	private fun refreshSpeaker() {
		binding.btnSpeaker.text = if (speakerOn) "外放 · 已开" else "外放 · 已关"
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
				// fx/fy differ per lens: re-report so the next reconstruction session gets the right
				// values (a running sidecar session keeps the intrinsics it was started with).
				val enumerator = Camera2Enumerator(this@RoomActivity)
				val id = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) == isFrontFacing }
				client?.let { CameraIntrinsics.report(it, cameraIntrinsics(id)) }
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
		if (open) {
			refreshSpeaker()
			binding.btnSwitchCamera.requestFocus()
		}
	}

	private class Row(val id: String, val name: String, val meta: String, val avatar: String, val color: Int)

	private fun refreshPeople() {
		binding.peopleList.removeAllViews()
		rowViews.clear()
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
			bindTranslate(view, row)
			rowViews[row.id] = view
			binding.peopleList.addView(view)
		}
	}

	/**
	 * 成员行里的翻译下拉。只对远端成员出现：自己、影院、网络流（INGEST）不显示；
	 * SFU 没开翻译（features.translation=false）或正在影院时不显示。
	 */
	private fun bindTranslate(view: View, row: Row) {
		val box = view.findViewById<View>(R.id.personTranslate)
		val spinner = view.findViewById<Spinner>(R.id.personTranslateLang)
		val caption = view.findViewById<TextView>(R.id.personCaption)
		val member = members[row.id]
		val canTranslate = member != null && translationEnabled && !cinema.active && member.kind != "INGEST"
		if (!canTranslate) {
			box.visibility = View.GONE
			caption.visibility = View.GONE
			spinner.setOnItemSelectedListener(null)
			return
		}
		box.visibility = View.VISIBLE
		val adapter = ArrayAdapter(this, R.layout.item_translate_selected, TRANSLATE_LABELS)
		adapter.setDropDownViewResource(R.layout.item_translate_option)
		spinner.adapter = adapter
		val slot = translations[row.id]
		val index = TRANSLATE_LANGS.indexOf(slot?.sourceLang ?: "").coerceAtLeast(0)
		spinner.setSelection(index, false)
		val peerId = row.id
		spinner.setOnItemSelectedListener(object : AdapterView.OnItemSelectedListener {
			override fun onNothingSelected(parent: AdapterView<*>?) {
			}

			override fun onItemSelected(parent: AdapterView<*>?, selected: View?, position: Int, id: Long) {
				val lang = TRANSLATE_LANGS.getOrNull(position) ?: return
				// 重新绑定时 setSelection 也会回调一次，和当前状态一致就不重复发请求。
				if (lang == (translations[peerId]?.sourceLang ?: "")) return
				chooseTranslation(peerId, lang)
			}
		})
		val text = slot?.caption.orEmpty()
		caption.text = text
		caption.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
	}

	/** 字幕是逐句推来的，只改这一行的文本，不重建整个名单。 */
	private fun onTranslationCaption(data: JSONObject) {
		if (cinema.active) return
		val peerId = data.optString("peerId")
		val slot = translations[peerId] ?: return
		slot.caption = data.optString("text")
		slot.sourceText = data.optString("sourceText")
		val view = rowViews[peerId] ?: return
		val caption = view.findViewById<TextView>(R.id.personCaption) ?: return
		caption.text = slot.caption
		caption.visibility = if (slot.caption.isEmpty()) View.GONE else View.VISIBLE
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
			// 对方在共享屏幕时优先显示屏幕轨：那才是他此刻想让大家看的内容。
			else -> remoteVideos.values.firstOrNull { it.peerId == stageId && isScreenVideo(it) }?.track as? VideoTrack
				?: remoteVideos.values.firstOrNull { it.peerId == stageId && !isCinemaVideo(it) }?.track as? VideoTrack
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
			binding.stageEmpty.text = when {
				stageId != "local" -> "对方未开启摄像头"
				sharingScreen -> "正在共享屏幕内容"
				else -> "摄像头已关闭"
			}
		}
		binding.stageLabel.text = title
	}

	/** Own camera in a corner window whenever something else is on the stage. */
	private var pipTrack: VideoTrack? = null

	private fun refreshPip() {
		// 共享屏幕时小窗先显示屏幕本身：共享者能一眼确认采集是真有画面的。
		val screen = localScreen?.takeIf { sharingScreen }
		val want = screen ?: localVideo?.takeIf { camOn() && stageId != "local" }
		if (pipTrack !== want) {
			pipTrack?.removeSink(binding.pip)
			pipTrack = want
			want?.addSink(binding.pip)
		}
		// 屏幕画面不镜像，只有前置摄像头才需要。
		binding.pip.setMirror(want !== screen && useFront)
		binding.pipBox.visibility = if (want != null) View.VISIBLE else View.GONE
	}

	private fun stageTitle(): String = when (stageId) {
		"cinema" -> cinema.movieName.ifEmpty { "影院画面" }
		"local" -> displayName
		reconPublisher -> "3D 重建"
		else -> members[stageId]?.name ?: stageId
	}

	/** The sidecar publishes the rendered scene as a normal peer: pin it, then restore on stop. */
	private fun onReconstructionEvent(data: JSONObject) {
		val publisher = data.optString("publisher")
		val state = data.optString("state")
		if (publisher.isNotEmpty() && state != "stopped" && state != "error") {
			reconPublisher = publisher
			userPinned = true
			stageId = publisher
			refreshStage()
			return
		}
		if (state == "stopped" || state == "error") {
			if (reconPublisher.isNotEmpty() && stageId == reconPublisher) {
				userPinned = false
				stageId = defaultStage()
				refreshStage()
			}
			reconPublisher = ""
		}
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
		if (info.track is VideoTrack) {
			info.track.setEnabled(true)
			Log.d(TAG, "onTrack mid=${info.mid} source=${info.source} peer=${info.peerId} stream=${info.streamId}")
			remoteVideos[info.mid] = info
			refreshStage()
			return
		}
		if (info.track is AudioTrack) {
			Log.d(TAG, "onTrack audio mid=${info.mid} source=${info.source} peer=${info.peerId} stream=${info.streamId}")
			remoteAudios[info.mid] = info
			applyAudioPolicy()
			// 只观看（不发布）的成员，ADM 是靠订阅连接起来的，这里补一次路由。
			applySpeaker()
		}
	}

	override fun onTrackRemoved(info: RemoteTrackInfo) {
		if (info.track is VideoTrack) {
			remoteVideos.remove(info.mid)
			if (stageTrack === info.track) stageTrack = null
			refreshStage()
			return
		}
		if (remoteAudios.remove(info.mid) != null) {
			applyAudioPolicy()
		}
	}

	/**
	 * 一个成员同时最多只有一路声音在响：选了译文就关掉这个人的原声，选回原声就关掉译文。
	 * 影院模式一律原声（进入影院时已把翻译全关掉）。
	 * 远端音频由 JavaAudioDeviceModule 自动混音播放，没有播放总线可摘轨，
	 * 所以用音量 0 静音（setEnabled 一并设置，兼容老版本只认 enabled 的实现）。
	 */
	private fun applyAudioPolicy() {
		for (info in remoteAudios.values) {
			val track = info.track as? AudioTrack ?: continue
			val peer = info.peerId.orEmpty()
			val translated = !cinema.active && translations.containsKey(peer)
			val play = if (isTranslationTrack(info)) translated else !translated
			track.setEnabled(play)
			track.setVolume(if (play) 1.0 else 0.0)
		}
	}

	private fun isTranslationTrack(info: RemoteTrackInfo): Boolean =
		info.source.orEmpty().startsWith("translation")

	/** 成员列表里的「原声 / 对方说中文，听英文 / 对方说英文，听中文」。空串即原声。 */
	private fun chooseTranslation(peerId: String, sourceLang: String) {
		val c = client ?: return
		if (sourceLang.isEmpty()) {
			c.setTranslation(peerId, "off") { result ->
				result.onFailure { toast("恢复原声失败：${it.message}") }
				translations.remove(peerId)
				applyAudioPolicy()
				refreshPeople()
			}
			return
		}
		val targetLang = if (sourceLang == "zh") "en" else "zh"
		c.setTranslation(peerId, sourceLang, targetLang) { result ->
			result.onSuccess {
				translations[peerId] = Translation(sourceLang, targetLang)
			}.onFailure {
				toast("开启翻译失败：${it.message}")
			}
			applyAudioPolicy()
			refreshPeople()
		}
	}

	/** 影院模式不支持翻译：进影院前把所有译文管道拆掉，恢复原声。 */
	private fun clearTranslations() {
		if (translations.isEmpty()) return
		val ids = translations.keys.toList()
		translations.clear()
		for (id in ids) {
			client?.setTranslation(id, "off") { }
		}
		applyAudioPolicy()
	}

	override fun onEvent(method: String, data: JSONObject) {
		when (method) {
			"message" -> onRoomMessage(data)
			"translation" -> onTranslationCaption(data)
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
			"reconstruction" -> onReconstructionEvent(data)
			"peerJoined" -> {
				val id = data.optString("peerId")
				val sidecar = data.optJSONObject("metadata")?.optString("kind") == "reconstruction"
				if (id.isNotEmpty() && id != selfId && !sidecar) {
					members[id] = Member(id, data.optString("name").ifEmpty { id }, data.optString("kind"))
					refreshPeople()
					refreshStage()
				}
			}
			"peerLeft" -> {
				val left = data.optString("peerId")
				members.remove(left)
				if (left.isNotEmpty() && translations.remove(left) != null) {
					applyAudioPolicy()
				}
				if (left.isNotEmpty() && left == reconPublisher) {
					reconPublisher = ""
				}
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
		// 影院一律原声：还没进影院时先把译文管道拆掉。
		if (!cinema.active) clearTranslations()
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

	/** 服务端把屏幕轨的 streamId 标成 peerId-screen，source 也可能是 screen。 */
	private fun isScreenVideo(info: RemoteTrackInfo): Boolean {
		val source = info.source.orEmpty()
		return source.startsWith("screen") || info.streamId.endsWith("-screen")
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
		applyAudioPolicy()
		refreshPeople()
		refreshStage()
	}

	private fun leave() {
		if (leaving) return
		leaving = true
		translations.clear()
		remoteAudios.clear()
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
		// 屏幕轨独立于摄像头，离开房间时一起释放（连接马上要关，不必再走 unpublish）。
		stopScreenShare(notifyPeer = false)
	}

	@Suppress("DEPRECATION")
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
		// 房间页才有外放，退出时交还给系统默认路由，别影响用户其他通话。
		if (::audioManager.isInitialized) {
			try {
				audioManager.isSpeakerphoneOn = false
			} catch (_: Exception) {
			}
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
		private const val CAPTURE_WIDTH = 1280
		private const val CAPTURE_HEIGHT = 720
		private const val CAPTURE_FPS = 30
		/** 翻译下拉的取值与显示文案一一对应；空串是「原声」。 */
		private val TRANSLATE_LANGS: List<String> = listOf("", "zh", "en")
		private val TRANSLATE_LABELS: List<String> = listOf("原声", "对方说中文，听英文", "对方说英文，听中文")
	}
}
