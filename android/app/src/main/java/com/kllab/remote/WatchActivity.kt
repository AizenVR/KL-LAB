package com.kllab.remote

import android.app.Activity
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView

/** Tela cheia de um dispositivo: mostra os quadros ao vivo que o servidor entrega. */
class WatchActivity : Activity(), RelayClient.Listener {

    companion object {
        const val EXTRA_ID = "device_id"
        const val EXTRA_NAME = "device_name"
    }

    private lateinit var ivScreen: ImageView
    private lateinit var tvWait: TextView
    private lateinit var tvName: TextView
    private lateinit var tvMeta: TextView

    private var deviceId: String = ""
    private var baseMeta: String = ""

    private val decoderThread = HandlerThread("kl-decode")
    private lateinit var decoder: Handler
    private val lock = Any()
    private var pending: ByteArray? = null
    private var draining = false

    private var frameCount = 0
    private var windowStart = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_watch)

        deviceId = intent.getStringExtra(EXTRA_ID).orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty().ifEmpty { "Android" }

        ivScreen = findViewById(R.id.ivScreen)
        tvWait = findViewById(R.id.tvWait)
        tvName = findViewById(R.id.tvName)
        tvMeta = findViewById(R.id.tvMeta)
        tvName.text = name

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        decoderThread.start()
        decoder = Handler(decoderThread.looper)
    }

    override fun onStart() {
        super.onStart()
        RelayClient.addListener(this)
        RelayClient.watch(deviceId)
        updateMeta()
    }

    override fun onStop() {
        RelayClient.removeListener(this)
        RelayClient.watch(null)
        super.onStop()
    }

    override fun onDestroy() {
        decoderThread.quitSafely()
        super.onDestroy()
    }

    override fun onDevices(devices: List<RelayClient.Device>) {
        updateMeta()
    }

    private fun updateMeta() {
        val device = RelayClient.devices.firstOrNull { it.id == deviceId }
        baseMeta = if (device == null) {
            ""
        } else {
            val parts = ArrayList<String>()
            if (device.battery >= 0) parts.add("${device.battery}%")
            parts.add(networkLabel(device.network))
            parts.add(if (device.online) "online" else "offline")
            parts.joinToString(" · ")
        }
        renderMeta(0f)
    }

    private fun networkLabel(network: String): String = when (network) {
        "wifi" -> getString(R.string.net_wifi)
        "5g" -> "5G"
        "4g" -> "4G"
        "3g" -> "3G"
        "2g" -> "2G"
        "cellular" -> getString(R.string.net_cellular)
        "ethernet" -> getString(R.string.net_ethernet)
        else -> getString(R.string.net_offline)
    }

    private fun renderMeta(fps: Float) {
        val fpsPart = if (fps > 0f) " · ${"%.1f".format(fps)} fps" else ""
        tvMeta.text = baseMeta + fpsPart
    }

    override fun onFrame(jpeg: ByteArray) {
        synchronized(lock) {
            pending = jpeg
            if (draining) return
            draining = true
            decoder.post { drain() }
        }
    }

    private fun drain() {
        while (true) {
            val bytes = synchronized(lock) {
                val next = pending
                pending = null
                if (next == null) draining = false
                next
            } ?: return

            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: continue
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    bitmap.recycle()
                    return@runOnUiThread
                }
                ivScreen.setImageBitmap(bitmap)
                tvWait.visibility = View.GONE

                frameCount++
                val now = SystemClock.elapsedRealtime()
                if (windowStart == 0L) windowStart = now
                val elapsed = now - windowStart
                if (elapsed >= 2000L) {
                    val fps = frameCount * 1000f / elapsed
                    frameCount = 0
                    windowStart = now
                    renderMeta(fps)
                }
            }
        }
    }
}
