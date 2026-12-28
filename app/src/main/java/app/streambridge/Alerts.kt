package app.streambridge

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/** Tells when a game of a followed team starts, also while the app is closed. The page hands over the coming games (web/src/teams.tsx). */
class Alerts(private val context: Context) {
    private val prefs = context.getSharedPreferences("alerts", Context.MODE_PRIVATE)

    /** Replaces what was planned. Games that were announced are not announced again when only their time moved a little. */
    fun plan(json: String) {
        prefs.edit().putString("list", JSONArray(json).toString()).commit()
        arm()
    }

    private fun games() = JSONArray(prefs.getString("list", "[]")).let { a -> List(a.length()) { a.getJSONObject(it) } }

    fun arm() {
        val told = prefs.getStringSet("told", emptySet())!!
        val next = games().filter { it.getString("id") !in told }.minOfOrNull { it.getLong("at") }
        val wake = PendingIntent.getBroadcast(context, 4, Intent(context, Due::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alarms = context.getSystemService(AlarmManager::class.java)
        if (next == null) return alarms.cancel(wake)
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, wake)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, wake)
    }

    private fun tell() {
        val now = System.currentTimeMillis()
        val told = prefs.getStringSet("told", emptySet())!!
        val due = games().filter { it.getLong("at") <= now + 1000 && it.getString("id") !in told }
        prefs.edit().putStringSet("told", (told intersect games().map { it.getString("id") }.toSet()) + due.map { it.getString("id") }).commit()
        // The open page says it itself.
        if (!open) due.filter { it.getLong("at") > now - LATE }.forEach(::show)
        arm()
    }

    private fun show(game: JSONObject) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("games", "Games of your teams", NotificationManager.IMPORTANCE_HIGH))
        val number = game.getString("id").hashCode()
        val tap = PendingIntent.getActivity(context, number, Intent(context, MainActivity::class.java).putExtra(PAGE, game.getString("to")), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify("game", number, NotificationCompat.Builder(context, "games").setSmallIcon(R.drawable.note).setContentTitle(game.getString("title")).setContentText(game.getString("text"))
            .setContentIntent(tap).setAutoCancel(true).setPriority(NotificationCompat.PRIORITY_HIGH).build())
    }

    /** At the time of a game, and after the device or the app was started anew, which drops alarms. */
    class Due : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) = Alerts(context).tell() }

    companion object {
        const val PAGE = "page"
        private const val LATE = 30 * 60_000L
        @Volatile var open = false  // the app is on the screen
    }
}
