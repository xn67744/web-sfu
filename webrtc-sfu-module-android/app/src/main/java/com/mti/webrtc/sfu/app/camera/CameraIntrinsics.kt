package com.mti.webrtc.sfu.app.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import com.mti.webrtc.sfu.sdk.SfuClient
import org.json.JSONObject

/**
 * Camera2 lens intrinsics for the 3D sidecar.
 *
 * The sidecar needs fx/fy/cx/cy at the capture resolution to turn the model's depth maps into
 * metric points. Everything is read from [CameraCharacteristics] without opening the camera, so the
 * values can travel in the join metadata and be refreshed right before publishing.
 */
object CameraIntrinsics {

	private const val TAG = "CameraIntrinsics"

	/**
	 * Focal length plus physical sensor size gives pixels:
	 * `fx = focalMm / sensorWidthMm * captureWidth`, principal point at the image centre.
	 * Returns null when the camera has no permission, no lens info, or no sensor size.
	 */
	fun read(context: Context, cameraId: String?, captureWidth: Int, captureHeight: Int): Map<String, Any>? {
		if (captureWidth <= 0 || captureHeight <= 0) return null
		val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return null
		return try {
			val id = cameraId ?: manager.cameraIdList.firstOrNull() ?: return null
			val characteristics = manager.getCameraCharacteristics(id)
			val focalMm = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
				?.firstOrNull() ?: return null
			val sensor = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
			if (sensor.width <= 0f || sensor.height <= 0f) return null
			mapOf(
				"width" to captureWidth,
				"height" to captureHeight,
				"fx" to round(focalMm / sensor.width * captureWidth),
				"fy" to round(focalMm / sensor.height * captureHeight),
				"cx" to captureWidth / 2.0,
				"cy" to captureHeight / 2.0,
				"focal" to round(focalMm),
				"sensorWidth" to round(sensor.width),
				"sensorHeight" to round(sensor.height)
			)
		} catch (e: Exception) {
			// No CAMERA permission yet or the camera node disappeared: intrinsics are optional.
			Log.w(TAG, "cannot read intrinsics: ${e.message}")
			null
		}
	}

	/** Publishes the values over signalling so the SFU attaches them to this peer. */
	fun report(client: SfuClient, intrinsics: Map<String, Any>?) {
		if (intrinsics == null) return
		client.request("setCameraIntrinsics", JSONObject().put("intrinsics", JSONObject(intrinsics))) { result ->
			result.onFailure { Log.w(TAG, "intrinsics rejected: ${it.message}") }
		}
	}

	private fun round(value: Float): Double = Math.round(value * 1000.0) / 1000.0
}
