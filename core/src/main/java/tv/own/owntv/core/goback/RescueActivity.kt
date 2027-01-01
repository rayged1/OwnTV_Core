package tv.own.owntv.core.goback

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.isVisible
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import tv.own.owntv.core.R
import tv.own.owntv.core.brand.AppIconSwitcher
import tv.own.owntv.core.di.coreModule
import tv.own.owntv.core.di.dataModule
import tv.own.owntv.core.di.databaseModule
import tv.own.owntv.core.i18n.AppLocale
import tv.own.owntv.core.i18n.LocaleStore

/**
 * Shown instead of an app that goes down at every start ([StartGuard]): "Go back" and "Try again". It runs in
 * a process of its own and out of plain views, so nothing that brought the app down is needed for it. The
 * database is opened only once, to save the user's data, and not again if that ended this process.
 */
class RescueActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var body: TextView
    private lateinit var goBack: Button
    private lateinit var tryAgain: Button

    private val manager: GoBackManager by lazy {
        if (GlobalContext.getOrNull() == null) {
            // Loaded after the start: recordings, reminders and downloads, which a start would create at
            // once, belong to the app, not to this screen.
            startKoin { androidContext(applicationContext) }
                .koin.loadModules(listOf(coreModule, databaseModule, dataModule), createEagerInstances = false)
        }
        GlobalContext.get().get()
    }

    override fun attachBaseContext(base: android.content.Context) =
        super.attachBaseContext(AppLocale.wrap(base, LocaleStore.from(base).readBlocking()))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(content())
        scope.launch { manager.state.collect(::show) }
        goBack.requestFocus()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun show(state: GoBackManager.State) {
        val busy = state is GoBackManager.State.Looking || state is GoBackManager.State.Downloading || state is GoBackManager.State.Saving
        body.text = when (state) {
            GoBackManager.State.Idle -> getString(R.string.goback_rescue_body)
            GoBackManager.State.Looking -> getString(R.string.goback_looking)
            GoBackManager.State.NotOffered -> getString(R.string.goback_not_offered)
            is GoBackManager.State.Found -> getString(R.string.goback_body, state.version)
            is GoBackManager.State.Downloading -> getString(R.string.goback_downloading, state.percent)
            GoBackManager.State.Saving -> getString(R.string.goback_saving)
            is GoBackManager.State.NotSaved -> getString(R.string.goback_rescue_not_saved)
            is GoBackManager.State.Failed -> getString(R.string.goback_failed)
        }
        goBack.text = getString(if (state is GoBackManager.State.NotSaved) R.string.goback_anyway else R.string.goback_button)
        val hadFocus = goBack.hasFocus() || tryAgain.hasFocus()
        goBack.visibility = if (busy || state is GoBackManager.State.NotOffered) View.GONE else View.VISIBLE
        tryAgain.visibility = if (busy) View.GONE else View.VISIBLE
        if (!busy && !hadFocus) (if (goBack.isVisible) goBack else tryAgain).requestFocus()
        goBack.setOnClickListener {
            when (state) {
                is GoBackManager.State.Found -> manager.goBack()
                is GoBackManager.State.NotSaved -> manager.goBack(withoutData = true)
                else -> manager.look()
            }
        }
    }

    private fun startAppAgain() {
        GoBack.files(this).starts = 0
        AppIconSwitcher.restartFrom(this, intent.getIntExtra(EXTRA_PID, -1))
    }

    private fun content(): View {
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        fun text(size: Float, color: Int) = TextView(this).apply { textSize = size; setTextColor(color); setPadding(0, 0, 0, dp(16)) }
        fun button() = Button(this).apply {
            isAllCaps = false
            textSize = 17f
            val focused = intArrayOf(android.R.attr.state_focused)
            backgroundTintList = ColorStateList(arrayOf(focused, intArrayOf()), intArrayOf(Color.WHITE, 0xFF2A2F33.toInt()))
            setTextColor(ColorStateList(arrayOf(focused, intArrayOf()), intArrayOf(Color.BLACK, Color.WHITE)))
        }
        val title = text(24f, Color.WHITE).apply { setText(R.string.goback_rescue_title) }
        body = text(17f, 0xFFCFCFD6.toInt())
        goBack = button()
        tryAgain = button().apply { setText(R.string.recovery_retry); setOnClickListener { startAppAgain() } }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(48), dp(28), dp(48))
            val width = minOf(dp(620), resources.displayMetrics.widthPixels - dp(56))
            for (view in listOf(title, body, goBack, tryAgain)) addView(view, LinearLayout.LayoutParams(width, WRAP_CONTENT))
            gravity = Gravity.CENTER
        }
        return ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(0xFF0B0B0D.toInt())
            addView(column, MATCH_PARENT, WRAP_CONTENT)
        }
    }

    internal companion object {
        const val EXTRA_PID = "pid"
    }
}
