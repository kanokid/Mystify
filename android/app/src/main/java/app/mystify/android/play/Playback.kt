package app.mystify.android.play

import app.mystify.android.core.ConnectState
import app.mystify.android.core.Core
import app.mystify.android.core.Device
import app.mystify.android.core.NativeState
import app.mystify.android.core.Problem
import app.mystify.android.core.RemoteSong
import app.mystify.android.core.Track
import app.mystify.android.core.get
import app.mystify.android.core.run
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Plays files of this phone. */
interface LocalPlayer {
    val now: StateFlow<Now?>
    fun play(songs: List<LocalSong>, index: Int, shuffle: Boolean)
    fun setPaused(paused: Boolean)
    fun seek(ms: Long)
    fun next()
    fun previous()
    fun skipTo(uri: String)
    fun setShuffle(on: Boolean)
    fun setRepeat(mode: Repeat)
}

/** One player for the interface over Mystify's native player, Spotify Connect and the files of this phone. */
class Playback(
    private val core: Core,
    private val local: LocalPlayer,
    private val phone: SpotifyPhone,
    val connect: StateFlow<ConnectState>,
    private val scope: CoroutineScope,
    private val native: NativePlayer? = null,
    val nativeMode: StateFlow<Boolean> = MutableStateFlow(false),
    private val rememberNativeMode: (Boolean) -> Unit = {},
) {
    /** Connect often sends only the address of a song. The rest is looked up here. */
    private val known = MutableStateFlow<Map<String, Track>>(emptyMap())
    private val asked = mutableSetOf<String>()
    private val lastLocal = MutableStateFlow(false)
    private var picked: String? = null
    private var letGo: Job? = null
    private val nativeState: StateFlow<NativeState?> = native?.state ?: MutableStateFlow<NativeState?>(null)
    private val connectDevice = MutableStateFlow<String?>(null)
    private var resumeNativeOnReturn = false
    private var onScreen = false
    private val nativeActive get() = native != null && nativeMode.value

    /** In native mode, null targets Mystify's engine on this phone; otherwise a Spotify Connect device id. */
    val connectTarget: StateFlow<String?> = connectDevice

    /** True from a tap on a song until Spotify plays it. Waking Spotify takes a few seconds. */
    val starting = MutableStateFlow(false)

    /** Safe labels for errors from Mystify's native player, never raw Spotify text. */
    val nativeProblems: Flow<String> get() = native?.problems ?: emptyFlow()

    private val remote: Flow<Now?> = combine(connect, nativeState, known, nativeMode, connectDevice) { state, nstate, tracks, useNative, target ->
        if (useNative && native != null && target == null) nativeRemote(nstate, tracks) else remoteNow(state, tracks)
    }

    val now: StateFlow<Now?> = combine(local.now, remote, lastLocal) { l, r, lastLocal ->
        when {
            l?.playing == true -> l
            r?.playing == true -> r
            lastLocal -> l ?: r
            else -> r ?: l
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    init {
        scope.launch {
            connect.map { s -> s.player?.let { p -> (listOf(p.song) + p.next.take(20)).filter { it.title.isEmpty() }.map { it.uri } }.orEmpty() }
                .distinctUntilChanged().filter { it.isNotEmpty() }.collect(::lookUp)
        }
        scope.launch { nativeMode.collect { updateNativeWatch() } }
    }

    /** The interface only polls the native player while it is on screen. */
    fun setScreenVisible(on: Boolean) {
        onScreen = on
        updateNativeWatch()
    }

    private fun updateNativeWatch() {
        native?.watch(onScreen && nativeMode.value)
    }

    suspend fun setNativeMode(on: Boolean) {
        if (native == null || on == nativeMode.value) return
        connectDevice.value = null
        resumeNativeOnReturn = false
        if (on) {
            if (connect.value.player?.playing == true) quietly { core.run("pause") }
        } else {
            quietly { native.stop() }
        }
        rememberNativeMode(on)
        updateNativeWatch()
    }

    suspend fun stopNative() {
        quietly { native?.stop() }
    }

    fun onSignedOut() {
        connectDevice.value = null
        resumeNativeOnReturn = false
        setScreenVisible(false)
    }

    private suspend fun lookUp(uris: List<String>) {
        val new = uris.filter { it.startsWith("spotify:track:") && asked.add(it) }
        if (new.isEmpty()) return
        try {
            val tracks = core.get<List<Track>>("tracks", "uris" to new)
            known.update { it + tracks.associateBy(Track::uri) }
        } catch (_: Problem) {
            asked -= new.toSet()
        }
    }

    suspend fun play(context: String = "", track: String = "", uid: String = "", shuffle: Boolean? = null) = begin {
        if (nativeActive) {
            lastLocal.value = false
            local.setPaused(true)
            val target = connectDevice.value
            if (target == null) {
                if (connect.value.player?.playing == true) quietly { core.run("pause") }
                native!!.play(context, track, uid, shuffle)
            } else {
                val args = arrayOf("context" to context, "track" to track, "uid" to uid, "shuffle" to shuffle)
                core.run("play", "target" to target, *args)
            }
        } else {
            val args = arrayOf("context" to context, "track" to track, "uid" to uid, "shuffle" to shuffle)
            onTarget { target -> core.run("play", "target" to target, *args) }
        }
    }

    fun playLocal(songs: List<LocalSong>, index: Int, shuffle: Boolean = false) {
        lastLocal.value = true
        if (nativeActive) scope.launch { quietly { native?.pause() } }
        if (connect.value.player?.playing == true) scope.launch { quietly { core.run("pause") } }
        local.play(songs, index, shuffle)
    }

    suspend fun toggle() {
        val n = now.value ?: return
        when {
            n.local -> {
                if (!n.playing) pauseOther()
                local.setPaused(n.playing)
            }
            nativeActive -> {
                val target = connectDevice.value
                if (target == null) native!!.toggle()
                else if (n.playing) core.run("pause", "target" to target)
                else begin { core.run("transfer", "target" to target, "on" to true) }
            }
            n.playing -> core.run("pause")
            else -> begin { onTarget { target -> core.run("transfer", "target" to target, "on" to true) } }
        }
    }

    private suspend fun pauseOther() {
        if (nativeActive) quietly { native?.pause() }
        if (connect.value.player?.playing == true) quietly { core.run("pause") }
    }

    suspend fun next() = when {
        now.value?.local == true -> local.next()
        nativeActive -> {
            val target = connectDevice.value
            if (target == null) native!!.next() else core.run("next", "target" to target)
        }
        else -> core.run("next")
    }

    /** Starts the song over, unless it has just begun. */
    suspend fun previous() {
        val n = now.value ?: return
        if (n.positionAt(System.currentTimeMillis()) > 3_000 || !n.canSkipPrev) seek(0)
        else if (n.local) local.previous()
        else if (nativeActive) {
            val target = connectDevice.value
            if (target == null) native!!.previous() else core.run("previous", "target" to target)
        } else core.run("previous")
    }

    suspend fun seek(ms: Long) = when {
        now.value?.local == true -> local.seek(ms)
        nativeActive -> {
            val target = connectDevice.value
            if (target == null) native!!.seek(ms) else core.run("seek", "target" to target, "ms" to ms)
        }
        else -> core.run("seek", "ms" to ms)
    }

    suspend fun skipTo(song: Song) = when {
        now.value?.local == true -> local.skipTo(song.uri)
        nativeActive -> {
            val target = connectDevice.value
            if (target == null) native!!.skipTo(song.uri) else core.run("skip_to", "target" to target, "uri" to song.uri, "uid" to song.uid)
        }
        else -> core.run("skip_to", "uri" to song.uri, "uid" to song.uid)
    }

    suspend fun toggleShuffle() {
        val n = now.value ?: return
        val on = !n.shuffle
        when {
            n.local -> local.setShuffle(on)
            nativeActive -> {
                val target = connectDevice.value
                if (target == null) native!!.setShuffle(on) else core.run("shuffle", "target" to target, "on" to on)
            }
            else -> core.run("shuffle", "on" to on)
        }
    }

    suspend fun cycleRepeat() {
        val n = now.value ?: return
        val mode = Repeat.entries[(n.repeat.ordinal + 1) % 3]
        when {
            n.local -> local.setRepeat(mode)
            nativeActive -> {
                val target = connectDevice.value
                if (target == null) native!!.setRepeat(mode) else core.run("repeat", "target" to target, "mode" to mode.name.lowercase())
            }
            else -> core.run("repeat", "mode" to mode.name.lowercase())
        }
    }

    /** Adds to the queue of the playing device. With nothing playing, the song just starts. */
    suspend fun queue(uri: String, next: Boolean) {
        if (nativeActive) {
            val target = connectDevice.value
            if (target == null) {
                if (nativeState.value?.player == null) play(track = uri) else native!!.queue(uri, next)
            } else if (connect.value.activeId.isEmpty()) {
                play(track = uri)
            } else {
                core.run("queue", "target" to target, "uri" to uri, "next" to next)
            }
        } else if (connect.value.activeId.isEmpty()) play(track = uri) else core.run("queue", "uri" to uri, "next" to next)
    }

    /**
     * With the native engine on, [device] null selects Mystify's player on this phone and a device selects
     * a Spotify Connect target. Switching to a Connect device hands over the current context and track.
     */
    suspend fun moveTo(device: Device?) {
        if (!nativeActive) {
            val id = (device ?: begin { try { phone.ready() } finally { letGoLater() } }).id
            picked = id
            if (connect.value.player != null) core.run("transfer", "target" to id)
            return
        }
        val previous = connectDevice.value
        if (device == null) {
            if (previous == null) return
            if (connect.value.player?.playing == true) quietly { core.run("pause", "target" to previous) }
            connectDevice.value = null
            if (resumeNativeOnReturn) {
                resumeNativeOnReturn = false
                quietly { native?.toggle() }
            }
            return
        }
        if (previous == device.id) return
        if (previous != null) {
            picked = device.id
            connectDevice.value = device.id
            if (connect.value.player != null) quietly { core.run("transfer", "target" to device.id) }
            return
        }
        // Leaving Mystify's engine for a Connect device.
        val nativeNow = nativeState.value?.player
        val wasPlaying = nativeNow?.playing == true || nativeNow?.buffering == true
        if (wasPlaying) quietly { native?.pause() }
        connectDevice.value = device.id
        resumeNativeOnReturn = wasPlaying
        picked = device.id
        if (wasPlaying && nativeNow.song.uri.isNotEmpty()) {
            val context = nativeNow.contextUri.ifEmpty { nativeNow.song.uri }
            quietly {
                core.run(
                    "play", "target" to device.id, "context" to context, "track" to nativeNow.song.uri,
                    "uid" to "", "shuffle" to nativeNow.shuffle,
                )
            }
        } else if (connect.value.player != null) {
            quietly { core.run("transfer", "target" to device.id) }
        }
    }

    suspend fun volume(device: Device, volume: Float) {
        if (nativeActive && connectDevice.value != device.id) return
        core.run("volume", "target" to device.id, "volume" to volume)
    }

    fun isThisPhone(device: Device) = phone.find()?.id == device.id

    fun thisPhoneIs(device: Device) = phone.remember(device)

    private suspend fun <T> begin(work: suspend () -> T): T {
        starting.value = true
        try {
            return work()
        } finally {
            starting.value = false
        }
    }

    /**
     * Runs [command] for the device that should play: the one that plays now, the one the listener
     * picked, or else this phone. If the phone does not start to play, Spotify is woken once more.
     */
    private suspend fun onTarget(command: suspend (String) -> Unit) {
        lastLocal.value = false
        local.setPaused(true)
        val state = withTimeoutOrNull(CONNECT_MS) { connect.first { it.connected || it.status == "signed_out" } }
        if (state?.connected != true) throw Problem(if (state?.status == "signed_out") "signed_out" else "offline")
        val other = state.devices.find { it.active && state.player?.playing == true } ?: state.devices.find { it.id == picked }
        val thisPhone = phone.find(state.devices)
        if (other != null && other.id != thisPhone?.id) return command(other.id)

        try {
            var target = phone.ready()
            if (attempt(target, command)) return
            target = phone.ready(asleep = true)
            if (!attempt(target, command)) throw Problem("spotify_asleep")
        } finally {
            letGoLater()
        }
    }

    private fun letGoLater() {
        letGo?.cancel()
        letGo = scope.launch {
            delay(RELEASE_MS)
            phone.release()
        }
    }

    /** Whether [target] took the command and plays. */
    private suspend fun attempt(target: Device, command: suspend (String) -> Unit): Boolean {
        try {
            command(target.id)
        } catch (e: Problem) {
            if (e.label in listOf("device_gone", "failed", "no_device")) return false
            throw e
        }
        // The state shows some commands before they happened, so ask Spotify how it really is.
        delay(CONFIRM_MS)
        quietly { core.run("refresh") }
        return withTimeoutOrNull(START_MS) { connect.first { it.activeId == target.id && it.player?.playing == true } } != null
    }

    private suspend fun quietly(work: suspend () -> Unit) = try {
        work()
    } catch (_: Problem) {
    }

    private companion object {
        const val CONNECT_MS = 12_000L
        const val CONFIRM_MS = 800L
        const val START_MS = 6_000L
        const val RELEASE_MS = 30_000L
    }
}

private fun nativeRemote(state: NativeState?, known: Map<String, Track>): Now? {
    val player = state?.player ?: return null
    return remoteNow(ConnectState(connected = true, status = "ready", activeId = "native", player = player), known)
}

private fun remoteNow(state: ConnectState, known: Map<String, Track>): Now? {
    val p = state.player ?: return null
    fun song(s: RemoteSong): Song {
        val t = known[s.uri]
        return Song(s.uri, s.title.ifEmpty { t?.title.orEmpty() }, s.artist.ifEmpty { t?.artistNames.orEmpty() }, s.image.ifEmpty { t?.art?.pick(300) }, s.uid, s.queued)
    }
    val t = known[p.song.uri]
    return Now(
        song = song(p.song),
        local = false,
        playing = p.playing,
        buffering = p.buffering,
        positionMs = p.positionMs,
        asOfMs = p.asOfMs,
        durationMs = p.durationMs.takeIf { it > 0 } ?: t?.durationMs ?: 0,
        speed = p.speed,
        shuffle = p.shuffle,
        repeat = if (p.repeatTrack) Repeat.TRACK else if (p.repeatContext) Repeat.CONTEXT else Repeat.OFF,
        contextUri = p.contextUri,
        contextTitle = p.contextTitle,
        albumUri = p.albumUri.ifEmpty { t?.album?.uri.orEmpty() },
        artistUri = p.artistUri.ifEmpty { t?.artists?.firstOrNull()?.uri.orEmpty() },
        next = p.next.map(::song),
        canSeek = p.canSeek,
        canSkipNext = p.canSkipNext,
        canSkipPrev = p.canSkipPrev,
    )
}
