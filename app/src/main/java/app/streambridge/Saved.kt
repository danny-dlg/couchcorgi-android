package app.streambridge

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Recordings, books and the viewer's own files, copied onto this device to have without a connection. The page's end is web/src/saved.tsx;
 *  assets/offline.html shows them while CouchCorgi cannot be reached. Beside a book lie its cover (.jpg), what it is called (.json) and,
 *  for each profile, where it is and what it marked (.<profile>.json). What those say is the page's business, see web/src/reader/device. */
class Saved private constructor(private val context: Context) {
    private class Copy(val json: JSONObject) {
        val id = json.getInt("id")
        val owner: String = json.getString("owner")
        val source: String = json.getString("source")  // what it is a copy of, so it is not made twice
        val name: String = json.getString("name")
        val file: String = json.getString("file")
        @Volatile var from: String = json.getString("from")  // nas://… or a link on CouchCorgi's server
        @Volatile var cell = json.optBoolean("cell")
        @Volatile var status: String = json.getString("status")  // waiting | saving | done | failed
        @Volatile var error: String = json.optString("error")
        @Volatile var bytes = json.optLong("bytes")
        @Volatile var total = json.optLong("total")
        @Volatile var at = json.optDouble("at", 0.0)
        @Volatile var of = json.optDouble("of", 0.0)
        @Volatile var kids = json.optBoolean("kids")  // a grown-up said kids may watch it here
        @Volatile var gone = false
        @Volatile var through = 0  // the port here from which a tunnel leads to it, while it is being copied
        val book get() = source.startsWith("book/")
        fun write(): JSONObject = json.put("from", from).put("cell", cell).put("status", status).put("error", error).put("bytes", bytes).put("total", total).put("at", at).put("of", of).put("kids", kids)
        fun tell() = JSONObject().put("id", id).put("source", source).put("name", name).put("file", file).put("status", status).put("error", error).put("bytes", bytes).put("total", total).put("at", at).put("of", of).put("kids", kids)
    }
    /** Trying again would not help. */
    private class Refused(message: String) : Exception(message)

