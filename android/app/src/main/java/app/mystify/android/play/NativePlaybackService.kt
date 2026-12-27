package app.mystify.android.play

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import app.mystify.android.MainActivity
import app.mystify.android.MystifyApp
import app.mystify.android.R
import app.mystify.android.core.NativeState
import app.mystify.android.core.Problem
import app.mystify.android.core.RemotePlayer
import app.mystify.android.core.RemoteSong
import app.mystify.android.core.get
import app.mystify.android.core.run
import coil3.SingletonImageLoader
import coil3.asDrawable
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Keeps Mystify's native player alive in the background with a media notification and lock-screen controls. */
class NativePlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var session: MediaSession
    private var polling: Job? = null
    private var playing = false
    private var title = "Mystify"
    private var artist = ""
    private var shownSong = ""
    private var artwork: Bitmap? = null
    private var noise: BroadcastReceiver? = null
    private var focusRequest: AudioFocusRequest? = null
    private var pausedForFocus = false
    private val core get() = (application as MystifyApp).services.core

    override fun onCreate() {
        super.onCreate()
        createChannel()
        session = MediaSession(this, "Mystify").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = send("player_resume")
                override fun onPause() = send("player_pause")
                override fun onSkipToNext() = send("player_next")
                override fun onSkipToPrevious() = send("player_previous")
                override fun onSeekTo(pos: Long) = send("player_seek", "ms" to pos)
                override fun onStop() {
                    send("player_stop")
                    stopSelf()
                }
            })
            isActive = true
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        listenForNoise()
        requestFocus()
        polling = scope.launch {
            while (isActive) {
                poll()
                delay(POLL_MS)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> send("player_toggle")
            ACTION_NEXT -> send("player_next")
            ACTION_PREVIOUS -> send("player_previous")
            ACTION_STOP -> {
                send("player_stop")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun send(op: String, vararg args: Pair<String, Any?>) {
        scope.launch {
            try {
                core.run(op, *args)
            } catch (_: Problem) {
            }
            if (polling?.isActive == true) poll()
        }
    }

    private suspend fun poll() {
        val state = try {
            core.get<NativeState?>("player_state")
        } catch (_: Problem) {
            null
        }
        if (state == null) {
            stopSelf()
            return
        }
        val p = state.player
        if (p == null) {
            if (state.error != null) stopSelf()
            return
        }
        val song = p.song
        if (song.uri != shownSong) {
            shownSong = song.uri
            artwork = null
            loadArtwork(song.image)
        }
        title = song.title.ifEmpty { "Mystify" }
        artist = song.artist
        setMetadata(p, song)
        if (p.playing != playing) {
            playing = p.playing
            if (playing) requestFocus()
        }
        updatePlaybackState(p)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun setMetadata(p: RemotePlayer, song: RemoteSong) {
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, song.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, song.artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, p.contextTitle)
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, song.uri)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, p.durationMs)
        artwork?.let { builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        session.setMetadata(builder.build())
    }

    private fun loadArtwork(url: String) {
        if (url.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val bitmap = try {
                val request = ImageRequest.Builder(this@NativePlaybackService).data(url).size(512).allowHardware(false).build()
                val result = SingletonImageLoader.get(this@NativePlaybackService).execute(request) as? SuccessResult
                result?.image?.asDrawable(resources)?.toBitmap(512, 512)
            } catch (_: Throwable) {
                null
            }
            if (bitmap != null) scope.launch(Dispatchers.Main.immediate) { artwork = bitmap }
        }
    }

    private fun updatePlaybackState(p: RemotePlayer) {
        val state = when {
            p.buffering -> PlaybackState.STATE_BUFFERING
            p.playing -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val passed = if (p.playing) ((System.currentTimeMillis() - p.asOfMs).coerceAtLeast(0) * p.speed).toLong() else 0L
        val position = (p.positionMs + passed).coerceIn(0L, p.durationMs.coerceAtLeast(0L))
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP,
                )
                .setState(state, position, if (p.playing) p.speed.toFloat() else 0f)
                .build(),
        )
    }

    private fun buildNotification(): Notification {
        val toggleIcon = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_music)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(playing)
            .setShowWhen(false)
            .setContentIntent(open)
            .setContentTitle(title)
            .setContentText(artist)
            .addAction(action(android.R.drawable.ic_media_previous, "Previous", ACTION_PREVIOUS))
            .addAction(action(toggleIcon, if (playing) "Pause" else "Play", ACTION_TOGGLE))
            .addAction(action(android.R.drawable.ic_media_next, "Next", ACTION_NEXT))
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Stop", ACTION_STOP))
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
        artwork?.let { builder.setLargeIcon(it) }
        return builder.build()
    }

    private fun action(icon: Int, title: String, action: String): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), title, actionIntent(action)).build()

    private fun actionIntent(action: String): PendingIntent = PendingIntent.getService(
        this, action.hashCode(), Intent(this, NativePlaybackService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Mystify playback controls"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun listenForNoise() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                send("player_pause")
            }
        }
        noise = receiver
        ContextCompat.registerReceiver(this, receiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun requestFocus() {
        if (focusRequest != null) return
        val manager = getSystemService(AudioManager::class.java)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
            )
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (playing) {
                        pausedForFocus = true
                        send("player_pause")
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> if (pausedForFocus) {
                        pausedForFocus = false
                        send("player_resume")
                    }
                }
            }
            .build()
        if (manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focusRequest = request
    }

    private fun abandonFocus() {
        focusRequest?.let { getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    override fun onDestroy() {
        polling?.cancel()
        polling = null
        scope.cancel()
        noise?.let { receiver ->
            try {
                unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
        }
        noise = null
        abandonFocus()
        if (::session.isInitialized) {
            session.isActive = false
            session.release()
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "mystify_native_playback"
        private const val NOTIFICATION_ID = 4102
        private const val POLL_MS = 500L
        private const val ACTION_TOGGLE = "app.mystify.android.action.NATIVE_TOGGLE"
        private const val ACTION_NEXT = "app.mystify.android.action.NATIVE_NEXT"
        private const val ACTION_PREVIOUS = "app.mystify.android.action.NATIVE_PREVIOUS"
        private const val ACTION_STOP = "app.mystify.android.action.NATIVE_STOP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, NativePlaybackService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, NativePlaybackService::class.java))
        }
    }
}
