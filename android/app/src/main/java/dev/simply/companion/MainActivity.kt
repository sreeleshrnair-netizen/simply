package dev.simply.companion

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * simply companion (Phase 2): native Android app pairing with the same
 * PC dashboard as the browser phone app, but with deeper, permission-gated
 * access: notifications mirror, SMS, call log, contacts, location,
 * clipboard, installed apps and file uploads.
 *
 * You stay in control: nothing is read or sent until you tap Connect,
 * grant the Android permission prompt, and (for notifications) enable
 * notification access in Settings.
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private lateinit var serverInput: EditText
    private lateinit var codeInput: EditText
    private lateinit var connectBtn: Button
    private lateinit var trustedCheck: CheckBox
    private lateinit var accessStatusView: TextView
    private lateinit var filePathView: TextView
    private lateinit var fileListView: ListView

    private var client: RelayClient? = null
    private var watchingLocation = false
    private var locManager: LocationManager? = null
    private val handler = Handler(Looper.getMainLooper())

    /** Trusted mode: once paired, PC requests run without re-asking on the
     *  phone (Android permissions granted once stay granted until revoked).
     *  Turn it off to get a local confirm dialog for sensitive requests. */
    private var trustedMode = true
    private var permRequestedThisConn = false
    private var pendingRetry: (() -> Unit)? = null

    // Screen capture (MediaProjection) — system consent once per session.
    private var mediaProjection: MediaProjection? = null
    private var screenReader: ImageReader? = null
    private var pendingScreenshot = false

    // File browser (shared storage, needs All-files access).
    private var currentDir: File = Environment.getExternalStorageDirectory()
    private var browserEntries: List<File?> = emptyList()

    private val watchListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            sendLocation(location)
        }
        override fun onProviderDisabled(provider: String) {}
        override fun onProviderEnabled(provider: String) {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        createAlertChannel()
        loadSaved()
        log("Enter your PC server URL + the 6-digit code, then tap Connect.")
        log("Tip: run the server on your PC (npm start), or deploy it (README) for access from anywhere.")
    }

    // ------------------------------------------------------------------ UI --
    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun section(title: String): TextView {
        val t = TextView(this)
        t.text = title
        t.textSize = 15f
        t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
        t.setPadding(0, dp(18), 0, dp(6))
        return t
    }

    private fun btn(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setPadding(dp(10), dp(10), dp(10), dp(10))
        b.setOnClickListener { onClick() }
        return b
    }

    private fun field(hint: String, numeric: Boolean = false): EditText {
        val e = EditText(this)
        e.hint = hint
        e.isSingleLine = true
        if (numeric) e.inputType = android.text.InputType.TYPE_CLASS_NUMBER
        return e
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        val title = TextView(this).apply {
            text = "simply companion"
            textSize = 24f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        root.addView(title)
        root.addView(TextView(this).apply {
            text = "Pairs with your PC dashboard. You approve every permission."
            setTextColor(0xFF8A94A6.toInt())
        })

        statusView = TextView(this).apply {
            text = "not paired"
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(4))
        }
        root.addView(statusView)

        serverInput = field("Server URL — e.g. http://192.168.1.39:3000 or https://…")
        codeInput = field("6-digit code from PC dashboard", numeric = true)
        root.addView(serverInput)
        root.addView(codeInput)

        connectBtn = btn("Connect to PC") { toggleConnection() }
        root.addView(connectBtn)

        trustedCheck = CheckBox(this).apply {
            text = "Trusted mode: after pairing, my PC can access without asking again"
            isChecked = true
            setPadding(0, dp(8), 0, 0)
            setOnCheckedChangeListener { _, checked ->
                trustedMode = checked
                getSharedPreferences("simply", Context.MODE_PRIVATE).edit()
                    .putBoolean("trusted", checked).apply()
                log(if (checked) "Trusted mode ON — PC requests run automatically (permissions already granted stay granted)."
                    else "Trusted mode OFF — your PC will have to ask on this phone before sensitive access.")
            }
        }
        root.addView(trustedCheck)

        root.addView(section("Permissions (your choice)"))
        root.addView(btn("🔐 Grant SMS / calls / contacts / location / notifications") {
            requestAllPermissions()
        })
        root.addView(btn("🔔 Notification mirror access (opens Settings)") {
            val i = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            startActivity(i)
            log("Find “simply companion” in the list and turn it ON to mirror notifications to your PC.")
        })
        root.addView(btn("📂 All-files access (send any file without picker)") {
            openAllFilesAccessSettings()
        })
        root.addView(btn("📍 Background location (Allow all the time)") {
            openAppSettings()
        })
        root.addView(btn("🔋 Keep connection alive (battery exemption)") {
            openBatterySettings()
        })
        accessStatusView = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFF8A94A6.toInt())
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(accessStatusView)

        root.addView(section("Share now"))
        root.addView(btn("ℹ️ Send device info") { sendInfo() })
        root.addView(btn("📍 Send location once") { requestLocationOnce() })
        root.addView(btn("📡 Live location (toggle)") { toggleLocationWatch() })
        root.addView(btn("📋 Share my clipboard with PC") { shareClipboard() })
        root.addView(btn("💬 Recent SMS (50)") { withSms { sendList("sms-list", readRecentSms(this)) } })
        root.addView(btn("📞 Recent calls (50)") { withCallLog { sendList("calls-list", readRecentCalls(this)) } })
        root.addView(btn("👥 Contacts (first 100)") { withContacts { sendList("contacts-list", searchContacts(this, "", 100)) } })
        root.addView(btn("🧩 Installed apps") { sendList("apps-list", listApps(this)) })
        root.addView(btn("📁 Pick a file to send to PC") { pickFile() })
        root.addView(btn("📷 Take a photo now → PC") { withCamera { takePhoto() } })
        root.addView(btn("🖥️ Screenshot → PC (approves once per session)") { requestScreenshot() })
        root.addView(btn("🎙️ Voice clip (6s) → PC") { withAudio { recordVoiceClip() } })

        root.addView(section("Browse & send files (needs All-files access)"))
        filePathView = TextView(this).apply { textSize = 13f }
        root.addView(filePathView)
        fileListView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(240))
            setOnItemClickListener { _, _, position, _ -> onBrowserItemClicked(position) }
        }
        root.addView(fileListView)

        root.addView(section("Activity"))
        logView = TextView(this).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(0xFF11141A.toInt())
        }
        root.addView(logView)

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)
    }

    private fun log(msg: String) {
        runOnUiThread {
            if (::logView.isInitialized) {
                logView.append("\n$msg")
            }
        }
    }

    private fun setStatus(s: String) {
        runOnUiThread { if (::statusView.isInitialized) statusView.text = s }
    }

    // ------------------------------------------------------------ connection --
    private fun loadSaved() {
        val p = getSharedPreferences("simply", Context.MODE_PRIVATE)
        serverInput.setText(p.getString("server", "") ?: "")
        codeInput.setText(p.getString("code", "") ?: "")
        trustedMode = p.getBoolean("trusted", true)
        if (::trustedCheck.isInitialized) trustedCheck.isChecked = trustedMode
    }

    override fun onResume() {
        super.onResume()
        if (::accessStatusView.isInitialized) refreshAccessStatus()
        if (::fileListView.isInitialized) refreshFileList()
    }

    /** One-time grant flow: right after pairing (a user gesture), ask for all
     *  runtime permissions at once. Granted permissions persist, so later PC
     *  requests just work — no re-asking. */
    private fun maybeAutoGrant() {
        if (!trustedMode || permRequestedThisConn) return
        permRequestedThisConn = true
        val missing = listOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        ).filter { !hasPerm(it) }
        if (missing.isEmpty()) {
            log("Trusted mode: all permissions already granted ✓ — your PC can access everything below without asking.")
        } else {
            log("Trusted mode: Android will now ask for permissions once. Grant them and your PC won't need to ask again.")
            requestAllPermissions()
        }
        log("One-time extras (Settings): notification mirror, All-files access, background location — buttons above.")
    }

    private fun toggleConnection() {
        if (client != null) {
            client?.stop()
            RelayBus.client = null
            client = null
            permRequestedThisConn = false
            connectBtn.text = "Connect to PC"
            log("Disconnected.")
            return
        }
        val url = serverInput.text.toString().trim()
        val code = codeInput.text.toString().trim()
        if (url.isEmpty() || code.length != 6) {
            log("Enter a server URL and the 6-digit code from your PC first.")
            return
        }
        getSharedPreferences("simply", Context.MODE_PRIVATE).edit()
            .putString("server", url).putString("code", code).apply()

        val c = RelayClient(
            baseUrlRaw = url,
            code = code,
            onLog = { log(it) },
            onStatus = { s ->
                setStatus(s)
                if (s.startsWith("paired")) runOnUiThread { maybeAutoGrant() }
            },
            onMessage = { msg -> runOnUiThread { handleMessage(msg) } },
        )
        client = c
        RelayBus.client = c
        connectBtn.text = "Disconnect"
        c.start()
    }

    private fun send(msg: JSONObject) {
        val c = client
        if (c == null) { log("Not connected — pair with your PC first."); return }
        c.send(msg)
    }

    private fun note(text: String, level: String = "") {
        log(text)
        send(JSONObject().put("type", "note").put("text", "[android] $text").put("level", level))
    }

    private fun sendInfo() {
        send(JSONObject().put("type", "info").put("info", collectDeviceInfo(this)))
        log("Device info sent.")
    }

    private fun sendList(type: String, items: org.json.JSONArray) {
        send(JSONObject().put("type", type).put("items", items))
        log("$type sent (${items.length()} items).")
    }

    private fun sendLocation(loc: Location) {
        send(
            JSONObject()
                .put("type", "location")
                .put("lat", loc.latitude)
                .put("lng", loc.longitude)
                .put("accuracy", loc.accuracy.toDouble())
                .put("at", System.currentTimeMillis())
        )
        log("Location sent: ${loc.latitude}, ${loc.longitude} (±${loc.accuracy.toInt()}m)")
    }

    // ------------------------------------------------------------ PC messages --
    private fun handleMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            "control" -> handleControl(msg.optString("action"), msg)
            "peer" -> { /* status handled by RelayClient */ }
        }
    }

    private fun handleControl(action: String, msg: JSONObject) {
        when (action) {
            "info" -> sendInfo()
            "location-once" -> guardSensitive("location") { requestLocationOnce() }
            "location-watch-on" -> guardSensitive("live location") { setLocationWatch(true) }
            "location-watch-off" -> setLocationWatch(false)
            "sms" -> guardSensitive("recent SMS") { withSms { sendList("sms-list", readRecentSms(this)) } }
            "calls" -> guardSensitive("recent calls") { withCallLog { sendList("calls-list", readRecentCalls(this)) } }
            "contacts" -> guardSensitive("contacts") {
                withContacts {
                    sendList("contacts-list", searchContacts(this, msg.optString("query"), 100))
                }
            }
            "apps" -> guardSensitive("installed apps") { sendList("apps-list", listApps(this)) }
            "photo" -> guardSensitive("a photo") { withCamera { takePhoto() } }
            "screenshot" -> guardSensitive("a screenshot") { requestScreenshot() }
            "audio-clip" -> guardSensitive("a 6-second voice clip") { withAudio { recordVoiceClip() } }
            "clipboard-read" -> shareClipboard()
            "clipboard-write" -> writeClipboard(msg.optString("text"))
            "alert" -> showAlert(msg.optString("text", "Hello from your PC!"))
            "request-files" -> note("Your PC asked for a file — tap “Pick a file to send to PC” above 👆", "warn")
            "camera-on", "mic-on", "screen-on" ->
                note("Camera/mic/screen streaming is handled by the browser phone app (WebRTC) — open simply phone.html on this phone for live media. This companion covers device data.", "warn")
            else -> log("PC asked for unknown action: $action")
        }
    }

    // ------------------------------------------------------------- clipboard --
    private fun shareClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
        send(JSONObject().put("type", "clipboard").put("text", text))
        log("Clipboard shared with PC ✓")
    }

    private fun writeClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("simply", text))
        send(JSONObject().put("type", "clipboard-result").put("ok", true))
        log("Copied PC text to clipboard ✓")
    }

    // ---------------------------------------------------------------- alerts --
    private fun createAlertChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("simply_alerts", "simply alerts", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun showAlert(text: String) {
        log("Alert from PC: $text")
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val n = Notification.Builder(this, "simply_alerts")
                .setContentTitle("simply")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .build()
            nm.notify((System.currentTimeMillis() % 100000).toInt(), n)
        } catch (e: Exception) {
            log("Could not show system alert: ${e.message}")
        }
    }

    // -------------------------------------------------------------- location --
    private fun lm(): LocationManager {
        if (locManager == null) locManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return locManager!!
    }

    private fun hasLocationPerm(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestLocationOnce() {
        if (!hasLocationPerm()) {
            ensurePerm(Manifest.permission.ACCESS_FINE_LOCATION, "Location") { requestLocationOnce() }
            return
        }
        val mgr = lm()
        val provider = if (mgr.isProviderEnabled(LocationManager.GPS_PROVIDER)) LocationManager.GPS_PROVIDER
                       else LocationManager.NETWORK_PROVIDER
        val once = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                sendLocation(location)
                try { mgr.removeUpdates(this) } catch (_: Exception) {}
            }
            override fun onProviderDisabled(provider: String) {}
            override fun onProviderEnabled(provider: String) {}
        }
        try {
            mgr.requestLocationUpdates(provider, 0L, 0f, once)
            mgr.getLastKnownLocation(provider)?.let { sendLocation(it) }
            handler.postDelayed({ try { mgr.removeUpdates(once) } catch (_: Exception) {} }, 12000)
            log("Waiting for a location fix…")
        } catch (e: SecurityException) {
            note("Location blocked: ${e.message}", "err")
        }
    }

    private fun toggleLocationWatch() { setLocationWatch(!watchingLocation) }

    private fun setLocationWatch(on: Boolean) {
        watchingLocation = on
        if (on) {
            if (!hasLocationPerm()) {
                watchingLocation = false
                note("Location permission not granted yet — tap “Grant …” above first.", "warn")
                return
            }
            try {
                lm().requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000L, 5f, watchListener)
                log("Live location ON — updates go to your PC.")
            } catch (e: Exception) {
                note("Could not start live location: ${e.message}", "err")
                watchingLocation = false
            }
        } else {
            try { lm().removeUpdates(watchListener) } catch (_: Exception) {}
            log("Live location OFF.")
        }
    }

    // ------------------------------------------------------------ permissions --
    private fun hasPerm(p: String): Boolean =
        checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    /** Returns true if [perm] is granted. In trusted mode, asks Android for
     *  it right now and retries [retry] automatically once granted. */
    private fun ensurePerm(perm: String, label: String, retry: () -> Unit): Boolean {
        if (hasPerm(perm)) return true
        if (trustedMode) {
            pendingRetry = retry
            requestPermissions(arrayOf(perm), 1)
            log("Trusted mode: asking Android for $label once — grant it and I'll complete the PC's request automatically.")
            return false
        }
        note("$label permission not granted yet — tap “Grant …” above and allow it, then try again.", "warn")
        return false
    }

    private fun withSms(block: () -> Unit) {
        if (!ensurePerm(Manifest.permission.READ_SMS, "SMS") { withSms(block) }) return
        Thread { block() }.start()
    }

    private fun withCallLog(block: () -> Unit) {
        if (!ensurePerm(Manifest.permission.READ_CALL_LOG, "Call log") { withCallLog(block) }) return
        Thread { block() }.start()
    }

    private fun withContacts(block: () -> Unit) {
        if (!ensurePerm(Manifest.permission.READ_CONTACTS, "Contacts") { withContacts(block) }) return
        Thread { block() }.start()
    }

    private fun withCamera(block: () -> Unit) {
        if (!ensurePerm(Manifest.permission.CAMERA, "Camera") { withCamera(block) }) return
        block()
    }

    private fun withAudio(block: () -> Unit) {
        if (!ensurePerm(Manifest.permission.RECORD_AUDIO, "Microphone") { withAudio(block) }) return
        block()
    }

    /** When trusted mode is OFF, sensitive PC requests need a local confirm. */
    private fun guardSensitive(what: String, block: () -> Unit) {
        if (trustedMode) { block(); return }
        AlertDialog.Builder(this)
            .setTitle("simply — PC request")
            .setMessage("Your paired PC is asking for: $what\n\nAllow it?")
            .setPositiveButton("Allow") { _, _ -> block() }
            .setNegativeButton("Block") { _, _ -> note("Blocked PC request for $what (trusted mode off).", "warn") }
            .show()
    }

    private fun requestAllPermissions() {
        val perms = mutableListOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        )
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        requestPermissions(perms.toTypedArray(), 1)
        log("Android will ask for each permission — grant only what you're comfortable sharing.")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            val granted = permissions.indices.count { grantResults.getOrElse(it) { PackageManager.PERMISSION_DENIED } == PackageManager.PERMISSION_GRANTED }
            log("Permissions granted: $granted of ${permissions.size}.")
            refreshAccessStatus()
            // If the PC's request triggered this prompt, run it now automatically.
            val retry = pendingRetry
            pendingRetry = null
            if (retry != null && granted > 0) {
                log("Permission granted — completing your PC's request now ✓")
                retry.invoke()
            }
        }
    }

    // ------------------------------------------------- photo / voice / screen --
    private fun stamp(): String = SimpleDateFormat("HHmmss", Locale.US).format(Date())

    private fun takePhoto() {
        log("📷 Taking a photo…")
        CameraPhoto.capture(this) { jpeg ->
            runOnUiThread {
                if (jpeg == null) {
                    note("Photo capture failed (camera busy or unavailable).", "err")
                    return@runOnUiThread
                }
                val c = client
                if (c == null) { log("Not connected — pair with your PC first."); return@runOnUiThread }
                c.uploadBytes("photo-${stamp()}.jpg", jpeg, "image/jpeg") { ok, m -> log(m) }
            }
        }
    }

    private fun recordVoiceClip() {
        Thread {
            var rec: MediaRecorder? = null
            try {
                val file = File(cacheDir, "voice-${stamp()}.m4a")
                @Suppress("DEPRECATION")
                val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
                rec = r
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setOutputFile(file.absolutePath)
                r.prepare()
                r.start()
                runOnUiThread { log("🎙️ Recording a 6-second voice clip…") }
                Thread.sleep(6000)
                r.stop(); r.release(); rec = null
                val c = client
                if (c == null) { file.delete(); runOnUiThread { log("Not connected — pair with your PC first.") } }
                else c.uploadFile(file) { ok, m -> runOnUiThread { log(m); if (ok) file.delete() } }
            } catch (e: Exception) {
                try { rec?.release() } catch (_: Exception) {}
                runOnUiThread { note("Voice clip failed: ${e.message}", "err") }
            }
        }.start()
    }

    /** Screenshot on PC request. Android shows its screen-capture consent
     *  dialog the first time per session (system-enforced, cannot be
     *  bypassed); after that, screenshots need no more phone taps. */
    private fun requestScreenshot() {
        if (mediaProjection != null) { captureScreenshot(); return }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        pendingScreenshot = true
        log("Android will ask you to approve screen sharing once — after that your PC can grab screenshots anytime.")
        startActivityForResult(mgr.createScreenCaptureIntent(), 43)
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data)
        mediaProjection = projection
        try {
            projection.registerCallback(object : MediaProjection.Callback() {}, Handler(Looper.getMainLooper()))
        } catch (_: Exception) { }
        val dm = resources.displayMetrics
        val scale = if (dm.widthPixels > 1080) 1080f / dm.widthPixels else 1f
        val w = (dm.widthPixels * scale).toInt().coerceAtLeast(320)
        val h = (dm.heightPixels * scale).toInt().coerceAtLeast(320)
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        screenReader = reader
        projection.createVirtualDisplay(
            "simply-screen", w, h, dm.densityDpi,
            android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, Handler(Looper.getMainLooper())
        )
        log("Screen sharing approved ✓ — your PC can now request screenshots.")
    }

    private fun captureScreenshot() {
        val reader = screenReader
        if (reader == null) { note("Screen capture is not ready yet — approve sharing first.", "warn"); return }
        var done = false
        reader.setOnImageAvailableListener({ r ->
            if (done) return@setOnImageAvailableListener
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            done = true
            r.setOnImageAvailableListener(null, null)
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowPadding = plane.rowStride - pixelStride * image.width
                val withPadding = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888)
                withPadding.copyPixelsFromBuffer(buffer)
                val bmp = Bitmap.createBitmap(withPadding, 0, 0, image.width, image.height)
                withPadding.recycle()
                val out = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                bmp.recycle()
                image.close()
                val bytes = out.toByteArray()
                val c = client
                if (c == null) log("Screenshot taken but not paired anymore.")
                else c.uploadBytes("screenshot-${stamp()}.png", bytes, "image/png") { ok, m -> log(m) }
                log("Screenshot sent to PC ✓")
            } catch (e: Exception) {
                try { image.close() } catch (_: Exception) {}
                note("Screenshot failed: ${e.message}", "err")
            }
        }, Handler(Looper.getMainLooper()))
        log("Capturing screenshot…")
    }

    // ------------------------------------------- one-time special access (API) --
    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) {
            log("All-files access is already granted ✓ — browse & send below without any picker.")
            return
        }
        try {
            val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            i.data = Uri.parse("package:$packageName")
            startActivity(i)
        } catch (e: Exception) {
            try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
            catch (e2: Exception) { log("Could not open All-files settings: ${e2.message}") }
        }
        log("Turn ON “Allow access to manage all files” for simply, then come back — file sending never needs the picker again.")
    }

    private fun openAppSettings() {
        val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        i.data = Uri.parse("package:$packageName")
        startActivity(i)
        log("In Permissions → Location, choose “Allow all the time” so your PC can ask for location in the background too.")
    }

    private fun openBatterySettings() {
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            i.data = Uri.parse("package:$packageName")
            startActivity(i)
        } catch (e: Exception) {
            log("Battery settings unavailable: ${e.message}")
        }
        log("Allow simply to run unrestricted so the pairing connection stays alive in the background.")
    }

    private fun refreshAccessStatus() {
        fun yn(label: String, on: Boolean) = "${if (on) "✓" else "○"} $label"
        val notifMirror = try {
            Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
                ?.contains(packageName) == true
        } catch (_: Exception) { false }
        val allFiles = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
        val bgLocation = hasPerm(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val batteryOk = try {
            (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .isIgnoringBatteryOptimizations(packageName)
        } catch (_: Exception) { false }
        val lines = listOf(
            yn("SMS", hasPerm(Manifest.permission.READ_SMS)),
            yn("Call log", hasPerm(Manifest.permission.READ_CALL_LOG)),
            yn("Contacts", hasPerm(Manifest.permission.READ_CONTACTS)),
            yn("Camera", hasPerm(Manifest.permission.CAMERA)),
            yn("Microphone", hasPerm(Manifest.permission.RECORD_AUDIO)),
            yn("Location", hasLocationPerm()),
            yn("Background location", bgLocation),
            yn("Notification mirror", notifMirror),
            yn("All-files access", allFiles),
            yn("Battery unrestricted", batteryOk),
        )
        accessStatusView.text = "Access status:\n" + lines.joinToString("\n")
    }

    // ------------------------------------------------------------ file browser --
    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()

    private fun refreshFileList() {
        if (!::fileListView.isInitialized) return
        filePathView.text = "📂 ${currentDir.path}"
        if (!hasAllFilesAccess()) {
            browserEntries = listOf(null)
            fileListView.adapter = ArrayAdapter(
                this, android.R.layout.simple_list_item_1,
                listOf("🔒 Grant “All-files access” (button above) — or use “Pick a file” below."))
            return
        }
        val items = try { currentDir.listFiles()?.toList() ?: emptyList() } catch (_: Exception) { emptyList() }
        val sorted = items.sortedWith(
            compareBy<File> { if (it.isDirectory) 0 else 1 }.thenBy { it.name.lowercase(Locale.ROOT) })
        val entries = mutableListOf<File?>()
        val display = mutableListOf<String>()
        currentDir.parentFile?.let { entries.add(null); display.add("⬆ .. (up)") }
        for (f in sorted.take(300)) {
            entries.add(f)
            display.add(if (f.isDirectory) "📁 ${f.name}/" else "📄 ${f.name} (${f.length() / 1024} KB)")
        }
        if (display.isEmpty()) display.add("(empty folder)")
        browserEntries = entries
        fileListView.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, display)
    }

    private fun onBrowserItemClicked(position: Int) {
        if (!hasAllFilesAccess()) return
        val entry = browserEntries.getOrNull(position) ?: run {
            // null marker = "up"
            currentDir.parentFile?.let { currentDir = it }
            refreshFileList()
            return
        }
        if (entry.isDirectory) {
            currentDir = entry
            refreshFileList()
        } else {
            val c = client
            if (c == null) { log("Not connected — pair with your PC first, then tap the file again."); return }
            log("Sending ${entry.name} to PC…")
            c.uploadFile(entry) { _, m -> runOnUiThread { log(m) } }
        }
    }

    // ------------------------------------------------------------- file pick --
    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, 42)
    }

    @Deprecated("deprecated in API 30, still supported")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 43) {
            if (resultCode == RESULT_OK && data != null) {
                try {
                    setupProjection(resultCode, data)
                    if (pendingScreenshot) { pendingScreenshot = false; captureScreenshot() }
                } catch (e: Exception) {
                    note("Screen sharing setup failed: ${e.message}", "err")
                }
            } else {
                pendingScreenshot = false
                note("Screen sharing was not approved — Android requires your OK for screen capture each session.", "warn")
            }
            return
        }
        if (requestCode != 42 || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        var name = "file"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { name = it }
        }
        val c = client
        if (c == null) { log("Not connected — pair with your PC first, then pick the file again."); return }
        log("Sending $name to PC…")
        // The client opens and copies the stream on its own upload thread.
        c.uploadUri(name, uri, contentResolver) { _, message ->
            runOnUiThread { log(message) }
        }
    }

    override fun onDestroy() {
        if (watchingLocation) setLocationWatch(false)
        client?.stop()
        super.onDestroy()
    }
}
