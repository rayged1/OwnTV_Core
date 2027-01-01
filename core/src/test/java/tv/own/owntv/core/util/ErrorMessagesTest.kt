package tv.own.owntv.core.util

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.stalker.StalkerEpgLoader

class ErrorMessagesTest {
    @Test
    fun `known host resolution failure is classified for localized presentation`() {
        assertEquals(
            FriendlySyncFailure.Unreachable,
            classifySyncFailure("Unable to resolve host example.test", online = true),
        )
    }

    /**
     * Both guide sources that can answer perfectly and carry nothing. Before this, the portal's
     * message fell through to [FriendlySyncFailure.Unknown] and was shown as raw English in every
     * language, and the XMLTV one had no message at all so the row showed no error whatsoever.
     */
    @Test
    fun `a guide that answered with nothing is classified rather than shown raw`() {
        assertEquals(
            FriendlySyncFailure.GuideEmpty,
            classifySyncFailure(StalkerEpgLoader.PortalHasNoGuideException().message, online = true),
        )
        assertEquals(
            FriendlySyncFailure.GuideEmpty,
            classifySyncFailure(EpgRepository.NoProgrammesInWindowException().message, online = true),
        )
    }

    /** A guide with programmes for other channels than the playlists' is not "empty, try later". */
    @Test
    fun `a guide that matches no playlist channel is told apart from an empty one`() {
        assertEquals(
            FriendlySyncFailure.GuideMatchesNoChannel,
            classifySyncFailure(EpgRepository.GuideMatchesNoChannelException().message, online = true),
        )
    }

    @Test
    fun `a panel answering 513 refused the login`() {
        assertEquals(
            FriendlySyncFailure.AuthenticationRejected,
            classifySyncFailure("HTTP 513 for http://panel.test/player_api.php?username=***&password=***", online = true),
        )
    }

    /** A guide download whose gzip was cut off is a dropped connection: told so, and retried. */
    @Test
    fun `a cut gzip download is an interrupted download, worth a retry`() {
        val raw = "Unexpected end of ZLIB input stream"
        assertEquals(FriendlySyncFailure.StreamInterrupted, classifySyncFailure(raw, online = true))
        assertEquals(true, isTransientSyncError(raw, online = true))
    }

    @Test
    fun `unmapped external failure preserves its raw text`() {
        val raw = "Provider-specific failure code X17"

        assertEquals(
            FriendlySyncFailure.Unknown(raw),
            classifySyncFailure(raw, online = true),
        )
    }

    @Test
    fun `an address OkHttp cannot parse is an invalid address, not raw text`() {
        assertEquals(
            FriendlySyncFailure.InvalidAddress,
            classifySyncFailure("Expected URL scheme 'http' or 'https' but was 'htts'", online = true),
        )
    }

    @Test
    fun `an address restored without its login says so and is not tried again`() {
        assertEquals(FriendlySyncFailure.AddressIncomplete, classifySyncFailure(tv.own.owntv.core.backup.AddressSecrets.INCOMPLETE, online = true))
        assertEquals(false, isTransientSyncError(tv.own.owntv.core.backup.AddressSecrets.INCOMPLETE, online = true))
    }

    @Test
    fun `an answer that is no guide and one that stopped halfway have messages of their own`() {
        assertEquals(FriendlySyncFailure.MalformedGuide, classifySyncFailure(EpgRepository.NotAGuideException().message, online = true))
        assertEquals(
            FriendlySyncFailure.StreamInterrupted,
            classifySyncFailure(EpgRepository.IncompleteGuideException(5, null).message, online = true),
        )
        assertEquals(FriendlySyncFailure.StreamInterrupted, classifySyncFailure("unexpected end of stream", online = true))
    }
}
