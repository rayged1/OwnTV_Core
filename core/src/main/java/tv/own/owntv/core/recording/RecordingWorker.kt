package tv.own.owntv.core.recording

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.coroutineScope
import tv.own.owntv.core.customize.LockedNotificationTitles
import tv.own.owntv.core.i18n.LocaleStore
import tv.own.owntv.core.util.LatestOnly

/**
 * Runs whatever is due to record, in a **`mediaPlayback`** foreground service so it keeps going once
 * the user leaves OwnTV — and so it is not subject to the six-hours-a-day cap Android 15 puts on
 * `dataSync`, which a DVR would hit. See [RecordingNotifications].
 *
 * One of these at a time (unique work, KEEP). It lives until nothing is recording and nothing is due;
 * the scheduler wakes it again at the next start time.
 *
 * **There is no network constraint, not even `CONNECTED`.** WorkManager watches a constraint for as long
 * as the work runs and stops it the moment the network is gone, so a few seconds without Wi-Fi ended a
 * recording for good. The engine waits such a drop out itself and goes on in the same file. The price is
 * that the work may start with no network and keep trying until the programme is over. Whether mobile data
 * may be used is asked by the engine too, before each recording.
 */
class RecordingWorker(
    appContext: Context,
    params: WorkerParameters,
    private val engine: RecordingEngine,
    private val localeStore: LocaleStore,
    private val lockedTitles: LockedNotificationTitles,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = coroutineScope {
        setForeground(RecordingNotifications.foregroundInfo(applicationContext, null, localeStore))
        // One update at a time, only the newest waiting: the lock check can be slow, and an older one finishing
        // last would put a stale title or progress back in the shade.
        val notification = LatestOnly<RecordingProgress>(this) { progress ->
            val showTitle = !lockedTitles.hidesRecording(progress.id)
            runCatching {
                setForegroundAsync(
                    RecordingNotifications.foregroundInfo(applicationContext, progress, localeStore, showTitle),
                )
            }
        }
        var lastTick = 0L
        val wifi = holdWifi()
        try {
            engine.drainQueue { progress ->
                val now = System.currentTimeMillis()
                if (now - lastTick > NOTIFICATION_INTERVAL_MS) {
                    lastTick = now
                    notification.offer(progress)
                }
            }
        } finally {
            runCatching { wifi?.release() }
        }
        notification.close()
        Result.success()
    }

    /**
     * Keeps Wi-Fi awake while something is recorded, as the players do while they play: with the screen off
     * a phone lets it doze, and WorkManager only holds the processor.
     */
    private fun holdWifi(): WifiManager.WifiLock? = runCatching {
        (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createWifiLock(
            // Low latency replaces the old mode from Android 14 on. Before that it works only with the
            // screen on and the app in front, which is not the case this lock is for.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "OwnTV:recording",
        )?.apply { setReferenceCounted(false); acquire() }
    }.getOrNull()

    companion object {
        const val WORK_NAME = "owntv-recordings"
        private const val NOTIFICATION_INTERVAL_MS = 5_000L

        /**
         * Make sure anything due is being recorded. KEEP, not REPLACE: a worker already running will
         * pick the new row up on its next poll, and replacing it would cut off whatever it is
         * currently writing.
         */
        fun kick(context: Context) {
            val request = OneTimeWorkRequestBuilder<RecordingWorker>()
                .addTag(WORK_NAME)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
