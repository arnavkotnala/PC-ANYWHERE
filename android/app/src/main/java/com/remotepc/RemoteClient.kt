package com.remotepc

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Connection to the relay, as the viewer side of the session.
 *
 * Everything the relay sees is either a cleartext control JSON (join/presence)
 * or an opaque encrypted blob. Decryption happens here; the key never leaves
 * the device.
 */
class RemoteClient(
    serverUrl: String,
    pairingKey: String,
    private val listener: Listener
) {
    interface Listener {
        fun onStatus(text: String, connected: Boolean)
        fun onFrame(frame: Proto.Frame)
        fun onInfo(json: String)
        fun onFatal(message: String)
    }

    private val key = Proto.keyFromString(pairingKey)
    private val room = Proto.roomId(key)
    private val crypto = Proto.Crypto(key)
    private val url = toWsUrl(serverUrl)
    private val httpBase = toHttpUrl(serverUrl)
    private val main = Handler(Looper.getMainLooper())

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)   // a streaming socket is never "idle too long"
        .pingInterval(25, TimeUnit.SECONDS)      // keeps mobile NAT bindings alive
        .retryOnConnectionFailure(true)
        .build()

    private var ws: WebSocket? = null
    @Volatile private var closedByUs = false
    @Volatile private var reconnectDelayMs = 1000L
    @Volatile var agentOnline = false; private set

    companion object {
        fun toWsUrl(s: String): String {
            var u = s.trim().trimEnd('/')
            u = when {
                u.startsWith("http://") -> "ws://" + u.substring(7)
                u.startsWith("https://") -> "wss://" + u.substring(8)
                u.startsWith("ws://") || u.startsWith("wss://") -> u
                else -> "wss://$u"
            }
            return u
        }

        fun toHttpUrl(s: String): String {
            val u = toWsUrl(s)
            return if (u.startsWith("wss://")) "https://" + u.substring(6)
            else "http://" + u.substring(5)
        }
    }

    /**
     * Render's free tier stops the service after ~15 minutes idle and a cold
     * start takes the better part of a minute. Poking /health first (and saying
     * so) turns "the app is broken" into "the server is waking up".
     */
    fun connect() {
        closedByUs = false
        Thread {
            listener.postStatus("Waking server...", false)
            var awake = false
            for (attempt in 0 until 8) {
                if (closedByUs) return@Thread
                try {
                    val req = Request.Builder().url("$httpBase/health").build()
                    http.newCall(req).execute().use { r: Response ->
                        if (r.isSuccessful) awake = true
                    }
                } catch (_: Exception) { }
                if (awake) break
                listener.postStatus("Waking server... (${attempt + 1}/8)", false)
                try { Thread.sleep(5000) } catch (_: InterruptedException) { return@Thread }
            }
            if (closedByUs) return@Thread
            if (!awake) {
                listener.postStatus("Server not reachable - retrying", false)
            }
            openSocket()
        }.start()
    }

    private fun openSocket() {
        if (closedByUs) return
        listener.postStatus("Connecting...", false)
        val req = Request.Builder().url(url).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectDelayMs = 1000L
                webSocket.send(
                    JSONObject()
                        .put("t", "join").put("role", "viewer").put("room", room)
                        .toString()
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val o = JSONObject(text)
                    when (o.optString("t")) {
                        "joined" -> {
                            agentOnline = o.optBoolean("agentOnline", false)
                            listener.postStatus(
                                if (agentOnline) "Connected" else "Waiting for PC...",
                                agentOnline
                            )
                        }
                        "agent_online" -> {
                            agentOnline = true
                            listener.postStatus("Connected", true)
                            send(Proto.refresh())
                        }
                        "agent_offline" -> {
                            agentOnline = false
                            listener.postStatus("PC offline - is the agent running?", false)
                        }
                        "error" -> listener.postFatal(o.optString("msg", "relay error"))
                    }
                } catch (_: Exception) { }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val plain = try {
                    crypto.decrypt(bytes.toByteArray())
                } catch (_: Exception) {
                    // Only a wrong pairing key can cause this, and retrying
                    // forever would just spin, so fail loudly once.
                    listener.postFatal("Wrong pairing key for this PC.")
                    closedByUs = true
                    webSocket.close(1000, "bad key")
                    return
                }
                when (val msg = Proto.decode(plain)) {
                    is Proto.Frame -> {
                        listener.onFrameAsync(msg)
                        send(Proto.ack(msg.seq))
                    }
                    is String -> main.post { listener.onInfo(msg) }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                agentOnline = false
                if (closedByUs) return
                listener.postStatus("Reconnecting... (${t.message ?: "lost"})", false)
                scheduleReconnect()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                agentOnline = false
                if (closedByUs) return
                listener.postStatus("Reconnecting...", false)
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        val delay = reconnectDelayMs
        reconnectDelayMs = (delay * 2).coerceAtMost(20000L)
        main.postDelayed({ if (!closedByUs) openSocket() }, delay)
    }

    fun send(plain: ByteArray) {
        val sock = ws ?: return
        try {
            sock.send(crypto.encrypt(plain).toByteString())
        } catch (_: Exception) { }
    }

    fun close() {
        closedByUs = true
        try { ws?.close(1000, "bye") } catch (_: Exception) { }
        ws = null
    }

    // Small helpers so callers never have to think about which thread they are on.
    private fun Listener.postStatus(s: String, c: Boolean) = main.post { onStatus(s, c) }
    private fun Listener.postFatal(s: String) = main.post { onFatal(s) }

    /**
     * Frames are decoded and blitted on the socket thread on purpose: JPEG
     * decode of a full keyframe is tens of milliseconds and would visibly
     * stutter the UI if it ran on the main looper.
     */
    private fun Listener.onFrameAsync(f: Proto.Frame) = onFrame(f)
}
