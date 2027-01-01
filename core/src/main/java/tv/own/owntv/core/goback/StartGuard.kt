package tv.own.owntv.core.goback

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import tv.own.owntv.core.CoreBuildInfo
import tv.own.owntv.core.database.DatabaseUpgrade

/**
 * Notices an app that goes down at every start, where the "go back" button is out of reach: the third dead
 * start in a row is followed by [RescueActivity] instead of the app. Only when there is a way back.
 */
object StartGuard {
    private const val DEAD_STARTS = 3

    /** A start that has a screen and an open database for this long is a good one. */
    private const val SETTLED_MS = 10_000L

    /** A process without a screen by then was started for work in the background. */
    private const val SCREEN_MS = 5_000L

    /** This process runs nothing of the app; its activity must call [divert] and return. */
    var tripped = false
        private set

    /**
     * In each app's `Application.onCreate`, after [CoreBuildInfo] is filled and before Koin. True: return at
     * once, the app is not started.
     */
    fun begin(app: Application): Boolean {
        val files = GoBack.files(app)
        val before = files.starts
        if (before >= DEAD_STARTS && GoBackManager.offer(files, CoreBuildInfo.versionCode) == GoBackManager.Offer.POSSIBLE) {
            tripped = true
            return true
        }
        files.starts = before + 1
        val main = Handler(Looper.getMainLooper())
        var screen = false
        fun settle() {
            if (DatabaseUpgrade.everOpened) files.starts = 0 else main.postDelayed(::settle, SETTLED_MS)
        }
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (screen) return
                screen = true
                main.postDelayed(::settle, SETTLED_MS)
            }
            // Left by the user, so it did not go down.
            override fun onActivityStopped(activity: Activity) { if (DatabaseUpgrade.everOpened) files.starts = 0 }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        main.postDelayed({ if (!screen) files.starts = before }, SCREEN_MS)
        return false
    }

    /** First in each launcher activity's `onCreate`, right after `super`: true when it must return. */
    fun divert(activity: Activity): Boolean {
        if (!tripped) return false
        open(activity)
        activity.finish()
        return true
    }

    /** The screen itself, also for an app that is up but cannot open its database. */
    fun open(activity: Activity) = activity.startActivity(
        Intent(activity, RescueActivity::class.java)
            .putExtra(RescueActivity.EXTRA_PID, Process.myPid())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )

    /** [RescueActivity]'s own process: the app's `Application.onCreate` returns right after [CoreBuildInfo]. */
    fun isRescueProcess(app: Application): Boolean = GoBack.processName(app) == app.packageName + RESCUE_PROCESS

    /** Must match `android:process` of [RescueActivity] in core's manifest. */
    private const val RESCUE_PROCESS = ":rescue"
}
