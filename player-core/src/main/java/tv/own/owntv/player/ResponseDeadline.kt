package tv.own.owntv.player

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A deadline for each live request's response headers: a network interceptor, so every hop of a redirect
 * (the panel, then the media server it picked) gets its own [deadlineMs], read as the hop starts.
 *
 * The case it exists for: a media server that accepts the connection and the request, then never
 * answers. Nothing else bounds that wait short of the read timeout (20 s), which must stay long because
 * a live TS body can legitimately pause and resume. Measured: a panel's redirect landed on a server that
 * sent nothing for 10.8 s after an outage, until the next reconnect went elsewhere; previews of another
 * channel hit silent servers of the same group three times in an afternoon, none of which ever answered.
 *
 * On a miss the call is cancelled and fails as a timeout, which Media3 retries like any connection
 * failure. Once the headers are in, the deadline is gone — the body keeps the read timeout.
 */
class ResponseDeadline(
    private val deadlineMs: () -> Long,
    /** A request ran out of time, with its host and how long it had. Called on the request's thread. */
    private val onMissed: (host: String, waitedMs: Long) -> Unit,
    /** A request was answered in time, other than by a redirect: a panel's 302 always answers before a
     *  silent server behind it, so counting it would hide that server. Called on the request's thread. */
    private val onAnswered: () -> Unit,
    private val scheduler: ScheduledExecutorService = SCHEDULER,
    /** False lets every request wait as long as it needs. Read on the request's thread. */
    private val active: () -> Boolean = { true },
) : Interceptor {

    private val unanswered = AtomicInteger(0)

    /** Whether a request under a deadline is waiting for its answer right now. */
    val waiting: Boolean get() = unanswered.get() > 0

    override fun intercept(chain: Interceptor.Chain): Response {
        if (!active()) return chain.proceed(chain.request())
        unanswered.incrementAndGet()
        try {
            return proceedWithin(deadlineMs(), chain)
        } finally {
            unanswered.decrementAndGet()
        }
    }

    private fun proceedWithin(deadlineMs: Long, chain: Interceptor.Chain): Response {
        val call = chain.call()
        // WAITING → ANSWERED or MISSED, exactly once: a deadline that fires as the headers arrive must not
        // cancel a stream that has already started.
        val state = AtomicInteger(WAITING)
        val timer = scheduler.schedule({
            if (state.compareAndSet(WAITING, MISSED)) call.cancel()
        }, deadlineMs, TimeUnit.MILLISECONDS)
        val response = try {
            chain.proceed(chain.request())
        } catch (e: IOException) {
            timer.cancel(false)
            if (state.get() == MISSED) throw missed(chain, deadlineMs, e)
            throw e
        }
        timer.cancel(false)
        if (!state.compareAndSet(WAITING, ANSWERED)) {
            response.close()
            throw missed(chain, deadlineMs, null)
        }
        if (!response.isRedirect) onAnswered()
        return response
    }

    private fun missed(chain: Interceptor.Chain, deadlineMs: Long, cause: IOException?): IOException {
        onMissed(chain.request().url.host, deadlineMs)
        return SocketTimeoutException("no response headers within ${deadlineMs}ms").apply { cause?.let { initCause(it) } }
    }

    companion object {
        /** The first step: healthy panels and media servers measured up to 1.6 s; a silent one never answered. */
        private val DEADLINES_MS = longArrayOf(4_000L, 8_000L, 12_000L)

        /** The longest a request may take, in [deadlineMsAfter]'s last step. */
        val MAX_DEADLINE_MS: Long = DEADLINES_MS.last()

        /** The deadline for a request after [misses] missed ones in the same outage. */
        fun deadlineMsAfter(misses: Int): Long = DEADLINES_MS[misses.coerceIn(0, DEADLINES_MS.lastIndex)]

        private const val WAITING = 0
        private const val ANSWERED = 1
        private const val MISSED = 2

        private val SCHEDULER: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "owntv-response-deadline").apply { isDaemon = true }
        }
    }
}
