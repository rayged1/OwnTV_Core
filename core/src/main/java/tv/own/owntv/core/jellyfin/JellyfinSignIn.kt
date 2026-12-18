package tv.own.owntv.core.jellyfin

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import tv.own.owntv.core.R

/** Screen-local sign-in, shared by the two forms. Credentials never enter saved UI state. */
class JellyfinSignIn(private val client: JellyfinClient, private val scope: CoroutineScope) {
    var pending by mutableStateOf(false)
        private set
    var code by mutableStateOf<String?>(null)
        private set
    var failure by mutableStateOf<Int?>(null)
        private set
    var connection by mutableStateOf<JellyfinClient.Connection?>(null)
        private set
    private var job: Job? = null

    fun start(address: String, username: String, password: String, quickConnect: Boolean, existingUser: String?) {
        if (pending) return
        pending = true
        failure = null
        job = scope.launch {
            try {
                val result = if (quickConnect) client.connectWithCode(address) { code = it }
                else client.connect(address, username, password)
                if (existingUser == null || result.session.userId == existingUser) {
                    connection = result
                } else {
                    failure = R.string.jellyfin_account_mismatch
                    try {
                        client.signOut(result.server.url, result.session)
                    } catch (_: IOException) {
                        // The session was never attached to this playlist.
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: JellyfinClient.QuickConnectDisabled) {
                failure = R.string.jellyfin_quick_connect_disabled
            } catch (_: JellyfinClient.UnsupportedVersion) {
                failure = R.string.jellyfin_version_required
            } catch (_: Exception) {
                failure = R.string.jellyfin_sign_in_failed
            } finally {
                code = null
                pending = false
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }
}
