package com.mti.webrtc.sfu.app.arcore

import android.util.Log
import com.google.ar.core.Pose
import com.mti.webrtc.sfu.sdk.SfuClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * Streams ARCore camera poses to the SFU at ~10 Hz.
 *
 * The ARCore capture loop calls [report] from its GL thread after `Session.update()`; this class
 * only throttles and forwards the values over the existing signalling socket. Pose alignment across
 * cameras stays a server-side concern, so nothing here touches the camera or the encoder.
 */
class PoseReporter(private val client: SfuClient, private val intervalMs: Long = 100L) {

	private var lastSentNs = Long.MIN_VALUE

	fun report(pose: Pose, timestampNs: Long) {
		if (lastSentNs != Long.MIN_VALUE && timestampNs - lastSentNs < intervalMs * 1_000_000L) {
			return
		}
		lastSentNs = timestampNs
		val payload = JSONObject()
			.put("timestampNs", timestampNs)
			.put(
				"q",
				JSONArray()
					.put(pose.qx().toDouble())
					.put(pose.qy().toDouble())
					.put(pose.qz().toDouble())
					.put(pose.qw().toDouble())
			)
			.put(
				"p",
				JSONArray()
					.put(pose.tx().toDouble())
					.put(pose.ty().toDouble())
					.put(pose.tz().toDouble())
			)
		client.request("setReconstructionPose", JSONObject().put("pose", payload)) { result ->
			result.onFailure { Log.w(TAG, "pose rejected: ${it.message}") }
		}
	}

	/** Call when a new ARCore session starts so the first pose is sent immediately. */
	fun reset() {
		lastSentNs = Long.MIN_VALUE
	}

	private companion object {
		const val TAG = "PoseReporter"
	}
}
