package com.lastwave.app.data.local

import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.lastwave.app.R

enum class AppIcon(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
    val componentName: String,
    @DrawableRes val logoRes: Int,
    @ColorRes val backgroundRes: Int,
) {
    DEFAULT(
        id = "default",
        titleRes = R.string.app_icon_default,
        subtitleRes = R.string.app_icon_default_sub,
        componentName = "com.lastwave.app.MainActivity",
        logoRes = R.drawable.nexora_foreground,
        backgroundRes = R.color.ic_launcher_background,
    ),
    ACID_MINT(
        id = "acid_mint",
        titleRes = R.string.app_icon_acid_mint,
        subtitleRes = R.string.app_icon_acid_mint_sub,
        componentName = "com.lastwave.app.MainActivityAcid",
        logoRes = R.drawable.nexora_foreground_acid,
        backgroundRes = R.color.ic_launcher_background_acid,
    ),
    AURORA(
        id = "aurora",
        titleRes = R.string.app_icon_aurora,
        subtitleRes = R.string.app_icon_aurora_sub,
        componentName = "com.lastwave.app.MainActivityAurora",
        logoRes = R.drawable.nexora_foreground_aurora,
        backgroundRes = R.color.ic_launcher_background_aurora,
    ),
    CHROME(
        id = "chrome",
        titleRes = R.string.app_icon_chrome,
        subtitleRes = R.string.app_icon_chrome_sub,
        componentName = "com.lastwave.app.MainActivityChrome",
        logoRes = R.drawable.nexora_foreground_chrome,
        backgroundRes = R.color.ic_launcher_background_chrome,
    ),
    OBSIDIAN(
        id = "obsidian",
        titleRes = R.string.app_icon_obsidian,
        subtitleRes = R.string.app_icon_obsidian_sub,
        componentName = "com.lastwave.app.MainActivityObsidian",
        logoRes = R.drawable.nexora_foreground_obsidian,
        backgroundRes = R.color.ic_launcher_background_obsidian,
    ),
    PRISM(
        id = "prism",
        titleRes = R.string.app_icon_prism,
        subtitleRes = R.string.app_icon_prism_sub,
        componentName = "com.lastwave.app.MainActivityPrism",
        logoRes = R.drawable.nexora_foreground_prism,
        backgroundRes = R.color.ic_launcher_background_prism,
    );

    companion object {
        fun fromId(id: String?): AppIcon =
            entries.firstOrNull { it.id == id }
                ?: when (id) {
                    "desktop" -> AURORA
                    "white" -> PRISM
                    "black" -> OBSIDIAN
                    else -> DEFAULT
                }
    }
}

