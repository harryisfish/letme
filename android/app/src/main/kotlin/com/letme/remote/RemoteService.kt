package com.letme.remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class RemoteService : android.app.Service() {

    companion object {
        private const val TAG = "LetMe"
        private const val CHANNEL_ID = "letme_service"
        private const val NOTIFICATION_ID = 1

        @Volatile var isRunning = false
        var mediaProjectionResultCode = 0
        var mediaProjectionData: Intent? = null
    }

    private var ws: WebSocket? = null
    private var client: OkHttpClient? = null
    private lateinit var executor: CommandExecutor
    private var serverUrl = ""
    private var token = ""
    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaProjection: MediaProjection? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        executor = CommandExecutor(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serverUrl = intent?.getStringExtra("server_url") ?: return START_NOT_STICKY
        token = intent.getStringExtra("token") ?: return START_NOT_STICKY

        // Start foreground with appropriate type
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                buildNotification("Connecting..."),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, buildNotification("Connecting..."))
        }

        isRunning = true

        // Create MediaProjection if consent was given
        initMediaProjection()

        acquireWakeLock()
        connectWebSocket()

        return START_STICKY
    }

    private fun initMediaProjection() {
        val data = mediaProjectionData ?: return
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpm.getMediaProjection(mediaProjectionResultCode, data)
            executor.mediaProjection = mediaProjection
            Log.i(TAG, "MediaProjection initialized")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to init MediaProjection: ${e.message}")
        }
    }

    private fun connectWebSocket() {
        client?.dispatcher?.cancelAll()
        client = OkHttpClient.Builder()
            .pingInterval(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder().url(serverUrl).build()
        ws = client!!.newWebSocket(request, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "Connected to relay")
                webSocket.send(JSONObject().apply {
                    put("type", "auth")
                    put("token", token)
                    put("role", "phone")
                }.toString())
                updateNotification("Connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.e(TAG, "WebSocket failed: ${t.message}")
                updateNotification("Disconnected")
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.i(TAG, "WebSocket closed")
                updateNotification("Disconnected")
                scheduleReconnect()
            }
        })
    }

    private fun handleMessage(webSocket: WebSocket, text: String) {
        try {
            val msg = JSONObject(text)

            // Auth response
            val type = msg.optString("type")
            if (type == "auth_ok") {
                Log.i(TAG, "Authenticated")
                return
            }
            if (type == "error") {
                Log.e(TAG, "Server: ${msg.optString("message")}")
                return
            }

            val cmd = msg.optString("cmd")
            if (cmd.isEmpty()) return

            val result = executor.execute(cmd, msg)
            webSocket.send(result.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Handle error", e)
            webSocket.send(JSONObject().apply {
                put("type", "error")
                put("message", e.message ?: "unknown error")
            }.toString())
        }
    }

    private fun scheduleReconnect() {
        android.os.Handler(mainLooper).postDelayed({
            if (isRunning) connectWebSocket()
        }, 5000)
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "letme:ws").apply {
            acquire()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "LetMe Remote",
            NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Keeps remote control running" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LetMe")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(status: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(status))
    }

    override fun onDestroy() {
        isRunning = false
        ws?.close(1000, "stopped")
        client?.dispatcher?.cancelAll()
        mediaProjection?.stop()
        mediaProjection = null
        executor.mediaProjection = null
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
