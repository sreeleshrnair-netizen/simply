package dev.simply.companion

import android.content.ContentResolver
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Talks to the simply server using exactly the same protocol as the
 * browser phone app: POST /api/join {code} -> SSE /api/sse?role=phone
 * in, POST /api/msg out. That means the Android companion pairs with the
 * same PC dashboard session codes — no separate backend.
 */
class RelayClient(
    baseUrlRaw: String,
    private val code: String,
    private val onLog: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onMessage: (JSONObject) -> Unit,
) {
    val baseUrl: String = baseUrlRaw.trim().trimEnd('/')

    @Volatile
    var room: String? = null
        private set

    @Volatile
    private var running = true

    private val sender = Executors.newSingleThreadExecutor()
    private var sseConn: HttpURLConnection? = null

    fun start() {
        Thread { connectLoop() }.apply { isDaemon = true }.start()
        onStatus("connecting…")
    }

    fun stop() {
        running = false
        try { sseConn?.disconnect() } catch (_: Exception) {}
        sender.shutdownNow()
        onStatus("not paired")
    }

    fun send(msg: JSONObject) {
        val r = room ?: return
        sender.execute {
            try {
                val body = JSONObject()
                    .put("room", r)
                    .put("role", "phone")
                    .put("msg", msg)
                    .toString()
                postJson("$baseUrl/api/msg", body)
            } catch (e: Exception) {
                onLog("send failed: ${e.message}")
            }
        }
    }

    /** Stream a picked file to the server; the PC is notified over SSE.
     *  The stream is opened and copied entirely on the upload thread. */
    fun uploadUri(name: String, uri: Uri, resolver: ContentResolver, onDone: (ok: Boolean, message: String) -> Unit) =
        uploadStream(name, "application/octet-stream", onDone) {
            resolver.openInputStream(uri) ?: throw IllegalStateException("could not open $uri")
        }

    /** Upload a file from shared storage (file-browser sends). */
    fun uploadFile(file: java.io.File, onDone: (ok: Boolean, message: String) -> Unit) =
        uploadStream(file.name, "application/octet-stream", onDone) { file.inputStream() }

    /** Upload in-memory bytes (screenshots, photos, voice clips). */
    fun uploadBytes(name: String, bytes: ByteArray, mime: String, onDone: (ok: Boolean, message: String) -> Unit) =
        uploadStream(name, mime, onDone) { java.io.ByteArrayInputStream(bytes) }

    private fun uploadStream(
        name: String,
        mime: String,
        onDone: (ok: Boolean, message: String) -> Unit,
        openInput: () -> java.io.InputStream,
    ) {
        val r = room
        if (r == null) { onDone(false, "not paired"); return }
        Thread {
            try {
                val conn = (URL("$baseUrl/api/upload?room=$r").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    setRequestProperty("X-Filename", URLEncoder.encode(name, "UTF-8"))
                    setRequestProperty("Content-Type", mime)
                    connectTimeout = 15000
                    readTimeout = 120000
                }
                openInput().use { input -> conn.outputStream.use { out -> input.copyTo(out, 16 * 1024) } }
                val text = conn.inputStream.bufferedReader().readText()
                if (conn.responseCode in 200..299) onDone(true, "sent $name to PC ✓ ($text)")
                else onDone(false, "upload failed: HTTP ${conn.responseCode} $text")
            } catch (e: Exception) {
                onDone(false, "upload failed: ${e.message}")
            }
        }.apply { isDaemon = true }.start()
    }

    private fun connectLoop() {
        while (running) {
            try {
                val joined = postJson(
                    "$baseUrl/api/join",
                    JSONObject().put("code", code).toString()
                )
                room = joined.optString("room").ifEmpty { null }
                if (room == null) {
                    onLog("join failed: ${joined.optString("error", "unknown error")}")
                    onStatus("pairing failed — check code/URL")
                    break
                }
                onLog("paired with PC session ✓")
                onStatus("paired ✓ — waiting for PC…")
                readSse(room!!)
            } catch (e: Exception) {
                if (running) {
                    onLog("connection issue: ${e.message} (retrying in 3s)")
                    onStatus("reconnecting…")
                }
            }
            if (running) {
                try { Thread.sleep(3000) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun readSse(roomId: String) {
        val conn = (URL("$baseUrl/api/sse?room=$roomId&role=phone").openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 0 // SSE: block forever, heartbeat keeps it alive
            setRequestProperty("Accept", "text/event-stream")
        }
        sseConn = conn
        val reader = BufferedReader(InputStreamReader(conn.inputStream, "UTF-8"))
        try {
            while (running) {
                val line = reader.readLine() ?: break
                if (line.startsWith("data:")) {
                    try {
                        val msg = JSONObject(line.substring(5).trim())
                        when (msg.optString("type")) {
                            "hello" -> onStatus("paired ✓")
                            "peer" -> if (msg.optString("role") == "pc") {
                                if (msg.optBoolean("online")) onStatus("paired ✓ PC connected")
                                else onStatus("paired ✓ PC offline")
                            }
                        }
                        onMessage(msg)
                    } catch (_: Exception) { /* malformed frame */ }
                }
            }
        } finally {
            try { reader.close() } catch (_: Exception) {}
            try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    private fun postJson(url: String, body: String): JSONObject {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val text = conn.inputStream.bufferedReader().readText()
        return if (text.isBlank()) JSONObject() else JSONObject(text)
    }
}

/** Shared handle so the NotificationListenerService can reach the relay. */
object RelayBus {
    @Volatile
    var client: RelayClient? = null

    fun send(msg: JSONObject) { client?.send(msg) }
}
