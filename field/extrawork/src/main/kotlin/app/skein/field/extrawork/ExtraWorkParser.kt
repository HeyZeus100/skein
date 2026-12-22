package app.skein.field.extrawork

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.DateTimeException
import java.time.LocalDate

object ExtraWorkParser {
    /**
     * Strictly parses the model's JSON and checks every quote against [note].
     * Never throws; malformed output is a failure Result. Failure messages
     * name only our own fields, never text that came from the model or note.
     */
    fun parse(
        modelJson: String,
        note: String,
        writtenOn: String,
    ): Result<ExtraWorkDraft> =
        try {
            Result.success(parseOrThrow(modelJson, note, writtenOn))
        } catch (e: InvalidModelOutput) {
            Result.failure(e)
        }

    private fun parseOrThrow(
        modelJson: String,
        note: String,
        writtenOn: String,
    ): ExtraWorkDraft {
        val root = parseRoot(modelJson)
        if (root.keys.any { it !in FieldNames.ALL }) invalid("model output has an unexpected field")
        val normalisedNote = normalise(note)

        fun <T : Any> field(
            name: String,
            convert: (String, JsonPrimitive) -> T,
        ): SourcedField<T> {
            val element = root[name] ?: invalid("$name is missing")
            val members = element as? JsonObject ?: invalid("$name is not an object")
            if (members.keys != MEMBERS) invalid("$name must have exactly value and quote")
            val value = primitiveOrNull(name, members.getValue("value"))?.let { convert(name, it) }
            val quote = primitiveOrNull(name, members.getValue("quote"))?.let { text(name, it) }
            val grounded =
                value == null ||
                    (isGrounded(quote, normalisedNote) && (value !is Double || numberIsInQuote(value, quote)))
            return SourcedField(value, quote, grounded)
        }

        return ExtraWorkDraft(
            note = note,
            writtenOn = writtenOn,
            requestedBy = field(FieldNames.REQUESTED_BY, ::text),
            approvedBy = field(FieldNames.APPROVED_BY, ::text),
            relayedBy = field(FieldNames.RELAYED_BY, ::text),
            requestedDate = field(FieldNames.REQUESTED_DATE, ::date),
            location = field(FieldNames.LOCATION, ::text),
            amountUsd = field(FieldNames.AMOUNT_USD, ::number),
            laborHours = field(FieldNames.LABOR_HOURS, ::number),
            change = field(FieldNames.CHANGE, ::text),
        )
    }

    private fun parseRoot(modelJson: String): JsonObject {
        val element =
            try {
                Json.parseToJsonElement(modelJson)
            } catch (_: SerializationException) {
                // The library's message quotes the input, so it is dropped on purpose.
                invalid("model output is not valid JSON")
            }
        return element as? JsonObject ?: invalid("model output is not a JSON object")
    }

    /** Models sometimes write the string "null", or an empty string, where they mean null. */
    private fun primitiveOrNull(
        name: String,
        element: JsonElement,
    ): JsonPrimitive? {
        if (element is JsonNull) return null
        val primitive = element as? JsonPrimitive ?: invalid("$name has a value or quote of the wrong type")
        val meansNull = primitive.content.isBlank() || primitive.content.trim().equals("null", ignoreCase = true)
        return primitive.takeUnless { it.isString && meansNull }
    }

    private fun text(
        name: String,
        primitive: JsonPrimitive,
    ): String = if (primitive.isString) primitive.content else invalid("$name has text of the wrong type")

    private fun date(
        name: String,
        primitive: JsonPrimitive,
    ): String {
        val text = text(name, primitive)
        if (!ISO_DATE.matches(text)) invalid("$name is not a yyyy-MM-dd date")
        try {
            LocalDate.parse(text)
        } catch (_: DateTimeException) {
            invalid("$name is not a real calendar date")
        }
        return text
    }

    private fun number(
        name: String,
        primitive: JsonPrimitive,
    ): Double {
        // The JSON library passes bare words such as `NaN` through as unquoted
        // primitives, so the JSON number grammar is checked here.
        if (primitive.isString || !JSON_NUMBER.matches(primitive.content)) invalid("$name is not a number")
        return primitive.content.toDouble().takeIf { it.isFinite() } ?: invalid("$name is out of range")
    }

    /**
     * True when the quote's text is somewhere in the note. That is ALL it
     * proves. It does not prove that the quote supports the value, or that the
     * note meant it: "$9,999" in a joke, or in an injected instruction, is
     * grounded. That is why a human reviews every field before it is saved.
     */
    private fun isGrounded(
        quote: String?,
        normalisedNote: String,
    ): Boolean {
        val normalisedQuote = normalise(quote.orEmpty())
        return normalisedQuote.isNotEmpty() && normalisedQuote in normalisedNote
    }

    /**
     * For an amount or hours the quote must also contain that number (sign
     * ignored, so a credit of -450 is backed by "$450"). Without this, 1850
     * "supported" by the quote "level 2" would count as grounded. A number
     * written in words is therefore never grounded, and the person types it.
     */
    private fun numberIsInQuote(
        value: Double,
        quote: String?,
    ): Boolean {
        val wanted = kotlin.math.abs(value)
        return NUMBER_IN_TEXT.findAll(quote.orEmpty()).any { it.value.replace(",", "").toDoubleOrNull() == wanted }
    }

    private fun normalise(text: String): String =
        buildString(text.length) {
            for (char in text) {
                if (!char.isWhitespace()) {
                    append(char)
                } else if (isNotEmpty() && last() != ' ') {
                    append(' ')
                }
            }
        }.trim().lowercase()

    private fun invalid(message: String): Nothing = throw InvalidModelOutput(message)

    private class InvalidModelOutput(
        message: String,
    ) : IllegalArgumentException(message)

    private val MEMBERS = setOf("value", "quote")
    private val NUMBER_IN_TEXT = Regex("""\d{1,3}(?:,\d{3})+(?:\.\d+)?|\d+(?:\.\d+)?""")
    private val ISO_DATE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
    private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
}
