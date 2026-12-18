package tv.own.owntv.core.jellyfin

import java.io.IOException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import tv.own.owntv.core.files.LyricsSource
import tv.own.owntv.core.skip.RawSkipSegment
import tv.own.owntv.core.skip.SkipKind

class JellyfinPlaybackTest {
    private val base = JellyfinClient.serverUrl("https://example.test/jellyfin")

    @Test
    fun directPlaybackSelectsSourceAndMapsExternalTracks() {
        val media = readJellyfinPlayback(base, "title", JSONObject("""{
            "PlaySessionId":"session","MediaSources":[{"Id":"remux","SupportsDirectStream":true},
            {"Id":"direct","SupportsDirectPlay":true,"MediaStreams":[
            {"Index":2,"Type":"Subtitle","Codec":"srt","Language":"eng","IsExternal":true,
             "IsTextSubtitleStream":true,"DeliveryUrl":"/Videos/title/direct/Subtitles/2/Stream.srt?ApiKey=secret"}]}]
        }"""), false)
        assertEquals("session", media.playSessionId)
        assertEquals("direct", media.mediaSourceId)
        assertEquals("https://example.test/jellyfin/Videos/title/stream?Static=true&MediaSourceId=direct", media.directUrl)
        val subtitle = media.subtitles.single()
        assertEquals(2, subtitle.index)
        assertEquals("eng", subtitle.language)
        assertEquals("https://example.test/jellyfin/Videos/title/direct/Subtitles/2/Stream.srt", subtitle.url)
    }

    @Test
    fun transcodeUsesServerPathAndDropsCredentialParameters() {
        val media = readJellyfinPlayback(base, "title", JSONObject("""{"MediaSources":[{
            "Id":"media","SupportsTranscoding":true,
            "TranscodingUrl":"/jellyfin/Videos/title/master.m3u8?DeviceId=abc&api_key=secret&Token=secret"
        }]}"""), false)
        assertNull(media.directUrl)
        assertEquals("https://example.test/jellyfin/Videos/title/master.m3u8?DeviceId=abc", media.transcodeUrl)
    }

    @Test
    fun rejectsCrossOriginMediaLinks() {
        assertThrows(IOException::class.java) {
            readJellyfinPlayback(base, "title", JSONObject("""{"MediaSources":[{
                "Id":"media","SupportsTranscoding":true,"TranscodingUrl":"//other.test/Videos/title/master.m3u8"
            }]}"""), false)
        }
    }

    @Test
    fun supportsLegacyLyricsAndTheMainTrackFromNewerServers() {
        val legacy = readJellyfinLyrics(JSONObject("""{"Lyrics":[{"Text":"Line","Start":120000000}]}"""))
        val tracks = readJellyfinLyrics(JSONObject("""{"Tracks":[
            {"Type":"Translation","Lines":[{"Text":"Translation"}]},
            {"Type":"Main","Lines":[{"Text":"Line","Start":120000000}]}
        ]}"""))
        assertEquals(legacy, tracks)
        assertEquals(LyricsSource.JELLYFIN, tracks?.source)
        assertEquals(12_000L, tracks?.lines?.single()?.timestampMs)
    }

    @Test
    fun mapsIntrosAndOutrosAndRejectsAnInvertedRange() {
        val parts = readJellyfinSegments(JSONObject("""{"Items":[
            {"Type":"Intro","StartTicks":10000000,"EndTicks":40000000},
            {"Type":"Outro","StartTicks":100000000,"EndTicks":140000000},
            {"Type":"Recap","StartTicks":90000000,"EndTicks":80000000}
        ]}"""))
        assertEquals(listOf(RawSkipSegment(SkipKind.INTRO, 1_000L, 4_000L),
            RawSkipSegment(SkipKind.CREDITS, 10_000L, 14_000L)), parts)
    }
}
