package app.streambridge

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Records channels onto a folder on the viewer's own network. The same job as Tapes.cs in the Windows app.
 *  WebDAV cannot add to a file, so a recording is a folder of one-minute pieces that play as one. */
class Tapes private constructor(private val context: Context) {
    private class Tape(val json: JSONObject) {
        val id = json.getInt("id")
        val owner: String = json.getString("owner")
        val key: String = json.getString("key")
        val path: String = json.getString("path")
        val name: String = json.getString("name")
        val link: String = json.getString("link")  // on CouchCorgi's server, which sends it on to the provider
        val starts = json.getLong("starts")
        @Volatile var ends = json.getLong("ends")
        @Volatile var status: String = json.getString("status")
        @Volatile var error: String = json.optString("error")
        @Volatile var pieces = json.optInt("pieces")
        @Volatile var bytes = json.optLong("bytes")
        @Volatile var seconds = json.optDouble("seconds", 0.0)
        @Volatile var clock = json.optLong("clock", -1)  // where the time inside the video was, and when
        @Volatile var seen = json.optLong("seen")
        val open get() = status == "scheduled" || status == "recording"
        fun write(): JSONObject = json.put("ends", ends).put("status", status).put("error", error).put("pieces", pieces).put("bytes", bytes).put("seconds", seconds).put("clock", clock).put("seen", seen)
    }

    private val prefs = context.getSharedPreferences("tapes", Context.MODE_PRIVATE)
    private val folders = Folders(context) { "" }
    private val waiting = File(context.noBackupFilesDir, "tapes")
    private val tapes = JSONArray(prefs.getString("list", "[]")).let { a -> MutableList(a.length()) { Tape(a.getJSONObject(it)) } }
    private val running = mutableSetOf<Int>()
    val recording get() = synchronized(tapes) { running.isNotEmpty() }
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    private fun keep() = synchronized(tapes) { prefs.edit().putString("list", JSONArray(tapes.map { it.write() }).toString()).commit() }

    /** Has Android start the app again when the next recording is due, also out of standby. */
    fun arm() {
        val next = synchronized(tapes) { tapes.filter { it.open && it.id !in running }.minOfOrNull { it.starts } } ?: return
        if (next <= System.currentTimeMillis()) return begin()
        val wake = PendingIntent.getBroadcast(context, 2, Intent(context, Due::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alarms = context.getSystemService(AlarmManager::class.java)
        if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, wake)
        else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, wake)
    }

    private fun begin() = try { ContextCompat.startForegroundService(context, Intent(context, Recorder::class.java)) } catch (_: IllegalStateException) { }  // not allowed right now; tried again when the app opens

    /** Starts whatever is due, and says when nothing is left. */
    fun look(idle: () -> Unit) {
        val due = synchronized(tapes) { tapes.filter { it.open && it.starts <= System.currentTimeMillis() + 1000 && running.add(it.id) } }
        for (t in due) thread(name = "tape ${t.id}") {
            try { record(t) } catch (e: IOException) { t.status = if (t.bytes > 0) "partial" else "failed"; t.error = "This device could not hold the recording. Its storage may be full." }
            synchronized(tapes) { running -= t.id }
            keep()
            arm()
            if (!recording) idle()
        }
        if (!recording) idle()
        arm()
    }

    fun ask(q: JSONObject, owner: String, server: String, answer: JSONObject) {
        fun mine() = synchronized(tapes) { tapes.find { it.owner == owner && it.id == q.getInt("tape") } }
        when (q.getString("op")) {
            "tape" -> {
                val starts = maxOf(q.getLong("starts"), System.currentTimeMillis())
                val name = q.getString("name").replace(Regex("""[\\/:*?"<>|\x00-\x1f#%\s]+"""), " ").trim(' ', '.').take(90).trimEnd() + SimpleDateFormat(" yyyy-MM-dd HH.mm", Locale.US).format(Date(starts))
                // Making its folder now shows right away whether the NAS lets us write there.
                val path = folders.make(owner, q.getString("key")) { n -> name + (if (n > 1) " $n" else "") + " " + Folders.RECORDED }
                synchronized(tapes) {
                    tapes += Tape(JSONObject().put("id", (tapes.maxOfOrNull { it.id } ?: 0) + 1).put("owner", owner).put("key", q.getString("key")).put("path", path).put("name", q.getString("name"))
                        .put("channel", q.getString("channel")).put("link", server.trimEnd('/') + q.getString("link")).put("starts", starts).put("ends", q.getLong("ends")).put("status", "scheduled"))
                }
                keep()
                arm()
            }
            "endtape" -> mine()?.takeIf { it.status == "recording" }?.let { it.ends = System.currentTimeMillis() }  // what is there so far stays
            "erase" -> mine()?.takeIf { it.status != "recording" }?.let { t ->
                folders.erase(owner, t.key, t.path)
                synchronized(tapes) { tapes -= t }
                keep()
            }
        }
        answer.put("tapes", synchronized(tapes) { JSONArray(tapes.filter { it.owner == owner }.map { t -> JSONObject(t.write().toString()).apply { remove("link"); remove("owner") } }) })
    }

