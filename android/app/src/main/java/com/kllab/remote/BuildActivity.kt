package com.kllab.remote

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView

/**
 * Gerador de APK: servidor e token viram configuração embutida no agente.
 * Os mesmos campos alimentam a conexão do dashboard com o painel.
 */
class BuildActivity : Activity() {

    companion object {
        const val PREFS = "kl_builder"
        const val KEY_URL = "url"
        const val KEY_TOKEN = "token"
    }

    private lateinit var etUrl: EditText
    private lateinit var etToken: EditText
    private lateinit var tvStatus: TextView
    private lateinit var btnGenerate: TextView
    private lateinit var btnInstall: TextView
    private var generatedUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_build)

        etUrl = findViewById(R.id.etUrl)
        etToken = findViewById(R.id.etToken)
        tvStatus = findViewById(R.id.tvStatus)
        btnGenerate = findViewById(R.id.btnGenerate)
        btnInstall = findViewById(R.id.btnInstall)

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        etUrl.setText(prefs.getString(KEY_URL, null) ?: BuildConfig.DEFAULT_SERVER)
        etToken.setText(prefs.getString(KEY_TOKEN, null) ?: BuildConfig.DEFAULT_TOKEN)

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }
        btnGenerate.setOnClickListener { generate() }
        btnInstall.setOnClickListener { openInstaller() }
    }

    private fun generate() {
        val server = etUrl.text.toString().trim()
        val token = etToken.text.toString().trim()
        if (server.isEmpty()) {
            tvStatus.text = getString(R.string.status_need_url)
            return
        }
        if (RelayClient.buildViewerUrl(server, token) == null) {
            tvStatus.text = getString(R.string.status_bad_url)
            return
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_URL, server)
            .putString(KEY_TOKEN, token)
            .apply()

        generatedUri = null
        btnInstall.visibility = View.GONE
        btnGenerate.isEnabled = false
        tvStatus.text = getString(R.string.status_generating)

        Thread {
            try {
                val result = ApkGenerator.generate(applicationContext, server, token)
                runOnUiThread {
                    generatedUri = result.uri
                    btnGenerate.isEnabled = true
                    btnInstall.visibility = View.VISIBLE
                    tvStatus.text = getString(R.string.status_done, result.name)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    btnGenerate.isEnabled = true
                    tvStatus.text = getString(R.string.status_failed, e.message ?: e.javaClass.simpleName)
                }
            }
        }.start()
    }

    private fun openInstaller() {
        val uri = generatedUri ?: return
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, ApkGenerator.APK_MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            tvStatus.text = getString(R.string.status_no_installer)
        }
    }
}
