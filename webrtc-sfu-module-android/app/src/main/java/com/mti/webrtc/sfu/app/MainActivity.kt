package com.mti.webrtc.sfu.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.mti.webrtc.sfu.app.databinding.ActivityMainBinding
import com.mti.webrtc.sfu.sdk.RemoteTrackInfo
import com.mti.webrtc.sfu.sdk.SfuClient
import com.mti.webrtc.sfu.sdk.SfuOptions
import com.mti.webrtc.sfu.sdk.WebRtcFactory
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

class MainActivity : AppCompatActivity(), SfuClient.Listener {

	private lateinit var binding: ActivityMainBinding
	private var client: SfuClient? = null
	private var egl: EglBase? = null
	private var videoCapturer: VideoCapturer? = null
	private var videoSource: VideoSource? = null
	private var audioSource: AudioSource? = null
	private var localVideo: VideoTrack? = null
	private var localAudio: AudioTrack? = null
	private var lastSipPeerId: String? = null
	private var surfaceHelper: SurfaceTextureHelper? = null

	private val permissionLauncher = registerForActivityResult(
		ActivityResultContracts.RequestMultiplePermissions()
	) { grants ->
		if (grants.values.all { it }) {
			doPublish()
		} else {
			toast("Camera/mic permission denied")
		}
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		binding = ActivityMainBinding.inflate(layoutInflater)
		setContentView(binding.root)

		WebRtcFactory.init(this)
		egl = WebRtcFactory.eglBase
		binding.localRenderer.init(egl!!.eglBaseContext, null)
		binding.remoteRenderer.init(egl!!.eglBaseContext, null)
		binding.localRenderer.setMirror(true)

		binding.btnJoin.setOnClickListener { join() }
		binding.btnLeave.setOnClickListener { leave() }
		binding.btnPublish.setOnClickListener { ensurePermsAndPublish() }
		binding.btnSipCall.setOnClickListener { sipCall() }
		binding.btnSipHangup.setOnClickListener { sipHangup() }
	}

	private fun join() {
		leaveInternal()
		val url = binding.inputUrl.text?.toString()?.trim().orEmpty()
		val room = binding.inputRoom.text?.toString()?.trim().orEmpty()
		val name = binding.inputName.text?.toString()?.trim().orEmpty()
		if (url.isEmpty() || room.isEmpty()) {
			toast("URL and room required")
			return
		}
		val c = SfuClient(
			SfuOptions(
				url = url,
				room = room,
				name = name.ifEmpty { null },
			)
		)
		c.addListener(this)
		client = c
		setStatus("Connecting…")
		c.connect { result ->
			result.onSuccess {
				setStatus("Joined as ${c.peerId}\n${it.toString().take(400)}")
			}.onFailure {
				setStatus("Join failed: ${it.message}")
			}
		}
	}

	private fun leave() {
		leaveInternal()
		setStatus("Left")
	}

	private fun leaveInternal() {
		stopCapture()
		client?.removeListener(this)
		client?.leave { }
		client = null
		lastSipPeerId = null
		binding.remoteRenderer.clearImage()
	}

	private fun ensurePermsAndPublish() {
		val need = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
			.filter {
				ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
			}
		if (need.isNotEmpty()) {
			permissionLauncher.launch(need.toTypedArray())
		} else {
			doPublish()
		}
	}

	private fun doPublish() {
		val c = client
		if (c == null) {
			toast("Join a room first")
			return
		}
		stopCapture()
		val factory = WebRtcFactory.factory
		val enumerator = Camera2Enumerator(this)
		val device = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
			?: enumerator.deviceNames.firstOrNull()
		if (device == null) {
			toast("No camera")
			return
		}
		val capturer = enumerator.createCapturer(device, null)
			?: run {
				toast("Cannot open camera")
				return
			}
		videoCapturer = capturer
		surfaceHelper = SurfaceTextureHelper.create("CaptureThread", egl!!.eglBaseContext)
		videoSource = factory.createVideoSource(capturer.isScreencast)
		capturer.initialize(surfaceHelper, this, videoSource!!.capturerObserver)
		capturer.startCapture(640, 480, 30)
		localVideo = factory.createVideoTrack("video0", videoSource).also {
			it.addSink(binding.localRenderer)
			it.setEnabled(true)
		}
		audioSource = factory.createAudioSource(MediaConstraints())
		localAudio = factory.createAudioTrack("audio0", audioSource).also { it.setEnabled(true) }

		val tracks = listOf(
			localAudio!! to "mic",
			localVideo!! to "camera",
		)
		c.publish(tracks) { result ->
			result.onSuccess { setStatus("${binding.txtStatus.text}\nPublished A/V") }
				.onFailure { setStatus("Publish failed: ${it.message}") }
		}
	}

	private fun sipCall() {
		val c = client
		if (c == null) {
			toast("Join a room first")
			return
		}
		val number = binding.inputSip.text?.toString()?.trim().orEmpty()
		if (number.isEmpty()) {
			toast("Enter SIP number")
			return
		}
		c.sipCall(number, follow = "me") { result ->
			result.onSuccess {
				lastSipPeerId = it?.optString("peerId")?.takeIf { id -> id.isNotEmpty() }
				setStatus("sipCall ok peerId=$lastSipPeerId\n$it")
			}.onFailure {
				setStatus("sipCall failed: ${it.message}")
			}
		}
	}

	private fun sipHangup() {
		val c = client
		val id = lastSipPeerId
		if (c == null || id.isNullOrEmpty()) {
			toast("No SIP peer to hang up")
			return
		}
		c.sipHangup(id) { result ->
			result.onSuccess { setStatus("sipHangup ok") }
				.onFailure { setStatus("sipHangup failed: ${it.message}") }
		}
	}

	override fun onTrack(info: RemoteTrackInfo) {
		val track = info.track
		if (track is VideoTrack) {
			track.addSink(binding.remoteRenderer)
			setStatus("${binding.txtStatus.text}\nRemote video mid=${info.mid} peer=${info.peerId}")
		} else {
			track.setEnabled(true)
			setStatus("${binding.txtStatus.text}\nRemote audio mid=${info.mid}")
		}
	}

	override fun onTrackRemoved(info: RemoteTrackInfo) {
		val track = info.track
		if (track is VideoTrack) {
			track.removeSink(binding.remoteRenderer)
		}
	}

	override fun onSipState(data: JSONObject) {
		val peer = data.optString("peerId")
		if (peer.isNotEmpty()) lastSipPeerId = peer
		setStatus("sipState: $data")
	}

	override fun onJoined(info: JSONObject) {
		setStatus("joined: peerId=${info.optString("peerId")}")
	}

	override fun onDisconnected() {
		setStatus("disconnected (will reconnect if enabled)")
	}

	override fun onKicked(data: JSONObject) {
		setStatus("kicked: $data")
		leaveInternal()
	}

	private fun stopCapture() {
		try {
			videoCapturer?.stopCapture()
		} catch (_: Exception) {
		}
		videoCapturer?.dispose()
		videoCapturer = null
		localVideo?.removeSink(binding.localRenderer)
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
		binding.localRenderer.clearImage()
	}

	override fun onDestroy() {
		leaveInternal()
		binding.localRenderer.release()
		binding.remoteRenderer.release()
		super.onDestroy()
	}

	private fun setStatus(text: String) {
		runOnUiThread { binding.txtStatus.text = text }
	}

	private fun toast(msg: String) {
		Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
	}
}
