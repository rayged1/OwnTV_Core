package tv.own.owntv.core.sync.work

import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.workDataOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.stalker.StalkerEpgLoader
import java.io.IOException

/**
 * Which EPG sync failures are worth another attempt.
 *
 * The case that prompted this: a Stalker portal whose guide had been emptied answered every route
 * successfully with nothing in it. That arrived as a plain `IOException`, which this worker read as
 * "network trouble" and retried three times with backoff — so Settings → EPG Sources sat on "Connecting…"
 * for six minutes before admitting a failure that was certain from the first second.
 */
class EpgSyncRetryTest {

    private val transient = IOException("unexpected end of stream on http://portal/")

    @Test
    fun `a portal with no guide is not retried`() {
        assertFalse(shouldRetryEpgSync(StalkerEpgLoader.PortalHasNoGuideException(), online = true, runAttemptCount = 0))
    }

    /** A feed that downloaded and parsed in full, and simply had nothing for the days we keep. */
    @Test
    fun `a feed with no programmes in the window is not retried`() {
        assertFalse(shouldRetryEpgSync(EpgRepository.NoProgrammesInWindowException(), online = true, runAttemptCount = 0))
    }

    /** Its channels aren't the playlists': the same feed gives the same answer until they're matched. */
    @Test
    fun `a feed matching no playlist channel is not retried`() {
        assertFalse(shouldRetryEpgSync(EpgRepository.GuideMatchesNoChannelException(), online = true, runAttemptCount = 0))
    }

    /** Restored without its login: only the user can complete the address. */
    @Test
    fun `an address without its login is not retried`() {
        val error = java.io.IOException(tv.own.owntv.core.backup.AddressSecrets.INCOMPLETE)
        assertFalse(shouldRetryEpgSync(error, online = true, runAttemptCount = 0))
    }

    /** The playlist behind a portal guide was deleted; no amount of waiting brings it back. */
    @Test
    fun `a portal guide whose playlist is gone is not retried`() {
        assertFalse(shouldRetryEpgSync(EpgRepository.PortalGuideSourceGoneException(7L), online = true, runAttemptCount = 0))
    }

    @Test
    fun `a broken connection is still retried`() {
        assertTrue(shouldRetryEpgSync(transient, online = true, runAttemptCount = 0))
    }

    @Test
    fun `the retry budget is still respected`() {
        assertFalse(shouldRetryEpgSync(transient, online = true, runAttemptCount = MAX_EPG_RETRY_ATTEMPTS))
    }

    /** A bad URL or malformed XML is terminal, exactly as before. */
    @Test
    fun `a permanent error is not retried`() {
        assertFalse(shouldRetryEpgSync(IllegalArgumentException("bad url"), online = true, runAttemptCount = 0))
    }

    /** An overloaded server's error page: asking again a little later usually gets the guide. */
    @Test
    fun `an answer that is not a guide is retried within the budget`() {
        val error = EpgRepository.NotAGuideException()
        assertTrue(shouldRetryEpgSync(error, online = true, runAttemptCount = 0))
        assertFalse(shouldRetryEpgSync(error, online = true, runAttemptCount = MAX_EPG_RETRY_ATTEMPTS))
    }

    @Test
    fun `a feed without its closing tag is fetched once more and then taken as it is`() {
        val error = EpgRepository.IncompleteGuideException(programmes = 10, cause = null)
        assertFalse(acceptIncompleteGuide(error, runAttemptCount = 0))
        assertTrue(shouldRetryEpgSync(error, online = true, runAttemptCount = 0))
        assertTrue(acceptIncompleteGuide(error, runAttemptCount = 1))
        assertFalse(acceptIncompleteGuide(EpgRepository.IncompleteGuideException(0, null), runAttemptCount = 1))
    }

    @Test
    fun `a broken download is retried and never taken as whole`() {
        val error = EpgRepository.IncompleteGuideException(programmes = 10, cause = transient)
        assertFalse(acceptIncompleteGuide(error, runAttemptCount = 2))
        assertTrue(shouldRetryEpgSync(error, online = true, runAttemptCount = 2))
        assertFalse(shouldRetryEpgSync(error, online = true, runAttemptCount = MAX_EPG_RETRY_ATTEMPTS))
    }

    @Test
    fun `a job that is not running yet is waiting, not at zero`() {
        val progress = workDataOf(EpgSyncWorker.KEY_PROGRESS_PROGRAMMES to 500)
        assertEquals(EpgSyncState.Idle, epgSyncState(null, Data.EMPTY))
        assertEquals(EpgSyncState.Idle, epgSyncState(WorkInfo.State.SUCCEEDED, progress))
        assertEquals(EpgSyncState.Waiting, epgSyncState(WorkInfo.State.ENQUEUED, progress))
        assertEquals(EpgSyncState.Waiting, epgSyncState(WorkInfo.State.BLOCKED, Data.EMPTY))
        assertEquals(EpgSyncState.Waiting, epgSyncState(WorkInfo.State.RUNNING, workDataOf(EpgSyncWorker.KEY_HELD_BACK to true)))
        assertEquals(EpgSyncState.Syncing(programmes = 500), epgSyncState(WorkInfo.State.RUNNING, progress))
        assertTrue(EpgSyncState.Waiting.isActive)
    }
}
