package app.skein.core.designsystem.theme

import androidx.compose.runtime.staticCompositionLocalOf

/**
 * T3 Code-inspired activity display modes (docs/user/activity-log.md):
 * controls whether Knowledge retrieval & turn steps appear inline in chat.
 */
enum class ChatActivityDisplayMode {
    SHOW_ALL,
    HIDE_SUCCESSFUL,
    HIDE_ALL,
    ZEN,
}

/** T3 Code-inspired built-in colour palette presets (offline, WCAG-checked). */
enum class SkeinColorPreset {
    ZINC,
    CATPPUCCIN,
    TOKYO_NIGHT,
    SOLARIZED,
    ROSE_PINE,
}

/** List row density preset: comfortable (56 dp touch) or compact (44 dp denser sidebar/lists). */
enum class SkeinDensityMode {
    COMFORTABLE,
    COMPACT,
}

val LocalSkeinDensity = staticCompositionLocalOf { SkeinDensityMode.COMFORTABLE }
val LocalChatActivityDisplayMode = staticCompositionLocalOf { ChatActivityDisplayMode.SHOW_ALL }
