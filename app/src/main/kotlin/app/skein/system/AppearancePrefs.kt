package app.skein.system

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.skein.core.designsystem.theme.ChatActivityDisplayMode
import app.skein.core.designsystem.theme.SkeinColorPreset
import app.skein.core.designsystem.theme.SkeinDensityMode
import app.skein.core.designsystem.theme.SkeinThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * `:app`-scoped DataStore instance for appearance settings — a separate
 * store from `SecurityPrefs`' `security_prefs` (spec §9 keeps security state
 * on its own store; this one is plain UI preference, but the project-wide
 * DataStore-not-SharedPreferences convention still applies).
 */
private val Context.appearancePrefsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "appearance_prefs",
)

/**
 * Persists the user's Settings › Appearance choices: theme mode, colour
 * preset, list row density, and chat activity log display mode.
 */
class AppearancePrefs(
    private val context: Context,
) {
    /** Defaults to [SkeinThemeMode.SYSTEM] until the user picks an explicit override. */
    val themeMode: Flow<SkeinThemeMode> =
        context.appearancePrefsDataStore.data.map { prefs ->
            prefs[Keys.THEME_MODE]?.let { stored ->
                runCatching { SkeinThemeMode.valueOf(stored) }.getOrDefault(DEFAULT_THEME_MODE)
            } ?: DEFAULT_THEME_MODE
        }

    /** Built-in colour preset (defaults to [SkeinColorPreset.ZINC]). */
    val colorPreset: Flow<SkeinColorPreset> =
        context.appearancePrefsDataStore.data.map { prefs ->
            prefs[Keys.COLOR_PRESET]?.let { stored ->
                runCatching { SkeinColorPreset.valueOf(stored) }.getOrDefault(DEFAULT_COLOR_PRESET)
            } ?: DEFAULT_COLOR_PRESET
        }

    /** List row density preset (defaults to [SkeinDensityMode.COMFORTABLE]). */
    val densityMode: Flow<SkeinDensityMode> =
        context.appearancePrefsDataStore.data.map { prefs ->
            prefs[Keys.DENSITY_MODE]?.let { stored ->
                runCatching { SkeinDensityMode.valueOf(stored) }.getOrDefault(DEFAULT_DENSITY_MODE)
            } ?: DEFAULT_DENSITY_MODE
        }

    /** Inline chat activity log mode (defaults to [ChatActivityDisplayMode.SHOW_ALL]). */
    val activityDisplayMode: Flow<ChatActivityDisplayMode> =
        context.appearancePrefsDataStore.data.map { prefs ->
            prefs[Keys.ACTIVITY_DISPLAY_MODE]?.let { stored ->
                runCatching { ChatActivityDisplayMode.valueOf(stored) }.getOrDefault(DEFAULT_ACTIVITY_DISPLAY_MODE)
            } ?: DEFAULT_ACTIVITY_DISPLAY_MODE
        }

    suspend fun setThemeMode(mode: SkeinThemeMode) {
        context.appearancePrefsDataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = mode.name
        }
    }

    suspend fun setColorPreset(preset: SkeinColorPreset) {
        context.appearancePrefsDataStore.edit { prefs ->
            prefs[Keys.COLOR_PRESET] = preset.name
        }
    }

    suspend fun setDensityMode(density: SkeinDensityMode) {
        context.appearancePrefsDataStore.edit { prefs ->
            prefs[Keys.DENSITY_MODE] = density.name
        }
    }

    suspend fun setActivityDisplayMode(mode: ChatActivityDisplayMode) {
        context.appearancePrefsDataStore.edit { prefs ->
            prefs[Keys.ACTIVITY_DISPLAY_MODE] = mode.name
        }
    }

    /**
     * Test-only: see [SecurityPrefs.clearAllForTest] for why a `preferencesDataStore`
     * delegate needs an explicit reset between Robolectric tests.
     */
    internal suspend fun clearAllForTest() {
        context.appearancePrefsDataStore.edit { it.clear() }
    }

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val COLOR_PRESET = stringPreferencesKey("color_preset")
        val DENSITY_MODE = stringPreferencesKey("density_mode")
        val ACTIVITY_DISPLAY_MODE = stringPreferencesKey("activity_display_mode")
    }

    companion object {
        val DEFAULT_THEME_MODE = SkeinThemeMode.SYSTEM
        val DEFAULT_COLOR_PRESET = SkeinColorPreset.ZINC
        val DEFAULT_DENSITY_MODE = SkeinDensityMode.COMFORTABLE
        val DEFAULT_ACTIVITY_DISPLAY_MODE = ChatActivityDisplayMode.SHOW_ALL
    }
}
