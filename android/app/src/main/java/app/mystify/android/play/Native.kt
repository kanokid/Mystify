package app.mystify.android.play

import android.content.Context
import androidx.core.content.edit
import app.mystify.android.core.Core
import app.mystify.android.core.NativeState
import app.mystify.android.core.Problem
import app.mystify.android.core.get
import app.mystify.android.core.run
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Remembers which Spotify playback engine the listener chose. Native playback is the experiment. */
class PlaybackSettings(context: Context) {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private val _native = MutableStateFlow(prefs.getBoolean("native_engine", true))
    val nativeMode: StateFlow<Boolean> = _native

    fun setNativeMode(on: Boolean) {
        prefs.edit { putBoolean("native_engine", on) }
        _native.value = on
    }
}

/** Mystify's own Spotify player, or a test stand-in. */
interface NativePlayer {
    val state: StateFlow<NativeState?>
    val problems: SharedFlow<String>

    /** Starts or stops polling while the interface is on screen. */
    fun watch(on: Boolean)

    suspend fun play(context: String = "", track: String = "", uid: String = "", shuffle: Boolean? = null)
    suspend fun toggle()
    suspend fun pause()
    suspend fun next()
    suspend fun previous()
    suspend fun seek(ms: Long)
    suspend fun skipTo(uri: String)
    suspend fun setShuffle(on: Boolean)
    suspend fun setRepeat(mode: Repeat)
    suspend fun queue(uri: String, next: Boolean)
    suspend fun stop()
}

/** Talks to the Rust player over the same JNI operation channel as the rest of the core. */
class RustNativePlayer(
    private val core: Core,
    private val scope: CoroutineScope,
    private val appContext: Context? = null,
) : NativePlayer {
    private val _state = MutableStateFlow<NativeState?>(null)
    override val state: StateFlow<NativeState?> = _state
    private val _problems = MutableSharedFlow<String>(extraBufferCapacity = 8)
    override val problems: SharedFlow<String> = _problems.asSharedFlow()
    private var polling: Job? = null
    private var lastErrorSerial = 0L

    private suspend fun refreshNow() {
        val next = try { core.get<NativeState?>("player_state") } catch (_: Problem) { null }
        if (next == null) {
            lastErrorSerial = 0
        } else if (next.error != null && next.errorSerial != lastErrorSerial) {
            lastErrorSerial = next.errorSerial
            _problems.tryEmit(next.error)
        }
        _state.value = next
    }

    override fun watch(on: Boolean) {
        if (on) {
            if (polling?.isActive == true) return
            polling = scope.launch {
                while (isActive) {
                    refreshNow()
                    delay(POLL_MS)
                }
            }
        } else {
            polling?.cancel()
            polling = null
        }
    }

    private suspend fun after(op: String, vararg args: Pair<String, Any?>) {
        core.run(op, *args)
        if (polling?.isActive == true) refreshNow()
    }

    override suspend fun play(context: String, track: String, uid: String, shuffle: Boolean?) {
        core.run("player_play", "context" to context, "track" to track, "uid" to uid, "shuffle" to shuffle)
        try {
            appContext?.let(NativePlaybackService::start)
        } catch (_: RuntimeException) {
            // The player still runs while the app stays in front if Android refuses the service.
        }
        if (polling?.isActive == true) refreshNow()
    }

    override suspend fun toggle() = after("player_toggle")
    override suspend fun pause() = after("player_pause")
    override suspend fun next() = after("player_next")
    override suspend fun previous() = after("player_previous")
    override suspend fun seek(ms: Long) = after("player_seek", "ms" to ms)
    override suspend fun skipTo(uri: String) = after("player_skip_to", "uri" to uri)
    override suspend fun setShuffle(on: Boolean) = after("player_shuffle", "on" to on)
    override suspend fun setRepeat(mode: Repeat) = after("player_repeat", "mode" to mode.name.lowercase())
    override suspend fun queue(uri: String, next: Boolean) = after("player_queue", "uri" to uri, "next" to next)

    override suspend fun stop() {
        try {
            core.run("player_stop")
        } catch (_: Problem) {
        }
        appContext?.let(NativePlaybackService::stop)
        if (polling?.isActive == true) refreshNow()
    }

    private companion object {
        const val POLL_MS = 500L
    }
}