    private fun now() = System.currentTimeMillis()

    private fun record(t: Tape) {
        val here = File(waiting, t.id.toString()).apply { mkdirs() }
        t.status = "recording"
        keep()
        val made = LinkedBlockingQueue<File>()
        // From before the app was closed.
        here.listFiles { f -> f.extension == "part" }!!.forEach { it.renameTo(File(here, it.nameWithoutExtension + ".ts")) }
        here.listFiles { f -> f.extension == "ts" && f.length() > 0 }!!.sorted().forEach(made::put)
        var full = ""
        val sending = thread(name = "tape ${t.id} sends") { send(t, made) { full = it } }
        val clock = TsClock(t.clock, t.seen)
        var beaten = now()
        fun going() = now() < t.ends - 1000 && full.isEmpty()
        while (going()) {
            var piece: File? = null
            var into: FileOutputStream? = null
            var size = 0L
            var since = 0L
            fun cut() {
                into?.close()
                piece?.let { p -> if (size > 0) { val whole = File(here, p.nameWithoutExtension + ".ts"); p.renameTo(whole); made.put(whole) } else p.delete() }
                piece = null; into = null; size = 0
            }
            try {
                http.newCall(Request.Builder().url(t.link).header("User-Agent", "StreamBridge").build()).execute().use { r ->
                    if (r.code != 200) {
                        t.error = "The channel did not answer."
                        if (r.priorResponse == null && r.code in 400..499) try { t.error = JSONObject(r.body!!.string()).getString("detail") } catch (_: JSONException) { }
                        return@use
                    }
                    val body = r.body!!.byteStream()
                    val buffer = ByteArray(188 * 2048)
                    var have = 0
                    clock.reconnected()
                    var last = now()
                    while (now() < t.ends && full.isEmpty()) {
                        val n = body.read(buffer, have, buffer.size - have)
                        if (n < 0) break
                        have += n
                        val (used, start, length) = clock.pass(buffer, have, now())
                        if (length > 0) try {
                            if (into == null) { t.pieces++; keep(); piece = File(here, "%04d.part".format(Locale.US, t.pieces)); into = FileOutputStream(piece!!); since = now() }
                            into!!.write(buffer, start, length)
                            size += length
                            t.error = ""
                            t.seconds += minOf(now() - last, 15_000) / 1000.0
                            last = now()
                            t.clock = clock.last
                            t.seen = last
                        } catch (_: IOException) { full = "This device could not hold the recording. Its storage may be full." }
                        System.arraycopy(buffer, used, buffer, 0, have - used)
                        have -= used
                        if (into != null && (now() - since > PIECE || size > PIECE_BYTES)) {
                            cut()
                            if (here.usableSpace < ROOM) full = "Your NAS could not be reached, and this device has no more room."
                        }
                        if (now() - beaten > 15_000) { beaten = now(); keep(); thread { tell(t, "beat") } }
                    }
                }
            } catch (_: IOException) { if (t.error.isEmpty()) t.error = "The connection to the channel dropped."
            } finally { cut() }
            if (going()) Thread.sleep(3000)
        }
        tell(t, "stop")
        made.put(END)
        sending.join()
        val wanted = (t.ends - t.starts) / 1000.0
        if (full.isNotEmpty()) t.error = full
        t.status = if (t.bytes == 0L) "failed" else if (full.isNotEmpty() || t.seconds < wanted - maxOf(20.0, wanted * 0.03)) "partial" else "done"
        if (t.status == "done") t.error = "" else if (t.error.isEmpty()) t.error = "Part of it is missing."
        here.deleteRecursively()
    }

    private fun tell(t: Tape, what: String) {
        try { http.newCall(Request.Builder().url("${t.link}/$what").post(ByteArray(0).toRequestBody()).build()).execute().close() } catch (_: IOException) { }
    }

    /** Moves finished pieces to the NAS, one after the other, for as long as it takes. */
    private fun send(t: Tape, made: LinkedBlockingQueue<File>, give: (String) -> Unit) {
        var failing = 0L
        while (true) {
            val piece = made.take()
            if (piece === END) break
            var tries = 0
            while (true) {
                val word = folders.put(t.owner, t.key, "${t.path}/${piece.name}", piece)
                if (word.isEmpty()) { t.bytes += piece.length(); piece.delete(); failing = 0; keep(); break }
                if (failing == 0L) failing = now()
                if (word == "full" || word in listOf("forbidden", "missing", "password") && tries > 2) return give(if (word == "full") "Your NAS is full." else "Your NAS no longer lets this app save there.")
                if (now() > t.ends && now() - failing > 15 * 60_000) return give("Your NAS could not be reached for too long.")
                Thread.sleep(minOf(30_000L, 1000L shl minOf(tries++, 5)))
            }
        }
        if (t.pieces > 0) {  // for other players, which do not know that the pieces belong together
            val list = File(waiting, "${t.id}.m3u")
            list.writeText((1..t.pieces).joinToString("") { "%04d.ts\n".format(Locale.US, it) })
            folders.put(t.owner, t.key, "${t.path}/All.m3u", list)
            list.delete()
        }
    }

