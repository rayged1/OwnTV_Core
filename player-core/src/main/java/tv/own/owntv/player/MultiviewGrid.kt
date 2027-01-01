package tv.own.owntv.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.live.OpenStreamRegistry
import tv.own.owntv.core.live.StreamGrant
import tv.own.owntv.core.live.StreamPurpose
import tv.own.owntv.core.live.connectionBudget

/** One tile of the grid: empty, playing a channel, or explaining why it could not start. */
data class MultiviewTile(
    val channel: ChannelEntity? = null,
    /** Set when the playlist had no connection to spare — the tile shows this instead of a picture. */
    val refusal: StreamGrant.Refused? = null,
    /**
     * Set when the *device* could not carry this tile: the provider had already allowed it, the video
     * arrived, and there was still no picture. Four simultaneous 4K streams is the real-world case.
     */
    val deviceLimit: Boolean = false,
) {
    val isEmpty: Boolean get() = channel == null && refusal == null && !deviceLimit
}

/**
 * How many tiles a grid opens with: two, or the ceiling when the user set it lower.
 *
 * Two because Multiview is for watching more than one thing — opening at one would be
 * indistinguishable from full screen — and because the second tile is the invitation: it says
 * "+ Add channel" and is one press away. Everything beyond the second is asked for.
 */
private fun openingTileCount(maxTiles: Int): Int = minOf(2, maxTiles).coerceAtLeast(1)

/**
 * What the Multiview grid is showing, and the rules for changing it — for both apps, which only draw it.
 *
 * Held for as long as the grid is open and thrown away with it, through [releaseAll]. Everything a tile
 * does — looking up its playlist, tuning, being watched — runs in one job per tile, so changing or
 * emptying a tile leaves nothing behind that could still start the channel that was in it.
 *
 * Main thread only, like the engines.
 */
