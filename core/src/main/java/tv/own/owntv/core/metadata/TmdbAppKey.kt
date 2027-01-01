package tv.own.owntv.core.metadata

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private val Context.tmdbKeyStore: DataStore<Preferences> by preferencesDataStore(name = "owntv_tmdb_key")

/**
 * OwnTV's own TMDB key, which lets the app ask TMDB directly.
 *
 * The key is not in the APK. It comes from a small static file ([FILE_URL]), is saved on the device and
 * is fetched again when TMDB rejects it, so a changed key reaches every install without an update. The
 * file is static on purpose: a file behind the Worker could not be read once the Worker's quota is used up.
 *
 * Never logged, never in a backup, never shown in the settings.
 */
class TmdbAppKey(
    private val load: suspend () -> String?,
    private val save: suspend (String) -> Unit,
    private val fetchFile: suspend () -> String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, fetchFile: suspend () -> String) : this(
        load = { context.tmdbKeyStore.data.first()[SAVED] },
        save = { key -> context.tmdbKeyStore.edit { it[SAVED] = key } },
        fetchFile = fetchFile,
    )

    // Held across the download: lookups that start together must share one, not start one each.
    private val mutex = Mutex()
    private var cached: String? = null
    private var loaded = false

    /** The key TMDB refused although the file still names it; not used again before [askAgainAt]. */
    private var refused: String? = null
    private var askAgainAt = 0L

    /** The key to use now, downloaded on first use. Null: ask the Worker instead. */
    suspend fun get(): String? = mutex.withLock {
        val key = saved()
        if (key != null && (key != refused || now() >= askAgainAt)) return@withLock key
        if (now() < askAgainAt) return@withLock null
        download()
    }

    /** TMDB rejected [key]: the current key of the file, or null when that is the same one or unreachable. */
    suspend fun replacementFor(key: String): String? = mutex.withLock {
        val current = saved()
        // Another lookup was rejected at the same moment and has already fetched the new key.
        if (current != null && current != key && current != refused) return@withLock current
        refused = key
        if (now() < askAgainAt) return@withLock null
        download()?.takeIf { it != key }
    }

    private suspend fun saved(): String? {
        if (!loaded) {
            cached = load()?.takeIf { it.isNotBlank() }
            loaded = true
        }
        return cached
    }

    private suspend fun download(): String? {
        val key = try {
            parse(fetchFile())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "key file not available: ${e.javaClass.simpleName}")
            null
        }
        if (key == null) {
            askAgainAt = now() + RETRY_FILE_MS
            return null
        }
        if (key == refused) {
            askAgainAt = now() + SAME_KEY_PAUSE_MS
            return null
        }
        refused = null
        askAgainAt = 0L
        if (key != cached) {
            cached = key
            save(key)
        }
        return key
    }

    companion object {
        private const val TAG = "TmdbAppKey"
        private val SAVED = stringPreferencesKey("key")

        const val FILE_URL = "https://cfg.owntv.me/tmdb/v1.json"

        /** The file could not be read: the Worker answers meanwhile. */
        const val RETRY_FILE_MS = 5 * 60_000L

        /** The file still names the key TMDB refuses: whoever replaces it needs a moment. */
        const val SAME_KEY_PAUSE_MS = 30 * 60_000L

        /** `{"v":1,"key":"…"}`; anything else is no key. */
        internal fun parse(body: String): String? = runCatching {
            val o = JSONObject(body)
            o.optString("key").trim().takeIf { o.optInt("v") == 1 && it.isNotEmpty() && it.all(Char::isLetterOrDigit) }
        }.getOrNull()
    }
}