    private val prefs = context.getSharedPreferences("saved", Context.MODE_PRIVATE)
    private val folder get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "saved").apply { mkdirs() }
    private val copies = JSONArray(prefs.getString("list", "[]")).let { a -> MutableList(a.length()) { Copy(a.getJSONObject(it)) } }
    private val folders = Folders(context) { "" }
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    private var busy = false

    private fun keep() = synchronized(copies) { prefs.edit().putString("list", JSONArray(copies.map { it.write() }).toString()).commit() }
    private fun next() = synchronized(copies) { copies.find { it.status == "waiting" || it.status == "saving" } }
    fun any(server: String) = synchronized(copies) { copies.any { it.status == "done" && it.owner.startsWith("$server#") } }
    /** Only the plain name counts, so nothing outside the folder can be opened. */
    fun file(name: String) = File(folder, File(name).name)
    /** A finished copy that may be opened now, for the page. */
    fun copy(name: String, server: String) = synchronized(copies) { copies.find { it.file == name && it.status == "done" && it.owner.startsWith("$server#") && (it.kids || !prefs.getBoolean("kid", false)) } }?.let { file(it.file) }
    fun cover(name: String, server: String) = copy(name, server)?.let { file(it.name + ".jpg") }?.takeIf { it.exists() }
    /** Everything that belongs to a copy, except the copy. */
    private fun beside(t: Copy) = folder.listFiles { f -> f.name.startsWith(t.file + ".") } ?: emptyArray()
    private fun write(name: String, text: String) { val new = file("$name.new"); new.writeText(text); if (!new.renameTo(file(name))) throw IOException("Not written") }
    private fun read(name: String) = file(name).takeIf { it.exists() }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }

    /** Goes on with what is not finished. Android allows it only while the app is on the screen. */
    fun begin() {
        if (next() != null) try { ContextCompat.startForegroundService(context, Intent(context, Saver::class.java)) } catch (_: IllegalStateException) { }
    }

    fun ask(q: JSONObject, owner: String, server: String, answer: JSONObject) {
        // Without a connection nobody can pick a profile, so the one picked last counts.
        if (q.has("kid")) prefs.edit().putBoolean("kid", q.getBoolean("kid")).apply()
        val kid = if (q.has("kid")) q.getBoolean("kid") else prefs.getBoolean("kid", false)
        if (q.has("profile")) prefs.edit().putInt("profile", q.getInt("profile")).apply()
        val profile = if (q.has("profile")) q.getInt("profile") else prefs.getInt("profile", 0)
        fun mine() = synchronized(copies) { copies.find { (it.owner == owner || q.optBoolean("all") && it.owner.startsWith("$server#")) && it.id == q.getInt("copy") } }
        when (q.getString("op")) {
            "save" -> {
                val from = q.getString("from").let { if (it.startsWith("/")) server.trimEnd('/') + it else it }
                if (!from.startsWith("nas://") && !from.startsWith(server.trimEnd('/') + "/")) throw Folders.Trouble("address")
                synchronized(copies) {
                    val old = copies.find { it.owner == owner && it.source == q.getString("source") }
                    if (old == null) {
                        val id = (copies.maxOfOrNull { it.id } ?: 0) + 1
                        val plain = q.getString("name").replace(Regex("""[\\/:*?"<>|\x00-\x1f#%\s]+"""), " ").trim(' ', '.').take(90).ifEmpty { "Video" }
                        copies += Copy(JSONObject().put("id", id).put("owner", owner).put("source", q.getString("source")).put("name", q.getString("name"))
                            .put("file", "$plain [$id].${q.getString("kind").filter { it.isLetterOrDigit() }.take(5).ifEmpty { "mkv" }}").put("from", from).put("cell", q.optBoolean("cell")).put("status", "waiting"))
                    } else if (old.status != "done") { old.from = from; old.cell = q.optBoolean("cell"); old.error = ""; if (old.status == "failed") old.status = "waiting" }
                }
                q.optJSONObject("about")?.let { about -> synchronized(copies) { copies.find { it.owner == owner && it.source == q.getString("source") } }?.let { write(it.file + ".json", about.toString()) } }
                keep()
                begin()
            }
            "unsave" -> mine()?.let { t ->
                t.gone = true
                synchronized(copies) { copies -= t }
                file(t.file).delete()
                for (f in beside(t)) f.delete()
                keep()
            }
            // Where a profile is in a book. Several may read the same copy.
            "note" -> mine()?.let { if (!kid || it.kids) write("${it.file}.$profile.json", q.getJSONObject("text").toString()) }
            "books" -> {
                val books = synchronized(copies) { copies.filter { it.book && it.status == "done" && (it.owner == owner || q.optBoolean("all") && it.owner.startsWith("$server#")) && (!kid || it.kids) } }
                answer.put("books", JSONArray(books.map { it.tell().put("about", read(it.file + ".json")).put("note", read("${it.file}.$profile.json")).put("cover", file(it.file + ".jpg").exists()) }))
                return
            }
            "kids" -> mine()?.let { it.kids = q.getBoolean("on"); keep() }
            "place" -> synchronized(copies) { copies.find { it.file == q.getString("path") } }?.let { it.at = q.getDouble("at"); it.of = q.getDouble("of"); keep() }
        }
        answer.put("saved", synchronized(copies) { JSONArray(copies.filter { (it.owner == owner || q.optBoolean("all") && it.owner.startsWith("$server#")) && (!kid || it.kids && it.status == "done") }.map { it.tell() }) })
        answer.put("room", folder.usableSpace)
    }

    private fun metered() = context.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered

    /** One after the other, until nothing is left. */
    private fun work(show: (String, Int) -> Unit, over: () -> Unit) {
        synchronized(copies) { if (busy) return; busy = true }
        thread(name = "saving") {
            var idle = 0
            while (true) {
                val t = next() ?: break
                if (!t.cell && metered()) {
                    if (t.status != "waiting" || t.error.isEmpty()) { t.status = "waiting"; t.error = "Waits for Wi-Fi. If you close the app, open it again there."; keep() }
                    if (idle++ > 120) break
                    show("Waiting for Wi-Fi", -1)
                    for (i in 1..15) if (!t.cell && !t.gone) Thread.sleep(1000)
                    continue
                }
                idle = 0
                t.status = "saving"
                t.error = ""
                keep()
                try {
                    fetch(t, show)
                    if (t.book && !t.gone) cover(t)
                    if (!t.gone) t.status = "done"
                } catch (e: Refused) { t.status = "failed"; t.error = e.message!!
                } catch (e: Exception) { t.status = "failed"; t.error = "The connection was lost. Try again when you are back on it." }
                if (t.gone) for (f in beside(t) + file(t.file)) f.delete()
                keep()
            }
            synchronized(copies) { busy = false }
            over()
        }
    }

    private fun fetch(t: Copy, show: (String, Int) -> Unit) {
        val part = file(t.file + ".part")
        var tries = 0
        while (!t.gone) {
            val had = part.length()
            try {
                if (t.from.startsWith("nas://")) nas(t, part, show) else web(t, part, show)
                if (t.gone) return
                if (t.total > 0 && part.length() < t.total) throw IOException("Cut off")
                if (!part.renameTo(file(t.file))) throw Refused("The file could not be saved.")
                t.bytes = file(t.file).length()
                t.total = t.bytes
                return
            } catch (e: IOException) {
                if (folder.usableSpace < SPARE / 4) throw Refused("This device is full.")
                if (part.length() == had) t.through = if (t.through == 0) tunnel(t) else 0  // away from home there may be only this way
                tries = if (part.length() > had) 1 else tries + 1
                if (tries > 6) throw e
                Thread.sleep(2000L * tries)
                if (!t.cell && metered()) throw e
            }
        }
    }

    private fun get(address: String) = http.newCall(Request.Builder().url(address).build()).execute()

    /** The other way home. The link says where it leads, if the CouchCorgi Server is there. */
    private fun tunnel(t: Copy): Int = if (t.from.startsWith("nas://")) 0 else try {
        val way = get("${t.from}?ask=tunnel").use { if (it.isSuccessful) JSONObject(it.body!!.string()) else null }
        val port = java.util.concurrent.CompletableFuture<Int>()
        if (way == null) 0 else { Tunnel.of(context).join(way) { port.complete(it.optInt("port")) }; port.get(15, TimeUnit.SECONDS) }
    } catch (_: Exception) { 0 }

    /** It is nice to have, so nothing is said if it does not come. */
    private fun cover(t: Copy) {
        try { get("${t.from}?ask=cover").use { if (it.isSuccessful) file(t.file + ".jpg").writeBytes(it.body!!.bytes()) } } catch (_: IOException) { }
    }

    private fun web(t: Copy, part: File, show: (String, Int) -> Unit) {
        val had = part.length()
        http.newCall(Request.Builder().url(if (t.through > 0) "${t.from}?through=${t.through}" else t.from).header("Range", "bytes=$had-").header("Accept-Encoding", "identity").build()).execute().use { r ->
            if (r.code == 416 && had > 0 && had == t.total) return
            if (r.code in 400..499) throw Refused(try { JSONObject(r.body!!.string()).getString("detail") } catch (_: JSONException) { "The file is not there any more." })
            if (!r.isSuccessful) throw IOException("Answer ${r.code}")
            val from = if (r.code == 206) had else 0L
            val length = r.body!!.contentLength()
            copy(t, part, from, if (length < 0) -1 else from + length, show) { b -> r.body!!.byteStream().read(b) }
        }
    }

    @OptIn(UnstableApi::class)
    private fun nas(t: Copy, part: File, show: (String, Int) -> Unit) {
        val had = part.length()
        if (had > 0 && had == t.total) return
        val source = folders.source.createDataSource()
        try {
            val length = source.open(DataSpec(Uri.parse(t.from), had, C.LENGTH_UNSET.toLong()))
            copy(t, part, had, if (length < 0) -1 else had + length, show) { b -> source.read(b, 0, b.size) }
        } finally { source.close() }
    }

    private fun copy(t: Copy, part: File, from: Long, total: Long, show: (String, Int) -> Unit, read: (ByteArray) -> Int) {
        if (total > 0) t.total = total
        if (total - from > folder.usableSpace - SPARE) throw Refused("Not enough room on this device.")
        FileOutputStream(part, from > 0).use { out ->
            val b = ByteArray(1 shl 17)
            var at = from
            var told = 0L
            while (!t.gone) {
                val n = read(b)
                if (n < 0) break
                out.write(b, 0, n)
                at += n
                t.bytes = at
                if (System.currentTimeMillis() - told > 1000) {
                    told = System.currentTimeMillis()
                    show(t.name, if (t.total > 0) (at * 100 / t.total).toInt() else -1)
                    if (!t.cell && metered()) throw IOException("On mobile data now")
                }
            }
        }
    }

    companion object {
        private const val SPARE = 300L shl 20  // stays free, or the device itself gets into trouble
        @Volatile private var one: Saved? = null
        fun of(context: Context) = one ?: synchronized(this) { one ?: Saved(context.applicationContext).also { one = it } }
    }

    /** Keeps the app going while it copies. */
    class Saver : Service() {
        private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "streambridge:saving") }
        @Suppress("DEPRECATION")  // the replacement only counts while the screen is on
        private val wifi by lazy { applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "streambridge:saving") }

        override fun onBind(intent: Intent?) = null
        override fun onDestroy() { if (awake.isHeld) awake.release(); if (wifi.isHeld) wifi.release(); super.onDestroy() }
        private fun note(text: String, percent: Int) = NotificationCompat.Builder(this, "saving").setSmallIcon(R.drawable.note).setContentTitle("Saving to this device").setContentText(text)
            .setContentIntent(PendingIntent.getActivity(this, 5, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setProgress(100, maxOf(percent, 0), percent < 0).setOngoing(true).setOnlyAlertOnce(true).build()

        override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("saving", "Saving to this device", NotificationManager.IMPORTANCE_LOW))
            ServiceCompat.startForeground(this, 6, note("", -1), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
            if (!awake.isHeld) { awake.acquire(6 * 3_600_000L); wifi.acquire() }
            of(this).work({ text, percent -> manager.notify(6, note(text, percent)) }, { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf() })
            return START_NOT_STICKY
        }
        // Android allows six hours a day. The rest follows when the app is opened again.
        override fun onTimeout(id: Int, type: Int) { stopSelf() }
    }
}
