package app.skein.field.card

import app.skein.field.extrawork.ApprovedExtraWork
import app.skein.field.extrawork.ExtraWorkDraft
import app.skein.field.extrawork.ExtraWorkParser
import app.skein.field.extrawork.ExtraWorkPrompt
import app.skein.field.extrawork.SourcedField
import app.skein.field.net.ExtractionOutcome
import app.skein.field.net.Extractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    data class Writing(
        val note: String = "",
        val message: String? = null,
        val saving: Boolean = false,
        /** False until the vault has been asked for a note in progress; nothing can be typed before. */
        val ready: Boolean = true,
        /** The last attempt to write this note to the vault failed; the screen says so. */
        val unsaved: Boolean = false,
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
 *  - the note is written to the vault BEFORE it is sent anywhere, and stays
 *    there until a record or a keep-for-later note replaces it, so no failure
 *    after that point can lose it;
 *  - exactly one extractor is asked, once; a failure is reported, never
 *    retried elsewhere;
 *  - nothing is saved as a record until the person approves;
 *  - a value whose quote is not in the note starts empty and must be typed in
 *    by the person to be kept, and is then marked as entered by hand.
 */
internal class ExtraWorkController(
    private val extractor: () -> Extractor?,
    private val modelLabel: () -> String,
    private val store: CardStore,
    private val today: () -> String = { LocalDate.now().toString() },
) {
    private val _state = MutableStateFlow<CardState>(CardState.Writing(ready = false))
    val state: StateFlow<CardState> = _state.asStateFlow()

    /**
     * One vault operation at a time. Never held across the request to the Mac,
     * so the save that runs while the vault is locking is never kept waiting.
     */
    private val vault = Mutex()

    /** The model that produced the card on screen; fixed when it answers, whatever is configured later. */
    private var extractedBy: String = ""

    /** The note text this card last read from, or wrote to, the vault. Null before the first read. */
    @Volatile
    private var synced: String? = null

    /**
     * Asks the vault for a note left in progress. Until this has succeeded the
     * card accepts no typing and writes nothing, so an unread draft can never
     * be overwritten or cleared by an empty card.
     */
    suspend fun restoreDraft() {
        vault.withLock {
            val writing = _state.value as? CardState.Writing ?: return
            if (writing.ready) return
            _state.value =
                try {
                    val note = store.loadDraft().orEmpty()
                    synced = note
                    writing.copy(note = note, ready = true, message = null)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    writing.copy(message = COULD_NOT_OPEN)
                }
        }
    }

    fun updateNote(text: String) {
        val writing = _state.value as? CardState.Writing ?: return
        if (!writing.ready || writing.saving || writing.note == text) return
        _state.value = writing.copy(note = text, message = null)
    }

    /**
     * Writes the note being typed to the vault. Safe to call often, and from
     * the locking path. Does nothing when nothing was typed since the card
     * last read or wrote the draft, so an edit made to that note elsewhere is
     * never undone by a card that is merely open.
     */
    suspend fun persistDraft() {
        vault.withLock {
            val writing = _state.value as? CardState.Writing ?: return
            if (!writing.ready || writing.saving || writing.note == synced) return
            val failed = !writeDraft(writing.note)
            _state.update { now ->
                if (now is CardState.Writing &&
                    now.unsaved != failed
                ) {
                    now.copy(unsaved = failed)
                } else {
                    now
                }
            }
        }
    }

    /** Caller holds [vault]. */
    private suspend fun writeDraft(note: String): Boolean {
        val done =
            guarded {
                if (note.isBlank()) store.clearDraft() else store.saveDraft(note)
                true
            } ?: false
        if (done) synced = note
        return done
    }

    suspend fun extract() {
        val (note, target) =
            vault.withLock {
                val writing = _state.value as? CardState.Writing ?: return
                if (!writing.ready || writing.saving) return
                val text = writing.note
                if (text.isBlank()) {
                    _state.value = writing.copy(message = "Type or paste the note first.")
                    return
                }
                // Into the vault first, whatever is decided next. Always asks the vault itself.
                if (!writeDraft(text)) {
                    _state.value = writing.copy(message = NOT_SENT, unsaved = true)
                    return
                }
                if (text.length > MAX_NOTE_CHARS) {
                    _state.value = writing.copy(message = TOO_LONG, unsaved = false)
                    return
                }
                val configured =
                    extractor() ?: run {
                        _state.value = writing.copy(message = "Set up your Mac first.", unsaved = false)
                        return
                    }
                _state.value = CardState.Extracting(text)
                text to configured
            }
        val label = modelLabel()
        val writtenOn = today()
        val outcome =
            try {
                target.extract(
                    ExtraWorkPrompt.SYSTEM,
                    ExtraWorkPrompt.user(note, writtenOn),
                    ExtraWorkPrompt.SCHEMA_JSON,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Whatever went wrong, its message could quote the note; it is dropped.
                ExtractionOutcome.Unreachable("unexpected failure")
            }
        _state.value =
            when (outcome) {
                is ExtractionOutcome.Success ->
                    ExtraWorkParser.parse(outcome.json, note, writtenOn).fold(
                        onSuccess = { draft ->
                            extractedBy = label
                            CardState.Review(draft, fieldsOf(draft))
                        },
                        onFailure = { CardState.Writing(note, UNREADABLE) },
                    )
                is ExtractionOutcome.Unreachable -> CardState.Writing(note, UNREACHABLE)
                is ExtractionOutcome.Refused -> CardState.Writing(note, refused(outcome.httpStatus))
                is ExtractionOutcome.Malformed -> CardState.Writing(note, UNREADABLE)
            }
    }

    fun backToNote() {
        val review = _state.value as? CardState.Review ?: return
        if (review.saving) return
        _state.value = CardState.Writing(note = review.draft.note)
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
        val approved = buildApproved(review.draft, checked)
        _state.value = review.copy(fields = checked, saving = true, message = null)
        val saved = vault.withLock { guarded { store.saveRecord(approved.title(), approved.toMarkdown()) } != null }
        if (saved) synced = ""
        _state.value =
            if (saved) {
                CardState.Saved(approved.title(), extracted = true)
            } else {
                review.copy(fields = checked, saving = false, message = "Couldn't save the record. Try again.")
            }
    }

    /** Saves the untouched note as its own dated note, to be turned into a card another time. */
    suspend fun keepForLater() {
        val writing = _state.value as? CardState.Writing ?: return
        if (!writing.ready || writing.saving || writing.note.isBlank()) return
        _state.value = writing.copy(saving = true, message = null)
        val title = "Extra work to extract, ${today()}"
        val body =
            buildString {
                append("This note has not been turned into an extra-work record yet.\n\n")
                append("## Original note\n\n")
                writing.note.lines().forEach { append("> ").append(it).append('\n') }
            }
        val saved = vault.withLock { guarded { store.saveRecord(title, body) } != null }
        if (saved) synced = ""
        _state.value =
            if (saved) {
                CardState.Saved(title, extracted = false)
            } else {
                writing.copy(saving = false, message = "Couldn't save the note. It is still here; try again.")
            }
    }

    /** Throws away the note in progress, in memory and in the vault. The screen asks first. */
    suspend fun discard() {
        val current = _state.value
        if ((current as? CardState.Writing)?.saving == true || (current as? CardState.Review)?.saving == true) return
        if (current is CardState.Extracting) return
        // The state changes inside the lock, so a save waiting on it sees a blank card and writes nothing back.
        vault.withLock {
            val cleared = guarded { store.clearDraft() } != null
            if (cleared) synced = ""
            _state.value =
                if (cleared || current is CardState.Saved) {
                    CardState.Writing()
                } else {
                    CardState.Writing(
                        (current as? CardState.Writing)?.note.orEmpty(),
                        "Couldn't clear the note. Try again.",
                    )
                }
        }
    }

    /** After a save: a fresh card. The draft is already gone. */
    fun startNew() {
        if (_state.value is CardState.Saved) _state.value = CardState.Writing()
    }

    internal fun buildApproved(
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
        // "By hand" covers both a changed value and one the note never backed up.
        val byHand =
            fields
                .filter { it.text.isNotBlank() && (!it.grounded || normal(it.text) != normal(it.suggested.orEmpty())) }
                .map { it.name }
                .toSet()
        // A quote is only evidence for the value the model gave. Once the
        // person changes the value, the quote no longer vouches for it.
        val quotes =
            fields
                .filter { it.grounded && it.quote != null && it.name !in byHand && it.text.isNotBlank() }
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
            edited = byHand,
            modelLabel = extractedBy.ifEmpty { modelLabel() },
            approvedOn = today(),
        )
    }

    /** Runs a vault call; any failure but cancellation becomes null, with its message dropped. */
    private suspend fun <T : Any> guarded(block: suspend () -> T?): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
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

        /** Keeps the note, the prompt and the answer inside the 4,096-token window the Mac model is given. */
        const val MAX_NOTE_CHARS = 6_000

        private const val KEPT = "Your note is saved in the vault and still here. Try again, or keep it for later."
        const val UNREADABLE = "The model's answer could not be read. $KEPT"
        const val UNREACHABLE = "Couldn't reach your Mac. It may be asleep or off the private network. $KEPT"
        const val TOO_LONG = "This note is too long for one record (limit 6,000 characters). Shorten it or split it."

        const val COULD_NOT_OPEN = "Couldn't open the note in progress."
        const val NOT_SENT = "Couldn't save the note to the vault, so it was not sent. Try again."

        fun refused(status: Int) =
            if (status == 503) {
                "Your Mac is still busy with an earlier request. Wait a minute. $KEPT"
            } else {
                "Your Mac answered with an error (HTTP $status). $KEPT"
            }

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

        /**
         * A number the person typed. A leading `$` and properly placed
         * thousands commas are accepted; anything ambiguous (`1.850,00`,
         * `12,50`, `1 2`) is refused, never guessed at.
         */
        fun parseNumber(text: String): Double? {
            val match = NUMBER.matchEntire(text.trim()) ?: return null
            val sign = if (match.groupValues[1].isEmpty()) 1.0 else -1.0
            val digits = match.groupValues[2].replace(",", "")
            return digits.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { it * sign }
        }

        /** How a typed number will be saved, shown beside the field before approval. */
        fun reading(field: CardField): String? {
            if (field.name !in NUMBERS) return null
            val value = parseNumber(field.text) ?: return null
            return if (field.name == AMOUNT_USD) {
                "Will be saved as ${ApprovedExtraWork.formatUsd(value)}."
            } else {
                "Will be saved as ${ApprovedExtraWork.formatHours(value)} hours."
            }
        }

        fun plainNumber(value: Double): String =
            if (value == Math.rint(value) && Math.abs(value) < 1e15) value.toLong().toString() else value.toString()

        private fun normal(text: String): String = text.trim().replace(WHITESPACE, " ")

        private val NUMBER = Regex("""(-?)\$?(\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?|\.\d+)""")
        private val WHITESPACE = Regex("""\s+""")
    }
}
