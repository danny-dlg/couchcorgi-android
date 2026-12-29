package app.streambridge

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Xml
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Folders on the viewer's own network, reached over WebDAV. Their passwords and files never go to CouchCorgi's server.
 *  The same job as Folders.cs in the Windows app. */
class Folders(private val context: Context, private val server: () -> String) {
    private class Folder(val json: JSONObject) {
        val key: String = json.getString("key")
        val owner: String = json.getString("owner")
        val address = json.getString("address").toHttpUrlOrNull()!!
        fun at(path: List<String>): HttpUrl {
            if (path.any { it == "." || it == ".." }) throw Trouble("missing")
            return address.newBuilder().apply { if (address.pathSegments.last().isEmpty()) removePathSegment(address.pathSize - 1); path.forEach { addPathSegment(it) } }.build()
        }
    }
    /** What went wrong, as a word the page has a sentence for. */
    class Trouble(val word: String, val detail: String = "") : Exception(word)
    /** A client that trusts one certificate beyond the usual ones, and remembers one it turned down. */
    private class Link(val http: OkHttpClient, val refused: () -> String)

    private val prefs = context.getSharedPreferences("folders", Context.MODE_PRIVATE)
    private val work = Executors.newCachedThreadPool()
    private val links = ConcurrentHashMap<String, Link>()

    private fun saved() = JSONArray(prefs.getString("list", "[]")).let { a -> List(a.length()) { Folder(a.getJSONObject(it)) } }
    private fun keep(list: List<Folder>) = prefs.edit().putString("list", JSONArray(list.map { it.json }).toString()).apply()

    /** Answers one question from the page, on another thread. */
    fun ask(q: JSONObject, tell: (JSONObject) -> Unit) = work.execute {
        val owner = "${server()}#${q.optString("who")}"
        val answer = JSONObject().put("id", q.getInt("id"))
        try {
            when (q.getString("op")) {
                "add" -> {
                    val f = Folder(JSONObject().put("key", ByteArray(8).also { SecureRandom().nextBytes(it) }.hex()).put("owner", owner).put("name", q.getString("name"))
                        .put("address", address(q.getString("address"))).put("user", q.getString("user")).put("secret", seal(q.getString("password"))).put("print", q.optString("print")))
                    list(link(f), f, "")  // only a folder that opens is kept
                    synchronized(this) { keep(saved() + f) }
                    answer.put("key", f.key)
                }
                "remove" -> synchronized(this) { keep(saved().filter { it.owner != owner || it.key != q.getString("key") }) }
                "list" -> {
                    val f = saved().find { it.owner == owner && it.key == q.getString("key") } ?: throw Trouble("missing")
                    answer.put("items", list(lasting(f), f, q.getString("path")))
                }
                "folders" -> {}
                "saved", "save", "unsave", "kids", "place", "note", "books" -> Saved.of(context).ask(q, owner, server(), answer)
                else -> Tapes.of(context).ask(q, owner, server(), answer)
            }
            answer.put("folders", JSONArray(saved().filter { it.owner == owner }.map { JSONObject().put("key", it.key).put("name", it.json.getString("name")).put("address", it.json.getString("address")) }))
        } catch (e: Trouble) { answer.put("error", e.word).put("detail", e.detail)
        } catch (e: IOException) { answer.put("error", "unreachable")
        } catch (e: XmlPullParserException) { answer.put("error", "notdav")
        } catch (e: GeneralSecurityException) { answer.put("error", "password") }
        tell(answer)
    }

    private fun address(typed: String): String {
        val u = typed.trim().toHttpUrlOrNull()?.takeIf { it.username.isEmpty() } ?: throw Trouble("address")
        return u.newBuilder().query(null).fragment(null).build().toString().trimEnd('/') + "/"
    }

    private fun lasting(f: Folder) = links.getOrPut(f.key) { link(f) }

