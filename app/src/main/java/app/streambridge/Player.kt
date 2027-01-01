package app.streambridge

import android.app.Activity
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Rational
import android.view.Gravity
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player.STATE_BUFFERING
import androidx.media3.common.Player.STATE_ENDED
import androidx.media3.common.Player.STATE_READY
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.SubtitleView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

/** Plays behind the page. The page draws the controls and is told what happens here. */
@OptIn(UnstableApi::class)
class Player(private val activity: Activity, private val root: FrameLayout, folders: Folders, private val tell: (JSONObject) -> Unit) :
    androidx.media3.common.Player.Listener {

    private val surface = SurfaceView(activity)
    private val frame = AspectRatioFrameLayout(activity).apply { addView(surface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) }
    private val words = SubtitleView(activity).apply { setUserDefaultStyle(); setUserDefaultTextSize() }
    private val main = Handler(Looper.getMainLooper())
    private var scale = 1f
    private var live = false
    private var audio = 0
    private var subtitles = -1
    private var tries = 0
    private val broken = mutableSetOf<String>()  // decoders that gave up on what is playing now

    private val exo = ExoPlayer.Builder(activity,
        // The phone's own decoders first, ffmpeg for the sound formats it does not have.
        DefaultRenderersFactory(activity).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON).setEnableDecoderFallback(true)
            .setMediaCodecSelector { type, secure, tunneling ->
                MediaCodecSelector.DEFAULT.getDecoderInfos(type, secure, tunneling).filter { it.name !in broken }
            })
        .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultHttpDataSource.Factory()
            .setUserAgent("StreamBridge").setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(15_000).setReadTimeoutMs(20_000)))
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true).setSeekBackIncrementMs(10_000).setSeekForwardIncrementMs(30_000).build()

    private val nas = DefaultMediaSourceFactory(folders.source)
    private var own = false  // from the viewer's network, so the page learns from here what is in the file

    /** Only listened to: without the picture, and it goes on while the app is not on the screen. */
    var listening = false
        private set
    // Between two songs nothing plays that would keep the phone awake, and the page still has to ask for the next one.
    private val awake = activity.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "streambridge:next").apply { setReferenceCounted(false) }
    private val giveUp = Runnable { stop() }

    private val clock = object : Runnable {
        override fun run() {
            tell(JSONObject().put("at", exo.currentPosition / 1000.0))
            main.postDelayed(this, if (listening) 500 else 250)
        }
    }

    init {
        root.addView(frame, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        root.addView(words, 1, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) root.post { resize() } }
        frame.visibility = android.view.View.GONE
        // As long as there is a picture, the screen stays on, whatever the page has said about watching.
        frame.keepScreenOn = true
        exo.setVideoSurfaceView(surface)
        exo.addListener(this)
    }

    fun load(json: JSONObject) {
        live = json.getBoolean("live")
        audio = json.getInt("audio")
        subtitles = json.getInt("subs")
        tries = 0
        broken.clear()
        main.removeCallbacks(giveUp)
        val sound = json.optJSONObject("sound")
        if (listening && sound == null) Sound.end()
        listening = sound != null
        frame.visibility = if (listening) android.view.View.GONE else android.view.View.VISIBLE
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().clearOverrides().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, listening).build()
        exo.setPlaybackSpeed(1f)
        exo.setWakeMode(if (listening) C.WAKE_MODE_NETWORK else C.WAKE_MODE_NONE)
        exo.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(if (!listening) C.AUDIO_CONTENT_TYPE_MOVIE else if (sound!!.getBoolean("talk")) C.AUDIO_CONTENT_TYPE_SPEECH else C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        val item = MediaItem.Builder().setUri(json.getString("url")).apply {
            if (sound != null) setMediaMetadata(MediaMetadata.Builder().setTitle(sound.getString("title")).setArtist(sound.getString("by")).build())
        }.build()
        own = item.localConfiguration?.uri?.scheme == "nas"
        if (own) exo.setMediaSource(nas.createMediaSource(item), (json.getDouble("at") * 1000).toLong()) else if (live) exo.setMediaItem(item) else exo.setMediaItem(item, (json.getDouble("at") * 1000).toLong())
        exo.prepare()
        exo.play()
        if (sound != null) Sound.begin(activity, exo, sound.getBoolean("next"), sound.getBoolean("back"), sound.getBoolean("talk")) { tell(JSONObject().put("key", it)) }
        main.removeCallbacks(clock)
        main.post(clock)
    }

    fun play() {
        if (live && !exo.playWhenReady) exo.seekToDefaultPosition()
        exo.play()
    }
    fun pause() = exo.pause()
    fun seek(seconds: Double) { if (!live) exo.seekTo((seconds * 1000).toLong()) }
    fun speed(times: Float) = exo.setPlaybackSpeed(times.coerceIn(0.5f, 3f))
    fun mute(on: Boolean) { exo.volume = if (on) 0f else 1f }
    fun chooseAudio(index: Int) { audio = index; choose() }
    fun chooseSubtitles(index: Int) { subtitles = index; choose() }
    fun zoom(to: Float) { scale = to; resize() }

    /** Something is on, and not paused or over. */
    val playing get() = exo.playWhenReady && exo.mediaItemCount > 0 && exo.playbackState != STATE_ENDED
    /** Width against height, and where the picture is on the screen. */
    val shape get() = exo.videoSize.let { if (it.height == 0) null else Rational((it.width * it.pixelWidthHeightRatio).roundToInt(), it.height) }
    val place get() = Rect().also { frame.getGlobalVisibleRect(it) }

    /** The next song is on its way. If the app let go now, Android would not let it start again with the screen off. */
    fun hold() {
        if (!listening) return stop()
        main.removeCallbacks(clock)
        exo.pause()
        awake.acquire(30_000)
        main.removeCallbacks(giveUp)
        main.postDelayed(giveUp, 40_000)
    }

    fun stop() {
        main.removeCallbacks(clock)
        main.removeCallbacks(giveUp)
        if (listening) { listening = false; Sound.end() }
        if (awake.isHeld) awake.release()
        exo.stop()
        exo.clearMediaItems()
        words.setCues(null)
        frame.visibility = android.view.View.GONE
    }

    fun release() { stop(); exo.release() }

    private fun resize() {
        frame.layoutParams = FrameLayout.LayoutParams((root.width * scale).roundToInt(), (root.height * scale).roundToInt(), Gravity.CENTER)
    }

    /** Tracks are numbered the way the server lists them: in the order they have in the file. */
    private fun choose() {
        val params = exo.trackSelectionParameters.buildUpon().clearOverrides()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitles < 0)
        fun pick(type: Int, index: Int) = exo.currentTracks.groups.filter { it.type == type }.getOrNull(index)
            ?.let { params.addOverride(TrackSelectionOverride(it.mediaTrackGroup, 0)) }
        if (!live || audio > 0) pick(C.TRACK_TYPE_AUDIO, audio)
        if (subtitles >= 0) pick(C.TRACK_TYPE_TEXT, subtitles)
        params.build().let { if (it != exo.trackSelectionParameters) exo.trackSelectionParameters = it }
    }

    override fun onTracksChanged(tracks: Tracks) {
        if (tracks.isEmpty) return
        choose()
        fun list(type: Int) = JSONArray(tracks.groups.filter { it.type == type }.map { it.getTrackFormat(0) }.map {
            JSONObject().put("language", it.language ?: "").put("title", it.label ?: "").put("forced", it.selectionFlags and C.SELECTION_FLAG_FORCED != 0) })
        if (own) tell(JSONObject().put("tracks", list(C.TRACK_TYPE_AUDIO)).put("subtitles", list(C.TRACK_TYPE_TEXT)))
    }
    override fun onCues(cues: CueGroup) = words.setCues(cues.cues)

    override fun onVideoSizeChanged(size: VideoSize) {
        if (size.width == 0) return
        frame.setAspectRatio(size.width * size.pixelWidthHeightRatio / size.height)
        tell(JSONObject().put("width", (size.width * size.pixelWidthHeightRatio).roundToInt()).put("height", size.height))
    }

    override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) = tell(JSONObject().put("playing", on))

    override fun onPlaybackStateChanged(state: Int) {
        when (state) {
            STATE_BUFFERING -> tell(JSONObject().put("waiting", true))
            STATE_READY -> { tries = 0; if (awake.isHeld) awake.release(); if (own && exo.duration > 0) tell(JSONObject().put("length", exo.duration / 1000.0)); tell(JSONObject().put("waiting", false).put("playing", exo.playWhenReady)) }
            STATE_ENDED -> if (!live) { if (listening) awake.acquire(30_000); tell(JSONObject().put("ended", true)) } else again()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        android.util.Log.w("StreamBridge", "Playback stopped: ${error.errorCodeName}")
        val decoder = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<MediaCodecDecoderException>().firstOrNull()?.codecInfo?.name
        if (decoder != null) {
            // Next time another decoder takes it, if the device has one.
            if (broken.add(decoder)) again() else tell(JSONObject().put("error", error.errorCodeName))
        } else if (tries < 4 && error.errorCode !in 4000..4999) again() else tell(JSONObject().put("error", error.errorCodeName))
    }

    /** A provider may refuse for a moment while it still counts the last stream. */
    private fun again() {
        tries++
        main.postDelayed({
            if (exo.mediaItemCount == 0) return@postDelayed
            if (live) exo.seekToDefaultPosition() else exo.seekTo(max(0, exo.currentPosition))
            exo.prepare()
        }, 800L * tries)
    }
}
