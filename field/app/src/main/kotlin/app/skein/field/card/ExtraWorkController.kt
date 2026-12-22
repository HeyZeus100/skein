package app.skein.field.card

import app.skein.field.extrawork.ApprovedExtraWork
import app.skein.field.extrawork.ExtraWorkDraft
import app.skein.field.extrawork.ExtraWorkParser
import app.skein.field.extrawork.ExtraWorkPrompt
import app.skein.field.extrawork.SourcedField
import app.skein.field.net.ExtractionOutcome
import app.skein.field.net.Extractor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** One row of the card: what the model said, whether the note backs it, and what the person typed. */
internal data class CardField(
    val name: String,
    val label: String,
    /** What the model returned, as text; null when it returned nothing. */
    val suggested: String?,
    val quote: String?,
    val grounded: Boolean,
    /** The editable text. Starts EMPTY for a value the note does not back up. */
    val text: String,
    val error: String? = null,
)

internal sealed interface CardState {
    /** Typing the note. [canKeepForLater] is set after the Mac could not be reached. */
    data class Writing(
        val note: String = "",
        val message: String? = null,
        val canKeepForLater: Boolean = false,
    ) : CardState

    data class Extracting(
        val note: String,
    ) : CardState

    data class Review(
        val draft: ExtraWorkDraft,
        val fields: List<CardField>,
        val saving: Boolean = false,
        val message: String? = null,
    ) : CardState

    data class Saved(
        val title: String,
        val extracted: Boolean,
    ) : CardState
}

/**
 * The extra-work card's whole flow, free of Android and Compose so it can be
 * tested on the JVM.
 *
 * Rules it enforces:
 *  - exactly one [extractor]; a failure is reported, never retried elsewhere;
 *  - nothing is saved until the person approves;
 *  - a value whose quote is not in the note starts empty and must be typed in
 *    by the person to be kept;
 *  - if the Mac cannot be reached the note is never lost: it stays on screen
 *    and can be saved as-is for later.
 */
