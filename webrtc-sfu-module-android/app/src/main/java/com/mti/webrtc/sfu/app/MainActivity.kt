package com.mti.webrtc.sfu.app

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.mti.webrtc.sfu.app.databinding.ActivityMainBinding

/** 首页：只填写服务器、房间和身份。 */
class MainActivity : AppCompatActivity() {

	private lateinit var binding: ActivityMainBinding

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		binding = ActivityMainBinding.inflate(layoutInflater)
		setContentView(binding.root)
		val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
		prefs.getString("url", null)?.let { binding.inputUrl.setText(it) }
		prefs.getString("room", null)?.let { binding.inputRoom.setText(it) }
		prefs.getString("name", null)?.let { binding.inputName.setText(it) }
		prefs.getString("sip", null)?.let { binding.inputSip.setText(it) }
		binding.btnJoin.setOnClickListener { join() }
	}

	private fun join() {
		val url = binding.inputUrl.text?.toString()?.trim().orEmpty()
		val room = binding.inputRoom.text?.toString()?.trim().orEmpty()
		val name = binding.inputName.text?.toString()?.trim().orEmpty()
		val sip = binding.inputSip.text?.toString()?.trim().orEmpty()
		if (url.isEmpty() || room.isEmpty()) {
			Toast.makeText(this, "请填写服务器地址和房间号", Toast.LENGTH_SHORT).show()
			return
		}
		getSharedPreferences(PREFS, MODE_PRIVATE).edit()
			.putString("url", url)
			.putString("room", room)
			.putString("name", name)
			.putString("sip", sip)
			.apply()
		startActivity(Intent(this, RoomActivity::class.java).apply {
			putExtra(RoomActivity.EXTRA_URL, url)
			putExtra(RoomActivity.EXTRA_ROOM, room)
			putExtra(RoomActivity.EXTRA_NAME, name.ifEmpty { "我" })
			putExtra(RoomActivity.EXTRA_SIP, sip)
		})
	}

	companion object {
		private const val PREFS = "sfu"
	}
}
