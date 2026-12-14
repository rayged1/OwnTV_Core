package tv.own.owntv.core.timeshift

/**
 * The arithmetic of a timeshift buffer: how much to keep, when to refuse, when to reconnect.
 * Pure, so the storage rules — the part that can fill a television's flash — are pinned by unit tests.
 */
object TimeshiftRules {

    /**
     * Whatever the window, at least this much of the device stays free.
     *
     * It was 1 GB, and that number silently turned rewind off on televisions that have little room
     * left: the channel played, the setting was on, and nothing anywhere said why. A buffer is worth
     * having on a full box — it is trimmed to this floor as it grows — so the floor is what the
     * device needs, not what a comfortable one has.
     */
    const val FREE_FLOOR_BYTES = 384L * 1024 * 1024

    /** Not worth starting at all below the floor plus this: the buffer would only ever hold seconds. */
    const val START_MARGIN_BYTES = 64L * 1024 * 1024

    /** The newest pieces are never dropped, whatever the space: they are what is on screen at the live edge. */
    const val KEEP_NEWEST = 3

    /** The choices Settings offers, in minutes. */
    val WINDOW_CHOICES_MINUTES = listOf(15, 30, 45, 60)
    const val DEFAULT_WINDOW_MINUTES = 15

    fun windowMinutesOf(stored: Int): Int =
        stored.takeIf { it in WINDOW_CHOICES_MINUTES } ?: DEFAULT_WINDOW_MINUTES

    /** Enough room to start a buffer on this device. */
    fun canStart(usableBytes: Long): Boolean = usableBytes >= FREE_FLOOR_BYTES + START_MARGIN_BYTES

    /**
     * How many of the oldest pieces to delete now.
     *
     * [durationsMs] and [sizes] run oldest first and include the piece being written. A piece goes when
     * the window without it would still cover [windowMs] — so the buffer holds *at least* the window,
     * never less — or while the device is under [floorBytes] free. The newest [keepNewest] always stay.
     */
    fun piecesToDrop(
        durationsMs: List<Long>,
        sizes: List<Long>,
        windowMs: Long,
        usableBytes: Long,
        floorBytes: Long = FREE_FLOOR_BYTES,
        keepNewest: Int = KEEP_NEWEST,
    ): Int {
        var span = durationsMs.sum()
        var free = usableBytes
        var drop = 0
        val limit = (durationsMs.size - keepNewest).coerceAtLeast(0)
        while (drop < limit) {
            val overWindow = span - durationsMs[drop] >= windowMs
            val underFloor = free < floorBytes
            if (!overWindow && !underFloor) break
            span -= durationsMs[drop]
            free += sizes[drop]
            drop++
        }
        return drop
    }

    /** Reconnects in a row before a live buffer gives up — the same budget mpv's live reconnect has. */
    const val MAX_RECONNECTS = 5

    /** Unbroken downloading that earns the reconnect budget back (the live engines' own 60 s rule). */
    const val HEALTHY_MS = 60_000L

    fun reconnectDelayMs(attempt: Int): Long = (1_000L shl (attempt - 1).coerceIn(0, 3))

    /**
     * A refused address is asked for again this many times before the buffer gives up and the channel
     * plays live. Three: one is a race, two is a hiccup, the fourth refusal is the answer.
     */
    const val MAX_AUTH_REFRESHES = 3

    /**
     * Longer than a dropped connection's backoff, not shorter. A 403 that survives a fresh single-use
     * address is usually the provider's simultaneous-connection limit, and an immediate retry presses
     * exactly the limit that was just hit.
     */
    fun authRefreshDelayMs(attempt: Int): Long = 5_000L * attempt.coerceIn(1, MAX_AUTH_REFRESHES)

    /**
     * Times a first connection refused because the account's session is still counted (`458`, or the
     * `407` some panels' front hosts answer) is tried again, after [reconnectDelayMs] each: 1 + 2 + 4 s,
     * inside the tune's wait for first data. Measured on a panel that refused a woken copy this way for
     * ~8 s after the app came back from Home; refusing the copy at once also refused the direct open.
     */
    const val SESSION_LIMIT_RETRIES = 3

    /** Whether a failure's text is the panel's "one session" refusal (see [SESSION_LIMIT_RETRIES]). */
    fun isSessionLimit(why: String): Boolean = SESSION_LIMIT_RX.containsMatchIn(why)

    private val SESSION_LIMIT_RX = Regex("""\b(407|458|460)\b""")

    /**
     * The device has no network (the provider's name cannot be looked up, or there is no route), as
     * opposed to a provider that drops the stream. Such a failure does not spend the reconnect budget:
     * the buffer waits the outage out, as the live engines do, instead of giving the channel up.
     */
    fun isOffline(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
        it is java.net.UnknownHostException || it is java.net.NoRouteToHostException ||
            (it is java.net.SocketException && it.message?.contains("ENETUNREACH") == true)
    }

    /** A parked buffer (the user left the channel) is kept this long for a "Resume from buffer". */
    const val PARKED_GRACE_MS = 5 * 60_000L

    /** Watching another channel this long deletes a parked buffer at once. */
    const val REPLACED_AFTER_MS = 2 * 60_000L
}