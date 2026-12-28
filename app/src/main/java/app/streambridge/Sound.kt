package app.streambridge

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.Player.COMMAND_SEEK_BACK
import androidx.media3.common.Player.COMMAND_SEEK_FORWARD
import androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT
import androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM
import androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS
import androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/** Keeps the app going while somebody only listens, with the controls on the lock screen. A picture never gets here: it ends
 *  when the app leaves the screen, or goes on in the small window. */
@OptIn(UnstableApi::class)
class Sound : MediaSessionService() {
    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(DefaultMediaNotificationProvider.Builder(this).build().apply { setSmallIcon(R.drawable.note) })
        running = this
        session?.let { addSession(it) }
    }
    override fun onGetSession(controller: MediaSession.ControllerInfo) = session
    // Swiping the app away ends it, because the pages that choose what comes next are gone then.
    override fun onTaskRemoved(intent: Intent?) = pauseAllPlayersAndStopSelf()
    override fun onDestroy() { running = null; super.onDestroy() }

    /** The player as the lock screen sees it. What comes before and after is known only to the page, so it is asked. */
    private class Shown(private val exo: ExoPlayer, private val press: (String) -> Unit) : ForwardingSimpleBasePlayer(exo) {
        var next = false
        var back = false
        fun changed() = invalidateState()
        override fun getState(): State = super.getState().let { now ->
            now.buildUpon().setAvailableCommands(now.availableCommands.buildUpon()
                .removeAll(COMMAND_SEEK_TO_NEXT, COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, COMMAND_SEEK_TO_PREVIOUS, COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .addIf(COMMAND_SEEK_TO_NEXT, next).addIf(COMMAND_SEEK_TO_PREVIOUS, back).build()).build()
        }
        override fun handleSeek(index: Int, position: Long, command: Int): ListenableFuture<*> = when (command) {
            COMMAND_SEEK_TO_NEXT -> { press("next"); Futures.immediateVoidFuture() }
            COMMAND_SEEK_TO_PREVIOUS -> { press("previous"); Futures.immediateVoidFuture() }
            else -> super.handleSeek(index, position, command)
        }
        override fun handleSetPlayWhenReady(on: Boolean): ListenableFuture<*> {
            if (on && exo.isCurrentMediaItemLive) exo.seekToDefaultPosition()  // back to what is on now
            return super.handleSetPlayWhenReady(on)
        }
    }

    companion object {
        private var session: MediaSession? = null
        private var running: Sound? = null

        fun begin(context: Context, exo: ExoPlayer, next: Boolean, back: Boolean, talk: Boolean, press: (String) -> Unit) {
            check(Looper.myLooper() == Looper.getMainLooper())
            val s = session ?: MediaSession.Builder(context, Shown(exo, press))
                .setSessionActivity(PendingIntent.getActivity(context, 7, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                .build().also { session = it }
            (s.player as Shown).let { it.next = next; it.back = back; it.changed() }
            fun button(icon: Int, name: String, command: Int) = CommandButton.Builder(icon).setDisplayName(name).setPlayerCommand(command).build()
            s.setMediaButtonPreferences(if (talk) listOf(button(CommandButton.ICON_SKIP_BACK_10, "Back 10 seconds", COMMAND_SEEK_BACK), button(CommandButton.ICON_SKIP_FORWARD_30, "Ahead 30 seconds", COMMAND_SEEK_FORWARD)) else emptyList())
            // Android starts it only while the app is on the screen. After that it runs until the listening ends.
            if (running == null) try { context.startService(Intent(context, Sound::class.java)) } catch (_: IllegalStateException) { }
            else if (!running!!.isSessionAdded(s)) running!!.addSession(s)
        }

        fun end() {
            session?.let { running?.removeSession(it); it.release() }
            session = null
            running?.stopSelf()
        }
    }
}
