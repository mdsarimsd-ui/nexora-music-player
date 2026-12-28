package com.lastwave.app.data.local

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AppIconTest {

    @Test
    fun allSixIconsHaveUniqueIdsComponentsAndResources() {
        val icons = AppIcon.entries
        assertThat(icons).hasSize(6)
        assertThat(icons.map { it.id }.distinct()).hasSize(6)
        assertThat(icons.map { it.componentName }.distinct()).hasSize(6)
        assertThat(icons.map { it.logoRes }.distinct()).hasSize(6)
        assertThat(icons.map { it.backgroundRes }.distinct()).hasSize(6)
        assertThat(AppIcon.DEFAULT.componentName).isEqualTo("com.lastwave.app.MainActivity")
    }

    @Test
    fun fromIdRoundTripsAllCurrentIconsAndMigratesLegacyValues() {
        AppIcon.entries.forEach { icon ->
            assertThat(AppIcon.fromId(icon.id)).isEqualTo(icon)
        }
        assertThat(AppIcon.fromId("desktop")).isEqualTo(AppIcon.AURORA)
        assertThat(AppIcon.fromId("white")).isEqualTo(AppIcon.PRISM)
        assertThat(AppIcon.fromId("black")).isEqualTo(AppIcon.OBSIDIAN)
        assertThat(AppIcon.fromId(null)).isEqualTo(AppIcon.DEFAULT)
        assertThat(AppIcon.fromId("nonexistent")).isEqualTo(AppIcon.DEFAULT)
    }

    @Test
    fun launcherAliasesContainEveryActiveIconAndLegacyUpgradeShims() {
        val aliases = AppIconManager.allLauncherAliases()
        assertThat(aliases.distinct()).hasSize(aliases.size)
        AppIcon.entries.forEach { icon ->
            assertThat(aliases).contains(icon.componentName)
        }
        assertThat(aliases).containsAtLeast(
            "com.lastwave.app.MainActivityDefault",
            "com.lastwave.app.MainActivityDesktop",
            "com.lastwave.app.MainActivityWhite",
            "com.lastwave.app.MainActivityBlack",
        )
    }
}
