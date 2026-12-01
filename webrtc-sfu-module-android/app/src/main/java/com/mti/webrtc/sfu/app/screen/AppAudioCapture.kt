package com.mti.webrtc.sfu.app.screen

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlin.math.sqrt

/**
 * 采集「其他应用正在播放的声音」（API 29+）。
 *
 * 需要复用屏幕共享的 MediaProjection：系统只允许在投影生效期间做音频回放捕获。
 * 被采集的应用必须允许 `allowAudioPlaybackCapture`（targetSdk ≥ 29 默认允许，DRM 内容永远不允许）。
 *
 * 目前只用来验证设备/应用是否真的能采到声音，[onSamples] 拿到的是 16bit 单声道 PCM，
 * 后续要推流时在这里接编码/上传即可，不影响麦克风那条链路。
 */
@RequiresApi(Build.VERSION_CODES.Q)
class AppAudioCapture(private val projection: MediaProjection) {

	private var record: AudioRecord? = null
	private var thread: Thread? = null

	@Volatile
	private var running = false
	private var frames = 0L

	/** 每次拿到一块 PCM 时回调（采集线程）。 */
	var onSamples: ((ByteArray) -> Unit)? = null

	/** 音量 0..1，用于日志/UI 指示。 */
	var onLevel: ((Float) -> Unit)? = null

	fun start(): Boolean {
		if (running) return true
		val config = try {
			AudioPlaybackCaptureConfiguration.Builder(projection)
				.addMatchingUsage(AudioAttributes.USAGE_MEDIA)
				.addMatchingUsage(AudioAttributes.USAGE_GAME)
				.addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
				.build()
		} catch (t: Throwable) {
			Log.e(TAG, "playback capture config failed", t)
			return false
		}
		val format = AudioFormat.Builder()
			.setEncoding(AudioFormat.ENCODING_PCM_16BIT)
			.setSampleRate(SAMPLE_RATE)
			.setChannelMask(AudioFormat.CHANNEL_IN_MONO)
			.build()
		val minBuffer = AudioRecord.getMinBufferSize(
			SAMPLE_RATE,
			AudioFormat.CHANNEL_IN_MONO,
			AudioFormat.ENCODING_PCM_16BIT
		)
		val bufferBytes = maxOf(minBuffer * 2, CHUNK_BYTES)
		val recorder = try {
			AudioRecord.Builder()
				.setAudioFormat(format)
				.setBufferSizeInBytes(bufferBytes)
				.setAudioPlaybackCaptureConfig(config)
				.build()
		} catch (t: Throwable) {
			Log.e(TAG, "AudioRecord build failed", t)
			return false
		}
		if (recorder.state != AudioRecord.STATE_INITIALIZED) {
			Log.e(TAG, "AudioRecord not initialized, state=${recorder.state}")
			recorder.release()
			return false
		}
		return try {
			recorder.startRecording()
			record = recorder
			running = true
			thread = Thread({ loop(recorder) }, "AppAudioCapture").also { it.start() }
			Log.i(TAG, "app audio capture started ${SAMPLE_RATE}Hz mono")
			true
		} catch (t: Throwable) {
			Log.e(TAG, "startRecording failed", t)
			recorder.release()
			false
		}
	}

	private fun loop(recorder: AudioRecord) {
		val buffer = ByteArray(CHUNK_BYTES)
		while (running) {
			val read = try {
				recorder.read(buffer, 0, buffer.size)
			} catch (t: Throwable) {
				Log.w(TAG, "read failed", t)
				-1
			}
			if (read <= 0) continue
			val chunk = buffer.copyOf(read)
			var sum = 0.0
			var i = 0
			while (i + 1 < read) {
				val sample = (((chunk[i + 1].toInt() shl 8) or (chunk[i].toInt() and 0xFF)).toShort()).toInt()
				sum += sample.toDouble() * sample
				i += 2
			}
			val rms = sqrt(sum / (read / 2).coerceAtLeast(1))
			frames++
			// 每 500ms 打一行：能直接判断「有没有采到」以及「声音大小」。
			if (frames % 5L == 0L) {
				Log.d(TAG, "audio chunk #$frames ${read}B rms=${rms.toInt()}")
			}
			onLevel?.invoke((rms / 32768.0).toFloat())
			onSamples?.invoke(chunk)
		}
	}

	fun stop() {
		running = false
		try {
			thread?.join(400)
		} catch (_: InterruptedException) {
		}
		thread = null
		try {
			record?.stop()
		} catch (t: Throwable) {
			Log.w(TAG, "stop failed", t)
		}
		record?.release()
		record = null
		Log.i(TAG, "app audio capture stopped")
	}

	companion object {
		private const val TAG = "AppAudioCapture"
		const val SAMPLE_RATE = 48000
		/** 100ms 一块，后续推流按这个节奏发。 */
		private const val CHUNK_BYTES = SAMPLE_RATE / 10 * 2
	}
}
