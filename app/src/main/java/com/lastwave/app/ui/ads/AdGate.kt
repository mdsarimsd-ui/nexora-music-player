package com.lastwave.app.ui.ads

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional capped ads: a way to support the dev without paying. Off by
 * default; when the user turns it on in Settings, at most [MAX_PER_DAY]
 * interstitials show per day with a minimum gap between them, then the rest
 * of the day stays completely ad-free. The UPI donation prompt is unchanged
 * and keeps asking quietly on its own cadence.
 *
 * The app and ad-unit IDs below are Google's public test placeholders.
 * Consent boundary: before replacing these with live AdMob publisher IDs or
 * shipping real ads, integrate Google UMP (User Messaging Platform) consent
 * gathering and gate [ensureInitialized] / [loadInterstitial] on confirmed
 * consent status (`canRequestAds`).
 */
object AdGate {
    // Google's official test app/unit IDs - safe placeholders that serve
    // test ads only.
    const val TEST_APP_ID = "ca-app-pub-3940256099942544~3347511713"
    const val INTERSTITIAL_UNIT = "ca-app-pub-3940256099942544/1033173712"

    private const val PREFS = "nexora_ads"
    private const val KEY_ENABLED = "ads_enabled"
    private const val KEY_DAY = "ads_day"
    private const val KEY_SHOWN_TODAY = "ads_shown_today"
    private const val KEY_LAST_SHOWN_AT = "ads_last_shown_at"

