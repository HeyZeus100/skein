package app.skein.core.designsystem.theme

/**
 * One theme's raw `0xAARRGGBB` palette (docs/ux/DESIGN_SYSTEM.md §6.2).
 * Names match `TOKENS` in `docs/ux/tools/contrast.py` one for one;
 * `SkeinColorContrastTest` fails if either side drifts. [SkeinColors] maps
 * these onto every Material 3 role and onto [SkeinExtendedColors].
 */
internal class SkeinPalette(
    val surfaceContainerLowest: Long,
    val surface: Long,
    val surfaceContainerLow: Long,
    val surfaceContainer: Long,
    val surfaceContainerHigh: Long,
    val surfaceContainerHighest: Long,
    val surfaceBright: Long,
    val surfaceDim: Long,
    val outlineVariant: Long,
    val outline: Long,
    val onSurfaceVariant: Long,
    val onSurface: Long,
    val inverseSurface: Long,
    val inverseOnSurface: Long,
    val inversePrimary: Long,
    val primary: Long,
    val onPrimary: Long,
    val primaryContainer: Long,
    val onPrimaryContainer: Long,
    val secondary: Long,
    val onSecondary: Long,
    val secondaryContainer: Long,
    val onSecondaryContainer: Long,
    val tertiary: Long,
    val onTertiary: Long,
    val tertiaryContainer: Long,
    val onTertiaryContainer: Long,
    val error: Long,
    val onError: Long,
    val errorContainer: Long,
    val onErrorContainer: Long,
    val success: Long,
    val onSuccess: Long,
    val successContainer: Long,
    val onSuccessContainer: Long,
    val warning: Long,
    val onWarning: Long,
    val warningContainer: Long,
    val onWarningContainer: Long,
    /** `#000000` at the theme's scrim alpha (§6.2: 48 % dark, 32 % light). */
    val scrim: Long,
)

/**
 * The colour tokens v2 (skein-xtov.23.2, DESIGN_SYSTEM.md §6): graphite
 * neutrals, a restrained cyan accent (owner decision, UX_MIGRATION_PLAN §2.0),
 * a cool-neutral secondary and violet reserved for "made by AI". Values are
 * byte-for-byte `contrast.py`'s; change both together.
 */
internal object SkeinColorHex {
    val Dark =
        SkeinPalette(
            surfaceContainerLowest = 0xFF09090B,
            surface = 0xFF0F0F11,
            surfaceContainerLow = 0xFF151517,
            surfaceContainer = 0xFF1A1A1D,
            surfaceContainerHigh = 0xFF202023,
            surfaceContainerHighest = 0xFF27272A,
            surfaceBright = 0xFF303034,
            surfaceDim = 0xFF0F0F11,
            outlineVariant = 0xFF2F2F33,
            outline = 0xFF7D7D86,
            onSurfaceVariant = 0xFFA8A8B1,
            onSurface = 0xFFEDEDEF,
            inverseSurface = 0xFFE4E4E7,
            inverseOnSurface = 0xFF18181B,
            inversePrimary = 0xFF2B4FD8,
            primary = 0xFF8FB0FF,
            onPrimary = 0xFF0A1A45,
            primaryContainer = 0xFF1B2B5C,
            onPrimaryContainer = 0xFFD6E1FF,
            secondary = 0xFFB4B4BD,
            onSecondary = 0xFF1C1C1F,
            secondaryContainer = 0xFF27272A,
            onSecondaryContainer = 0xFFEDEDEF,
            tertiary = 0xFFBEB0EC,
            onTertiary = 0xFF261D42,
            tertiaryContainer = 0xFF37304C,
            onTertiaryContainer = 0xFFE2DDF7,
            error = 0xFFF29891,
            onError = 0xFF420F0D,
            errorContainer = 0xFF542523,
            onErrorContainer = 0xFFFBD8D4,
            success = 0xFF85CE9E,
            onSuccess = 0xFF0C2B17,
            successContainer = 0xFF1C3A27,
            onSuccessContainer = 0xFFCDEAD6,
            warning = 0xFFE9C67D,
            onWarning = 0xFF2E2206,
            warningContainer = 0xFF403419,
            onWarningContainer = 0xFFF1E3C7,
            scrim = 0x7A000000,
        )

    val Light =
        SkeinPalette(
            surfaceContainerLowest = 0xFFFFFFFF,
            surface = 0xFFFCFCFC,
            surfaceContainerLow = 0xFFF7F7F8,
            surfaceContainer = 0xFFF1F1F3,
            surfaceContainerHigh = 0xFFEAEAEC,
            surfaceContainerHighest = 0xFFE3E3E6,
            surfaceBright = 0xFFFCFCFC,
            surfaceDim = 0xFFD9D9DD,
            outlineVariant = 0xFFD4D4D8,
            outline = 0xFF71717A,
            onSurfaceVariant = 0xFF52525B,
            onSurface = 0xFF18181B,
            inverseSurface = 0xFF27272A,
            inverseOnSurface = 0xFFF4F4F5,
            inversePrimary = 0xFF8FB0FF,
            primary = 0xFF2B4FD8,
            onPrimary = 0xFFFFFFFF,
            primaryContainer = 0xFFDCE5FF,
            onPrimaryContainer = 0xFF0F2470,
            secondary = 0xFF55555E,
            onSecondary = 0xFFFFFFFF,
            secondaryContainer = 0xFFE9E9EC,
            onSecondaryContainer = 0xFF1C1C1F,
            tertiary = 0xFF61489B,
            onTertiary = 0xFFFFFFFF,
            tertiaryContainer = 0xFFE9E4FE,
            onTertiaryContainer = 0xFF38255F,
            error = 0xFFB72D29,
            onError = 0xFFFFFFFF,
            errorContainer = 0xFFFFE1DE,
            onErrorContainer = 0xFF6B1E1B,
            success = 0xFF246E3A,
            onSuccess = 0xFFFFFFFF,
            successContainer = 0xFFD8F2DC,
            onSuccessContainer = 0xFF163F21,
            warning = 0xFF875814,
            onWarning = 0xFFFFFFFF,
            warningContainer = 0xFFFBE9C6,
            onWarningContainer = 0xFF54360B,
            scrim = 0x52000000,
        )

    // Material's "fixed" roles are the same in both themes (§6.4).
    const val PRIMARY_FIXED = 0xFFDCE5FF
    const val PRIMARY_FIXED_DIM = 0xFF8FB0FF
    const val ON_PRIMARY_FIXED = 0xFF0F2470
    const val ON_PRIMARY_FIXED_VARIANT = 0xFF1B2B5C
    const val SECONDARY_FIXED = 0xFFE9E9EC
    const val SECONDARY_FIXED_DIM = 0xFFB4B4BD
    const val ON_SECONDARY_FIXED = 0xFF1C1C1F
    const val ON_SECONDARY_FIXED_VARIANT = 0xFF27272A
    const val TERTIARY_FIXED = 0xFFE9E4FE
    const val TERTIARY_FIXED_DIM = 0xFFBEB0EC
    const val ON_TERTIARY_FIXED = 0xFF38255F
    const val ON_TERTIARY_FIXED_VARIANT = 0xFF37304C
}
