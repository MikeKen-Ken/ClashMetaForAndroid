package com.github.kr328.clash

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContract
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.github.kr328.clash.common.compat.isAllowForceDarkCompat
import com.github.kr328.clash.common.compat.isLightNavigationBarCompat
import com.github.kr328.clash.common.compat.isLightStatusBarsCompat
import com.github.kr328.clash.common.compat.isSystemBarsTranslucentCompat
import com.github.kr328.clash.common.compat.wrapSimplifiedChinese
import com.github.kr328.clash.core.bridge.ClashException
import com.github.kr328.clash.design.Design
import com.github.kr328.clash.design.model.DarkMode
import com.github.kr328.clash.design.store.UiStore
import com.github.kr328.clash.design.ui.DayNight
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.design.util.resolveThemedBoolean
import com.github.kr328.clash.design.util.resolveThemedColor
import com.github.kr328.clash.design.util.showExceptionToast
import com.github.kr328.clash.remote.Broadcasts
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.util.ActivityResultLifecycle
import com.github.kr328.clash.util.ApplicationObserver
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import com.github.kr328.clash.design.R

abstract class BaseActivity<D : Design<*>> : AppCompatActivity(),
    CoroutineScope by MainScope(),
    Broadcasts.Observer {
    
    protected val uiStore by lazy { UiStore(this) }
    protected val events = Channel<Event>(Channel.UNLIMITED)
    protected var activityStarted: Boolean = false
    protected val clashRunning: Boolean
        get() = Remote.broadcasts.clashRunning
    protected var design: D? = null
        set(value) {
            if (field !== value) {
                field?.destroy()
            }
            field = value
            if (value != null) {
                setContentView(value.root)
            } else {
                setContentView(View(this))
            }
        }

    private var defer: suspend () -> Unit = {}
    @Volatile
    private var deferRunning = false
    private val nextRequestKey = AtomicInteger(0)
    private var dayNight: DayNight = DayNight.Day
    private var dayNightRecreateScheduled = false
    private var panelDecisionPosted = false

    protected abstract suspend fun main()

    fun defer(operation: suspend () -> Unit) {
        this.defer = operation
    }

    suspend fun <I, O> startActivityForResult(
        contracts: ActivityResultContract<I, O>,
        input: I,
    ): O = withContext(Dispatchers.Main) {
        val requestKey = nextRequestKey.getAndIncrement().toString()

        ActivityResultLifecycle().use { lifecycle, start ->
            suspendCancellableCoroutine { c ->
                val launcher = activityResultRegistry.register(requestKey, lifecycle, contracts) {
                    if (c.isActive) {
                        c.resume(it)
                    }
                }
                c.invokeOnCancellation {
                    launcher.unregister()
                }
                start()
                launcher.launch(input)
            }
        }
    }

    suspend fun setContentDesign(design: D) {
        suspendCancellableCoroutine<Unit> { cont ->
            val runnable = Runnable {
                this.design = design
                if (cont.isActive) {
                    cont.resume(Unit)
                }
            }
            window.decorView.post(runnable)
            cont.invokeOnCancellation {
                window.decorView.removeCallbacks(runnable)
            }
        }
    }

    override fun attachBaseContext(newBase: Context?) {
        super.attachBaseContext(newBase?.wrapSimplifiedChinese())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        when (queryDayNight()) {
            DayNight.Night -> setTheme(R.style.AppThemeDark)
            DayNight.Day -> setTheme(R.style.AppThemeLight)
        }
        super.onCreate(savedInstanceState)
        applyDayNight()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (handleUserBack()) return
                PanelMemory.noteUserBack()
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })

        launch {
            main()
        }
    }

    /**
     * Return true when this screen handles back itself. Otherwise the user is
     * leaving the panel, and the main screen must not immediately reopen it.
     */
    protected open fun handleUserBack(): Boolean = false

    protected open fun shouldSkipPanelRestore(): Boolean = false

    override fun onRestart() {
        super.onRestart()
        dayNightRecreateScheduled = false
    }

    override fun onStart() {
        super.onStart()
        if (recreateForDayNightIfNeeded()) {
            return
        }
        activityStarted = true
        Remote.broadcasts.addObserver(this)
        events.trySend(Event.ActivityStart)
    }

    override fun onResume() {
        super.onResume()
        if (dayNightRecreateScheduled) {
            return
        }
        val panel = PanelMemory.idOf(this) ?: return
        val reopen = PanelRestore.panelToReopen(
            visible = panel,
            remembered = AppPanel.fromId(uiStore.lastPanel),
            userNavigatedBack = PanelMemory.userNavigatedBack(),
            explicitIntent = shouldSkipPanelRestore(),
        )
        if (reopen != null) {
            if (panelDecisionPosted) {
                panelDecisionPosted = false
                window.decorView.alpha = 1f
                uiStore.lastPanel = panel.storageId
                return
            }
            panelDecisionPosted = true
            window.decorView.alpha = 0f
            startActivity(
                PanelMemory.intent(this, reopen)
                    .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION),
            )
            if (Build.VERSION.SDK_INT >= 34) {
                overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            } else {
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
            return
        }
        panelDecisionPosted = false
        window.decorView.alpha = 1f
        uiStore.lastPanel = panel.storageId
    }

    override fun onStop() {
        super.onStop()
        panelDecisionPosted = false
        activityStarted = false
        Remote.broadcasts.removeObserver(this)
        events.trySend(Event.ActivityStop)
    }

    override fun onDestroy() {
        design?.destroy()
        cancel()
        super.onDestroy()
    }

    fun finishImmediate() {
        deferRunning = true
        super.finish()
    }

    override fun finish() {
        if (deferRunning) return
        deferRunning = true

        if (!isActive) {
            super.finish()
            return
        }

        val job = launch {
            withContext(NonCancellable) {
                try {
                    Remote.service.withTemporaryBind {
                        defer()
                    }
                } finally {
                    super.finish()
                }
            }
        }
        if (job.isCancelled && !isFinishing) {
            super.finish()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        if (queryDayNight(newConfig) != dayNight) {
            ApplicationObserver.createdActivities.toList().forEach { activity ->
                when {
                    activity is BaseActivity<*> -> activity.recreateForDayNightIfNeeded(newConfig)
                    !activity.isFinishing && !activity.isDestroyed -> activity.recreate()
                }
            }
        }
    }

    open fun shouldDisplayHomeAsUpEnabled(): Boolean {
        return true
    }

    override fun onSupportNavigateUp(): Boolean {
        this.onBackPressed()
        return true
    }

    override fun onProfileChanged() {
        events.trySend(Event.ProfileChanged)
    }

    override fun onProfileUpdateCompleted(uuid: UUID?) {
        events.trySend(Event.ProfileUpdateCompleted)
    }

    override fun onProfileUpdateFailed(uuid: UUID?, reason: String?) {
        events.trySend(Event.ProfileUpdateFailed)
    }

    override fun onProfileLoaded() {
        events.trySend(Event.ProfileLoaded)
    }

    override fun onRuntimeConfigUpdated() {
        events.trySend(Event.RuntimeConfigUpdated)
    }

    override fun onServiceRecreated() {
        events.trySend(Event.ServiceRecreated)
    }

    override fun onStarted() {
        events.trySend(Event.ClashStart)
    }

    override fun onStopped(cause: String?) {
        events.trySend(Event.ClashStop)

        if (cause != null && activityStarted) {
            launch {
                design?.showExceptionToast(ClashException(cause))
            }
        }
    }

    private fun currentDayNightConfig(): Configuration {
        return applicationContext?.resources?.configuration ?: resources.configuration
    }

    internal fun recreateForDayNightIfNeeded(
        config: Configuration = currentDayNightConfig(),
    ): Boolean {
        if (dayNightRecreateScheduled || isFinishing || isDestroyed) {
            return dayNightRecreateScheduled
        }
        if (queryDayNight(config) != dayNight) {
            dayNightRecreateScheduled = true
            recreate()
            return true
        }
        return false
    }

    private fun queryDayNight(config: Configuration = currentDayNightConfig()): DayNight {
        return when (uiStore.darkMode) {
            DarkMode.Auto -> if (config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) DayNight.Night else DayNight.Day
            DarkMode.ForceLight -> DayNight.Day
            DarkMode.ForceDark -> DayNight.Night
        }
    }

    private fun applyDayNight(config: Configuration = currentDayNightConfig()) {
        val dayNight = queryDayNight(config)
        when (dayNight) {
            DayNight.Night -> theme.applyStyle(R.style.AppThemeDark, true)
            DayNight.Day -> theme.applyStyle(R.style.AppThemeLight, true)
        }

        window.isAllowForceDarkCompat = false
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.isSystemBarsTranslucentCompat = true

        if (Build.VERSION.SDK_INT < 35) {
            @Suppress("DEPRECATION")
            window.statusBarColor = resolveThemedColor(android.R.attr.statusBarColor)
            @Suppress("DEPRECATION")
            window.navigationBarColor = resolveThemedColor(android.R.attr.navigationBarColor)
        }

        if (Build.VERSION.SDK_INT >= 23) {
            window.isLightStatusBarsCompat = resolveThemedBoolean(android.R.attr.windowLightStatusBar)
        }

        if (Build.VERSION.SDK_INT >= 27) {
            window.isLightNavigationBarCompat = resolveThemedBoolean(android.R.attr.windowLightNavigationBar)
        }

        this.dayNight = dayNight
    }

    enum class Event {
        ServiceRecreated,
        ActivityStart,
        ActivityStop,
        ClashStop,
        ClashStart,
        ProfileLoaded,
        ProfileChanged,
        ProfileUpdateCompleted,
        ProfileUpdateFailed,
        RuntimeConfigUpdated,
    }
}
