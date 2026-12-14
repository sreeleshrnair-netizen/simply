package dev.simply.companion

import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.CallLog
import android.provider.ContactsContract
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Rich device info for the PC dashboard (browser can only see a subset). */
fun collectDeviceInfo(ctx: Context): JSONObject {
    val info = JSONObject()
    info.put("Model", "${Build.MANUFACTURER} ${Build.MODEL}")
    info.put("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
    info.put("Device", Build.DEVICE)
    info.put("Board / hardware", "${Build.BOARD} / ${Build.HARDWARE}")
    info.put("Language", Locale.getDefault().toString())

    val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    val charging = bm.isCharging
    info.put("Battery", if (pct < 0) "—" else "$pct%${if (charging) " (charging)" else ""}")

    val dm = ctx.resources.displayMetrics
    info.put("Screen", "${dm.widthPixels}×${dm.heightPixels} @ ${dm.densityDpi}dpi")

    try {
        val stat = StatFs(Environment.getDataDirectory().path)
        val gb = 1024.0 * 1024 * 1024
        info.put("Storage free / total", "%.1f GB / %.1f GB".format(
            stat.availableBytes / gb, stat.totalBytes / gb))
    } catch (_: Exception) { }

    try {
        val ip = NetworkInterface.getNetworkInterfaces()?.toList()
            ?.flatMap { it.inetAddresses.toList() }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
        if (ip != null) info.put("Local IP", ip)
    } catch (_: Exception) { }

    val pm = ctx.packageManager
    info.put("simply companion", try {
        pm.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (_: Exception) { "?" })
    return info
}

private val dateFmt = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault())
private fun fmtDate(ms: Long): String = if (ms <= 0) "—" else dateFmt.format(Date(ms))

/** Recent SMS as display strings. Caller must hold READ_SMS. */
fun readRecentSms(ctx: Context, limit: Int = 50): JSONArray {
    val out = JSONArray()
    val uri = Uri.parse("content://sms")
    ctx.contentResolver.query(
        uri,
        arrayOf("address", "body", "date", "type"),
        null, null, "date DESC LIMIT $limit"
    )?.use { c: Cursor ->
        while (c.moveToNext() && out.length() < limit) {
            val addr = c.getString(0) ?: "unknown"
            val body = (c.getString(1) ?: "").replace("\n", " ")
            val date = c.getLong(2)
            val kind = if (c.getInt(3) == 2) "sent" else "received"
            out.put("$kind · ${fmtDate(date)} · $addr: ${body.take(160)}")
        }
    }
    return out
}

/** Recent call history as display strings. Caller must hold READ_CALL_LOG. */
fun readRecentCalls(ctx: Context, limit: Int = 50): JSONArray {
    val out = JSONArray()
    val cols = arrayOf(
        CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME,
        CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE
    )
    ctx.contentResolver.query(
        CallLog.Calls.CONTENT_URI, cols, null, null,
        "${CallLog.Calls.DATE} DESC LIMIT $limit"
    )?.use { c: Cursor ->
        while (c.moveToNext() && out.length() < limit) {
            val name = c.getString(1)
            val number = c.getString(0) ?: "unknown"
            val who = if (!name.isNullOrBlank()) "$name ($number)" else number
            val kind = when (c.getInt(4)) {
                CallLog.Calls.INCOMING_TYPE -> "incoming"
                CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                CallLog.Calls.MISSED_TYPE -> "missed"
                else -> "call"
            }
            out.put("$kind · ${fmtDate(c.getLong(2))} · $who · ${c.getLong(3)}s")
        }
    }
    return out
}

/** Contacts matching [query] (name or number contains), max [limit]. */
fun searchContacts(ctx: Context, query: String, limit: Int = 100): JSONArray {
    val out = JSONArray()
    val cols = arrayOf(
        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
        ContactsContract.CommonDataKinds.Phone.NUMBER
    )
    val q = query.trim()
    val selection: String?
    val args: Array<String>?
    if (q.isEmpty()) { selection = null; args = null }
    else {
        selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        args = arrayOf("%$q%", "%$q%")
    }
    ctx.contentResolver.query(
        ContactsContract.CommonDataKinds.Phone.CONTENT_URI, cols,
        selection, args,
        "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC LIMIT $limit"
    )?.use { c: Cursor ->
        while (c.moveToNext() && out.length() < limit) {
            val name = c.getString(0) ?: "?"
            val number = c.getString(1) ?: "?"
            val line = "$name — $number"
            if (out.length() == 0 || out.optString(out.length() - 1) != line) out.put(line)
        }
    }
    return out
}

/** Installed (launchable + user) apps as display strings. */
fun listApps(ctx: Context, limit: Int = 300): JSONArray {
    val out = JSONArray()
    val pm = ctx.packageManager
    val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
        .sortedBy { it.loadLabel(pm).toString().lowercase(Locale.ROOT) }
    for (a in apps) {
        if (out.length() >= limit) break
        out.put("${a.loadLabel(pm)} (${a.packageName})")
    }
    return out
}
