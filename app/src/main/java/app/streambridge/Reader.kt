package app.streambridge

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/** Answers for addresses under /on-device/ on CouchCorgi's own address, so that saved books open in the same reader and with the same settings, also
 *  when nothing else answers. The reader is made from web/src/reader/device and lies in the app (assets/reader). */
class Reader(private val context: Context, private val server: () -> String) {
    /** Called on another thread. */
    fun answer(uri: Uri, method: String): WebResourceResponse? {
        val path = uri.path?.takeIf { it.startsWith(HERE) }?.removePrefix(HERE) ?: return null
        if (method != "GET") return nothing()
        return try {
            when (path.substringBefore('/')) {
                "app" -> {
                    val name = path.substringAfter('/')
                    ok(TYPES[name.substringAfterLast('.')] ?: "application/octet-stream", context.assets.open("reader/$name"), "Content-Security-Policy" to POLICY)
                }
                "cover" -> ok("image/jpeg", Saved.of(context).cover(path.substringAfter('/'), server())!!.inputStream())
                "file" -> file(Saved.of(context).copy(path.substringAfter('/'), server())!!, uri.getQueryParameter("part"))
                else -> nothing()
            }
        } catch (_: IOException) { nothing() } catch (_: NullPointerException) { nothing() }
    }

    /** `part` stands in the address, because a WebView skips by itself what a Range header leaves out. */
    private fun file(file: File, part: String?): WebResourceResponse {
        val size = file.length()
        val (from, to) = Regex("""(\d{1,15})-(\d{1,15})""").matchEntire(part ?: "0-${size - 1}")?.destructured?.let { (a, b) -> a.toLong() to minOf(b.toLong(), size - 1) } ?: return nothing()
        if (from > to) return nothing()
        val whole = RandomAccessFile(file, "r").apply { seek(from) }
        return ok("application/octet-stream", Part(whole, to - from + 1), "Content-Range" to "bytes $from-$to/$size", "Content-Length" to "${to - from + 1}", "Cache-Control" to "no-store")
    }

    private class Part(private val file: RandomAccessFile, private var left: Long) : InputStream() {
        override fun read(): Int { val one = ByteArray(1); return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 255 }
        override fun read(b: ByteArray, at: Int, most: Int): Int {
            if (left <= 0) return -1
            return file.read(b, at, minOf(most.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }
        override fun available() = minOf(left, Int.MAX_VALUE.toLong()).toInt()
        override fun close() = file.close()
    }

    private fun ok(type: String, body: InputStream, vararg more: Pair<String, String>) =
        WebResourceResponse(type, if (type.startsWith("text/")) "utf-8" else null, 200, "OK", mapOf("X-Content-Type-Options" to "nosniff", "Referrer-Policy" to "no-referrer") + more, body)
    private fun nothing() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))

    companion object {
        const val HERE = "/on-device/"
        // Books are web pages inside. This keeps their scripts from running and lets none of them call anywhere.
        private const val POLICY = "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self' 'unsafe-inline' blob:; img-src 'self' blob: data:; font-src 'self' blob: data:; media-src blob: data:; " +
            "frame-src blob:; connect-src 'self' blob:; worker-src 'self' blob:; base-uri 'none'; form-action 'none'; frame-ancestors 'self'"
        private val TYPES = mapOf("html" to "text/html", "js" to "text/javascript", "mjs" to "text/javascript", "css" to "text/css", "json" to "application/json", "wasm" to "application/wasm", "svg" to "image/svg+xml", "woff2" to "font/woff2", "woff" to "font/woff", "txt" to "text/plain")
    }
}