@UnstableApi
class MultiviewGrid(
    val pool: LiveEnginePool,
    private val registry: OpenStreamRegistry,
    /** The **most** tiles this grid may have, from Settings — not how many it opens with. */
    private val maxTiles: Int,
    /** The playlist a channel came from, for what it allows. */
    private val sourceOf: suspend (ChannelEntity) -> SourceEntity?,
    /**
     * Starts a channel on a tile's engine: [LiveTuneController.playTile], behind the app's own checks.
     * `muted` is asked when the stream starts, because the sound can move while a link is being minted.
     */
    private val tune: suspend (engine: LivePreviewEngine, channel: ChannelEntity, muted: () -> Boolean) -> Unit,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    /**
     * The tiles on screen now. Grows and shrinks from the end only, which is what keeps a tile's
     * index — and therefore its engine in [LiveEnginePool] — the same for as long as it exists.
     */
    val tiles = mutableStateListOf<MultiviewTile>().apply {
        repeat(openingTileCount(maxTiles)) { add(MultiviewTile()) }
    }

    /** Room for one more? */
    val canAddTile: Boolean get() = tiles.size < maxTiles

    /** One more empty tile for the user to fill. */
    fun addTile() {
        if (canAddTile) tiles.add(MultiviewTile())
    }

    /** Which tile the D-pad is on. */
    var focused by mutableIntStateOf(0)
        private set

    /** Which tile has the sound. Kept here as well as in the pool so the badge can be drawn. */
    var audible by mutableIntStateOf(0)
        private set

    /**
     * Tiles playing sound with no picture — watch one channel while another's commentary plays behind
     * it. It costs a provider connection exactly as a picture does, because dropping the video track
     * does not close the stream, so the tile says so instead of looking free.
     */
    val soundOnly = mutableStateListOf<Int>()

    private val claims = HashMap<Int, OpenStreamRegistry.Claim>()
    private val jobs = HashMap<Int, Job>()

    /** One tile asks for its connection at a time, in the order they were filled. */
    private val asking = Mutex()
    private var released = false

    fun focus(tile: Int) {
        if (tile in tiles.indices) focused = tile
    }

    fun setSoundOnly(tile: Int, value: Boolean) {
        if (tiles.getOrNull(tile)?.channel == null) return
        pool.setSoundOnly(tile, value)
        if (value) {
            if (tile !in soundOnly) soundOnly.add(tile)
            audible = tile
        } else {
            soundOnly.remove(tile)
        }
    }

    /** Give the sound to a filled tile. An empty one keeps whatever had it — there is nothing to hear. */
    fun giveSoundTo(tile: Int) {
        if (tiles.getOrNull(tile)?.channel == null) return
        // A failed tile has no sound to give, so handing it the sound would only un-mute the audio of
        // a channel that is not on screen.
        if (failed(tile)) return
        audible = tile
        pool.giveSoundTo(tile)
    }

    private fun failed(tile: Int): Boolean = pool.peek(tile)?.state?.value == LivePreviewEngine.State.ERROR

    /** The sound leaves [tile] for the first other one that still plays something. */
    private fun passSoundOnFrom(tile: Int) {
        if (audible != tile) return
        val next = tiles.indices.firstOrNull { it != tile && tiles[it].channel != null && !failed(it) }
        if (next != null) giveSoundTo(next) else pool.giveSoundTo(null)
    }

    /**
     * Put [channel] in [tile], if that playlist has a connection to spare.
     *
     * Tiles and recordings count against one budget, per playlist, and a tile that loses is told why
     * instead of being left to fail into a spinner. What the tile played before is stopped and its
     * connection handed back first, so swapping a channel never counts as two.
     */
    fun fill(tile: Int, channel: ChannelEntity) {
        if (released || tile !in tiles.indices) return
        jobs.remove(tile)?.cancel()
        releaseClaim(tile)
        pool.peek(tile)?.stop()
        // The first channel to arrive takes the sound; after that the user decides. Settled here, not in
        // the job: several tiles filled at once would each find an empty grid and each take it.
        if (tiles.none { it.channel != null }) audible = tile
        tiles[tile] = MultiviewTile(channel = channel)
        jobs[tile] = scope.launch {
            // Out of sight the pool has stopped every engine, so the connection goes back too: a recording
            // may need it. In front again the tile asks for one anew and is tuned from the start, at the
            // live edge and with a link minted now.
            pool.visible.collectLatest { visible ->
                if (!visible) {
                    releaseClaim(tile)
                    return@collectLatest
                }
                if (!claimFor(tile, channel)) return@collectLatest
                val engine = pool.engineFor(tile)
                if (audible == tile) pool.giveSoundTo(tile)
                tune(engine, channel) { audible != tile }
                watch(tile, engine)
            }
        }
    }

    /** A connection for [tile]; false when the playlist has none to spare, which the tile then says. */
    private suspend fun claimFor(tile: Int, channel: ChannelEntity): Boolean = asking.withLock {
        val source = sourceOf(channel)
        val grant = connectionBudget(source, registry.openOn(channel.sourceId), StreamPurpose.WATCHING)
        if (grant is StreamGrant.Refused) {
            end(tile, MultiviewTile(refusal = grant))
            return@withLock false
        }
        claims[tile] = registry.claim(channel.sourceId, StreamPurpose.WATCHING)
        true
    }

    /** Follows a tuned tile until it is changed, emptied or found to be more than this device can show. */
    private suspend fun watch(tile: Int, engine: LivePreviewEngine) = coroutineScope {
        launch {
            engine.state.collect { state ->
                when {
                    // The picture failing does not stop the audio track, so a tile showing its failure
                    // went on making a noise from a channel nobody could see.
                    state == LivePreviewEngine.State.ERROR -> {
                        engine.setMuted(true)
                        passSoundOnFrom(tile)
                    }
                    // Every tile had failed — the network was gone — and this one is back.
                    state == LivePreviewEngine.State.PLAYING && !pool.hasSound -> giveSoundTo(tile)
                }
            }
        }
        val starved = StarvedTile()
        while (true) {
            delay(WATCH_STEP_MS)
            if (starved.after(WATCH_STEP_MS, engine.state.value == LivePreviewEngine.State.LOADING, engine.bufferedToPlay)) {
                refuseDeviceLimit(tile)
            }
        }
    }

    /**
     * The video keeps arriving in [tile] and there is no picture, while other tiles play on.
     *
     * The provider allowed this many streams and is sending this one, so what is missing is the
     * device's: decoders or video planes. The tile says that, instead of the minutes of black the
     * engine's own reconnects would take to give up.
     */
    fun refuseDeviceLimit(tile: Int) {
        if (tiles.getOrNull(tile)?.channel == null) return
        end(tile, MultiviewTile(deviceLimit = true))
    }

    /** Stop what [tile] plays, free everything it holds, and show [after] in its place. */
    private fun end(tile: Int, after: MultiviewTile) {
        jobs.remove(tile)?.cancel()
        releaseClaim(tile)
        pool.release(tile)
        soundOnly.remove(tile)
        tiles[tile] = after
        passSoundOnFrom(tile)
    }

    /**
     * Empty a tile: stop its engine, hand the connection back, and forget the refusal it was showing.
     *
     * Emptying the *last* tile also removes it, so "Remove tile" shrinks a grid the user has finished
     * with instead of leaving a permanent hole. Only ever from the end, so no surviving tile changes
     * index and no engine is silently handed to a different channel.
     */
    fun clear(tile: Int) {
        if (tile !in tiles.indices) return
        end(tile, MultiviewTile())
        while (tiles.size > openingTileCount(maxTiles) && tiles.last().isEmpty) {
            tiles.removeAt(tiles.lastIndex)
        }
        if (focused > tiles.lastIndex) focused = tiles.lastIndex
        if (audible > tiles.lastIndex) audible = tiles.lastIndex
    }

    /** Leaving the grid. Every job, engine and claim goes, or the next tile is refused for a ghost. */
    fun releaseAll() {
        if (released) return
        released = true
        scope.cancel()
        jobs.clear()
        claims.values.forEach { registry.release(it) }
        claims.clear()
        pool.releaseAll()
    }

    private fun releaseClaim(tile: Int) {
        claims.remove(tile)?.let { registry.release(it) }
    }

    private companion object {
        const val WATCH_STEP_MS = 1_000L
    }
}

/**
 * When a tile is more than the device can show: it is loading, enough video for a picture has arrived,
 * and that has gone on for [LIMIT_MS] in all.
 *
 * Time without that much video does not count: with the network gone or slow the tile is waiting for
 * the network, and the engine reconnects and says so itself. It is not forgotten either — the engine's
 * reconnects empty the buffer in between, and a decoder that shows nothing after each of them is still
 * the same fault. A picture, a pause or an error ends the count.
 */
internal class StarvedTile {
    private var starvedMs = 0L

    /** [stepMs] have passed; true once the tile has starved for too long. */
    fun after(stepMs: Long, loading: Boolean, bufferedToPlay: Boolean): Boolean {
        if (!loading) starvedMs = 0L else if (bufferedToPlay) starvedMs += stepMs
        return starvedMs >= LIMIT_MS
    }

    companion object {
        /** Well past the slowest tile open measured on a television (2.9 s). */
        const val LIMIT_MS = 12_000L
    }
}
