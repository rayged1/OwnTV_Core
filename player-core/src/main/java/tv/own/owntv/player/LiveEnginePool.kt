package tv.own.owntv.player

import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The engines behind a Multiview grid: one [LivePreviewEngine] per tile, created on demand and
 * released together.
 *
 * Two rules live here rather than in either app, because getting them wrong is the difference
 * between a grid and a mess, and both apps would otherwise implement them separately:
 *
 * 1. **Exactly one tile has sound.** Giving a tile the sound mutes whichever tile had it. Four
 *    engines each grabbing audio focus is precisely what must not happen.
 * 2. **The tiles without sound are asked for less video.** The focused tile keeps the full picture;
 *    the rest are capped, which is one of the only two mitigations left for a device that runs
 *    out of hardware decoders (the other is the tile saying so — see
 *    [PlaybackFailure.DecoderExhausted]).
 *
 * The pool does not tune anything and knows nothing about channels: the screen still drives each
 * engine. It owns their lifetime and their volume, nothing else.
 *
 * Main thread only, like the engines themselves.
 */
@UnstableApi
class LiveEnginePool(private val newEngine: () -> LivePreviewEngine) {

    private val engines = LinkedHashMap<Int, LivePreviewEngine>()
    /** The tile whose sound is playing, or null while every tile is muted. */
    private val _audibleTile = MutableStateFlow<Int?>(null)

    /** Whether any tile has the sound. */
    val hasSound: Boolean get() = _audibleTile.value != null

    /** How many engines exist right now — tiles that have been asked for, filled or not. */
    val size: Int get() = engines.size

    private val _inUse = MutableStateFlow(false)

    /** True while any tile has an engine — what [PlaybackEngines] watches for memory pressure. */
    val inUse: StateFlow<Boolean> = _inUse.asStateFlow()

    /**
     * The engine for [tile], building it the first time. A new engine starts muted and capped unless
     * [giveSoundTo] already named its tile, so a tile can never steal audio by opening.
     */
    fun engineFor(tile: Int): LivePreviewEngine = engines.getOrPut(tile) {
        newEngine().also {
            val audible = _audibleTile.value == tile
            it.setMuted(!audible)
            it.setMaxVideoHeight(if (audible) null else BACKGROUND_TILE_HEIGHT)
            it.setTunnelingAllowed(false)
        }
    }.also { _inUse.value = true }

    /** The engine for [tile] if it has one, without building one. */
    fun peek(tile: Int): LivePreviewEngine? = engines[tile]

    /**
     * Move the sound to [tile] — or, with null, mute everything. The tile that gains the sound also
     * gains the full picture, and the one that loses it goes back to the capped one.
     *
     * A call, another app or unplugged headphones pause the tile with the sound ([PlaybackSession]).
     * Choosing a tile is how the user says "go on", and a tile that lost the sound must not stay behind
     * as a still picture, so whatever is paused plays again here.
     */
    fun giveSoundTo(tile: Int?) {
        if (tile != null) engines.values.forEach { if (it.paused) it.togglePlayPause() }
        if (_audibleTile.value == tile) return
        _audibleTile.value = tile
        engines.forEach { (index, engine) ->
            val audible = index == tile
            engine.setMuted(!audible)
            engine.setMaxVideoHeight(if (audible) null else BACKGROUND_TILE_HEIGHT)
        }
    }

    /** Holding a stream and told not to play it; an empty, stopped or failed tile is not paused. */
    private val LivePreviewEngine.paused: Boolean
        get() = !playRequested &&
            (state.value == LivePreviewEngine.State.PLAYING || state.value == LivePreviewEngine.State.LOADING)

    /**
     * The background-audio case: one tile keeps the picture, another gives up its picture and
     * plays only sound.
     *
     * A sound-only tile takes the sound, because sound is all it has left. It still costs a provider
     * connection — dropping the video track does not close the stream — which is why the tile says so
     * rather than looking free.
     */
    fun setSoundOnly(tile: Int, soundOnly: Boolean) {
        val engine = engines[tile] ?: return
        if (soundOnly) {
            engine.enterAudioOnly()
            giveSoundTo(tile)
        } else {
            engine.exitAudioOnly()
        }
    }

    /** Free one tile's engine — the user emptied it, or the grid shrank. */
    fun release(tile: Int) {
        engines.remove(tile)?.release()
        if (_audibleTile.value == tile) _audibleTile.value = null
        _inUse.value = engines.isNotEmpty()
    }

    private val _visible = MutableStateFlow(true)

    /** False from [onAppBackgrounded] to [onAppForegrounded]. [MultiviewGrid] tunes only while it is true. */
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    /** Home / screensaver: every tile frees its stream. The flag goes first, so a tile still opening is
     *  called off before the engines are stopped. */
    fun onAppBackgrounded() {
        _visible.value = false
        engines.values.forEach { it.stop() }
    }

    /** Back in front: the grid tunes every tile again. */
    fun onAppForegrounded() {
        _visible.value = true
    }

    /** Nothing here plays again on return — see [PlaybackEngines.discardBackgroundRestore]. The grid itself
     *  is closed by the app before this; the next one starts in front. */
    fun discardBackgroundRestore() {
        releaseAll()
        _visible.value = true
    }

    /** Critical memory pressure — see [LivePreviewEngine.onMemoryPressure]. */
    fun onMemoryPressure() = engines.values.forEach { it.onMemoryPressure() }

    /** Free every engine. Leaving Multiview, and the only thing a caller must not forget. */
    fun releaseAll() {
        engines.values.forEach { it.release() }
        engines.clear()
        _audibleTile.value = null
        _inUse.value = false
    }

    companion object {
        /**
         * The video ceiling for a tile without the sound. 720p is a quarter of a 4K panel, which is
         * roughly the size such a tile is drawn at anyway, and it is the difference between four
         * decoder instances a mid-range box can serve and four it cannot.
         */
        const val BACKGROUND_TILE_HEIGHT = 720
    }
}
