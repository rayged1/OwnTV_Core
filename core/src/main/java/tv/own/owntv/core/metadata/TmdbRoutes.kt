package tv.own.owntv.core.metadata

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import tv.own.owntv.core.CoreBuildInfo
import tv.own.owntv.core.network.HttpClient
import java.io.IOException

/**
 * How the built-in service reaches TMDB: directly with OwnTV's key, over TMDB's second address when the
 * first cannot be reached, and through the shared Worker only when neither can.
 *
 * The Worker has one daily quota for all installs together, so it is for a device that cannot reach TMDB,
 * never for a TMDB that has trouble itself: on a 5xx every install would run to it at the same moment.
 *
 * Every function returns null for "no answer now". Callers treat that as being offline: provider data
 * still shows and nothing is remembered as "no match".
 */
class TmdbRoutes(
    private val keys: TmdbAppKey,
    /** The body of a GET; throws [HttpClient.HttpStatusException] for an error status, IOException otherwise. */
    private val get: suspend (url: String, headers: Map<String, String>) -> String,
    private val worker: suspend () -> Worker,
    /** Spends one request of this install's share of the Worker; false when it is used up. */
    private val spendWorkerShare: suspend () -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    class Worker(val baseUrl: String, val headers: Map<String, String>)

    private enum class Route { MAIN, SECOND, WORKER }

    /** The route that last worked when the main address did not, used first until [preferredUntil]. */
    @Volatile private var preferred = Route.MAIN
    @Volatile private var preferredUntil = 0L

    /** TMDB asked this address to wait (429). */
    @Volatile private var waitUntil = 0L

    private val minuteLock = Any()
    private var minuteStart = 0L
    private var minuteCount = 0

    private val _onWorker = MutableStateFlow(false)

    /** True while lookups go through the Worker, whose allowance the settings then show. */
    val onWorker: StateFlow<Boolean> = _onWorker

    /** Whether TMDB can be asked directly right now. Extra rows are loaded only then. */
    suspend fun isDirect(): Boolean = first() != Route.WORKER && keys.get() != null

    private fun first(): Route = if (now() < preferredUntil) preferred else Route.MAIN

    /**
     * One lookup. [url] builds the address for a base and, on the direct routes, a key. Without
     * [allowWorker] a TMDB that cannot be reached directly is "no answer", and nothing of the Worker's
     * share is spent.
     */
    suspend fun fetch(label: String, allowWorker: Boolean = true, url: (baseUrl: String, apiKey: String?) -> String): String? {
        val start = first()
        var unreachable = 0
        var keyRefused = false
        for (route in listOf(start) + (Route.entries - start)) {
            if (route == Route.WORKER && !allowWorker) continue
            val reply = when {
                route == Route.WORKER -> askWorker(label, url)
                keyRefused -> continue
                else -> keys.get()?.let { askTmdb(route, it, label, url) } ?: Reply.KeyRefused
            }
            when (reply) {
                is Reply.Body -> {
                    worked(route, unreachable)
                    return reply.text
                }
                Reply.NoAnswer -> return null
                Reply.Unreachable -> unreachable++
                Reply.KeyRefused -> keyRefused = true
            }
        }
        return null
    }

    /**
     * Keeps a detour only when every address before it could not be reached. A lookup that went to the
     * Worker for want of a key is no reason to avoid TMDB: [TmdbAppKey] has its own pause for that.
     */
    private fun worked(route: Route, unreachable: Int) {
        _onWorker.value = route == Route.WORKER
        if (route == Route.MAIN) {
            preferredUntil = 0L
        } else if (unreachable >= route.ordinal) {
            preferred = route
            preferredUntil = now() + REMEMBER_MS
        }
    }

    private suspend fun askTmdb(route: Route, key: String, label: String, url: (String, String?) -> String): Reply {
        val base = if (route == Route.MAIN) TmdbProvider.TMDB_DIRECT_BASE else TmdbProvider.TMDB_SECOND_BASE
        var useKey = key
        var newKeyTried = false
        var waited = false
        while (true) {
            val wait = waitUntil - now()
            if (wait > MAX_WAIT_MS) return Reply.NoAnswer
            if (wait > 0) delay(wait)
            if (!underMinuteLimit()) {
                Log.w(TAG, "too many lookups in a minute, skipping $label")
                return Reply.NoAnswer
            }
            try {
                return Reply.Body(get(url(base, useKey), emptyMap()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpClient.HttpStatusException) {
                when (e.code) {
                    401 -> {
                        val fresh = if (newKeyTried) null else keys.replacementFor(useKey)
                        Log.w(TAG, "TMDB rejected the key for $label, new key=${fresh != null}")
                        useKey = fresh ?: return Reply.KeyRefused
                        newKeyTried = true
                    }
                    429 -> {
                        waitUntil = now() + (e.retryAfterSecs ?: DEFAULT_WAIT_SECS).coerceIn(1, MAX_RETRY_AFTER_SECS) * 1000
                        Log.w(TAG, "TMDB asks to wait at $label")
                        if (waited) return Reply.NoAnswer
                        waited = true
                    }
                    // Refused for this network or country, not for the key: another way may be open.
                    403, 451 -> return Reply.Unreachable
                    else -> { Log.w(TAG, "TMDB $label failed: HTTP ${e.code}"); return Reply.NoAnswer }
                }
            } catch (e: IOException) {
                Log.w(TAG, "TMDB not reached at $route for $label: ${e.javaClass.simpleName}")
                return Reply.Unreachable
            }
        }
    }

    private suspend fun askWorker(label: String, url: (String, String?) -> String): Reply {
        if (!spendWorkerShare()) {
            Log.w(TAG, "metadata allowance spent, skipping $label")
            _onWorker.value = true
            return Reply.NoAnswer
        }
        val w = worker()
        return try {
            Reply.Body(get(url(w.baseUrl, null), w.headers))
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpClient.HttpStatusException) {
            Log.w(TAG, "Worker $label failed: HTTP ${e.code}")
            Reply.NoAnswer
        } catch (e: IOException) {
            Log.w(TAG, "Worker not reached for $label: ${e.javaClass.simpleName}")
            Reply.Unreachable
        }
    }

    /** Only against a runaway loop: ordinary browsing stays far below it. */
    private fun underMinuteLimit(): Boolean = synchronized(minuteLock) {
        val t = now()
        if (t - minuteStart >= 60_000 || t < minuteStart) { minuteStart = t; minuteCount = 0 }
        if (minuteCount >= DIRECT_PER_MINUTE) return false
        minuteCount++
        true
    }

    private sealed interface Reply {
        class Body(val text: String) : Reply
        /** Answered, but with nothing to use. No other route. */
        data object NoAnswer : Reply
        data object Unreachable : Reply
        data object KeyRefused : Reply
    }

    companion object {
        private const val TAG = "TmdbRoutes"

        /** How long a detour is kept before the main address is tried again. */
        const val REMEMBER_MS = 30 * 60_000L
        const val DIRECT_PER_MINUTE = 240
        private const val DEFAULT_WAIT_SECS = 2L
        private const val MAX_RETRY_AFTER_SECS = 3_600L

        /** A lookup itself waits no longer than this; until then the ones after it are not sent. */
        private const val MAX_WAIT_MS = 5_000L

        /**
         * The shared Worker with this install's identity: the edge-rule secret plus an opaque per-install
         * id. These headers go to the Worker only, never to TMDB. A build without the secret (fork CI, a
         * fresh clone) talks to the open legacy address, where they would be pointless.
         */
        suspend fun sharedWorker(clientId: OwnTVClientId): Worker {
            val key = CoreBuildInfo.edgeKey
            if (key.isBlank()) return Worker(TmdbProvider.LEGACY_WORKER_BASE, emptyMap())
            return Worker(
                TmdbProvider.DEFAULT_WORKER_BASE,
                mapOf(
                    "x-owntv-key" to key,
                    // The Worker validates the key per app version, so it needs the version alongside it.
                    "x-owntv-version" to CoreBuildInfo.versionName,
                    "x-owntv-client" to runCatching { clientId.get() }.getOrDefault(""),
                ),
            )
        }
    }
}
