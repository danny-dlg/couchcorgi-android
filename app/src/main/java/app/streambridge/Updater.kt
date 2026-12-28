package app.streambridge

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Offers a newer version of this app when the owner's CouchCorgi has one.
 * Android itself refuses a file that was not signed with the same key as this app.
 */
class Updater(private val activity: ComponentActivity, private val server: () -> String, private val busy: () -> Boolean) {
    private val prefs = activity.getSharedPreferences("app", Context.MODE_PRIVATE)
    private var checked = 0L
    private var working = false

    // Not exported: only Android's installer, through our own PendingIntent, may report here.
    private val reports = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION ->
                    IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let(activity::startActivity)
                PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> working = false
                else -> failed()
            }
        }
    }

    init { ContextCompat.registerReceiver(activity, reports, IntentFilter(REPORT), ContextCompat.RECEIVER_NOT_EXPORTED) }
    fun close() = activity.unregisterReceiver(reports)

    fun check() {
        val now = System.currentTimeMillis()
        if (working || server().isEmpty() || now - checked < HOUR) return
        checked = now
        thread {
            val found = try { open("/api/app/android.json").run { JSONObject(inputStream.bufferedReader().readText()).also { disconnect() } } } catch (_: Exception) { return@thread }
            val code = found.optInt("code")
            val asked = prefs.getInt("laterCode", 0) == code && now - prefs.getLong("laterAt", 0) < 24 * HOUR
            if (code > BuildConfig.VERSION_CODE && !asked) onScreen { if (busy()) checked = 0 else offer(code, found.optString("name")) }
        }
    }

    private fun offer(code: Int, name: String) {
        val later = { prefs.edit().putInt("laterCode", code).putLong("laterAt", System.currentTimeMillis()).apply() }
        AlertDialog.Builder(activity).setTitle("CouchCorgi $name is ready")
            .setMessage("It takes about a minute. CouchCorgi closes when it is done, then you can open it again.")
            .setPositiveButton("Update now") { _, _ -> install() }
            .setNegativeButton("Later") { _, _ -> later() }
            .setOnCancelListener { later() }
            .show().getButton(AlertDialog.BUTTON_POSITIVE).requestFocus()
    }

    private fun install() {
        working = true
        val progress = AlertDialog.Builder(activity).setTitle("Getting the update").setMessage("0%").setCancelable(false).show()
        thread {
            try {
                val from = open("/api/app/streambridge.apk")
                val size = from.contentLengthLong
                val installer = activity.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(activity.packageName)
                    if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                installer.openSession(installer.createSession(params)).use { session ->
                    session.openWrite("app", 0, size).use { to ->
                        val part = ByteArray(1 shl 16)
                        var done = 0L
                        from.inputStream.use { while (true) {
                            val n = it.read(part)
                            if (n < 0) break
                            to.write(part, 0, n)
                            done += n
                            if (size > 0) { val percent = done * 100 / size; onScreen { progress.setMessage("$percent%") } }
                        } }
                        session.fsync(to)
                    }
                    val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0  // Android adds the result to it
                    session.commit(PendingIntent.getBroadcast(activity, 1, Intent(REPORT).setPackage(activity.packageName),
                        PendingIntent.FLAG_UPDATE_CURRENT or mutable).intentSender)
                }
                onScreen { progress.dismiss() }
            } catch (_: Exception) {
                onScreen { progress.dismiss(); failed() }
            }
        }
    }

    private fun failed() {
        working = false
        if (!activity.isFinishing) AlertDialog.Builder(activity).setTitle("The update did not work").setMessage("Nothing has changed. CouchCorgi offers it again later.")
            .setPositiveButton("OK", null).show()
    }

    private fun open(path: String) = (URL(server() + path).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 30_000
        if (responseCode != 200) throw java.io.IOException("$responseCode")
    }

    private fun onScreen(work: () -> Unit) = activity.runOnUiThread { if (!activity.isDestroyed) work() }

    private companion object {
        const val REPORT = "app.streambridge.INSTALL_REPORT"
        const val HOUR = 3_600_000L
    }
}
