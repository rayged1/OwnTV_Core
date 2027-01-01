package tv.own.owntv.core.goback

import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.di.coreModule
import tv.own.owntv.core.di.dataModule
import tv.own.owntv.core.di.databaseModule

/** [RescueActivity] has core's modules only: nothing it needs may come from an app or from `:player-core`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RescueModulesTest {

    @After fun stop() = stopKoin()

    @Test
    fun `core alone can go back, without opening the database`() {
        val context = RuntimeEnvironment.getApplication()
        val koin = startKoin { androidContext(context) }.koin
        koin.loadModules(listOf(coreModule, databaseModule, dataModule), createEagerInstances = false)
        // The real one reads a certificate from the resources, which unit tests do not have.
        koin.loadModules(listOf(module { single { OkHttpClient() } }))

        assertNotNull(koin.get<GoBackManager>())
        assertEquals(false, context.getDatabasePath(OwnTVDatabase.NAME).exists())
    }
}
