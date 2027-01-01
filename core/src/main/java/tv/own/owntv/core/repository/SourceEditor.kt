package tv.own.owntv.core.repository

import java.io.IOException
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.backup.AddressSecrets
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.jellyfin.JellyfinClient
import tv.own.owntv.core.jellyfin.jellyfinSession
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.stalker.StalkerAuthManager
import tv.own.owntv.core.sync.ImportFinalizer
import tv.own.owntv.core.sync.SyncContentTypes
import tv.own.owntv.core.sync.work.CatalogSyncScheduler

/**
 * Saves an edited playlist and decides whether it must be fetched again — the one edit path both
 * apps use, so the two cannot disagree about when an edit takes effect.
 */
class SourceEditor(
    private val sourceDao: SourceDao,
    private val stalkerAuth: StalkerAuthManager,
    private val catalogSync: CatalogSyncScheduler,
    private val importFinalizer: ImportFinalizer,
    private val jellyfin: JellyfinClient,
    private val epgSources: EpgSourceStore,
) {
    suspend fun editJellyfin(id: Long, name: String, connection: JellyfinClient.Connection? = null) {
        val source = sourceDao.getById(id)?.takeIf { it.type == SourceType.JELLYFIN } ?: return
        val edited = source.copy(name = name.trim().ifBlank { source.name })
        if (connection == null) {
            sourceDao.rename(id, edited.name)
        } else {
            if (connection.server.url != source.url || connection.session.userId != source.username) {
                // Never leave the new token signed in on the server when it is not stored.
                withTimeoutOrNull(5_000) {
                    try { jellyfin.signOut(connection.server.url, connection.session) } catch (_: IOException) { }
                }
                throw IllegalArgumentException("Jellyfin sign-in is for another server or account")
            }
            save(source, edited.copy(password = connection.session.token, stalkerDeviceId = connection.session.deviceId,
                lastSyncAt = null))
        }
    }

    suspend fun signOutJellyfin(id: Long) {
        val source = sourceDao.getById(id)?.takeIf { it.type == SourceType.JELLYFIN && !it.password.isNullOrBlank() } ?: return
        catalogSync.cancelSync(id)
        sourceDao.clearPassword(id)
        withTimeoutOrNull(5_000) {
            try {
                jellyfin.signOut(source.url, source.jellyfinSession())
            } catch (_: IOException) {
                // The device is signed out even when the server could not revoke the token.
            }
        }
    }

    /**
     * Stores [edited] over [existing]. A Stalker edit drops the cached portal session, so the next
     * call handshakes again instead of using a token issued for the old MAC or portal. A section
     * switched off cancels the running sync; Off never deletes the cached catalogue.
     */
    suspend fun save(existing: SourceEntity, edited: SourceEntity) {
        if (existing.type == SourceType.STALKER) stalkerAuth.invalidate(existing.id)
        sourceDao.update(withWholeGuideAddress(edited))
        completeGuides()
        if (scopeChanged(existing, edited)) catalogSync.cancelSync(existing.id)
        if (needsResync(existing, edited)) {
            val counts = importFinalizer.contentCounts(existing.id)
            catalogSync.enqueueSync(
                existing.id,
                reason = "playlist_edit",
                contentTypes = SyncContentTypes.enabledFor(edited),
                baseItemCount = counts.channels + counts.movies + counts.series,
            )
        }
    }

    /**
     * The guides restored without their login get it back once a playlist on the same server has one:
     * nobody should have to type an address the app can put together.
     */
    private suspend fun completeGuides() {
        val masked = epgSources.getAll().filter { AddressSecrets.isMasked(it.url) }
        if (masked.isEmpty()) return
        val sources = sourceDao.getAllOnce()
        masked.forEach { feed -> AddressSecrets.fillFrom(feed.url, sources)?.let { epgSources.update(feed.copy(url = it)) } }
    }

    internal companion object {
        /** [source] with the login put back into a guide address of its own that was restored without it. */
        fun withWholeGuideAddress(source: SourceEntity): SourceEntity {
            val masked = source.epgUrl?.takeIf { AddressSecrets.isMasked(it) } ?: return source
            return source.copy(epgUrl = AddressSecrets.fill(masked, source) ?: masked)
        }

        fun scopeChanged(a: SourceEntity, b: SourceEntity): Boolean =
            a.syncLive != b.syncLive || a.syncMovies != b.syncMovies || a.syncSeries != b.syncSeries

        /**
         * Fetch again when a section was switched on, when the playlist has never completed a sync,
         * or when anything that decides *what the provider sends* changed. The last is what makes a
         * corrected password take effect: a pass that ran with the wrong one may already be stamped
         * synced, so neither of the first two rules would ever fire.
         */
        fun needsResync(existing: SourceEntity, edited: SourceEntity): Boolean {
            val scopeTurnedOn = (!existing.syncLive && edited.syncLive) ||
                (!existing.syncMovies && edited.syncMovies) ||
                (!existing.syncSeries && edited.syncSeries)
            return scopeTurnedOn || edited.lastSyncAt == null || accountChanged(existing, edited)
        }

        private fun accountChanged(a: SourceEntity, b: SourceEntity): Boolean =
            a.url != b.url || a.username != b.username || a.password != b.password ||
                a.mac != b.mac || a.stalkerSerialNumber != b.stalkerSerialNumber ||
                a.stalkerDeviceId != b.stalkerDeviceId || a.stalkerDeviceId2 != b.stalkerDeviceId2 ||
                a.stalkerSignature != b.stalkerSignature
    }
}
