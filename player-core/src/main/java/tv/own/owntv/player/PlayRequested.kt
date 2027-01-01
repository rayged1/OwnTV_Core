package tv.own.owntv.player

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest

/** How soon a Pause given somewhere else, a headset say, shows on the button of a stream still loading. */
private const val PLAY_REQUESTED_POLL_MS = 150L

/** After this many answers without a change (half a minute), something paused or failed is asked once a second. */
private const val PLAY_REQUESTED_FAST_POLLS = 200
private const val PLAY_REQUESTED_IDLE_POLL_MS = 1_000L

/** [PlaybackEngine.playRequested] as it changes, for a Play/Pause button: Pause from the tune on, not from the first picture. */
fun PlaybackEngine.playRequestedUpdates(): Flow<Boolean> = playRequestedUpdates(isPlaying) { playRequested }

/**
 * [requested] every time it changes. The engines publish [isPlaying] but not the request, and a Pause while
 * a stream loads changes only the request, so it is asked again until the stream is really playing: from
 * there every pause moves [isPlaying] too.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun playRequestedUpdates(
    isPlaying: Flow<Boolean>,
    pollMs: Long = PLAY_REQUESTED_POLL_MS,
    requested: () -> Boolean,
): Flow<Boolean> = isPlaying.transformLatest { playing ->
    var last: Boolean? = null
    var same = 0
    while (true) {
        val now = requested()
        emit(now)
        if (playing && now) break
        same = if (now == last) same + 1 else 0
        last = now
        delay(if (same < PLAY_REQUESTED_FAST_POLLS) pollMs else maxOf(pollMs, PLAY_REQUESTED_IDLE_POLL_MS))
    }
}.distinctUntilChanged()
