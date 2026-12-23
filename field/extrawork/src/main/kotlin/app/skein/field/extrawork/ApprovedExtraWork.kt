package app.skein.field.extrawork

import java.math.BigDecimal
import java.util.Locale
import kotlin.math.abs

/** What the human approved. Values may have been edited by the human; [edited] lists the field names they changed. */
data class ApprovedExtraWork(
    val note: String,
    val writtenOn: String,
    val requestedBy: String?,
    val approvedBy: String?,
    val relayedBy: String?,
    val requestedDate: String?,
    val location: String?,
    val amountUsd: Double?,
    val laborHours: Double?,
    val change: String?,
    /** Field name to supporting quote, only for grounded fields. */
    val quotes: Map<String, String>,
    val edited: Set<String>,
    /** For example "gemma4:26b on your Mac". */
    val modelLabel: String,
    /** ISO date. */
    val approvedOn: String,
) {
    /** Short one-line title for the saved note. */
    fun title(): String {
        val subject = listOf(change, location).firstOrNull { !it.isNullOrBlank() } ?: writtenOn
        val title = "Extra work: ${oneLine(subject)}"
        if (title.length <= MAX_TITLE_LENGTH) return title
        return title.take(MAX_TITLE_LENGTH - 1).dropLastWhile { it.isHighSurrogate() }.trimEnd() + "…"
    }

    /** The saved note body. */
    fun toMarkdown(): String {
        val fields =
            listOf(
                Triple(FieldNames.REQUESTED_BY, "Requested by", requestedBy),
                Triple(FieldNames.APPROVED_BY, "Approved by", approvedBy),
                Triple(FieldNames.RELAYED_BY, "Relayed by", relayedBy),
                Triple(FieldNames.REQUESTED_DATE, "Requested on", requestedDate),
                Triple(FieldNames.LOCATION, "Location", location),
                Triple(FieldNames.AMOUNT_USD, "Amount", amountUsd?.let(::formatUsd)),
                Triple(FieldNames.LABOR_HOURS, "Labor hours", laborHours?.let(::formatHours)),
                Triple(FieldNames.CHANGE, "Change", change),
            )
        val rows =
            fields.mapNotNull { (name, label, value) ->
                value?.let { "- **$label:** ${oneLine(it)}${if (name in edited) " (entered by hand)" else ""}" }
            }
        val sources =
            fields.mapNotNull { (name, label, _) ->
                quotes[name]?.let { "**$label**\n\n${blockquote(it)}" }
            }
        val blocks =
            listOf(
                "# ${title()}",
                "This is a record of what was said. It is not a price or a change order.",
                (rows + "- **Note written on:** ${oneLine(writtenOn)}").joinToString("\n"),
                "## Sources",
            ) + sources.ifEmpty { listOf("No supporting quotes.") } +
                listOf(
                    "## Original note",
                    blockquote(note),
                    "Extracted by ${oneLine(modelLabel)}, approved ${oneLine(approvedOn)}.",
                )
        return blocks.joinToString("\n\n", postfix = "\n")
    }

    companion object {
        const val MAX_TITLE_LENGTH = 80

        /** Keeps a value on its own line and neutralizes `[[...]]` wikilink tokens. */
        fun oneLine(text: String): String =
            escapeWikilinks(text.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" "))

        /** `lines()` splits on LF, CRLF and lone CR, which are all the line endings Markdown has. */
        fun blockquote(text: String): String = escapeWikilinks(text).lines().joinToString("\n") { "> $it" }

        /**
         * Inserts a Markdown backslash escape before any consecutive `[` or `]` so untrusted
         * jobsite notes cannot create live `[[wikilinks]]` inside saved Extra Work records
         * while still rendering as literal brackets in CommonMark.
         */
        fun escapeWikilinks(text: String): String =
            text
                .replace(CONSECUTIVE_LBRACKET) { """\[""" }
                .replace(CONSECUTIVE_RBRACKET) { """\]""" }

        private val CONSECUTIVE_LBRACKET = Regex("""(?<=\[)\[""")
        private val CONSECUTIVE_RBRACKET = Regex("""(?<=])\]""")

        fun formatUsd(amount: Double): String {
            val digits = String.format(Locale.US, "%,.2f", abs(amount))
            return if (amount < 0 && digits != "0.00") "-$$digits" else "$$digits"
        }

        fun formatHours(hours: Double): String =
            if (hours.isFinite()) BigDecimal.valueOf(hours).stripTrailingZeros().toPlainString() else hours.toString()
    }
}
