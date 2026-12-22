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
                value?.let { "- **$label:** ${oneLine(it)}${if (name in edited) " (edited)" else ""}" }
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

    private companion object {
        const val MAX_TITLE_LENGTH = 80

        /** Keeps a value on its own line, so it cannot start a heading or list of its own. */
        fun oneLine(text: String): String = text.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

        /** `lines()` splits on LF, CRLF and lone CR, which are all the line endings Markdown has. */
        fun blockquote(text: String): String = text.lines().joinToString("\n") { "> $it" }

        fun formatUsd(amount: Double): String {
            val digits = String.format(Locale.US, "%,.2f", abs(amount))
            return if (amount < 0 && digits != "0.00") "-$$digits" else "$$digits"
        }

        fun formatHours(hours: Double): String =
            if (hours.isFinite()) BigDecimal.valueOf(hours).stripTrailingZeros().toPlainString() else hours.toString()
    }
}

/** Approves every extracted value unchanged. Quotes that are not in the note are not carried over. */
fun ExtraWorkDraft.approveAsIs(
    modelLabel: String,
    approvedOn: String,
): ApprovedExtraWork =
    ApprovedExtraWork(
        note = note,
        writtenOn = writtenOn,
        requestedBy = requestedBy.value,
        approvedBy = approvedBy.value,
        relayedBy = relayedBy.value,
        requestedDate = requestedDate.value,
        location = location.value,
        amountUsd = amountUsd.value,
        laborHours = laborHours.value,
        change = change.value,
        quotes =
            buildMap {
                for ((name, field) in fieldsByName()) {
                    val quote = field.quote
                    if (field.value != null && field.grounded && quote != null) put(name, quote)
                }
            },
        edited = emptySet(),
        modelLabel = modelLabel,
        approvedOn = approvedOn,
    )