    internal const val MAX_PER_DAY = 3
    internal const val MIN_GAP_MS = 90L * 60L * 1000L
    internal const val DAY_MS = 86_400_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val initLock = Any()
    private val initStarted = AtomicBoolean(false)
    private val initReady = AtomicBoolean(false)
    private val initCallbacks = CopyOnWriteArrayList<() -> Unit>()
    private val lock = Any()
    private var pendingRunnable: Runnable? = null
    private var pendingActivityRef: WeakReference<Activity>? = null

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, on).apply()
    }

    /** Warm the SDK once per process; safe to call on every open. */
    fun init(context: Context) {
        ensureInitialized(context.applicationContext) {}
    }

    private fun ensureInitialized(context: Context, onReady: () -> Unit) {
        var runNow = false
        var shouldStart = false
        synchronized(initLock) {
            if (initReady.get()) {
                runNow = true
            } else {
                initCallbacks.add(onReady)
                shouldStart = initStarted.compareAndSet(false, true)
            }
        }
        if (runNow) {
            onReady()
            return
        }
        if (!shouldStart) return
        val appContext = context.applicationContext ?: context
        val started = runCatching {
            MobileAds.initialize(appContext) {
                val callbacks = synchronized(initLock) {
                    initReady.set(true)
                    initCallbacks.toList().also { initCallbacks.clear() }
                }
                callbacks.forEach { it() }
            }
        }
        if (started.isFailure) {
            synchronized(initLock) {
                initStarted.set(false)
                initCallbacks.clear()
            }
        }
    }

    /**
     * Call on app open, after launch UI settles. Shows at most
     * [MAX_PER_DAY] ads per day, [MIN_GAP_MS] apart; otherwise silent.
     */
    fun maybeShowInterstitial(activity: Activity) {
        if (!isActivityEligible(activity)) return
        if (!enabled(activity)) return
        if (rollDayIfNeeded(activity)) return  // day just rolled, counter at 0
        if (capReached(activity)) return
        if (tooSoon(activity)) return

        val activityRef = WeakReference(activity)
        // The Ads SDK spins up a WebView engine; keep it OFF the launch path.
        // Initialize once right before the first load, then load when ready.
        ensureInitialized(activity.applicationContext) {
            val host = activityRef.get() ?: return@ensureInitialized
            if (!isActivityEligible(host) || !enabled(host)) return@ensureInitialized
            loadInterstitial(host)
        }
    }

    private fun loadInterstitial(activity: Activity) {
        if (!canShow(activity)) return
        val activityRef = WeakReference(activity)
        InterstitialAd.load(
            activity,
            INTERSTITIAL_UNIT,
            AdRequest.Builder().build(),
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) {
                    val host = activityRef.get() ?: return
                    val appContext = host.applicationContext ?: host
                    var previousShown = 0
                    var previousLastAt = 0L
                    val counted = AtomicBoolean(false)
                    val failedToShow = AtomicBoolean(false)
                    ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                        override fun onAdDismissedFullScreenContent() = Unit

                        override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                            failedToShow.set(true)
                            if (counted.compareAndSet(true, false)) {
                                rollbackShown(appContext, previousShown, previousLastAt)
                            }
                        }
                    }
                    // Re-check enabled, cap, gap, and activity lifecycle right before show.
                    if (!canShow(host)) return
                    val snapshot = showSnapshot(appContext)
                    previousShown = snapshot.first
                    previousLastAt = snapshot.second
                    val shown = runCatching { ad.show(host) }.isSuccess
                    if (shown && !failedToShow.get()) {
                        countShown(appContext)
                        counted.set(true)
                        if (failedToShow.get() && counted.compareAndSet(true, false)) {
                            rollbackShown(appContext, previousShown, previousLastAt)
                        }
                    }
                }

                override fun onAdFailedToLoad(error: LoadAdError) = Unit
            },
        )
    }

    internal fun canShowNow(
        enabled: Boolean,
        capReached: Boolean,
        tooSoon: Boolean,
        isFinishing: Boolean,
        isDestroyed: Boolean,
        isResumed: Boolean,
    ): Boolean = enabled && !capReached && !tooSoon && !isFinishing && !isDestroyed && isResumed

    internal fun isActivityEligible(activity: Activity): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        return if (activity is LifecycleOwner) {
            activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        } else {
            true
        }
    }

    private fun canShow(activity: Activity): Boolean {
        if (rollDayIfNeeded(activity)) return false
        return canShowNow(
            enabled = enabled(activity),
            capReached = capReached(activity),
            tooSoon = tooSoon(activity),
            isFinishing = activity.isFinishing,
            isDestroyed = activity.isDestroyed,
            isResumed = isActivityEligible(activity),
        )
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** True when the stored day is older than today, after resetting the counter. */
    internal fun rollDayIfNeeded(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(context)
        val today = nowMs / DAY_MS
        if (p.getLong(KEY_DAY, -1L) != today) {
            p.edit().putLong(KEY_DAY, today).putInt(KEY_SHOWN_TODAY, 0).apply()
            return true
        }
        return false
    }

    internal fun capReached(context: Context): Boolean =
        prefs(context).getInt(KEY_SHOWN_TODAY, 0) >= MAX_PER_DAY

    internal fun tooSoon(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val lastAt = prefs(context).getLong(KEY_LAST_SHOWN_AT, 0L)
        return lastAt > 0L && nowMs - lastAt < MIN_GAP_MS
    }

    private fun showSnapshot(context: Context): Pair<Int, Long> {
        val p = prefs(context)
        return p.getInt(KEY_SHOWN_TODAY, 0) to p.getLong(KEY_LAST_SHOWN_AT, 0L)
    }

    internal fun countShown(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val p = prefs(context)
        p.edit()
            .putInt(KEY_SHOWN_TODAY, p.getInt(KEY_SHOWN_TODAY, 0) + 1)
            .putLong(KEY_LAST_SHOWN_AT, nowMs)
            .apply()
    }

    internal fun rollbackShown(context: Context, previousShown: Int, previousLastAt: Long) {
        prefs(context).edit()
            .putInt(KEY_SHOWN_TODAY, previousShown.coerceAtLeast(0))
            .putLong(KEY_LAST_SHOWN_AT, previousLastAt.coerceAtLeast(0L))
            .apply()
    }

    /** Used by MainActivity: one show attempt once launch UI settles; no SDK work at launch. */
    fun warmAndMaybeShow(activity: Activity, delayMs: Long = 12_000L) {
        if (!enabled(activity)) return
        val activityRef = WeakReference(activity)
        val runnable = Runnable {
            synchronized(lock) {
                pendingRunnable = null
                pendingActivityRef = null
            }
            val host = activityRef.get() ?: return@Runnable
            maybeShowInterstitial(host)
        }
        synchronized(lock) {
            pendingRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingRunnable = runnable
            pendingActivityRef = activityRef
        }
        mainHandler.postDelayed(runnable, delayMs)
    }

    /** Cancels any delayed ad attempt targeting [activity] (or any activity when null). */
    fun cancelPending(activity: Activity? = null) {
        synchronized(lock) {
            val tracked = pendingActivityRef?.get()
            if (activity == null || tracked == null || tracked === activity) {
                pendingRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingRunnable = null
                pendingActivityRef = null
            }
        }
    }

    internal fun hasPending(): Boolean = synchronized(lock) { pendingRunnable != null }

    internal fun resetForTests() {
        cancelPending(null)
        synchronized(initLock) {
            initStarted.set(false)
            initReady.set(false)
            initCallbacks.clear()
        }
    }
}
