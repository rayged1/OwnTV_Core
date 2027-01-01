package tv.own.owntv.player

import android.content.Context
import android.graphics.SurfaceTexture
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import android.view.Surface
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.flow.flowOf
import okhttp3.OkHttpClient
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.metadata.MetadataOverrideStore
import tv.own.owntv.core.metadata.MetadataRepository
import tv.own.owntv.core.metadata.OriginalLanguageLookup
import tv.own.owntv.core.network.ConnectivityObserver
import tv.own.owntv.core.network.ProxyConfig
import tv.own.owntv.core.network.ProxyConfigHolder
import tv.own.owntv.core.network.StreamingHttpClient
import tv.own.owntv.core.player.PlaybackPrefsStore
import tv.own.owntv.core.player.VodEngineStore
import tv.own.owntv.core.settings.SettingsRepository
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An mpv core with no library behind it: it records the commands and property writes the player
 * makes, answers reads from [props], and lets a test deliver mpv's events the way the library's event
 * thread does ([fileLoaded], [endFile], [property]).
 */
internal class FakeMpvCore : MpvCore {
    val commands = CopyOnWriteArrayList<List<String>>()
    val props = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val observers = CopyOnWriteArrayList<MPVLib.EventObserver>()
    @Volatile var destroyed = false
    @Volatile var surfaceDetached = false

    /** Every `loadfile` URL, in order. */
    val loads: List<String> get() = commands.filter { it.firstOrNull() == "loadfile" }.map { it[1] }
    val stops: Int get() = commands.count { it.firstOrNull() == "stop" }

    override fun init() {}
    override fun requestShutdown() { holdStop?.countDown() }
    /** Set to keep `destroy` from ever returning, as a core stuck inside the TV's own decoder. */
    @Volatile var holdDestroy: java.util.concurrent.CountDownLatch? = null
    override fun destroy() { holdDestroy?.await(); destroyed = true; disposed.countDown() }
    /** Set to make mpv refuse every surface it is given, as a core that cannot let go of its old one. */
    @Volatile var refuseSurface = false
    @Volatile var surfaceAttaches = 0
    /** Set to keep mpv inside taking a surface until it is counted down. */
    @Volatile var holdAttach: java.util.concurrent.CountDownLatch? = null
    override fun attachSurface(surface: Surface): Boolean {
        holdAttach?.await()
        surfaceAttaches++
        if (refuseSurface) return false
        surfaceDetached = false
        return true
    }
    override fun detachSurface() { surfaceDetached = true }
    /** Set to keep the next `stop` inside mpv (a core stuck in a network read) until it is counted down. */
    val enteredStop = java.util.concurrent.CountDownLatch(1)
    val disposed = java.util.concurrent.CountDownLatch(1)
    @Volatile var holdStop: java.util.concurrent.CountDownLatch? = null
    private val logObservers = CopyOnWriteArrayList<MPVLib.LogObserver>()

