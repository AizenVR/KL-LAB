package com.kllab.remote

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.ListView
import android.widget.TextView

/**
 * Dashboard: lista todos os dispositivos conhecidos com status, bateria, rede e IP.
 * Toque no dispositivo abre a tela ao vivo. Ícone no topo abre o gerador de APK.
 */
class DashboardActivity : Activity(), RelayClient.Listener {

    private lateinit var adapter: DeviceAdapter
    private lateinit var tvConn: TextView
    private lateinit var emptyBox: View
    private lateinit var tvEmpty: TextView
    private lateinit var btnEmptyAction: TextView
    private var server: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_dashboard)

        tvConn = findViewById(R.id.tvConn)
        emptyBox = findViewById(R.id.emptyBox)
        tvEmpty = findViewById(R.id.tvEmpty)
        btnEmptyAction = findViewById(R.id.btnEmptyAction)

        adapter = DeviceAdapter(this)
        val list = findViewById<ListView>(R.id.lvDevices)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            val device = adapter.getItem(position)
            startActivity(
                Intent(this, WatchActivity::class.java)
                    .putExtra(WatchActivity.EXTRA_ID, device.id)
                    .putExtra(WatchActivity.EXTRA_NAME, device.name)
            )
        }

        val btnBuild = findViewById<ImageButton>(R.id.btnBuild)
        btnBuild.setOnClickListener { openBuild() }
        btnEmptyAction.setOnClickListener { openBuild() }
    }

    private fun openBuild() {
        startActivity(Intent(this, BuildActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        val prefs = getSharedPreferences(BuildActivity.PREFS, MODE_PRIVATE)
        server = prefs.getString(BuildActivity.KEY_URL, null).orEmpty().trim()
            .ifEmpty { BuildConfig.DEFAULT_SERVER.trim() }
        val token = prefs.getString(BuildActivity.KEY_TOKEN, null).orEmpty().trim()
            .ifEmpty { BuildConfig.DEFAULT_TOKEN.trim() }

        RelayClient.addListener(this)
        RelayClient.watch(null)
        if (server.isEmpty()) {
            RelayClient.disconnect()
        } else {
            RelayClient.connect(server, token)
        }
        adapter.submit(RelayClient.devices)
        render(RelayClient.state)
    }

    override fun onPause() {
        RelayClient.removeListener(this)
        super.onPause()
    }

    override fun onConnection(state: RelayClient.State) {
        render(state)
    }

    override fun onDevices(devices: List<RelayClient.Device>) {
        adapter.submit(devices)
        render(RelayClient.state)
    }

    private fun render(state: RelayClient.State) {
        val devices = RelayClient.devices
        val online = devices.count { it.online }
        tvConn.text = when (state) {
            RelayClient.State.CONNECTED ->
                getString(R.string.conn_online, online, devices.size, server)
            RelayClient.State.CONNECTING ->
                getString(R.string.conn_connecting, server)
            RelayClient.State.DISCONNECTED ->
                getString(R.string.conn_disconnected, server)
            RelayClient.State.IDLE ->
                getString(R.string.conn_no_server)
        }

        val connected = state == RelayClient.State.CONNECTED
        val showEmpty = !connected || devices.isEmpty()
        emptyBox.visibility = if (showEmpty) View.VISIBLE else View.GONE
        if (showEmpty) {
            when {
                server.isEmpty() -> tvEmpty.text = getString(R.string.empty_no_server)
                !connected -> tvEmpty.text = getString(R.string.empty_disconnected, server)
                else -> tvEmpty.text = getString(R.string.empty_no_devices)
            }
            btnEmptyAction.visibility = if (connected) View.GONE else View.VISIBLE
        }
    }
}