    /** Redirects are not followed, so the password only goes to the address that was typed. */
    private fun link(f: Folder): Link {
        val pinned = f.json.optString("print")
        var refused = ""
        val usual = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).run { init(null as KeyStore?); trustManagers.filterIsInstance<X509TrustManager>().first() }
        // Most NAS devices sign their own certificate. The viewer may accept that one, and only that one.
        fun accepted(c: X509Certificate): Boolean { val print = MessageDigest.getInstance("SHA-256").digest(c.encoded).hex().uppercase(); return (print == pinned).also { if (!it) refused = print } }
        val trust = @Suppress("CustomX509TrustManager") object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) = throw CertificateException()
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) =
                try { usual.checkServerTrusted(chain, type) } catch (e: CertificateException) { if (accepted(chain[0])) Unit else throw e }
            override fun getAcceptedIssuers(): Array<X509Certificate> = usual.acceptedIssuers
        }
        val plain = OkHttpClient()
        val sign = f.json.getString("user").takeIf { it.isNotEmpty() }?.let { Credentials.basic(it, open(f.json.getString("secret")), Charsets.UTF_8) }
        val http = plain.newBuilder().followRedirects(false).followSslRedirects(false).proxy(java.net.Proxy.NO_PROXY).connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .sslSocketFactory(SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory, trust)
            .hostnameVerifier { host, session -> plain.hostnameVerifier.verify(host, session) || accepted(session.peerCertificates[0] as X509Certificate) }
            .addInterceptor { chain -> chain.proceed(if (sign == null) chain.request() else chain.request().newBuilder().header("Authorization", sign).build()) }
            .build()
        return Link(http) { refused }
    }

    private fun of(owner: String, key: String) = saved().find { it.owner == owner && it.key == key } ?: throw Trouble("missing")

    /** Makes the folder a recording goes into, under the first name that is free. */
    fun make(owner: String, key: String, name: (Int) -> String): String {
        val f = of(owner, key)
        for (n in 1..9) {
            val code = lasting(f).http.newCall(Request.Builder().url(f.at(listOf(name(n), ""))).method("MKCOL", null).build()).execute().use { r -> if (r.isSuccessful) return name(n); if (r.code == 401) throw refusal(r); r.code }
            if (code == 507) throw Trouble("full")
            // 405 is the answer for a name that is taken, and also of a server that only lets us read.
            val taken = code == 405 && list(lasting(f), f, "").let { all -> (0 until all.length()).any { all.getJSONObject(it).getString("name") == name(n) } }
            if (!taken) break
        }
        throw Trouble("readonly")
    }

    /** Empty when the file arrived, otherwise what went wrong. */
    fun put(owner: String, key: String, path: String, from: File): String = try {
        val f = of(owner, key)
        val patient = lasting(f).http.newBuilder().writeTimeout(60, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
        patient.newCall(Request.Builder().url(f.at(path.split('/'))).put(from.asRequestBody("application/octet-stream".toMediaType())).build()).execute()
            .use { r -> if (r.isSuccessful) "" else if (r.code == 507 || r.code == 413) "full" else refusal(r).word }
    } catch (e: Trouble) { e.word } catch (e: IOException) { "unreachable" } catch (e: GeneralSecurityException) { "password" }

    /** Only ever a recording this app made. */
    fun erase(owner: String, key: String, path: String) {
        if (!path.endsWith(RECORDED) || '/' in path) return
        val f = saved().find { it.owner == owner && it.key == key } ?: return
        lasting(f).http.newCall(Request.Builder().url(f.at(listOf(path, ""))).delete().build()).execute().use { r -> if (!r.isSuccessful && r.code != 404) throw if (r.code == 401) refusal(r) else Trouble("readonly") }
    }

    private fun refusal(r: Response) = when (r.code) {
        401 -> Trouble(if (r.headers("WWW-Authenticate").let { all -> all.isEmpty() || all.any { it.startsWith("Basic", true) } }) "password" else "digest")
        403 -> Trouble("forbidden")
        404 -> Trouble("missing")
        in 301..399 -> Trouble("moved", r.header("Location") ?: "")
        500, in 502..599 -> Trouble("unreachable")
        else -> Trouble("notdav")
    }

    private fun list(link: Link, f: Folder, path: String): JSONArray {
        val where = f.at(path.split('/').filter { it.isNotEmpty() } + "")
        val ask = Request.Builder().url(where).header("Depth", "1").method("PROPFIND",
            """<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/></prop></propfind>""".toRequestBody("application/xml; charset=utf-8".toMediaType())).build()
        val found = try { link.http.newCall(ask).execute().use { r -> if (r.code != 207) throw refusal(r); read(where, r.body!!.byteStream()) } }
        catch (e: IOException) { throw if (link.refused().isNotEmpty() && e is javax.net.ssl.SSLException) Trouble("certificate", link.refused()) else e }
        if (found.isEmpty()) throw Trouble("notdav")
        // The folder lists itself too. Its path is the shortest; a proxy in between may have changed how it starts.
        val self = found.minBy { it.first.size }
        return JSONArray(found.filter { it !== self }.map { it.second.put("name", it.first.last()) })
    }

    private fun read(where: HttpUrl, xml: InputStream): List<Pair<List<String>, JSONObject>> {
        val found = mutableListOf<Pair<List<String>, JSONObject>>()
        val p = Xml.newPullParser()
        p.setInput(xml, null)
        var href: List<String>? = null
        var one = JSONObject()
        while (p.next() != XmlPullParser.END_DOCUMENT) {
            if (p.namespace != "DAV:") continue
            if (p.eventType == XmlPullParser.START_TAG) when (p.name) {
                "response" -> { href = null; one = JSONObject().put("folder", false).put("size", 0).put("changed", 0) }
                "href" -> if (href == null) href = where.resolve(p.nextText().trim())?.pathSegments?.filter { it.isNotEmpty() }
                "collection" -> one.put("folder", true)
                "getcontentlength" -> one.put("size", p.nextText().trim().toLongOrNull() ?: 0)
                "getlastmodified" -> one.put("changed", runCatching { SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(p.nextText().trim())!!.time }.getOrDefault(0))
            } else if (p.eventType == XmlPullParser.END_TAG && p.name == "response") href?.let { found += it to one }
        }
        return found
    }

    // Passwords are saved under a key that never leaves this device's own key store.
    private fun lock(): SecretKey = KeyStore.getInstance("AndroidKeyStore").run {
        load(null)
        getKey("folders", null) as SecretKey? ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("folders", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    @Synchronized private fun seal(text: String): String = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, lock()); Base64.encodeToString(iv + doFinal(text.toByteArray()), Base64.NO_WRAP) }
    @Synchronized private fun open(sealed: String): String = Base64.decode(sealed, Base64.NO_WRAP).let { b ->
        Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, lock(), GCMParameterSpec(128, b, 0, 12)); String(doFinal(b, 12, b.size - 12)) }
    }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    /** Reads nas://key/path for the player. */
    @OptIn(UnstableApi::class)
    inner class Source : BaseDataSource(true) {
        private var spec: DataSpec? = null
        private var call: Call? = null
        private var answer: Response? = null
        private var body: InputStream? = null
        private var at = 0L
        private var left = 0L
        private var parts = emptyList<Pair<String, Long>>()  // the pieces of a recording, which play as one
        private var part = 0L  // what is left of the current one

        private var here: FileDataSource? = null  // a copy on this device

        override fun getUri(): Uri? = spec?.uri

        override fun open(spec: DataSpec): Long {
            this.spec = spec
            transferInitializing(spec)
            if (spec.uri.host == "saved") {
                val copy = Saved.of(context).file(spec.uri.lastPathSegment ?: "")
                return FileDataSource().also { here = it }.open(spec.withUri(Uri.fromFile(copy))).also { transferStarted(spec) }
            }
            at = spec.position
            parts = emptyList()
            val path = spec.uri.pathSegments
            if (path.last().endsWith(RECORDED)) {
                val f = saved().find { it.key == spec.uri.host } ?: throw DataSourceException("No such folder", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
                val all = try { list(lasting(f), f, path.joinToString("/")) } catch (e: Trouble) { throw IOException(e) } catch (e: GeneralSecurityException) { throw IOException(e) } catch (e: XmlPullParserException) { throw IOException(e) }
                parts = List(all.length()) { all.getJSONObject(it) }.filter { it.getString("name").endsWith(".ts") }.map { it.getString("name") to it.getLong("size") }.sortedBy { it.first }
                val whole = parts.sumOf { it.second }
                if (at > whole || parts.isEmpty()) throw DataSourceException("Past the end", null, if (parts.isEmpty()) PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND else PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
                left = whole - at
                if (left > 0) ask()
            } else left = ask()
            if (spec.length != C.LENGTH_UNSET.toLong()) left = if (left < 0) spec.length else minOf(left, spec.length)
            transferStarted(spec)
            return left
        }

        /** Gives back how many bytes follow, or -1 if the NAS does not say. */
        private fun ask(): Long {
            val uri = spec!!.uri
            val f = saved().find { it.key == uri.host } ?: throw DataSourceException("No such folder", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
            val link = try { lasting(f) } catch (e: GeneralSecurityException) { throw IOException(e) }
            var from = at
            val piece = parts.find { p -> (from < p.second).also { if (!it) from -= p.second } }
            part = if (piece == null) Long.MAX_VALUE else piece.second - from
            call = link.http.newCall(Request.Builder().url(f.at(uri.pathSegments + listOfNotNull(piece?.first))).header("Range", "bytes=$from-").header("Accept-Encoding", "identity").build())
            val r = call!!.execute()
            // Without ranges only the start can be read, and nothing can be skipped.
            if (r.code != 206 && (r.code != 200 || from > 0)) {
                r.close()
                throw DataSourceException("Answer ${r.code}", null, if (r.code == 416) PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE else PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
            }
            answer = r
            body = r.body!!.byteStream()
            return r.body!!.contentLength()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            here?.let { h -> return h.read(buffer, offset, length).also { if (it > 0) bytesTransferred(it) } }
            if (left == 0L) return C.RESULT_END_OF_INPUT
            var tries = 0
            while (true) try {
                if (part == 0L) drop()
                if (body == null) ask()
                val n = body!!.read(buffer, offset, if (left > 0) minOf(left, part, length.toLong()).toInt() else length)
                if (n < 0) { if (left > 0) throw IOException("Cut off") else return C.RESULT_END_OF_INPUT }
                at += n
                if (left > 0) left -= n
                part -= n
                bytesTransferred(n)
                return n
            } catch (e: IOException) {
                drop()
                if (e is java.io.InterruptedIOException && Thread.interrupted() || e is DataSourceException || tries == 3) throw e
                Thread.sleep(500L shl tries++)
            }
        }

        private fun drop() { answer?.close(); answer = null; body = null }
        override fun close() { if (spec == null) return; here?.close(); here = null; call?.cancel(); drop(); spec = null; transferEnded() }
    }
    @OptIn(UnstableApi::class) val source = DataSource.Factory { Source() }

    companion object { const val RECORDED = "(recording)" }
}