    var entry = 0L
    fun taggedLoaded(id: Long) = onEventThread {
        observers.forEach { it.fileEvent(this, MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED, id, 0, 0) }
    }
    fun taggedEnd(id: Long) = onEventThread {
        observers.forEach { it.fileEvent(this, MPVLib.MpvEvent.MPV_EVENT_END_FILE, id, MPVLib.MpvEndFileReason.ERROR, -13) }
    }
    fun taggedStart(id: Long) = onEventThread {
        observers.forEach { it.fileEvent(this, MPVLib.MpvEvent.MPV_EVENT_START_FILE, id, 0, 0) }
    }
    override fun command(cmd: Array<String>): Long {
        if (cmd.firstOrNull() == "stop") { enteredStop.countDown(); holdStop?.await() }
        commands += cmd.toList()
        return if (cmd.firstOrNull() == "loadfile") ++entry else 0L
    }
    override fun setOptionString(name: String, value: String): Int { props[name] = value; return 0 }
    override fun getPropertyInt(property: String): Int? = (props[property] as? Number)?.toInt()
    override fun setPropertyInt(property: String, value: Int) { props[property] = value }
    override fun getPropertyDouble(property: String): Double? = (props[property] as? Number)?.toDouble()
    override fun setPropertyDouble(property: String, value: Double) { props[property] = value }
    override fun getPropertyBoolean(property: String): Boolean? = props[property] as? Boolean
    override fun setPropertyBoolean(property: String, value: Boolean) { props[property] = value }
    /** Set to keep a read of this property inside mpv, answering what it held when asked. */
    @Volatile var holdRead: String? = null
    val enteredRead = java.util.concurrent.CountDownLatch(1)
    val releaseRead = java.util.concurrent.CountDownLatch(1)
    override fun getPropertyString(property: String): String? {
        val value = props[property]?.toString()
        if (property == holdRead) {
            enteredRead.countDown()
            releaseRead.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
        return value
    }
    override fun setPropertyString(property: String, value: String) { props[property] = value }
    override fun observeProperty(property: String, format: Int) {}
    override fun addObserver(o: MPVLib.EventObserver) { observers += o }
    override fun removeObserver(o: MPVLib.EventObserver) { observers -= o }
    override fun addLogObserver(o: MPVLib.LogObserver) { logObservers += o }
    override fun removeLogObserver(o: MPVLib.LogObserver) { logObservers -= o }

    // --- mpv's event thread ---------------------------------------------------------------------

    private fun onEventThread(block: () -> Unit) {
        val t = Thread(block, "fake-mpv-events")
        t.start()
        t.join()
    }

    /** The latest `loadfile`'s file opened, as the library reports it: tagged with its playlist entry. */
    fun fileLoaded() = taggedLoaded(entry)

    /** The latest `loadfile`'s file ended, for [reason]. */
    fun endFile(reason: Int, error: Int = 0) = onEventThread {
        observers.forEach { it.fileEvent(this, MPVLib.MpvEvent.MPV_EVENT_END_FILE, entry, reason, error) }
    }

    fun property(name: String, value: Long) = onEventThread { observers.forEach { it.eventProperty(name, value) } }

    fun property(name: String, value: Boolean) = onEventThread { observers.forEach { it.eventProperty(name, value) } }

    fun property(name: String, value: String) = onEventThread { observers.forEach { it.eventProperty(name, value) } }

    fun property(name: String, value: Double) = onEventThread { observers.forEach { it.eventProperty(name, value) } }

    /** A line of mpv's log, at "warn". */
    fun log(text: String, level: Int = 30) = onEventThread { logObservers.forEach { it.logMessage("ffmpeg", level, text) } }
}

/**
 * The real [OwnTVPlayer] on Robolectric, with [FakeMpvCore] cores. Time is Robolectric's paused main
 * looper: [advance] moves it, and with it every `delay` the player's main-thread coroutines wait on.
 */
internal class MpvHarness(attachInitially: Boolean = true) {
    val app: Context = RuntimeEnvironment.getApplication()
    val cores = CopyOnWriteArrayList<FakeMpvCore>()
    val core: FakeMpvCore get() = cores.last()
    val diagnostics = PlayerDiagnostics()
    val player: OwnTVPlayer
    val settings: SettingsRepository
    private var surface = Surface(SurfaceTexture(0))

    /** What the player screen does when [OwnTVPlayer.surfaceResetToken] moves: a new SurfaceView. */
    fun recreateSurface() {
        player.detachSurface()
        surface = Surface(SurfaceTexture(0))
        player.attachSurface(surface)
        settle()
    }

