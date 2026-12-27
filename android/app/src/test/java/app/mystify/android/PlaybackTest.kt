package app.mystify.android

import app.mystify.android.core.*
import app.mystify.android.play.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackTest {
    private class World(
        test: TestScope,
        devices: List<Device>,
        val memory: FakeMemory = FakeMemory(),
        val native: FakeNativePlayer? = null,
        val nativeMode: MutableStateFlow<Boolean> = MutableStateFlow(false),
    ) {
        val core = FakeCore().apply { state.value = ConnectState(1, true, "ready", devices = devices) }
        val waker = FakeWaker()
        val local = FakeLocal()
        val phone = SpotifyPhone(core, waker, core.state, memory)
        val playback = Playback(core, local, phone, core.state, test.backgroundScope, native, nativeMode) { nativeMode.value = it }

        fun starts(id: String, song: String = "spotify:track:a") = core.state.update {
            it.copy(revision = it.revision + 1, activeId = id, devices = it.devices.map { d -> d.copy(active = d.id == id) }, player = RemotePlayer(song = RemoteSong(song, title = "Low Sun"), playing = true, durationMs = 200_000))
        }

        fun joins(vararg d: Device) = core.state.update { it.copy(revision = it.revision + 1, devices = it.devices + d) }

        /** Devices do what they are told. */
        fun obedient() {
            core.on = { op, args -> if (op == "play" || op == "transfer") starts(args["target"].toString().trim('"')) }
        }
    }

    private suspend fun problem(work: suspend () -> Unit): String? = try {
        work()
        null
    } catch (e: Problem) {
        e.label
    }

    @Test
    fun playsOnThisPhoneWithoutWakingWhenSpotifyIsThere() = runTest {
        val w = World(this, listOf(DESK, HERE)).apply { obedient() }
        w.playback.play("spotify:album:b")
        assertEquals(listOf<Pair<String, String?>>("play" to "here"), w.core.sent("play"))
        assertTrue(w.waker.did.isEmpty())
        assertFalse(w.playback.starting.value)
    }

    @Test
    fun wakesSpotifyQuietlyFirst() = runTest {
        val w = World(this, listOf(DESK)).apply { obedient() }
        w.waker.onHold = { w.joins(HERE) }
        w.playback.play("spotify:album:b")
        assertEquals(listOf("hold"), w.waker.did)
        assertEquals("here", w.memory.deviceId)
        advanceTimeBy(40_000)
        assertEquals("lets go once it plays", listOf("hold", "release"), w.waker.did)
    }

    @Test
    fun pressesPlayWhenHoldingIsNotEnough() = runTest {
        val w = World(this, emptyList()).apply { obedient() }
        // Its name says nothing, but it was not there before Spotify was woken here.
        w.waker.onPress = { w.joins(Device("new", "Android", "phone")) }
        w.playback.play("spotify:album:b")
        assertEquals(listOf("hold", "press"), w.waker.did)
        assertEquals("new", w.memory.deviceId)
    }

    @Test
    fun saysWhenSpotifyStaysAsleepOrIsMissing() = runTest {
        val w = World(this, listOf(DESK))
        assertEquals("spotify_asleep", problem { w.playback.play("spotify:album:b") })
        w.waker.installed = false
        assertEquals("spotify_missing", problem { w.playback.play("spotify:album:b") })
        assertTrue(w.core.sent("play").isEmpty())
        assertFalse(w.playback.starting.value)
    }

    @Test
    fun neverTakesAPhoneItDoesNotKnow() = runTest {
        val w = World(this, listOf(Device("other", "Ben’s phone", "phone", "Galaxy")))
        assertEquals("which_phone", problem { w.playback.play("spotify:album:b") })
        assertTrue(w.core.sent("play").isEmpty())
        w.obedient()
        w.playback.thisPhoneIs(w.core.state.value.devices[0])
        w.playback.play("spotify:album:b")
        assertEquals("other", w.core.sent("play").single().second)
    }

    @Test
    fun twoPhonesWithTheSameNameAreNotToldApart() = runTest {
        val w = World(this, listOf(HERE, HERE.copy(id = "twin")))
        assertNull(w.phone.find())
    }

    @Test
    fun wakesAndTriesAgainWhenTheDeviceIsOnlyRemembered() = runTest {
        val w = World(this, listOf(HERE))
        w.core.on = { op, _ -> if (op == "play") { if ("hold" in w.waker.did) w.starts("here") else throw Problem("device_gone") } }
        w.playback.play("spotify:album:b")
        assertEquals(listOf("hold"), w.waker.did)
        assertEquals(2, w.core.sent("play").size)
    }

    @Test
    fun aResumeThatOnlyLooksLikeOneIsNoticed() = runTest {
        val w = World(this, listOf(HERE))
        w.starts("here")
        w.core.state.update { it.copy(player = it.player!!.copy(playing = false)) }
        var reallyPlays = false
        w.core.on = { op, _ ->
            when (op) {
                "transfer" -> { reallyPlays = "hold" in w.waker.did; w.starts("here") }
                "refresh" -> w.core.state.update { it.copy(player = it.player!!.copy(playing = reallyPlays)) }
            }
        }
        runCurrent()
        w.playback.toggle()
        assertTrue(reallyPlays)
        assertEquals(2, w.core.sent("transfer").size)
    }

    @Test
    fun staysOnTheDeviceThatPlaysOrWasPicked() = runTest {
        val w = World(this, listOf(DESK, HERE)).apply { obedient() }
        w.starts("desk")
        w.playback.play("spotify:album:b")
        assertEquals("desk", w.core.sent("play").last().second)
        w.core.state.update { it.copy(player = it.player!!.copy(playing = false)) }
        w.playback.play("spotify:album:b")
        assertEquals("a paused computer elsewhere is not meant", "here", w.core.sent("play").last().second)
        w.playback.moveTo(DESK)
        w.core.state.update { it.copy(player = it.player!!.copy(playing = false)) }
        w.playback.play("spotify:album:b")
        assertEquals("desk", w.core.sent("play").last().second)
    }

    @Test
    fun filesAndSpotifyNeverPlayTogether() = runTest {
        val w = World(this, listOf(HERE)).apply { obedient() }
        val file = LocalSong("content://media/1", "Demo", "", "", 60_000, "")
        w.starts("here")
        w.playback.playLocal(listOf(file), 0)
        runCurrent()
        assertEquals(1, w.core.sent("pause").size)
        w.core.state.update { it.copy(player = it.player!!.copy(playing = false)) }
        runCurrent()
        assertTrue(w.playback.now.value!!.local)
        w.playback.toggle()
        runCurrent()
        assertTrue("a paused file stays in view", w.playback.now.value!!.local)
        w.playback.toggle()
        w.playback.play("spotify:album:b")
        runCurrent()
        assertFalse(w.local.now.value!!.playing)
        assertFalse(w.playback.now.value!!.local)
    }

    @Test
    fun saysOfflineInsteadOfWaitingForever() = runTest {
        val w = World(this, listOf(HERE))
        w.core.state.value = ConnectState(status = "offline")
        assertEquals("offline", problem { w.playback.play("spotify:album:b") })
        assertTrue(w.waker.did.isEmpty())
    }

    @Test
    fun looksUpSongsThatCameWithoutAName() = runTest {
        val w = World(this, listOf(HERE))
        w.core.answers["tracks"] = { json.parseToJsonElement("""[{"uri":"spotify:track:n","title":"Harbour","artist_names":"Ode"}]""") }
        w.core.state.update { it.copy(revision = 2, player = RemotePlayer(song = RemoteSong("spotify:track:n"), next = listOf(RemoteSong("spotify:track:n")))) }
        runCurrent()
        assertEquals("Harbour", w.playback.now.value!!.song.title)
        assertEquals("Ode", w.playback.now.value!!.next[0].artist)
        assertEquals(1, w.core.sent("tracks").size)
    }

    @Test
    fun nativeModeRoutesPlaybackToMystify() = runTest {
        val native = FakeNativePlayer()
        val w = World(this, listOf(HERE), native = native, nativeMode = MutableStateFlow(true))
        w.playback.setScreenVisible(true)
        assertEquals(true, native.watched)

        w.playback.play("spotify:album:b", "spotify:track:a", "", false)
        assertEquals(listOf("play"), native.calls)
        assertEquals(listOf("spotify:album:b", "spotify:track:a", "", "false"), native.playArgs)
        assertTrue("Connect must not be asked to play", w.core.sent("play").isEmpty())

        native.state.value = NativeState(
            RemotePlayer(
                contextUri = "spotify:album:b", contextTitle = "Tides",
                song = RemoteSong("spotify:track:a", "", "Low Sun", "Nova Vale", "", false),
                playing = true, positionMs = 1_000, asOfMs = 5_000, durationMs = 200_000,
            ),
        )
        runCurrent()
        val now = w.playback.now.value
        assertNotNull(now)
        assertEquals("Low Sun", now!!.song.title)
        assertEquals("Tides", now.contextTitle)
        assertFalse(now.local)

        w.playback.toggle()
        w.playback.next()
        w.playback.seek(2_000)
        w.playback.toggleShuffle()
        w.playback.cycleRepeat()
        assertEquals(listOf("play", "toggle", "next", "seek:2000", "shuffle:true", "repeat:CONTEXT"), native.calls)
    }

    @Test
    fun nativeModeCanSwitchToAConnectDeviceAndReturn() = runTest {
        val native = FakeNativePlayer()
        val mode = MutableStateFlow(true)
        val w = World(this, listOf(DESK, HERE), native = native, nativeMode = mode).apply { obedient() }
        native.state.value = NativeState(
            RemotePlayer(
                contextUri = "spotify:album:b", contextTitle = "Tides",
                song = RemoteSong("spotify:track:a", "", "Low Sun", "Nova Vale", "", false),
                playing = true, positionMs = 500, asOfMs = 5_000, durationMs = 200_000, shuffle = true,
            ),
        )
        w.playback.setScreenVisible(true)
        runCurrent()
        assertEquals("Low Sun", w.playback.now.value?.song?.title)

        w.playback.moveTo(DESK)
        runCurrent()
        assertEquals("desk", w.playback.connectTarget.value)
        assertTrue("native pauses when a Connect device takes over", "pause" in native.calls)
        assertEquals(listOf<Pair<String, String?>>("play" to "desk"), w.core.sent("play"))
        assertEquals("Low Sun", w.playback.now.value?.song?.title)

        w.playback.next()
        assertEquals("desk", w.core.sent("next").last().second)
        assertFalse("native is not asked while Desk plays", "next" in native.calls)

        w.playback.moveTo(null)
        runCurrent()
        assertNull(w.playback.connectTarget.value)
        assertTrue(w.core.sent("pause").any { it.second == "desk" })
        assertTrue("the native engine resumes where it paused", "toggle" in native.calls)
        assertTrue("the engine setting stays In Mystify", mode.value)
        val connectNext = w.core.sent("next").size
        w.playback.next()
        assertEquals("native controls come back", connectNext, w.core.sent("next").size)
        assertEquals("next", native.calls.last())

        w.playback.play("spotify:album:b", "spotify:track:a", "", false)
        assertEquals("play", native.calls.last())
    }

    @Test
    fun nativeWatchFollowsVisibilityAndSwitchingStopsIt() = runTest {
        val native = FakeNativePlayer()
        val mode = MutableStateFlow(true)
        val w = World(this, listOf(HERE), native = native, nativeMode = mode)
        w.playback.setScreenVisible(true)
        assertEquals(true, native.watched)
        w.playback.setScreenVisible(false)
        assertEquals(false, native.watched)
        w.playback.setScreenVisible(true)
        w.playback.setNativeMode(false)
        assertEquals(false, native.watched)
        assertEquals(listOf("stop"), native.calls)
        assertFalse(mode.value)
    }

    @Test
    fun nativeErrorsSurfaceLabelsAndLocalFilesPauseNative() = runTest {
        val native = FakeNativePlayer()
        val w = World(this, listOf(HERE), native = native, nativeMode = MutableStateFlow(true))
        val file = LocalSong("content://media/1", "Demo", "", "", 60_000, "")
        w.playback.playLocal(listOf(file), 0)
        runCurrent()
        assertTrue("pause" in native.calls)
        assertTrue(w.playback.now.value!!.local)
    }

    @Test
    fun positionRunsWithTheClockAndStopsAtTheEnd() {
        val now = Now(Song("a", "", "", null), local = false, playing = true, positionMs = 1_000, asOfMs = 10_000, durationMs = 5_000)
        assertEquals(3_000, now.positionAt(12_000))
        assertEquals(5_000, now.positionAt(99_000))
        assertEquals(1_000, now.copy(playing = false).positionAt(99_000))
    }
}
