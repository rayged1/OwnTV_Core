package tv.own.owntv.core.categorylock

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.customize.CategoryLockView
import tv.own.owntv.core.customize.CategoryUnlockSession
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.database.jvmTestDatabase
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.settings.SettingsRepository

/** A system page the app opened itself, the file picker say, is not the user leaving the app; Home from it is. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CategoryRelockOwnPageTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = jvmTestDatabase()
    private val settings = SettingsRepository(app, LocaleStore.from(app))
    private val session = CategoryUnlockSession()
    private val open get() = session.isUnlocked(PROFILE, MediaType.MOVIE, KEY)

    @After
    fun tearDown() = db.close()

    private fun TestScope.unlockedCategory(): CategoryRelock {
        session.unlock(PROFILE, MediaType.MOVIE, KEY)
        val customize = CustomizationStore(app, CategoryLockView(settings, session, db.categoryDao(), db.profileDao()))
        return CategoryRelock(backgroundScope, settings, customize, session)
    }

    @Test
    fun `leaving the app closes the category`() = runTest {
        unlockedCategory().leftApp()
        assertFalse(open)
    }

    @Test
    fun `picking a file and coming back keeps it open, and leaving afterwards closes it`() = runTest {
        val relock = unlockedCategory()
        relock.openingOwnPage()
        relock.leftApp()
        advanceTimeBy(60_000)
        relock.backInFront()
        advanceTimeBy(60 * 60_000)
        assertTrue(open)
        relock.leftApp()
        assertFalse(open)
    }

    @Test
    fun `Home from inside the picker closes it at once`() = runTest {
        val relock = unlockedCategory()
        relock.openingOwnPage()
        relock.leftApp()
        relock.leftFromOwnPage()
        assertFalse(open)
    }

    @Test
    fun `Home before the picker has covered the app counts when the app is hidden`() = runTest {
        val relock = unlockedCategory()
        relock.openingOwnPage()
        relock.leftFromOwnPage()
        assertTrue(open)
        relock.leftApp()
        assertFalse(open)
    }

    @Test
    fun `a picker nobody comes back from closes it after a while`() = runTest {
        val relock = unlockedCategory()
        relock.openingOwnPage()
        relock.leftApp()
        advanceTimeBy(CategoryRelock.OWN_PAGE_LIMIT_MS - 1)
        assertTrue(open)
        advanceTimeBy(2)
        assertFalse(open)
    }

    @Test
    fun `Home with no picker open is left to the app's own callback`() = runTest {
        unlockedCategory().leftFromOwnPage()
        assertTrue(open)
    }

    private companion object {
        const val PROFILE = 1L
        const val KEY = "c1"
    }
}
