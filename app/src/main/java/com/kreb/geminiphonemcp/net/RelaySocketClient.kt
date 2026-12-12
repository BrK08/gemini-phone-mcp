package com.kreb.geminiphonemcp.net

import android.os.Handler
import android.os.Looper
import com.kreb.geminiphonemcp.security.SecurityConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class PairingResult(
    val ok: Boolean,
    val code: String = "",
    val expiresAt: Long = 0L,
    val error: String = ""
)

class RelaySocketClient(
    private val config: SecurityConfig,
    private val onStateChanged: (state: String) -> Unit,
    private val onCommand: (reqId: String, cmd: String, args: JSONObject) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var shouldRun = false
    @Volatile
    private var currentState = "disconnected"
    private var reconnectDelayMs = 1500L

    private val pingRunnable = object : Runnable {
        override fun run() {
            val ws = webSocket
            if (shouldRun && ws != null && currentState == "connected") {
                ws.send("ping")
                handler.postDelayed(this, 25000L)
            }
        }
    }

    private val reconnectRunnable = Runnable {
        if (shouldRun) openSocket()
    }

    private fun updateState(newState: String) {
        currentState = newState
        onStateChanged(newState)
    }

    fun start() {
        if (shouldRun && webSocket != null && (currentState == "connected" || currentState == "connecting")) {
            onStateChanged(currentState)
            return
        }
        shouldRun = true
        reconnectDelayMs = 1500L
        openSocket()
    }

    fun restart() {
        stop()
        start()
    }

    fun stop() {
        shouldRun = false
        handler.removeCallbacks(pingRunnable)
        handler.removeCallbacks(reconnectRunnable)
        val old = webSocket
        webSocket = null
        try {
            old?.close(1000, "user_stopped")
        } catch (_: Exception) {}
        updateState("disconnected")
    }

    fun sendResponse(reqId: String, payload: JSONObject) {
        val wrapper = JSONObject().apply {
            put("type", "res")
            put("reqId", reqId)
            put("payload", payload)
        }
        webSocket?.send(wrapper.toString())
    }

    private fun openSocket() {
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(pingRunnable)

        val previous = webSocket
        webSocket = null
        if (previous != null) {
            try { previous.close(1000, "reopening") } catch (_: Exception) {}
        }

        updateState("connecting")
        val wsUrl = config.relayUrl
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") + "/ws/device"

        val req = Request.Builder()
            .url(wsUrl)
            .header("Authorization", "Bearer ${config.deviceId}:${config.deviceSecret}")
            .build()

        val createdSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket) {
                    try { ws.close(1000, "stale_socket") } catch (_: Exception) {}
                    return
                }
                reconnectDelayMs = 1500L
                updateState("connected")
                handler.removeCallbacks(pingRunnable)
                handler.postDelayed(pingRunnable, 25000L)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                if (text == "pong" || text == "ping") return
                try {
                    val obj = JSONObject(text)
                    if (obj.optString("type") == "cmd") {
                        val reqId = obj.optString("reqId")
                        val cmd = obj.optString("cmd")
                        val args = obj.optJSONObject("args") ?: JSONObject()
                        if (reqId.isNotBlank() && cmd.isNotBlank()) {
                            onCommand(reqId, cmd, args)
                        }
                    }
                } catch (_: Exception) {}
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                webSocket = null
                if (reason == "replaced_by_new_connection") {
                    scheduleReconnect(3000L)
                } else {
                    scheduleReconnect(null)
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                webSocket = null
                scheduleReconnect(null)
            }
        })
        webSocket = createdSocket
    }

    private fun scheduleReconnect(overrideDelayMs: Long?) {
        handler.removeCallbacks(pingRunnable)
        handler.removeCallbacks(reconnectRunnable)
        if (!shouldRun) {
            updateState("disconnected")
            return
        }
        updateState("reconnecting")
        val delayToUse = overrideDelayMs ?: reconnectDelayMs
        handler.postDelayed(reconnectRunnable, delayToUse)
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(15000L)
    }

    suspend fun createPairingCode(): PairingResult = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("device_id", config.deviceId)
                put("device_secret", config.deviceSecret)
                put("device_name", config.deviceName)
            }
            val req = Request.Builder()
                .url("${config.relayUrl}/api/pair/create")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext PairingResult(false, error = "HTTP ${resp.code}: $body")
                }
                val json = JSONObject(body)
                PairingResult(
                    ok = true,
                    code = json.optString("pairing_code"),
                    expiresAt = json.optLong("expires_at", 0L)
                )
            }
        } catch (e: Exception) {
            PairingResult(false, error = e.message ?: "Bağlantı hatası")
        }
    }

    suspend fun revokeAllSessions(): Boolean = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("device_id", config.deviceId)
                put("device_secret", config.deviceSecret)
            }
            val req = Request.Builder()
                .url("${config.relayUrl}/api/device/revoke")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }
}
