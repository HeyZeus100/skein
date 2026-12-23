package app.skein.feature.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.skein.core.designsystem.theme.ChatActivityDisplayMode
import app.skein.core.designsystem.theme.SkeinColorPreset
import app.skein.core.designsystem.theme.SkeinDensityMode
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.designsystem.theme.SkeinThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WaveCAppearanceSettingsTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `AppearanceSection updates colour preset, row density, and activity log display mode`() {
        var preset = SkeinColorPreset.ZINC
        var density = SkeinDensityMode.COMFORTABLE
        var activityMode = ChatActivityDisplayMode.SHOW_ALL
        composeRule.setContent {
            SkeinTheme(mode = SkeinThemeMode.DARK, colorPreset = preset, density = density) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    AppearanceSection(
                        themeMode = SkeinThemeMode.DARK,
                        onThemeModeChange = {},
                        colorPreset = preset,
                        onColorPresetChange = { preset = it },
                        densityMode = density,
                        onDensityModeChange = { density = it },
                        activityDisplayMode = activityMode,
                        onActivityDisplayModeChange = { activityMode = it },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("settings_color_preset_catppuccin").performScrollTo().performClick()
        assertEquals(SkeinColorPreset.CATPPUCCIN, preset)

        composeRule.onNodeWithText("Compact").performScrollTo().performClick()
        assertEquals(SkeinDensityMode.COMPACT, density)

        composeRule.onNodeWithTag("settings_activity_mode_zen").performScrollTo().performClick()
        assertEquals(ChatActivityDisplayMode.ZEN, activityMode)
    }
}
