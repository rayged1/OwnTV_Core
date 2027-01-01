package tv.own.owntv.core.database

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import tv.own.owntv.core.database.entity.ProfileEntity

@RunWith(AndroidJUnit4::class)
class PlaybackPrefsResetTest {
    @Test
    fun resetsAndCountsFollowProfileAndPreserveTracks() = runBlocking {
        val db = ownTVTestDatabase()
        try {
            val a = db.profileDao().insert(ProfileEntity(name = "A", avatarColor = 1))
            val b = db.profileDao().insert(ProfileEntity(name = "B", avatarColor = 2))
            val prefs = db.playbackPrefsDao()
            for (id in listOf(a, b)) {
                prefs.setZoom(id, "film", "FIT")
                prefs.setVolume(id, "film", 110)
            }
            prefs.setAudioLang(a, "film", "fr")
            prefs.setZoom(a, "other", "FIT")
            assertEquals(2, prefs.observeZoomCount(a).first())
            prefs.clearZoom(a)
            assertNull(prefs.get(a, "other"))
            assertEquals(0, prefs.observeZoomCount(a).first())
            assertEquals(1, prefs.observeVolumeCount(a).first())
            prefs.clearVolume(a)
            assertEquals(0, prefs.observeVolumeCount(a).first())
            assertEquals("fr", prefs.get(a, "film")?.audioLang)
            prefs.setSubtitleLang(a, "film", "off")
            prefs.setSubtitleLang(a, "show", "off")
            prefs.setZoom(a, "show", "FIT")
            assertEquals("both choices of one title count once", 2, prefs.observeTrackCount(a).first())
            prefs.clearTracks(a)
            assertEquals(0, prefs.observeTrackCount(a).first())
            assertNull("nothing left to remember", prefs.get(a, "film"))
            assertEquals("FIT", prefs.get(a, "show")?.zoomMode)
            assertEquals(1, prefs.observeZoomCount(b).first())
            assertEquals(1, prefs.observeVolumeCount(b).first())
        } finally {
            db.close()
        }
    }
}
