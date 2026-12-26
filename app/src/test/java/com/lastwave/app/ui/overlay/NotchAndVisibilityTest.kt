package com.lastwave.app.ui.overlay

import android.app.Activity
import android.app.Application
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.util.AppVisibility
import io.mockk.mockk
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class NotchAndVisibilityTest {

    private val previousLocale = Locale.getDefault()

    @Before
    fun setUp() {
        AppVisibility.resetForTests()
    }

    @After
    fun tearDown() {
        AppVisibility.resetForTests()
        Locale.setDefault(previousLocale)
    }

    @Test
    fun `applyOffset accumulates vertical drag without snapping back and clamps bounds`() {
        val natBaseY = 40
        val natExpandedY = 120

        // Drag right and down
        val first = NotchLayoutMath.applyOffset(
            natBaseY = natBaseY,
            natExpandedY = natExpandedY,
            offX = 0,
            offY = 0,
            dx = 30,
            dy = 50,
            screenWidthPx = 1000,
        )
        assertThat(first.offX).isEqualTo(30)
        assertThat(first.offY).isEqualTo(50)
        assertThat(first.baseY).isEqualTo(90)
        assertThat(first.expandedY).isEqualTo(170)

        // Second drag continues from first.offY (no snap-back)
        val second = NotchLayoutMath.applyOffset(
            natBaseY = natBaseY,
            natExpandedY = natExpandedY,
            offX = first.offX,
            offY = first.offY,
            dx = 600,
            dy = 20,
            screenWidthPx = 1000,
        )
        assertThat(second.offX).isEqualTo(500) // clamped to screenWidthPx / 2
        assertThat(second.offY).isEqualTo(70)
        assertThat(second.baseY).isEqualTo(110)
        assertThat(second.expandedY).isEqualTo(190)

        // Drag far upward respects -natBaseY floor so pill stays on screen
        val upward = NotchLayoutMath.applyOffset(
            natBaseY = natBaseY,
            natExpandedY = natExpandedY,
            offX = second.offX,
            offY = second.offY,
            dx = -2000,
            dy = -500,
            screenWidthPx = 1000,
        )
        assertThat(upward.offX).isEqualTo(-500)
        assertThat(upward.offY).isEqualTo(-natBaseY)
        assertThat(upward.baseY).isEqualTo(0)
        assertThat(upward.expandedY).isEqualTo(80)
    }

    @Test
    fun `collapsedPlayPauseHitX scales with scaleF and clamps extremes`() {
        val base = NotchLayoutMath.collapsedPlayPauseHitX(widthPx = 600, density = 2f, scaleF = 1.0f)
        val enlarged = NotchLayoutMath.collapsedPlayPauseHitX(widthPx = 600, density = 2f, scaleF = 1.5f)
        val overMax = NotchLayoutMath.collapsedPlayPauseHitX(widthPx = 600, density = 2f, scaleF = 3.0f)
        val underMin = NotchLayoutMath.collapsedPlayPauseHitX(widthPx = 600, density = 2f, scaleF = 0.2f)

        assertThat(base).isWithin(0.01f).of(600f - 60f)
        assertThat(enlarged).isWithin(0.01f).of(600f - 90f)
        assertThat(overMax).isWithin(0.01f).of(600f - 96f) // clamped to 1.6f
        assertThat(underMin).isWithin(0.01f).of(600f - 36f) // clamped to 0.6f
    }

    @Test
    fun `formatDuration always uses ASCII digits regardless of locale`() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG"))
        assertThat(NotchLayoutMath.formatDuration(125_000L)).isEqualTo("2:05")
        assertThat(NotchLayoutMath.formatDuration(-5_000L)).isEqualTo("0:00")
    }

    @Test
    fun `NotchPlayerPrefs migrates default disabled and clamps scale and style`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("notch_player_prefs", android.content.Context.MODE_PRIVATE)
            .edit().clear().commit()

        assertThat(NotchPlayerPrefs.enabled(context)).isFalse()

        NotchPlayerPrefs.setEnabled(context, true)
        assertThat(NotchPlayerPrefs.enabled(context)).isTrue()

        NotchPlayerPrefs.setLayout(context, offsetX = 12, offsetY = 34, scalePct = 500)
        assertThat(NotchPlayerPrefs.offsetX(context)).isEqualTo(12)
        assertThat(NotchPlayerPrefs.offsetY(context)).isEqualTo(34)
        assertThat(NotchPlayerPrefs.scalePct(context)).isEqualTo(160)

        NotchPlayerPrefs.setLayout(context, offsetX = 0, offsetY = 0, scalePct = 10)
        assertThat(NotchPlayerPrefs.scalePct(context)).isEqualTo(60)

        NotchPlayerPrefs.setAnimStyle(context, 99)
        assertThat(NotchPlayerPrefs.animStyle(context)).isEqualTo(3)
        NotchPlayerPrefs.setAnimStyle(context, -2)
        assertThat(NotchPlayerPrefs.animStyle(context)).isEqualTo(0)
    }

    @Test
    fun `AppVisibility notifies multiple listeners independently across activity transitions`() {
        val app = RuntimeEnvironment.getApplication()
        val callbacks = AppVisibility.createCallbacks(app)
        val act1 = mockk<Activity>()
        val act2 = mockk<Activity>()
        val log1 = mutableListOf<Boolean>()
        val log2 = mutableListOf<Boolean>()
        val l1: () -> Unit = { log1 += AppVisibility.isVisible }
        val l2: () -> Unit = { log2 += AppVisibility.isVisible }

        AppVisibility.addVisibleListener(l1)
        AppVisibility.addVisibleListener(l2)
        try {
            callbacks.onActivityStarted(act1)
            assertThat(AppVisibility.isVisible).isTrue()
            assertThat(log1).containsExactly(true)
            assertThat(log2).containsExactly(true)

            callbacks.onActivityStarted(act2)
            assertThat(AppVisibility.isVisible).isTrue()
            assertThat(log1).containsExactly(true, true)

            callbacks.onActivityStopped(act1)
            assertThat(AppVisibility.isVisible).isTrue()

            AppVisibility.removeVisibleListener(l1)
            callbacks.onActivityStopped(act2)
            assertThat(AppVisibility.isVisible).isFalse()
            assertThat(log1).containsExactly(true, true, true)
            assertThat(log2).containsExactly(true, true, true, false).inOrder()
        } finally {
            AppVisibility.removeVisibleListener(l1)
            AppVisibility.removeVisibleListener(l2)
        }
    }
}
