package app.streambridge

import android.content.pm.PackageManager
import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager.FEATURE_LEANBACK
import android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.util.Rational
import android.view.KeyEvent
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/** CouchCorgi's own pages, with a player behind them that handles every format. */
class MainActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private lateinit var web: WebView
    private lateinit var player: Player
    private lateinit var updater: Updater
    private val folders by lazy { Folders(applicationContext) { server } }
    private val reader by lazy { Reader(applicationContext) { server } }
    private var watching = false
    private var quietField = false
    private var openingKeyboard = false
    private var failed = false
    private var settled = true  // false: the back key would still lead to the old address
    private var fresh = false  // the page for no connection was just opened
    private var files: ValueCallback<Array<Uri>>? = null
    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private var server: String
        get() = prefs.getString("server", null) ?: BuildConfig.SERVER
        set(value) = prefs.edit().putString("server", value).apply()

    private val notes = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val pick = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        files?.onReceiveValue(if (uri == null) null else arrayOf(uri))
        files = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        root = FrameLayout(this)
        setContentView(root)
        paint()
        player = Player(this, root, folders) { report ->
            web.evaluateJavascript("window.onStreamBridge&&window.onStreamBridge($report)", null)
            if (report.has("playing") || report.has("width") || report.has("ended")) small()
        }
        ContextCompat.registerReceiver(this, button, IntentFilter(BUTTON), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (BuildConfig.SERVER.startsWith("http://127.0.0.1") || BuildConfig.SERVER.startsWith("http://localhost")) WebView.setWebContentsDebuggingEnabled(true)  // test builds only
        updater = Updater(this, { server }, { watching || player.listening || Tapes.of(this).recording })
        web = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            defaultFocusHighlightEnabled = false  // the page draws its own
            // The page chooses the next song, also while the app is not on the screen.
            setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = packageManager.hasSystemFeature(FEATURE_LEANBACK)  // on a TV the page chooses its width
            settings.mediaPlaybackRequiresUserGesture = false
            addJavascriptInterface(Bridge(), "StreamBridgeApp")
            webViewClient = Pages()
            webChromeClient = Chrome()
        }
        root.addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        ViewCompat.setOnApplyWindowInsetsListener(web) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            (view.layoutParams as FrameLayout.LayoutParams).let {
                if (watching) it.setMargins(0, 0, 0, 0) else it.setMargins(bars.left, bars.top, bars.right, bars.bottom)
                view.layoutParams = it
            }
            WindowInsetsCompat.CONSUMED
        }
        onBackPressedDispatcher.addCallback(this) {
            // An open list or panel on the page closes first.
            web.evaluateJavascript("!!(window.streambridgeBack&&window.streambridgeBack())") { closed ->
                if (closed == "true") return@evaluateJavascript
                if (web.canGoBack()) web.goBack() else if (watching) web.loadUrl(server) else if (player.listening) moveTaskToBack(true) else finish()
            }
        }
        web.requestFocus()
        val first = page(intent) ?: server
        if (server.isEmpty()) askServer() else if (Moved.signIn(server)) Moved.pages(web) { settled = false; web.loadUrl(first) } else web.loadUrl(first)
        onNewIntent(intent)
        Tapes.of(this).arm()
        Saved.of(this).begin()
    }

    // On phones, what is playing goes on in a small window when the viewer leaves the app.
    private val floats by lazy { packageManager.hasSystemFeature(FEATURE_PICTURE_IN_PICTURE) && !packageManager.hasSystemFeature(FEATURE_LEANBACK) }
    private val button = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { if (player.playing) player.pause() else player.play() }
    }

    private fun smallWindow(): PictureInPictureParams {
        val on = player.playing
        val press = PendingIntent.getBroadcast(this, 0, Intent(BUTTON).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
        val name = if (on) "Pause" else "Play"
        val icon = Icon.createWithResource(this, if (on) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
        // Android refuses anything narrower or wider than this.
        val shape = player.shape?.let { if (it > WIDEST) WIDEST else if (it < TALLEST) TALLEST else it } ?: Rational(16, 9)
        return PictureInPictureParams.Builder().setAspectRatio(shape).setSourceRectHint(player.place)
            .setActions(listOf(RemoteAction(icon, name, name, press)))
            .apply { if (Build.VERSION.SDK_INT >= 31) setAutoEnterEnabled(watching && on) }.build()
    }

    /** Tells Android what the small window looks like now, and whether leaving should open one. */
    private fun small() { if (floats) setPictureInPictureParams(smallWindow()) }

    // Newer Android does this by itself, more smoothly.
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (floats && Build.VERSION.SDK_INT < 31 && watching && player.playing && files == null) enterPictureInPictureMode(smallWindow())
    }

    override fun onPictureInPictureModeChanged(isSmall: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(isSmall, config)
        uncover()
    }

    /** The page's controls are too small to use there. Only see-through: a hidden page would be slowed down, and the stream closed. */
    private fun uncover() { web.alpha = if (isInPictureInPictureMode && watching) 0f else 1f }

    override fun onStart() { super.onStart(); Alerts.open = true; updater.check() }
    // Android may end the app any time after this, and the sign-in would be lost with it.
    override fun onStop() { super.onStop(); Alerts.open = false; if (!player.listening) player.pause(); CookieManager.getInstance().flush() }
    // The remote's OK on a text field opens the keyboard. Moving across the field does not.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER && (quietField || openingKeyboard)) {
            openingKeyboard = event.action == KeyEvent.ACTION_DOWN
            if (openingKeyboard && event.repeatCount == 0) {
                web.evaluateJavascript("window.streambridgeType&&window.streambridgeType()", null)
                web.postDelayed({ getSystemService(InputMethodManager::class.java).showSoftInput(web, 0) }, 200)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onDestroy() { unregisterReceiver(button); updater.close(); player.release(); web.destroy(); super.onDestroy() }

    private fun askServer(problem: String? = null) {
        val field = EditText(this).apply { setText(server.ifEmpty { "https://" }); inputType = InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_CLASS_TEXT }
        AlertDialog.Builder(this).setTitle(problem ?: "Address of your CouchCorgi").setView(field).setCancelable(false)
            .setPositiveButton(if (problem == null) "Open" else "Try again") { _, _ ->
                val typed = field.text.toString().trim().trimEnd('/')
                if (Uri.parse(typed).host.isNullOrEmpty()) askServer() else { server = typed; failed = false; web.loadUrl(typed) }
            }.show()
    }

    private fun ours(uri: Uri) = Uri.parse(server).let { it.scheme == uri.scheme && it.authority == uri.authority }

    /** Where the tapped note about a game leads. */
    private fun page(intent: Intent) = intent.getStringExtra(Alerts.PAGE)?.takeIf { it.startsWith("/") && server.isNotEmpty() }?.let { server.trimEnd('/') + it }

    private fun outside(uri: Uri) {
        try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: ActivityNotFoundException) { }
    }

    private inner class Pages : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = if (ours(request.url)) reader.answer(request.url, request.method) else null
        // The player and sign-in are only for CouchCorgi's own pages; every other address opens in the browser.
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (ours(request.url)) return false
            // A book's page: a window inside ours, made by our own page.
            if (!request.isForMainFrame && request.url.scheme == "blob" && ours(Uri.parse(request.url.schemeSpecificPart))) return false
            if (request.url.scheme == "https" || request.url.scheme == "http") outside(request.url)
            return true
        }
        // The page that was playing something is gone, so nothing may play on behind the new one.
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) { if (watching) watch(false) else player.stop() }
        // Otherwise the back key would lead to the page that did not load.
        // Only once, because this is also called when that page opens its player.
        override fun onPageFinished(view: WebView, url: String) {
            if (!settled) { settled = true; view.clearHistory() }
            if (url == OFFLINE && fresh) { fresh = false; view.clearHistory() }
        }
        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame || failed) return
            if (Saved.of(this@MainActivity).any(server)) { fresh = true; return view.loadUrl(OFFLINE) }  // what is on the device plays anyway
            failed = true
            view.loadUrl("about:blank")
            askServer("CouchCorgi is not answering")
        }
    }

    private inner class Chrome : WebChromeClient() {
        // Otherwise a grey play symbol covers the picture behind the page.
        override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
            files?.onReceiveValue(null)
            files = callback
            pick.launch("*/*")
            return true
        }
    }

    private fun digest(text: String) = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()), FLAGS)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        page(intent)?.let { if (web.url != null) web.loadUrl(it) }
        intent.removeExtra(Alerts.PAGE)
        val uri = intent.data?.takeIf { it.scheme == "streambridge" } ?: return
        val detail = JSONObject().put("code", uri.getQueryParameter("code") ?: "").put("notice", uri.getQueryParameter("notice") ?: "")
            .put("verifier", prefs.getString("verifier", ""))
        prefs.edit().remove("verifier").apply()
        web.evaluateJavascript("window.dispatchEvent(new CustomEvent('streambridge-signin',{detail:$detail}))", null)
    }

    /** The color set the page wore last, see `wall`. The one from the theme stands in until there is one. */
    private fun paint() {
        val color = Color.parseColor(prefs.getString("wall", null) ?: return)
        window.setBackgroundDrawable(ColorDrawable(color))
        val light = Color.luminance(color) > 0.5f
        WindowInsetsControllerCompat(window, root).apply { isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light }
    }

    private fun watch(on: Boolean) {
        watching = on
        if (!on) player.stop()
        root.setBackgroundColor(if (on) Color.BLACK else Color.TRANSPARENT)
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        if (on) window.addFlags(FLAG_KEEP_SCREEN_ON) else window.clearFlags(FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (on) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(web)
        small()
        if (on) uncover() else web.postDelayed({ if (!isDestroyed) uncover() }, 1500)  // the next episode may follow
    }

    /** What the pages may ask of the app. Called on another thread. */
    @Suppress("unused")
    private inner class Bridge {
        private fun main(work: () -> Unit) = runOnUiThread { if (!isDestroyed) work() }
        @JavascriptInterface fun load(json: String) = main { player.load(JSONObject(json)) }
        @JavascriptInterface fun play() = main { player.play() }
        @JavascriptInterface fun pause() = main { player.pause() }
        @JavascriptInterface fun stop() = main { player.stop() }
        @JavascriptInterface fun hold() = main { player.hold() }
        @JavascriptInterface fun speed(times: Double) = main { player.speed(times.toFloat()) }
        @JavascriptInterface fun seek(seconds: Double) = main { player.seek(seconds) }
        @JavascriptInterface fun audio(index: Int) = main { player.chooseAudio(index) }
        @JavascriptInterface fun subtitles(index: Int) = main { player.chooseSubtitles(index) }
        @JavascriptInterface fun zoom(scale: Double) = main { player.zoom(scale.toFloat()) }
        @JavascriptInterface fun mute(on: Boolean) = main { player.mute(on) }

        @JavascriptInterface fun nas(json: String) = folders.ask(JSONObject(json)) { answer -> main { web.evaluateJavascript("window.onStreamBridgeFolders&&window.onStreamBridgeFolders($answer)", null) } }
        @JavascriptInterface fun tunnel(json: String) = Tunnel.of(this@MainActivity).join(JSONObject(json)) { answer -> main { web.evaluateJavascript("window.onStreamBridgeTunnel&&window.onStreamBridgeTunnel($answer)", null) } }
        @JavascriptInterface fun remind(json: String) = main {
            Alerts(this@MainActivity).plan(json)
            // Asked once, and only of people who follow a team.
            if (json != "[]" && Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("askedNotes", false)) {
                prefs.edit().putBoolean("askedNotes", true).apply()
                notes.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        @JavascriptInterface fun saves() = true
        @JavascriptInterface fun books() = true
        @JavascriptInterface fun keepsBooks() = true
        @JavascriptInterface fun read() = main { web.loadUrl(server.trimEnd('/') + Reader.HERE + "app/device.html") }
        @JavascriptInterface fun online() = main { web.loadUrl(server) }
        @JavascriptInterface fun tv() = packageManager.hasSystemFeature(FEATURE_LEANBACK)
        @JavascriptInterface fun quit() = main { finishAndRemoveTask() }
        @JavascriptInterface fun field(quiet: Boolean) = main { quietField = quiet }
        /** The color behind the page's edges, where the clock and the battery are. */
        @JavascriptInterface fun wall(color: String) = main {
            if (!Regex("#[0-9a-f]{6}").matches(color)) return@main
            prefs.edit().putString("wall", color).apply()
            paint()
        }
        @JavascriptInterface fun watching(on: Boolean) = main { watch(on) }

        /** Google refuses sign-in inside apps' own pages, so it happens in the browser and comes back here. */
        @JavascriptInterface fun signIn(service: String) = main {
            val verifier = Base64.encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) }, FLAGS)
            prefs.edit().putString("verifier", verifier).apply()
            outside(Uri.parse(server).buildUpon().path("/api/auth/$service/start").appendQueryParameter("app", digest(verifier)).build())
        }
    }

    private companion object {
        const val FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        const val OFFLINE = "file:///android_asset/offline.html"
        const val BUTTON = "app.streambridge.PLAY_OR_PAUSE"
        val WIDEST = Rational(239, 100)
        val TALLEST = Rational(100, 239)
    }
}
