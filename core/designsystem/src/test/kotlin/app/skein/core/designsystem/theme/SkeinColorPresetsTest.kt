package app.skein.core.designsystem.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.round

/**
 * Verifies every built-in [SkeinColorPreset] meets WCAG AA contrast in both
 * dark and light modes across text (4.5:1) and UI (3.0:1) role pairs.
 */
class SkeinColorPresetsTest {
    @Test
    fun `all 5 built-in colour presets meet WCAG AA contrast in dark and light modes`() {
        val failures = mutableListOf<String>()
        for (preset in SkeinColorPreset.entries) {
            for (dark in listOf(true, false)) {
                val modeName = if (dark) "dark" else "light"
                val scheme = SkeinColors.colorScheme(dark, preset)
                val ext = SkeinColors.extendedColors(dark, preset)
                val textPairs =
                    listOf(
                        "onSurface/surface" to (scheme.onSurface to scheme.surface),
                        "onSurface/lowest" to (scheme.onSurface to scheme.surfaceContainerLowest),
                        "onSurface/low" to (scheme.onSurface to scheme.surfaceContainerLow),
                        "onSurface/container" to (scheme.onSurface to scheme.surfaceContainer),
                        "onSurface/high" to (scheme.onSurface to scheme.surfaceContainerHigh),
                        "onSurface/highest" to (scheme.onSurface to scheme.surfaceContainerHighest),
                        "onSurfaceVariant/surface" to (scheme.onSurfaceVariant to scheme.surface),
                        "onSurfaceVariant/high" to (scheme.onSurfaceVariant to scheme.surfaceContainerHigh),
                        "onSurfaceVariant/highest" to (scheme.onSurfaceVariant to scheme.surfaceContainerHighest),
                        "primary/surface" to (scheme.primary to scheme.surface),
                        "primary/high" to (scheme.primary to scheme.surfaceContainerHigh),
                        "primary/userMessage" to (scheme.primary to ext.userMessageContainer),
                        "onPrimary/primary" to (scheme.onPrimary to scheme.primary),
                        "onPrimaryContainer/primaryContainer" to (scheme.onPrimaryContainer to scheme.primaryContainer),
                        "onSecondaryContainer/secondaryContainer" to
                            (scheme.onSecondaryContainer to scheme.secondaryContainer),
                        "tertiary/surface" to (scheme.tertiary to scheme.surface),
                        "onTertiaryContainer/tertiaryContainer" to
                            (scheme.onTertiaryContainer to scheme.tertiaryContainer),
                        "error/surface" to (scheme.error to scheme.surface),
                        "onError/error" to (scheme.onError to scheme.error),
                        "onErrorContainer/errorContainer" to (scheme.onErrorContainer to scheme.errorContainer),
                        "success/surface" to (ext.success to scheme.surface),
                        "onSuccessContainer/successContainer" to (ext.onSuccessContainer to ext.successContainer),
                        "warning/surface" to (ext.warning to scheme.surface),
                        "onWarningContainer/warningContainer" to (ext.onWarningContainer to ext.warningContainer),
                        "inverseOnSurface/inverseSurface" to (scheme.inverseOnSurface to scheme.inverseSurface),
                        "inversePrimary/inverseSurface" to (scheme.inversePrimary to scheme.inverseSurface),
                        "codeBlock" to (ext.onCodeBlock to ext.codeBlockContainer),
                        "codeInline" to (ext.onCodeInline to ext.codeInlineContainer),
                        "selection" to (scheme.onSurface to blend(scheme.primary, 0.30, scheme.surface)),
                    )
                for ((label, pair) in textPairs) {
                    val ratio = WcagContrast.ratio(argb(pair.first), argb(pair.second))
                    if (ratio < 4.5) {
                        failures += "${preset.name}/$modeName $label = ${"%.2f".format(ratio)} < 4.5"
                    }
                }
                val uiPairs =
                    listOf(
                        "outline/surface" to (scheme.outline to scheme.surface),
                        "outline/high" to (scheme.outline to scheme.surfaceContainerHigh),
                        "secondary/surface" to (scheme.secondary to scheme.surface),
                    )
                for ((label, pair) in uiPairs) {
                    val ratio = WcagContrast.ratio(argb(pair.first), argb(pair.second))
                    if (ratio < 3.0) {
                        failures += "${preset.name}/$modeName $label = ${"%.2f".format(ratio)} < 3.0"
                    }
                }
            }
        }
        assertTrue("Preset contrast failures:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    private fun argb(color: Color): Long = color.toArgb().toLong() and 0xFFFFFFFFL

    private fun blend(
        fg: Color,
        alpha: Double,
        bg: Color,
    ): Color {
        val f = argb(fg)
        val b = argb(bg)
        val out =
            listOf(16, 8, 0).fold(0xFF000000L) { acc, shift ->
                val fc = (f shr shift) and 0xFF
                val bc = (b shr shift) and 0xFF
                acc or (round(alpha * fc + (1 - alpha) * bc).toLong() shl shift)
            }
        return Color(out)
    }
}
