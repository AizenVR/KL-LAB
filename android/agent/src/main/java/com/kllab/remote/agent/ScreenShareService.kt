package com.kllab.remote.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Captura a tela com MediaProjection e transmite JPEGs por WebSocket.
 * Mantém o MediaProjection em um foreground service do tipo mediaProjection.
 */
class ScreenShareService : Service() {

    companion object {
        const val ACTION_STOP = "com.kllab.remote.agent.action.STOP"
        const val EXTRA_URL = "url"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        private const val CHANNEL_ID = "kl_remote"
        private const val NOTIF_ID = 1
        private const val TARGET_FPS = 10
        private const val FRAME_INTERVAL_MS = 1000L / TARGET_FPS
        private const val MAX_WIDTH = 720
        private const val JPEG_QUALITY = 55
        private const val MAX_RECONNECT_MS = 8000L
        private const val INFO_INTERVAL_MS = 20000L

        /**
         * Aceita "host:port", "http://host:port", "ws://host:port" ou a URL completa.
         * Sem caminho, usa /ws. Devolve null se a URL for inválida.
         */
        fun buildWsUrl(base: String, token: String, name: String): String? {
            var raw = base.trim()
            if (raw.isEmpty()) return null
            if (!raw.startsWith("ws://") && !raw.startsWith("wss://")) raw = "ws://$raw"
            val secure = raw.startsWith("wss://")
            val asHttp = (if (secure) "https://" else "http://") + raw.substringAfter("://")
            var httpUrl = asHttp.toHttpUrlOrNull() ?: return null
            if (httpUrl.encodedPath == "/") {
                httpUrl = httpUrl.newBuilder().encodedPath("/ws").build()
            }
            val builder = httpUrl.newBuilder()
                .addQueryParameter("role", "agent")
                .addQueryParameter("name", name)
            if (token.isNotEmpty()) builder.addQueryParameter("token", token)
            val built = builder.build().toString()
            return if (secure) built.replaceFirst("https://", "wss://")
            else built.replaceFirst("http://", "ws://")
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private var reconnectAttempt = 0

    private lateinit var client: OkHttpClient
    private var wsUrl: String = ""
    private var ws: WebSocket? = null

    @Volatile
    private var connected = false

    @Volatile
    private var stopping = false

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var frameHandler: Handler? = null
    private var captureWidth = 0
    private var captureHeight = 0
    private var lastFrameAt = 0L

    private val connectRunnable = Runnable { connect() }

    private val infoRunnable = object : Runnable {
        override fun run() {
            if (stopping) return
            sendInfo()
            mainHandler.postDelayed(this, INFO_INTERVAL_MS)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            if (!stopping) stopSelf()
        }
    }

    private val wsListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            ws = webSocket
            connected = true
            reconnectAttempt = 0
            val hello = payload(includeSize = true).put("type", "hello")
            webSocket.send(hello.toString())
            mainHandler.removeCallbacks(infoRunnable)
            mainHandler.postDelayed(infoRunnable, INFO_INTERVAL_MS)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (ws === webSocket) {
                ws = null
                connected = false
                scheduleReconnect()
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (ws === webSocket) {
                ws = null
                connected = false
                scheduleReconnect()
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    override fun onCreate() {
        super.onCreate()
        client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY // já em execução

        startForegroundCompat()
        val base = intent?.getStringExtra(EXTRA_URL).orEmpty()
        val token = intent?.getStringExtra(EXTRA_TOKEN).orEmpty()
        val built = buildWsUrl(base, token, "${Build.MANUFACTURER} ${Build.MODEL}")
        if (built == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        wsUrl = built
        startCapture(resultCode, resultData)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startCapture(resultCode: Int, resultData: Intent) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val mp = manager.getMediaProjection(resultCode, resultData)
        if (mp == null) {
            stopSelf()
            return
        }
        projection = mp
        mp.registerCallback(projectionCallback, mainHandler)

        val (w, h) = screenSize()
        val density = resources.displayMetrics.densityDpi
        captureWidth = w
        captureHeight = h

        val thread = HandlerThread("kl-capture").also { it.start() }
        handlerThread = thread
        val handler = Handler(thread.looper)
        frameHandler = handler

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> onFrame(r) }, handler)

        virtualDisplay = mp.createVirtualDisplay(
            "kl-remote",
            w,
            h,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
        connect()
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val bounds = getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun onFrame(reader: ImageReader) {
        val image = reader.acquireLatestImage() ?: return
        try {
            val socket = ws ?: return
            if (!connected || !socket.sendQueueIsEmpty()) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameAt < FRAME_INTERVAL_MS) return
            lastFrameAt = now

            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val paddedWidth = rowStride / pixelStride
            if (paddedWidth <= 0 || image.height <= 0) return

            val raw = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            try {
                raw.copyPixelsFromBuffer(plane.buffer)
                val cropped = if (paddedWidth != image.width) {
                    Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
                } else {
                    raw
                }
                try {
                    val targetWidth = min(image.width, MAX_WIDTH)
                    val targetHeight = (image.height.toLong() * targetWidth / image.width).toInt()
                    val scaled = if (targetWidth != cropped.width) {
                        Bitmap.createScaledBitmap(cropped, targetWidth, targetHeight, true)
                    } else {
                        cropped
                    }
                    try {
                        val out = ByteArrayOutputStream(64 * 1024)
                        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                        socket.send(out.toByteArray().toByteString())
                    } finally {
                        if (scaled !== cropped) scaled.recycle()
                    }
                } finally {
                    if (cropped !== raw) cropped.recycle()
                }
            } finally {
                raw.recycle()
            }
        } catch (_: Throwable) {
            // Quadro corrompido ou socket fechando: descarta e segue.
        } finally {
            image.close()
        }
    }

    private fun WebSocket.sendQueueIsEmpty(): Boolean = queueSize() == 0L

    private fun payload(includeSize: Boolean): JSONObject {
        val (battery, charging) = DeviceInfo.battery(this)
        val json = JSONObject()
            .put("id", DeviceInfo.id(this))
            .put("name", DeviceInfo.name)
            .put("model", DeviceInfo.model)
            .put("battery", battery)
            .put("charging", charging)
            .put("network", DeviceInfo.network(this))
        if (includeSize) {
            json.put("width", captureWidth)
                .put("height", captureHeight)
                .put("fps", TARGET_FPS)
        }
        return json
    }

    private fun sendInfo() {
        val socket = ws ?: return
        if (!connected) return
        socket.send(payload(includeSize = false).put("type", "info").toString())
    }

    private fun connect() {
        if (stopping) return
        val request = Request.Builder().url(wsUrl).build()
        ws = client.newWebSocket(request, wsListener)
    }

    private fun scheduleReconnect() {
        if (stopping) return
        reconnectAttempt++
        val delay = min(MAX_RECONNECT_MS, 500L shl min(reconnectAttempt - 1, 4))
        reconnectHandler.removeCallbacks(connectRunnable)
        reconnectHandler.postDelayed(connectRunnable, delay)
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    override fun onDestroy() {
        stopping = true
        reconnectHandler.removeCallbacksAndMessages(null)
        mainHandler.removeCallbacks(infoRunnable)
        connected = false
        val socket = ws
        ws = null
        socket?.close(1000, "encerrado")

        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        projection = null
        handlerThread?.quitSafely()
        handlerThread = null
        frameHandler = null

        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        super.onDestroy()
    }
}
