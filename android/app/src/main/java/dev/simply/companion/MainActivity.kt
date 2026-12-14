package dev.simply.companion

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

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

    private var client: RelayClient? = null
    private var watchingLocation = false
    private var locManager: LocationManager? = null
    private val handler = Handler(Looper.getMainLooper())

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

        root.addView(section("Permissions (your choice)"))
        root.addView(btn("🔐 Grant SMS / calls / contacts / location / notifications") {
            requestAllPermissions()
        })
        root.addView(btn("🔔 Notification mirror access (opens Settings)") {
            val i = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            startActivity(i)
            log("Find “simply companion” in the list and turn it ON to mirror notifications to your PC.")
        })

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
    }

    private fun toggleConnection() {
        if (client != null) {
            client?.stop()
            RelayBus.client = null
            client = null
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
            onStatus = { setStatus(it) },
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
            "location-once" -> requestLocationOnce()
            "location-watch-on" -> setLocationWatch(true)
            "location-watch-off" -> setLocationWatch(false)
            "sms" -> withSms { sendList("sms-list", readRecentSms(this)) }
            "calls" -> withCallLog { sendList("calls-list", readRecentCalls(this)) }
            "contacts" -> withContacts {
                sendList("contacts-list", searchContacts(this, msg.optString("query"), 100))
            }
            "apps" -> sendList("apps-list", listApps(this))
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
            note("Location permission not granted yet — tap “Grant …” above, then ask again.", "warn")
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

    private fun withSms(block: () -> Unit) {
        if (!hasPerm(Manifest.permission.READ_SMS)) {
            note("SMS permission not granted yet — tap “Grant …” above and allow SMS, then try again.", "warn")
            return
        }
        Thread { block() }.start()
    }

    private fun withCallLog(block: () -> Unit) {
        if (!hasPerm(Manifest.permission.READ_CALL_LOG)) {
            note("Call log permission not granted yet — tap “Grant …” above and allow Phone/call log, then try again.", "warn")
            return
        }
        Thread { block() }.start()
    }

    private fun withContacts(block: () -> Unit) {
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) {
            note("Contacts permission not granted yet — tap “Grant …” above and allow Contacts, then try again.", "warn")
            return
        }
        Thread { block() }.start()
    }

    private fun requestAllPermissions() {
        val perms = mutableListOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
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
