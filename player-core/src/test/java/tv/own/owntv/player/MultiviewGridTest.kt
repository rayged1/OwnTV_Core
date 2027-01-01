package tv.own.owntv.player

import android.os.Looper
import androidx.media3.common.util.UnstableApi
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.live.StreamPurpose
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.core.player.PlaybackPrefsStore
import tv.own.owntv.core.settings.SettingsRepository

/** What the grid does with its tiles; the engines are real but nothing here gives them a stream. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultiviewGridTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val registry = OpenStreamRegistry()
    private val pool = LiveEnginePool(::engine)

    /** "channel id, muted" for every tune that got as far as starting its stream. */
    private val started = mutableListOf<Pair<Long, Boolean>>()
    private var maxConnections = 0

    /** Makes a playlist lookup or a link wait until the test lets it go on. */
    private var source: suspend () -> Unit = {}
    private var link: suspend () -> Unit = {}

    private val grid = MultiviewGrid(
        pool, registry, maxTiles = 4,
        sourceOf = { source(); playlist() },
        tune = { _, channel, muted -> link(); started += channel.id to muted() },
    )

    private fun engine() = LivePreviewEngine(
        app, StreamingHttpClient(OkHttpClient()), PlayerDiagnostics(), settings,
        ConnectivityObserver(app), PlaybackPrefsStore(inert(), settings, inert()),
    )

    private fun playlist() = SourceEntity(id = 1, name = "List", type = SourceType.M3U, url = "http://h", maxConnections = maxConnections)
    private fun channel(id: Long) = ChannelEntity(id = id, sourceId = 1, name = "C$id", streamUrl = "http://h/$id")
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private val open get() = registry.openOn(1).watching

    @After
    fun tearDown() = grid.releaseAll()

    @Test
    fun theFirstTileHasTheSoundAndTheNextOnesDoNot() {
        grid.fill(0, channel(1))
        grid.fill(1, channel(2))
        assertEquals(listOf(1L to false, 2L to true), started)
        assertEquals(0, grid.audible)
        assertEquals(2, open)
    }

    @Test
    fun tilesFilledWhileTheirPlaylistsAreLookedUpStillGiveOneTheSound() {
        val lookup = CompletableDeferred<Unit>()
        source = { lookup.await() }
        grid.fill(0, channel(1))
        grid.fill(1, channel(2))
        lookup.complete(Unit)
        idle()
        assertEquals(listOf(1L to false, 2L to true), started)
    }

    @Test
    fun aTileChangedWhileItOpensStartsOnlyTheNewChannel() {
        val first = CompletableDeferred<Unit>()
        link = { first.await() }
        grid.fill(0, channel(1))
        link = {}
        grid.fill(0, channel(2))
        first.complete(Unit)
        idle()
        assertEquals(listOf(2L to false), started)
        assertEquals("swapping a channel never counts as two", 1, open)
    }

    @Test
    fun aTileEmptiedOrAGridClosedWhileItOpensStartsNothing() {
        val late = CompletableDeferred<Unit>()
        link = { late.await() }
        grid.fill(0, channel(1))
        grid.fill(1, channel(2))
        grid.clear(1)
        assertNull(pool.peek(1))
        assertEquals(1, open)
        grid.releaseAll()
        late.complete(Unit)
        idle()
        assertTrue(started.isEmpty())
        assertEquals(0, open)
        assertEquals(0, pool.size)
    }

    @Test
    fun hiddenTilesHoldNoConnectionAndOneTakenMeanwhileIsRefusedOnReturn() {
        maxConnections = 2
        grid.fill(0, channel(1))
        grid.fill(1, channel(2))
        pool.onAppBackgrounded()
        idle()
        assertEquals("nothing streams, so nothing is claimed", 0, open)
        val recording = registry.claim(1, StreamPurpose.RECORDING)
        started.clear()
        pool.onAppForegrounded()
        idle()
        assertEquals(listOf(1L), started.map { it.first })
        assertEquals(1, open)
        assertTrue("the tile without a connection says so", grid.tiles[1].refusal != null)
        registry.release(recording)
    }

    @Test
    fun leavingTheAppStopsTheTilesAndComingBackTunesThemAgain() {
        maxConnections = 2 // exactly the tiles that are filled
        grid.fill(0, channel(1))
        grid.fill(1, channel(2))
        started.clear()
        pool.onAppBackgrounded()
        idle()
        // Hidden for longer than a tile may starve.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
        assertTrue(started.isEmpty())
        assertEquals("the channels are still in their tiles", listOf(1L, 2L), grid.tiles.map { it.channel?.id })
        pool.onAppForegrounded()
        idle()
        assertEquals(listOf(1L to false, 2L to true), started)
        assertEquals("no tile is refused on the way back", listOf(null, null), grid.tiles.take(2).map { it.refusal })
        assertEquals(2, open)
    }

    @Test
    fun aTileStillOpeningWhenTheAppIsLeftDoesNotStartBehindTheLauncher() {
        val late = CompletableDeferred<Unit>()
        link = { late.await() }
        grid.fill(0, channel(1))
        pool.onAppBackgrounded()
        late.complete(Unit)
        idle()
        assertTrue(started.isEmpty())
        pool.onAppForegrounded()
        idle()
        assertEquals(listOf(1L to false), started)
    }

    @Test
    fun aRefusedTileFreesItsEngineAndSaysWhy() {
        maxConnections = 1
        grid.fill(0, channel(1))
        grid.fill(1, channel(2))
        assertNotNull(grid.tiles[1].refusal)
        assertNull(pool.peek(1))
        assertEquals(1, open)
        // The tile that has the only connection can still be given another channel.
        grid.fill(0, channel(3))
        assertEquals(3L, grid.tiles[0].channel?.id)
        assertEquals(1, open)
    }

    @Test
    fun theSoundMovesOnWhenItsTileGoes() {
        grid.fill(0, channel(1))
        grid.fill(1, channel(2))
        grid.clear(0)
        assertEquals(1, grid.audible)
        assertTrue(pool.hasSound)
        grid.fill(0, channel(3))
        assertEquals("a refilled tile does not take it back", 3L to true, started.last())
    }

    @Test
    fun aFailedTileHandsItsSoundOver() {
        grid.fill(0, channel(1))
        grid.fill(1, channel(2))
        pool.peek(0)!!.abandon("gone")
        idle()
        assertEquals(1, grid.audible)
        pool.peek(1)!!.abandon("gone")
        idle()
        assertFalse(pool.hasSound)
    }

    @Test
    fun aReleasedEngineIgnoresALatePlay() {
        val built = engine()
        var players = 0
        built.playerFactory = { builder -> players++; builder.build() }
        built.release()
        built.play("http://h/late.ts", muted = false)
        assertNull(built.currentUrl)
        assertEquals(0, players)
    }

    // --- more than the device can show -------------------------------------------------------------

    private fun StarvedTile.seconds(n: Int, loading: Boolean = true, buffered: Boolean = true): Boolean =
        (1..n).any { after(1_000, loading, buffered) }

    @Test
    fun videoThatKeepsComingWithoutAPictureIsTheDevicesLimit() {
        val tile = StarvedTile()
        assertFalse(tile.seconds(11))
        assertTrue(tile.seconds(1))
    }

    @Test
    fun aTileWaitingForTheNetworkIsNeverTheDevicesLimit() {
        assertFalse(StarvedTile().seconds(600, buffered = false))
    }

    @Test
    fun reconnectsInBetweenDoNotHideAnEmptyPicture() {
        val tile = StarvedTile()
        assertFalse(tile.seconds(8))
        assertFalse(tile.seconds(5, buffered = false))
        assertTrue(tile.seconds(4))
    }

    @Test
    fun aPictureStartsTheCountAgain() {
        val tile = StarvedTile()
        assertFalse(tile.seconds(11))
        assertFalse(tile.seconds(1, loading = false))
        assertFalse(tile.seconds(11))
    }
}
