package com.kllab.remote

import android.os.Handler
import android.os.Looper
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Conexão única do app gerador com o servidor do painel (role=viewer).
 * Recebe a lista de dispositivos e os quadros do dispositivo assistido.
 * Vive fora das Activities para sobreviver à troca de telas.
 */
object RelayClient {

    enum class State { IDLE, CONNECTING, CONNECTED, DISCONNECTED }

    data class Device(
        val id: String,
        val name: String,
        val model: String,
        val battery: Int,
        val charging: Boolean,
        val network: String,
        val ip: String,
        val online: Boolean,
    )

    interface Listener {
        fun onConnection(state: State) {}
        fun onDevices(devices: List<Device>) {}
        /** Chamado na thread do OkHttp, não na main. */
        fun onFrame(jpeg: ByteArray) {}
    }

    private const val MAX_RECONNECT_MS = 5000L

    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
    private val listeners = CopyOnWriteArrayList<Listener>()

    private var ws: WebSocket? = null
    private var desiredUrl: String? = null
    private var reconnectAttempt = 0

    @Volatile
    private var watchId: String? = null

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var devices: List<Device> = emptyList()
        private set

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    /** Aceita "host:port", "ws://host:port" ou a URL completa; sem caminho usa /ws. */
    fun buildViewerUrl(base: String, token: String): String? {
        var raw = base.trim()
        if (raw.isEmpty()) return null
        if (!raw.startsWith("ws://") && !raw.startsWith("wss://")) raw = "ws://$raw"
        val secure = raw.startsWith("wss://")
        val asHttp = (if (secure) "https://" else "http://") + raw.substringAfter("://")
        var httpUrl = asHttp.toHttpUrlOrNull() ?: return null
        if (httpUrl.encodedPath == "/") {
            httpUrl = httpUrl.newBuilder().encodedPath("/ws").build()
        }
        val builder = httpUrl.newBuilder().addQueryParameter("role", "viewer")
        if (token.isNotEmpty()) builder.addQueryParameter("token", token)
        val built = builder.build().toString()
        return if (secure) built.replaceFirst("https://", "wss://")
        else built.replaceFirst("http://", "ws://")
    }

    /** Abre a conexão com o painel. Não faz nada se a mesma URL já está ativa. */
    fun connect(base: String, token: String) {
        val url = buildViewerUrl(base, token)
        if (url == null) {
            disconnect()
            return
        }
        if (url == desiredUrl && (ws != null || state == State.CONNECTING)) return
        desiredUrl = url
        reconnectAttempt = 0
        main.removeCallbacks(reconnectRunnable)
        val old = ws
        ws = null
        old?.cancel()
        open()
    }

    fun disconnect() {
        desiredUrl = null
        reconnectAttempt = 0
        main.removeCallbacks(reconnectRunnable)
        val old = ws
        ws = null
        old?.close(1000, null)
        setState(State.IDLE)
    }

    /** null deixa de assistir qualquer dispositivo. */
    fun watch(deviceId: String?) {
        watchId = deviceId
        val socket = ws ?: return
        if (state != State.CONNECTED) return
        val msg = JSONObject().put("type", "watch")
        msg.put("id", deviceId ?: JSONObject.NULL)
        socket.send(msg.toString())
    }

    private fun open() {
        val url = desiredUrl ?: return
        setState(State.CONNECTING)
        ws = client.newWebSocket(Request.Builder().url(url).build(), listener)
    }

    private val reconnectRunnable = Runnable {
        if (desiredUrl != null && ws == null) open()
    }

    private fun scheduleReconnect() {
        if (desiredUrl == null) return
        reconnectAttempt++
        val shift = minOf(reconnectAttempt - 1, 4)
        val delay = minOf(MAX_RECONNECT_MS, 500L shl shift)
        main.removeCallbacks(reconnectRunnable)
        main.postDelayed(reconnectRunnable, delay)
    }

    private fun setState(next: State) {
        state = next
        main.post { for (l in listeners) l.onConnection(next) }
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== ws) return
            reconnectAttempt = 0
            setState(State.CONNECTED)
            watchId?.let { id ->
                webSocket.send(JSONObject().put("type", "watch").put("id", id).toString())
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) return
            val data = try {
                JSONObject(text)
            } catch (e: Exception) {
                return
            }
            if (data.optString("type") != "devices") return
            val parsed = parseDevices(data.optJSONArray("devices"))
            devices = parsed
            main.post { for (l in listeners) l.onDevices(parsed) }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (webSocket !== ws) return
            val jpeg = bytes.toByteArray()
            for (l in listeners) l.onFrame(jpeg)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== ws) return
            ws = null
            setState(State.DISCONNECTED)
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== ws) return
            ws = null
            setState(State.DISCONNECTED)
            scheduleReconnect()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private fun parseDevices(array: JSONArray?): List<Device> {
        if (array == null) return emptyList()
        val out = ArrayList<Device>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isEmpty()) continue
            out.add(
                Device(
                    id = id,
                    name = o.optString("name").ifEmpty { "Android" },
                    model = o.optString("model"),
                    battery = o.optInt("battery", -1),
                    charging = o.optBoolean("charging", false),
                    network = o.optString("network"),
                    ip = o.optString("ip"),
                    online = o.optBoolean("online", false),
                )
            )
        }
        return out
    }
}
