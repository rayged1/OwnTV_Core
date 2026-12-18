package tv.own.owntv.core.jellyfin

import android.util.JsonReader
import java.io.StringReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.companion.CompanionHttpProtocol
import tv.own.owntv.core.companion.CompanionSourceEdit
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.sync.SyncContentTypes

class JellyfinCatalogTest {
    @Test
    fun readsMovieMetadataAndImagesFromTheServerPage() {
        val page = parse("""{
            "Items":[{
                "Name":"Test movie","Id":"00000000000000000000000000000001","Type":"Movie",
                "Overview":"Synopsis","RunTimeTicks":72000000000,"ProductionYear":2024,
                "CommunityRating":7.8,"DateCreated":"2026-12-01T10:00:00.0000000Z",
                "ProviderIds":{"Tmdb":"123","Imdb":"tt456"},
                "ImageTags":{"Primary":"poster"},"BackdropImageTags":["backdrop"],"UserData":{"Played":false}
            }],"TotalRecordCount":12,"StartIndex":0
        }""")
        val movie = page.items.single()
        assertEquals(12, page.total)
        assertEquals("Test movie", movie.name)
        assertEquals(7200, movie.durationSecs)
        assertEquals(123, movie.tmdbId)
        assertEquals("poster", movie.primaryTag)
        assertEquals("backdrop", movie.backdropTag)
        assertEquals(2024, movie.year)
        assertEquals("Synopsis", movie.overview)
    }

    @Test
    fun readsLegacyItemShapesWithMissingOptionalFields() {
        val page = parse("""{
            "Items":[
                {"Name":"Season 2","Id":"00000000000000000000000000000002","Type":"Season",
                 "SeriesId":"00000000000000000000000000000001","IndexNumber":2,"ImageTags":{},"BackdropImageTags":[]},
                {"Name":"Episode 3","Id":"00000000000000000000000000000003","Type":"Episode",
                 "SeriesId":"00000000000000000000000000000001","ParentIndexNumber":2,"IndexNumber":3,
                 "RunTimeTicks":17939050000,"PremiereDate":"2018-05-17T22:00:00Z","Overview":null},
                {"Name":"Another episode","Id":"00000000000000000000000000000004","Type":"Episode",
                 "SeriesId":"00000000000000000000000000000005","ParentIndexNumber":1,"IndexNumber":1}
            ],"TotalRecordCount":3,"StartIndex":0
        }""")
        val hierarchy = page.items.forJellyfinShow("00000000000000000000000000000001")
        assertEquals(2, hierarchy.size)
        assertEquals(2, hierarchy.first().index)
        val episode = hierarchy.last()
        assertEquals(2, episode.parentIndex)
        assertEquals(3, episode.index)
        assertEquals(1793, episode.durationSecs)
        assertNull(episode.overview)
        assertNull(episode.tmdbId)
    }

    @Test
    fun rejectsMalformedCatalogRatherThanTreatingItAsAnEmptyLibrary() {
        assertThrows(IllegalArgumentException::class.java) { parse("""{"TotalRecordCount":0}""") }
        assertTrue(parse("""{"Items":[],"TotalRecordCount":0}""").items.isEmpty())
    }

    @Test
    fun acceptsSupportedServerVersionsAndPreservesReverseProxyPaths() {
        assertFalse(JellyfinClient.supportedVersion("10.9.9"))
        for (version in listOf("10.10.0", "10.11.11", "12.4.0")) {
            assertTrue(version, JellyfinClient.supportedVersion(version))
        }
        assertEquals("http://server.local:8096/", JellyfinClient.serverUrl("server.local:8096").toString())
        assertEquals("https://server.example/jellyfin", JellyfinClient.serverUrl("https://server.example/jellyfin").toString())
        assertThrows(IllegalArgumentException::class.java) { JellyfinClient.serverUrl("https://user:pass@server.example") }
        assertThrows(IllegalArgumentException::class.java) { JellyfinClient.serverUrl("https://server.example?token=abc") }
    }

    @Test
    fun companionTransfersAddressWithoutTheStoredSessionAndSyncHasNoLiveTv() {
        val source = SourceEntity(
            name = "Test server", type = SourceType.JELLYFIN, url = "https://server.example", username = "id", password = "test-token",
        )
        val prefill = CompanionSourceEdit.prefill(source)
        assertEquals(source.url, prefill.server)
        assertTrue(prefill.user.isEmpty())
        assertTrue(prefill.pass.isEmpty())
        val payload = CompanionHttpProtocol.parsePayload(
            "application/x-www-form-urlencoded", "type=jellyfin&server=https%3A%2F%2Fserver.example&user=abc&pass=def", SourceType.JELLYFIN,
        )
        assertEquals(SourceType.JELLYFIN, payload?.type)
        assertEquals("abc", payload?.user)
        assertEquals("def", payload?.pass)
        assertEquals(SyncContentTypes(live = false), SyncContentTypes.enabledFor(source))
    }

    private fun parse(json: String): JellyfinPage = JsonReader(StringReader(json)).use(::readJellyfinPage)
}
