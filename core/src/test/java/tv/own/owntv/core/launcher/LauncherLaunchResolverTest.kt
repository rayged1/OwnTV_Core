package tv.own.owntv.core.launcher

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.entity.EpisodeEntity
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LauncherLaunchResolverTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()

    @After
    fun close() = db.close()

    @Test
    fun `an episode opened from the launcher brings the whole show`() = runBlocking {
        val settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null))
        db.profileDao().insert(ProfileEntity(id = 1, name = "Me", avatarColor = 0))
        db.sourceDao().insert(SourceEntity(id = 1, name = "List", type = SourceType.STALKER, url = "http://portal.example"))
        db.sourceDao().link(ProfileSourceCrossRef(1, 1))
        db.seriesDao().insertSeries(listOf(SeriesEntity(id = 5, sourceId = 1, name = "Show", remoteId = "s")))
        fun episode(id: Long, season: Int, number: Int) = EpisodeEntity(
            id = id, seriesId = 5, seasonNumber = season, episodeNumber = number, name = "", streamUrl = "season-$season", remoteId = "e$id",
        )
        db.seriesDao().upsertEpisodes(listOf(episode(1, 0, 1), episode(2, 1, 1), episode(3, 1, 2), episode(4, 2, 1)))
        val resolver = LauncherLaunchResolver(
            db.sourceDao(), db.channelDao(), db.movieDao(), db.seriesDao(), db.progressDao(), db.categoryDao(), db.profileDao(),
            CustomizationStore(context, CategoryLockView(settings, CategoryUnlockSession(), db.categoryDao(), db.profileDao())),
        )

        val launch = resolver.resolveLaunch(1, LauncherDeepLink.Episode(seriesItemId = 5, episodeItemId = 3)) as LauncherLaunch.Episode

        assertEquals(3L, launch.episode.id)
        assertEquals("the seasons in turn, the Specials last", listOf(2L, 3L, 4L, 1L), launch.queue.map { it.id })
    }
}
