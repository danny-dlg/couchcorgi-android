package app.streambridge

import android.app.Application
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray

/** CouchCorgi got a new address (`-PwasServer` when building). What this app keeps under the old one moves over the first time it starts.
 *  Here, because a recording may start the app without its window. The same job as Moved.cs in the Windows app. */
class Moved : Application() {
    override fun onCreate() {
        super.onCreate()
        val (was, now) = BuildConfig.WAS.trimEnd('/') to BuildConfig.SERVER.trimEnd('/')
        if (was.isEmpty() || was == now) return
        val app = getSharedPreferences("app", Context.MODE_PRIVATE)
        app.getString("server", null)?.let { if (it.trimEnd('/') == was) app.edit().remove("server").commit() else return }  // somebody's own CouchCorgi
        for (name in listOf("folders", "tapes", "saved")) {
            val prefs = getSharedPreferences(name, Context.MODE_PRIVATE)
            val list = JSONArray(prefs.getString("list", "[]"))
            var moved = false
            for (i in 0 until list.length()) for ((key, end) in listOf("owner" to "#", "link" to "/", "from" to "/")) {
                val old = list.getJSONObject(i).optString(key)
                if (old.startsWith(was + end)) { list.getJSONObject(i).put(key, now + old.removePrefix(was)); moved = true }
            }
            if (moved) prefs.edit().putString("list", list.toString()).commit()
        }
    }

    companion object {
        /** Signed in there is signed in here: both addresses lead to the same CouchCorgi. True when there was something to take along. */
        fun signIn(server: String): Boolean {
            val was = BuildConfig.WAS.trimEnd('/')
            if (was.isEmpty() || server.trimEnd('/') != BuildConfig.SERVER.trimEnd('/')) return false
            val cookies = CookieManager.getInstance()
            fun of(address: String) = cookies.getCookie("$address/api/")?.split("; ")?.find { it.startsWith("sb_session=") }
            val old = of(was) ?: return false
            if (of(server.trimEnd('/')) == null) cookies.setCookie("$server/api/", "$old; Path=/api; Max-Age=2592000; HttpOnly; SameSite=Lax" + if (server.startsWith("https")) "; Secure" else "")
            cookies.setCookie("$was/api/", "sb_session=; Path=/api; Max-Age=0")
            cookies.flush()
            return true
        }

        /** What the pages remember themselves, such as where a film on the NAS was left, is kept per address too. Without a connection it stays behind. */
        fun pages(web: WebView, then: () -> Unit) {
            val usual = web.webViewClient
            var kept = ""
            var over = false
            fun done() { if (!over) { over = true; web.webViewClient = usual; then() } }
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (kept.isEmpty()) view.evaluateJavascript("(()=>{try{return Object.entries(localStorage)}catch{return []}})()") { found ->
                        kept = found
                        if (found.startsWith("[[")) view.loadUrl(BuildConfig.SERVER.trimEnd('/') + QUIET) else done()
                    } else view.evaluateJavascript("try{for(const [k,v] of $kept)localStorage[k]??=v}catch{}") { done() }
                }
            }
            web.loadUrl(BuildConfig.WAS.trimEnd('/') + QUIET)
            web.postDelayed(::done, 10_000)
        }
        private const val QUIET = "/api/health"  // an address of ours that starts nothing
    }
}
