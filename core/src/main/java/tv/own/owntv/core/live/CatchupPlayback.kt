package tv.own.owntv.core.live

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.player.ExternalPlayerLauncher
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.settings.SourceOverrides

/**
 * How far back a channel's archive goes: the one answer for the programme pages, "Watch from start",
 * rewind and recording from catch-up. With an answer each, a day page listed a week of programmes whose
 * buttons worked only for the last day.
 */
object CatchupWindow {
    private const val DAY_MS = 24L * 60 * 60 * 1000

    /** Days of archive for a playlist's own number: [DEFAULT_CATCHUP_DAYS] when it gives none, and never
     *  more than [MAX_CATCHUP_DAYS]. */
    fun days(catchupDays: Int): Int =
        (catchupDays.takeIf { it > 0 } ?: DEFAULT_CATCHUP_DAYS).coerceAtMost(MAX_CATCHUP_DAYS)

    /** Whether a programme that began at [startMs] can be replayed on [ch]: it keeps an archive, the
     *  programme has begun, and its beginning is still held. */
    fun canReplay(ch: ChannelEntity, startMs: Long, nowMs: Long): Boolean =
        ch.catchup && startMs in (nowMs - days(ch.catchupDays) * DAY_MS)..nowMs
}

/**
 * Where a catch-up programme plays ("Play catch-up in…"), and the hand-over to another app. Every place
 * that starts one asks [playerFor] first, so the same programme never behaves differently by where it was
 * picked. Playing it inside the app stays with the app; the profile and lock checks do too.
 */
class CatchupPlayback(
    private val settings: SettingsRepository,
    private val sourceDao: SourceDao,
    private val archiveUrls: LiveArchiveUrls,
    private val launcher: ExternalPlayerLauncher,
) {
    enum class External {
        OPENED,

        /** The provider cannot serve this programme: the app has to say so. */
        NO_ARCHIVE,

        /** No app took it; [ExternalPlayerLauncher] has already said so. */
        NOT_OPENED,
    }

    /** ASK: put the question, then play it in the app or call [openExternal]. */
    suspend fun playerFor(ch: ChannelEntity): SettingsRepository.CatchupPlayer =
        choose(settings.catchupPlayer.first(), drmProtected = ch.drmConfig != null)

    /** Opens [programme]'s archive in another app, with the identity the app's own player would use. */
    suspend fun openExternal(ch: ChannelEntity, programme: EpgProgrammeEntity): External {
        val url = archiveUrls.forProgramme(ch, programme) ?: return External.NO_ARCHIVE
        val source = withContext(Dispatchers.IO) { sourceDao.getById(ch.sourceId) }
        val opened = launcher.launch(
            url = url,
            title = ch.name,
            subtitle = programme.title,
            userAgent = source?.userAgent,
            httpHeaders = SourceOverrides.headersWithReferer(ch.httpHeaders, source),
        )
        return if (opened) External.OPENED else External.NOT_OPENED
    }

    internal companion object {
        /** A protected channel always plays in the app: no intent carries its licence to another player. */
        fun choose(setting: SettingsRepository.CatchupPlayer, drmProtected: Boolean): SettingsRepository.CatchupPlayer =
            if (drmProtected) SettingsRepository.CatchupPlayer.INTERNAL else setting
    }
}