internal class ExtraWorkController(
    private val extractor: Extractor,
    private val modelLabel: String,
    private val saveNote: suspend (title: String, bodyMd: String) -> Unit,
    private val today: () -> String = { LocalDate.now().toString() },
) {
    private val _state = MutableStateFlow<CardState>(CardState.Writing())
    val state: StateFlow<CardState> = _state.asStateFlow()

    fun startOver() {
        _state.value = CardState.Writing()
    }

    fun backToNote() {
        val review = _state.value as? CardState.Review ?: return
        _state.value = CardState.Writing(note = review.draft.note)
    }

    suspend fun extract(note: String) {
        if (_state.value !is CardState.Writing) return
        if (note.isBlank()) {
            _state.value = CardState.Writing(note, "Type or paste the note first.")
            return
        }
        _state.value = CardState.Extracting(note)
        val writtenOn = today()
        val outcome =
            extractor.extract(
                ExtraWorkPrompt.SYSTEM,
                ExtraWorkPrompt.user(note, writtenOn),
                ExtraWorkPrompt.SCHEMA_JSON,
            )
        _state.value =
            when (outcome) {
                is ExtractionOutcome.Success ->
                    ExtraWorkParser.parse(outcome.json, note, writtenOn).fold(
                        onSuccess = { draft -> CardState.Review(draft, fieldsOf(draft)) },
                        onFailure = { CardState.Writing(note, UNREADABLE) },
                    )
                is ExtractionOutcome.Unreachable -> CardState.Writing(note, UNREACHABLE, canKeepForLater = true)
                is ExtractionOutcome.Refused ->
                    CardState.Writing(
                        note,
                        "Your Mac answered with an error (HTTP ${outcome.httpStatus}). $NOTHING_SAVED",
                    )
                is ExtractionOutcome.Malformed -> CardState.Writing(note, UNREADABLE)
            }
    }

    fun edit(
        name: String,
        text: String,
    ) {
        val review = _state.value as? CardState.Review ?: return
        if (review.saving) return
        _state.value =
            review.copy(
                fields = review.fields.map { if (it.name == name) it.copy(text = text, error = null) else it },
                message = null,
            )
    }

    /** Saves the card exactly as it reads on screen. Does nothing unless every typed value is valid. */
    suspend fun approve() {
        val review = _state.value as? CardState.Review ?: return
        if (review.saving) return
        val checked = review.fields.map { it.copy(error = errorFor(it)) }
        if (checked.any { it.error != null }) {
            _state.value = review.copy(fields = checked, message = "Fix the highlighted fields first.")
            return
        }
        val approved = approvedFrom(review.draft, checked)
        _state.value = review.copy(fields = checked, saving = true, message = null)
        _state.value =
            try {
                saveNote(approved.title(), approved.toMarkdown())
                CardState.Saved(approved.title(), extracted = true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                review.copy(fields = checked, saving = false, message = "Couldn't save the record. Try again.")
            }
    }

    /** Saves the untouched note so it can be turned into a card once the Mac is reachable. */
    suspend fun keepForLater() {
        val writing = _state.value as? CardState.Writing ?: return
        if (!writing.canKeepForLater || writing.note.isBlank()) return
        val title = "Extra work to extract, ${today()}"
        val body =
            buildString {
                append("This note has not been turned into an extra-work record yet: ")
                append("the Mac could not be reached when it was written.\n\n")
                append("## Original note\n\n")
                writing.note.lines().forEach { append("> ").append(it).append('\n') }
            }
        _state.value =
            try {
                saveNote(title, body)
                CardState.Saved(title, extracted = false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                writing.copy(message = "Couldn't save the note. It is still here; try again.")
            }
    }

    private fun approvedFrom(
        draft: ExtraWorkDraft,
        fields: List<CardField>,
    ): ApprovedExtraWork {
        val byName = fields.associateBy { it.name }

        fun text(name: String): String? =
            byName
                .getValue(name)
                .text
                .trim()
                .ifEmpty { null }

        fun number(name: String): Double? = text(name)?.let(::parseNumber)
        val edited = fields.filter { normal(it.text) != normal(it.suggested.orEmpty()) }.map { it.name }.toSet()
        // A quote is only evidence for the value the model gave. Once the
        // person changes the value, the quote no longer vouches for it.
        val quotes =
            fields
                .filter { it.grounded && it.quote != null && it.name !in edited && it.text.isNotBlank() }
                .associate { it.name to it.quote!! }
        return ApprovedExtraWork(
            note = draft.note,
            writtenOn = draft.writtenOn,
            requestedBy = text(REQUESTED_BY),
            approvedBy = text(APPROVED_BY),
            relayedBy = text(RELAYED_BY),
            requestedDate = text(REQUESTED_DATE),
            location = text(LOCATION),
            amountUsd = number(AMOUNT_USD),
            laborHours = number(LABOR_HOURS),
            change = text(CHANGE),
            quotes = quotes,
            edited = edited,
            modelLabel = modelLabel,
            approvedOn = today(),
        )
    }

    internal companion object {
        const val REQUESTED_BY = "requested_by"
        const val APPROVED_BY = "approved_by"
        const val RELAYED_BY = "relayed_by"
        const val REQUESTED_DATE = "requested_date"
        const val LOCATION = "location"
        const val AMOUNT_USD = "amount_usd"
        const val LABOR_HOURS = "labor_hours"
        const val CHANGE = "change"

        const val NOTHING_SAVED = "Nothing was saved."
        const val UNREADABLE = "The model's answer could not be read. $NOTHING_SAVED Try again."
        const val UNREACHABLE =
            "Couldn't reach your Mac. It may be asleep or off the private network. " +
                "Your note is still here. Try again, or keep it for later."

        private val NUMBERS = setOf(AMOUNT_USD, LABOR_HOURS)

        fun fieldsOf(draft: ExtraWorkDraft): List<CardField> =
            listOf(
                row(CHANGE, "What changed", draft.change),
                row(LOCATION, "Where", draft.location),
                row(REQUESTED_BY, "Who asked", draft.requestedBy),
                row(APPROVED_BY, "Who approved", draft.approvedBy),
                row(RELAYED_BY, "Who passed it on", draft.relayedBy),
                row(REQUESTED_DATE, "Date asked (YYYY-MM-DD)", draft.requestedDate),
                row(AMOUNT_USD, "Amount stated (USD)", draft.amountUsd),
                row(LABOR_HOURS, "Labor hours stated", draft.laborHours),
            )

        private fun row(
            name: String,
            label: String,
            field: SourcedField<*>,
        ): CardField {
            val suggested =
                when (val value = field.value) {
                    null -> null
                    is Double -> plainNumber(value)
                    else -> value.toString()
                }
            return CardField(
                name = name,
                label = label,
                suggested = suggested,
                quote = field.quote,
                grounded = field.grounded,
                text = if (field.grounded) suggested.orEmpty() else "",
            )
        }

        fun errorFor(field: CardField): String? {
            val text = field.text.trim()
            if (text.isEmpty()) return null
            return when (field.name) {
                in NUMBERS -> if (parseNumber(text) == null) "Enter a number, for example 1850 or -450." else null
                REQUESTED_DATE ->
                    try {
                        LocalDate.parse(text)
                        null
                    } catch (_: DateTimeParseException) {
                        "Enter a date like 2026-11-03."
                    }
                else -> null
            }
        }

        /** A number the person typed: `$` and thousands commas are accepted from a human, never from the model. */
        fun parseNumber(text: String): Double? {
            val cleaned =
                text
                    .trim()
                    .replace(",", "")
                    .replace("$", "")
                    .replace(" ", "")
            if (!NUMBER.matches(cleaned)) return null
            return cleaned.toDoubleOrNull()?.takeIf { it.isFinite() }
        }

        fun plainNumber(value: Double): String =
            if (value == Math.rint(value) && Math.abs(value) < 1e15) value.toLong().toString() else value.toString()

        private fun normal(text: String): String = text.trim().replace(WHITESPACE, " ")

        private val NUMBER = Regex("""-?\d+(\.\d+)?""")
        private val WHITESPACE = Regex("""\s+""")
    }
}
