// `E2.I10` (bd `skein-90d`): filename sanitization + collision
// disambiguation for `ExportServiceImpl.exportVaultZip`'s `<safe title>.md`
// zip entries (plan `E2.I10`, Transfer.kt's `ExportService.exportVaultZip`
// KDoc). Kept as pure, stateless string functions so they're trivially
// testable without a `VaultRepository` or any I/O.

package app.skein.core.vault.export

import java.util.Locale

/**
 * Turns an arbitrary document `title` into a filesystem/zip-entry-safe
 * base name, and disambiguates repeated base names with a `" (2)"`,
 * `" (3)"`, ... suffix (matching common "Save As" conventions and the
 * plan's `E2.I10` description: "collision suffix ` (2)`").
 */
public object SafeFileName {
    /**
     * Strips path separators (`/`, `\`), colons (`:`), and control characters
     * entirely, and collapses any run of one or more non-ASCII characters into
     * a single `_`. Leading/trailing whitespace and trailing dots are trimmed,
     * dot-only names fall back to `"untitled"`, and Windows reserved device
     * names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`..`COM9`, `LPT1`..`LPT9`,
     * case-insensitive, bare or with extensions) are prefixed with `_`.
     */
    public fun sanitize(title: String): String {
        val out = StringBuilder(title.length)
        var pendingUnderscore = false
        for (ch in title) {
            when {
                ch == '/' || ch == '\\' || ch == ':' || Character.isISOControl(ch) -> {
                    pendingUnderscore = false
                }
                ch.code > MAX_ASCII_CODE -> {
                    if (!pendingUnderscore) {
                        out.append('_')
                        pendingUnderscore = true
                    }
                }
                else -> {
                    out.append(ch)
                    pendingUnderscore = false
                }
            }
        }
        val cleaned = out.toString().trim().trimEnd { it == '.' || it.isWhitespace() }
        if (cleaned.isEmpty() || cleaned.all { it == '.' }) return DEFAULT_NAME
        val baseStem = cleaned.substringBefore('.').trimEnd().uppercase(Locale.ROOT)
        return if (baseStem in WINDOWS_RESERVED_NAMES) "_$cleaned" else cleaned
    }

    /**
     * Returns `"$baseName.$extension"`, or `"$baseName (n).$extension"` for
     * the smallest `n >= 2` not already present in [used]. The returned
     * name is added to [used] before returning, so repeated calls against
     * the same [used] set never collide with each other or with a name
     * this function already returned.
     */
    public fun uniqueName(
        baseName: String,
        extension: String,
        used: MutableSet<String>,
    ): String {
        val plain = "$baseName.$extension"
        if (used.add(plain)) return plain

        var suffix = 2
        while (true) {
            val candidate = "$baseName ($suffix).$extension"
            if (used.add(candidate)) return candidate
            suffix += 1
        }
    }

    private const val MAX_ASCII_CODE: Int = 127
    private const val DEFAULT_NAME: String = "untitled"
    private val WINDOWS_RESERVED_NAMES: Set<String> =
        setOf(
            "CON",
            "PRN",
            "AUX",
            "NUL",
            "COM1",
            "COM2",
            "COM3",
            "COM4",
            "COM5",
            "COM6",
            "COM7",
            "COM8",
            "COM9",
            "LPT1",
            "LPT2",
            "LPT3",
            "LPT4",
            "LPT5",
            "LPT6",
            "LPT7",
            "LPT8",
            "LPT9",
        )
}