    companion object {
        private const val PIECE = 60_000L
        private const val PIECE_BYTES = 64L shl 20
        private const val ROOM = 400L shl 20  // never fill the device
        private val END = File("")
        @Volatile private var one: Tapes? = null
        fun of(context: Context) = one ?: synchronized(this) { one ?: Tapes(context.applicationContext).also { one = it } }
    }

    /** The time has come for a recording, or the device was just switched on. */
    class Due : BroadcastReceiver() { override fun onReceive(context: Context, intent: Intent) = of(context).arm() }

    /** Keeps the app going while it records, also in standby. */
    class Recorder : Service() {
        private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "streambridge:recording") }
        @Suppress("DEPRECATION")  // the replacement only counts while the screen is on
        private val wifi by lazy { applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "streambridge:recording") }

        @Volatile private var latest = 0

        override fun onBind(intent: Intent?) = null
        override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
            getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("recording", "Recording", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 3, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val note: Notification = NotificationCompat.Builder(this, "recording").setSmallIcon(R.drawable.note).setContentTitle("CouchCorgi is recording").setContentIntent(open).setOngoing(true).build()
            ServiceCompat.startForeground(this, 1, note, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
            if (!awake.isHeld) { awake.acquire(13 * 3_600_000L); wifi.acquire() }
            latest = id
            of(this).look { stopSelf(latest) }
            return START_STICKY
        }
        override fun onDestroy() { if (awake.isHeld) awake.release(); if (wifi.isHeld) wifi.release(); super.onDestroy() }
    }
}

/** Keeps the time inside the video running on after a dropped connection, so a player can still jump around in the whole recording. */
class TsClock(last: Long, private var seen: Long) {
    private var pid = -1
    var last = last
        private set
    private var shift = 0L
    private var waiting = false

    fun reconnected() { waiting = last >= 0 }

    /** Changes whole packets in place. Gives back how much was looked at, and which part of it to keep. */
    fun pass(b: ByteArray, size: Int, now: Long): Triple<Int, Int, Int> {
        fun u(at: Int) = b[at].toInt() and 0xff
        var i = 0
        while (i + 188 < size && !(u(i) == 0x47 && u(i + 188) == 0x47)) i++  // to the start of a packet
        var start = i
        while (i + 188 <= size && u(i) == 0x47) {
            val field = if (u(i + 3) and 0x20 != 0) u(i + 4) + 1 else 0
            if (field >= 8 && u(i + 5) and 0x10 != 0) {
                val from = u(i + 1) and 0x1f shl 8 or u(i + 2)
                if (pid < 0 || waiting) pid = from
                var time = u(i + 6).toLong() shl 25 or (u(i + 7).toLong() shl 17) or (u(i + 8).toLong() shl 9) or (u(i + 9).toLong() shl 1) or (u(i + 10).toLong() shr 7)
                if (from == pid) {
                    val step = if (last < 0) 0 else (time + shift - last + 2 * WRAP) % WRAP
                    if (last >= 0 && step > 10 * SECOND + (now - seen) * 90) shift = (last + maxOf(now - seen, 40) * 90 - time + 2 * WRAP) % WRAP
                    last = (time + shift) % WRAP
                    seen = now
                }
                if (waiting) { waiting = false; start = i }
                if (shift != 0L) {
                    time = (time + shift) % WRAP
                    b[i + 6] = (time shr 25).toByte(); b[i + 7] = (time shr 17).toByte(); b[i + 8] = (time shr 9).toByte(); b[i + 9] = (time shr 1).toByte()
                    b[i + 10] = (u(i + 10) and 0x7f or ((time and 1).toInt() shl 7)).toByte()
                }
            }
            val s = i + 4 + field
            if (shift != 0L && u(i + 1) and 0x40 != 0 && u(i + 3) and 0x10 != 0 && 4 + field + 19 <= 188 && u(s) == 0 && u(s + 1) == 0 && u(s + 2) == 1
                && (u(s + 3) in 0xc0..0xef || u(s + 3) == 0xbd || u(s + 3) == 0xfd) && u(s + 6) and 0xc0 == 0x80) {
                if (u(s + 7) and 0x80 != 0) move(b, s + 9)
                if (u(s + 7) and 0x40 != 0) move(b, s + 14)
            }
            i += 188
        }
        return if (waiting) Triple(i, 0, 0) else Triple(i, start, i - start)
    }

    private fun move(b: ByteArray, at: Int) {
        fun u(n: Int) = b[at + n].toLong() and 0xff
        val time = ((u(0) shr 1 and 7 shl 30) or (u(1) shl 22) or (u(2) shr 1 shl 15) or (u(3) shl 7) or (u(4) shr 1)).plus(shift) % WRAP
        b[at] = (u(0) and 0xf1 or (time shr 30 shl 1)).toByte(); b[at + 1] = (time shr 22).toByte(); b[at + 2] = (time shr 15 and 0x7f shl 1 or 1).toByte()
        b[at + 3] = (time shr 7).toByte(); b[at + 4] = (time and 0x7f shl 1 or 1).toByte()
    }

    private companion object { const val WRAP = 1L shl 33; const val SECOND = 90_000L }
}
