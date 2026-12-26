package com.lastwave.app.ui.ads

import android.app.Activity
import android.app.Application
import android.content.Context
import androidx.fragment.app.FragmentActivity
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class AdGateTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("nexora_ads", Context.MODE_PRIVATE).edit().clear().commit()
        AdGate.resetForTests()
    }

    @After
    fun tearDown() {
        AdGate.resetForTests()
        context.getSharedPreferences("nexora_ads", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `disabled by default and toggles cleanly`() {
        assertThat(AdGate.enabled(context)).isFalse()

        AdGate.setEnabled(context, true)
        assertThat(AdGate.enabled(context)).isTrue()

        AdGate.setEnabled(context, false)
        assertThat(AdGate.enabled(context)).isFalse()
    }

    @Test
    fun `warmAndMaybeShow skips when disabled and cancelPending targets matching activity`() {
        val act1 = mockk<Activity>(relaxed = true)
        val act2 = mockk<Activity>(relaxed = true)
        every { act1.getSharedPreferences("nexora_ads", Context.MODE_PRIVATE) } returns
            context.getSharedPreferences("nexora_ads", Context.MODE_PRIVATE)
        every { act2.getSharedPreferences("nexora_ads", Context.MODE_PRIVATE) } returns
            context.getSharedPreferences("nexora_ads", Context.MODE_PRIVATE)

        AdGate.warmAndMaybeShow(act1, delayMs = 60_000L)
        assertThat(AdGate.hasPending()).isFalse()

        AdGate.setEnabled(context, true)
        AdGate.warmAndMaybeShow(act1, delayMs = 60_000L)
        assertThat(AdGate.hasPending()).isTrue()

        // Cancelling for another activity keeps act1's pending callback intact
        AdGate.cancelPending(act2)
        assertThat(AdGate.hasPending()).isTrue()

        AdGate.cancelPending(act1)
        assertThat(AdGate.hasPending()).isFalse()
    }

    @Test
    fun `daily cap minimum gap rollover and rollback track ad cadence accurately`() {
        val day0 = 1_700_000_000_000L
        assertThat(AdGate.rollDayIfNeeded(context, day0)).isTrue()
        assertThat(AdGate.rollDayIfNeeded(context, day0 + 1_000L)).isFalse()
        assertThat(AdGate.capReached(context)).isFalse()
        assertThat(AdGate.tooSoon(context, day0)).isFalse()

        AdGate.countShown(context, day0)
        assertThat(AdGate.capReached(context)).isFalse()
        assertThat(AdGate.tooSoon(context, day0 + AdGate.MIN_GAP_MS - 1L)).isTrue()
        assertThat(AdGate.tooSoon(context, day0 + AdGate.MIN_GAP_MS)).isFalse()

        AdGate.countShown(context, day0 + AdGate.MIN_GAP_MS)
        AdGate.countShown(context, day0 + AdGate.MIN_GAP_MS * 2)
        assertThat(AdGate.capReached(context)).isTrue()

        // Rolling back a failed show restores prior count & last-shown timestamp
        AdGate.rollbackShown(context, previousShown = 2, previousLastAt = day0 + AdGate.MIN_GAP_MS)
        assertThat(AdGate.capReached(context)).isFalse()
        assertThat(AdGate.tooSoon(context, day0 + AdGate.MIN_GAP_MS + 10_000L)).isTrue()

        // Next UTC day resets shown count
        val nextDay = day0 + AdGate.DAY_MS
        assertThat(AdGate.rollDayIfNeeded(context, nextDay)).isTrue()
        assertThat(AdGate.capReached(context)).isFalse()
    }

    @Test
    fun `canShowNow and isActivityEligible reject finishing destroyed or paused activities`() {
        assertThat(
            AdGate.canShowNow(
                enabled = true,
                capReached = false,
                tooSoon = false,
                isFinishing = false,
                isDestroyed = false,
                isResumed = true,
            ),
        ).isTrue()

        assertThat(AdGate.canShowNow(enabled = false, capReached = false, tooSoon = false, isFinishing = false, isDestroyed = false, isResumed = true)).isFalse()
        assertThat(AdGate.canShowNow(enabled = true, capReached = true, tooSoon = false, isFinishing = false, isDestroyed = false, isResumed = true)).isFalse()
        assertThat(AdGate.canShowNow(enabled = true, capReached = false, tooSoon = true, isFinishing = false, isDestroyed = false, isResumed = true)).isFalse()
        assertThat(AdGate.canShowNow(enabled = true, capReached = false, tooSoon = false, isFinishing = true, isDestroyed = false, isResumed = true)).isFalse()
        assertThat(AdGate.canShowNow(enabled = true, capReached = false, tooSoon = false, isFinishing = false, isDestroyed = true, isResumed = true)).isFalse()
        assertThat(AdGate.canShowNow(enabled = true, capReached = false, tooSoon = false, isFinishing = false, isDestroyed = false, isResumed = false)).isFalse()

        val controller = Robolectric.buildActivity(FragmentActivity::class.java).create().start()
        val activity = controller.get()
        // STARTED but not yet RESUMED -> ineligible
        assertThat(AdGate.isActivityEligible(activity)).isFalse()

        controller.resume()
        assertThat(AdGate.isActivityEligible(activity)).isTrue()

        controller.pause()
        assertThat(AdGate.isActivityEligible(activity)).isFalse()

        controller.resume()
        activity.finish()
        assertThat(AdGate.isActivityEligible(activity)).isFalse()
        controller.destroy()
    }
}