    init {
        online()
        // What the player learns about a panel lasts the session, which in a JVM is every test after it:
        // a software rescue in one test would start the next test's catch-up in software.
        LiveStreamQuirks.clearForTest()

        val localeStore = LocaleStore.from(app)
        settings = SettingsRepository(app, localeStore)
        val metadata = MetadataRepository(inert(), inert(), settings, MetadataOverrideStore(app), inert(), inert(),
            tv.own.owntv.core.jellyfin.JellyfinClient(app, okhttp3.OkHttpClient()))
        player = OwnTVPlayer(
            context = app,
            settings = settings,
            connectivity = ConnectivityObserver(app),
            streamingHttp = StreamingHttpClient(OkHttpClient()),
            diagnostics = diagnostics,
            proxyHolder = ProxyConfigHolder(flowOf(ProxyConfig())),
            vodEngineStore = VodEngineStore(app, inert()),
            localeStore = localeStore,
            playbackPrefs = PlaybackPrefsStore(inert(), settings, inert()),
            originalLanguage = OriginalLanguageLookup(inert(), inert(), metadata),
        )
        player.mpvFactory = { FakeMpvCore().also { cores += it } }
        idle()
        if (attachInitially) player.attachSurface(surface)
        settle()
    }

    /** The active network has validated internet, as [ConnectivityObserver.isOnlineNow] requires. */
    private fun online() {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = ShadowNetworkCapabilities.newInstance()
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
    }

    fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Lets the player's mpv worker drain and the main looper run what it posted, without moving time. */
    fun settle() {
        repeat(5) {
            idle()
            Thread.sleep(30)
        }
        idle()
    }

    /** Moves the clock by [ms] in small steps, letting the worker run between them. */
    fun advance(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(left, 100L)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            left -= step
            Thread.sleep(2)
        }
        settle()
    }

    fun playLive(url: String) { player.play(url, isLive = true); settle() }
    fun playFilm(url: String) { player.play(url, isLive = false); settle() }

    /** mpv opened a file or channel that has sound and no picture. */
    fun openedSoundOnly(positionSecs: Long = 1, durationSecs: Long = 0) {
        core.props["track-list/count"] = 1
        core.props["track-list/0/type"] = "audio"; core.props["track-list/0/id"] = 1
        core.props["track-list/0/codec"] = "aac"; core.props["track-list/0/selected"] = true
        core.fileLoaded()
        if (durationSecs > 0) core.property("duration", durationSecs)
        core.property("time-pos", positionSecs)
        settle()
    }

    /** mpv opened the file and is showing its first picture at [positionSecs]. */
    fun opened(positionSecs: Long = 1, durationSecs: Long = 0, subtitles: Int = 0) {
        // One video and one audio track, as a normal channel lists them; subtitles are the test's own.
        core.props["track-list/count"] = 2 + subtitles
        core.props["track-list/0/type"] = "video"; core.props["track-list/0/id"] = 1
        core.props["track-list/1/type"] = "audio"; core.props["track-list/1/id"] = 1
        core.props["track-list/1/codec"] = "aac"; core.props["track-list/1/selected"] = true
        core.props["height"] = 1080
        core.props["width"] = 1920
        core.props["hwdec-current"] = "mediacodec"
        core.fileLoaded()
        if (durationSecs > 0) core.property("duration", durationSecs)
        core.property("width", 1920)
        core.property("height", 1080)
        core.property("time-pos", positionSecs)
        settle()
    }
}

/**
 * A DAO, or any interface, that holds nothing: every read is empty and every write is dropped. A
 * suspend function answers null (nothing stored); a Flow is empty or one empty list.
 */
@Suppress("UNCHECKED_CAST")
internal inline fun <reified T> inert(): T = Proxy.newProxyInstance(
    T::class.java.classLoader, arrayOf(T::class.java),
) { proxy, method, _ ->
    when {
        method.name == "toString" -> "inert ${T::class.java.simpleName}"
        method.name == "hashCode" -> System.identityHashCode(proxy)
        method.name == "equals" -> false
        method.returnType == kotlinx.coroutines.flow.Flow::class.java -> flowOf(emptyList<Any>())
        method.returnType == java.util.List::class.java -> emptyList<Any>()
        method.returnType == Int::class.javaPrimitiveType -> 0
        method.returnType == Long::class.javaPrimitiveType -> 0L
        method.returnType == Boolean::class.javaPrimitiveType -> false
        else -> null
    }
} as T
