package com.kllab.remote.agent

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import org.json.JSONObject

/**
 * Agente gerado pelo builder KL Remote.
 * Lê o servidor/token embutidos em assets/kl_config.json e pede a captura
 * de tela já na abertura; ao aceitar, a transmissão começa sozinha.
 */
class MainActivity : Activity() {

    private lateinit var tvStatus: TextView
    private lateinit var btnStart: Button
    private lateinit var projectionManager: MediaProjectionManager
    private var server: String = ""
    private var token: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        tvStatus = findViewById(R.id.tvStatus)
        btnStart = findViewById(R.id.btnStart)
        projectionManager = getSystemService(MediaProjectionManager::class.java)

        btnStart.setOnClickListener { requestConsent() }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            startService(Intent(this, ScreenShareService::class.java).setAction(ScreenShareService.ACTION_STOP))
            tvStatus.text = getString(R.string.status_stopped)
        }

        if (!loadConfig()) {
            btnStart.isEnabled = false
            tvStatus.text = getString(R.string.status_unconfigured)
            return
        }
        requestConsent()
    }

    private fun loadConfig(): Boolean {
        val raw = try {
            assets.open(CONFIG_ASSET).use { it.readBytes().toString(Charsets.UTF_8) }.trim()
        } catch (e: Exception) {
            Log.w(TAG, "config ausente", e)
            return false
        }
        if (!raw.startsWith(CONFIG_MAGIC)) return false
        return try {
            val json = JSONObject(raw.removePrefix(CONFIG_MAGIC).trim())
            server = json.optString("server").trim()
            token = json.optString("token").trim()
            server.isNotEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "config invalida", e)
            false
        }
    }

    private fun requestConsent() {
        tvStatus.text = getString(R.string.status_waiting_consent)
        startActivityForResult(projectionManager.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    @Deprecated("ActivityResult API exigiria AndroidX; mantemos Activity pura.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECTION) return
        if (resultCode != RESULT_OK || data == null) {
            tvStatus.text = getString(R.string.status_denied)
            return
        }
        val service = Intent(this, ScreenShareService::class.java)
            .putExtra(ScreenShareService.EXTRA_URL, server)
            .putExtra(ScreenShareService.EXTRA_TOKEN, token)
            .putExtra(ScreenShareService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(ScreenShareService.EXTRA_RESULT_DATA, data)
        startForegroundService(service)
        tvStatus.text = getString(R.string.status_transmitting, server)
    }

    companion object {
        const val CONFIG_ASSET = "kl_config.json"
        const val CONFIG_MAGIC = "KL-CFG-V1-"
        private const val TAG = "KlAgent"
        private const val REQ_PROJECTION = 1001
    }
}
