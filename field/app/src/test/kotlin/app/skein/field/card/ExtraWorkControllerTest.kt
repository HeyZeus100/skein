package app.skein.field.card

import app.skein.field.net.ExtractionOutcome
import app.skein.field.net.Extractor
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ExtraWorkControllerTest {
    private val note =
        "Talked to Dana Whitlock this morning. Wants the hallway on level 2 taken to level 5. Quoted \$1,850."

    private fun field(
        value: String?,
        quote: String?,
    ) = if (value == null) """{"value":null,"quote":null}""" else """{"value":$value,"quote":"$quote"}"""

    private fun modelJson(
        amount: String = field("1850", "\$1,850"),
        requestedBy: String = field("\"Dana Whitlock\"", "Dana Whitlock"),
    ) = """
        {"requested_by":$requestedBy,"approved_by":${field(null, null)},"relayed_by":${field(null, null)},
         "requested_date":${field(null, null)},"location":${field("\"hallway, level 2\"", "hallway on level 2")},
         "amount_usd":$amount,"labor_hours":${field(null, null)},"change":${field("\"level 5 finish\"", "level 5")}}
        """.trimIndent()

    private class Saved {
        val notes = mutableListOf<Pair<String, String>>()
        var fail = false
        val save: suspend (String, String) -> Unit = { title, body ->
            if (fail) error("disk full")
            notes += title to body
        }
    }

    private class Recording(
        private val outcome: ExtractionOutcome,
    ) : Extractor {
        val calls = mutableListOf<Triple<String, String, String>>()

        override suspend fun extract(
            system: String,
            user: String,
            schemaJson: String,
        ): ExtractionOutcome {
            calls += Triple(system, user, schemaJson)
            return outcome
        }
    }

    private fun controller(
        outcome: ExtractionOutcome,
        saved: Saved = Saved(),
    ): Triple<ExtraWorkController, Recording, Saved> {
        val extractor = Recording(outcome)
        val controller = ExtraWorkController(extractor, "gemma4:26b on your Mac", saved.save) { "2026-11-03" }
        return Triple(controller, extractor, saved)
    }

    private fun CardState.field(name: String) = (this as CardState.Review).fields.single { it.name == name }

    @Test
    fun `nothing is saved until the person approves, and the saved record carries the note and its sources`() =
        runTest {
            val (controller, extractor, saved) = controller(ExtractionOutcome.Success(modelJson()))

            controller.extract(note)

            assertThat(extractor.calls).hasSize(1)
            assertThat(extractor.calls.single().second).contains(note)
            assertThat(controller.state.value).isInstanceOf(CardState.Review::class.java)
            assertThat(
                controller.state.value
                    .field("amount_usd")
                    .text,
            ).isEqualTo("1850")
            assertThat(saved.notes).isEmpty()

            controller.approve()

            assertThat(controller.state.value).isInstanceOf(CardState.Saved::class.java)
            val body = saved.notes.single().second
            assertThat(body).contains("Dana Whitlock")
            assertThat(body).contains("gemma4:26b on your Mac")
            note.lines().forEach { assertThat(body).contains(it) }
        }

    @Test
    fun `a value the note does not back up starts empty and is left out unless the person types it`() =
        runTest {
            val invented = field("9999", "\$9,999")
            val (controller, _, saved) = controller(ExtractionOutcome.Success(modelJson(amount = invented)))

            controller.extract(note)

            val amount = controller.state.value.field("amount_usd")
            assertThat(amount.grounded).isFalse()
            assertThat(amount.suggested).isEqualTo("9999")
            assertThat(amount.text).isEmpty()

            controller.approve()

            assertThat(saved.notes.single().second).doesNotContain("9,999")
            assertThat(saved.notes.single().second).doesNotContain("9999")
        }

    @Test
    fun `an edited value is saved as typed and its old quote is not offered as its source`() =
        runTest {
            val (controller, _, saved) = controller(ExtractionOutcome.Success(modelJson()))
            controller.extract(note)

            controller.edit("requested_by", "Dana W.")
            controller.approve()

            val body = saved.notes.single().second
            assertThat(body).contains("Dana W.")
            assertThat(body).contains("(edited)")
        }

    @Test
    fun `a bad number or date blocks the save and says which field`() =
        runTest {
            val (controller, _, saved) = controller(ExtractionOutcome.Success(modelJson()))
            controller.extract(note)

            controller.edit("amount_usd", "about two grand")
            controller.edit("requested_date", "last Tuesday")
            controller.approve()

            assertThat(saved.notes).isEmpty()
            assertThat(
                controller.state.value
                    .field("amount_usd")
                    .error,
            ).isNotNull()
            assertThat(
                controller.state.value
                    .field("requested_date")
                    .error,
            ).isNotNull()

            controller.edit("amount_usd", "\$2,000")
            controller.edit("requested_date", "2026-11-03")
            controller.approve()

            assertThat(saved.notes).hasSize(1)
        }

    @Test
    fun `when the Mac cannot be reached the note stays and can be kept for later, with no second attempt`() =
        runTest {
            val (controller, extractor, saved) = controller(ExtractionOutcome.Unreachable("timeout"))

            controller.extract(note)

            val writing = controller.state.value as CardState.Writing
            assertThat(writing.note).isEqualTo(note)
            assertThat(writing.canKeepForLater).isTrue()
            assertThat(extractor.calls).hasSize(1)
            assertThat(saved.notes).isEmpty()

            controller.keepForLater()

            assertThat((controller.state.value as CardState.Saved).extracted).isFalse()
            val (title, body) = saved.notes.single()
            assertThat(title).contains("to extract")
            note.lines().forEach { assertThat(body).contains(it) }
        }

    @Test
    fun `an error status or an unreadable answer keeps the note, saves nothing and offers no keep-for-later`() =
        runTest {
            val outcomes =
                listOf(
                    ExtractionOutcome.Refused(500),
                    ExtractionOutcome.Malformed("not json"),
                    ExtractionOutcome.Success("{not json"),
                    ExtractionOutcome.Success("""{"requested_by":"Dana"}"""),
                )
            for (outcome in outcomes) {
                val (controller, _, saved) = controller(outcome)

                controller.extract(note)

                val writing = controller.state.value as CardState.Writing
                assertThat(writing.note).isEqualTo(note)
                assertThat(writing.message).isNotNull()
                assertThat(writing.canKeepForLater).isFalse()
                controller.keepForLater()
                assertThat(saved.notes).isEmpty()
            }
        }

    @Test
    fun `a failed save keeps the card on screen so it can be retried`() =
        runTest {
            val saved = Saved().apply { fail = true }
            val (controller, _, _) = controller(ExtractionOutcome.Success(modelJson()), saved)
            controller.extract(note)

            controller.approve()

            val review = controller.state.value as CardState.Review
            assertThat(review.saving).isFalse()
            assertThat(review.message).isNotNull()

            saved.fail = false
            controller.approve()

            assertThat(saved.notes).hasSize(1)
        }

    @Test
    fun `a blank note is never sent`() =
        runTest {
            val (controller, extractor, _) = controller(ExtractionOutcome.Success(modelJson()))

            controller.extract("   ")

            assertThat(extractor.calls).isEmpty()
        }

    @Test
    fun `typed numbers accept a dollar sign and commas, and nothing vaguer`() {
        assertThat(ExtraWorkController.parseNumber("\$1,850.50")).isEqualTo(1850.5)
        assertThat(ExtraWorkController.parseNumber("-450")).isEqualTo(-450.0)
        assertThat(ExtraWorkController.parseNumber("1e9")).isNull()
        assertThat(ExtraWorkController.parseNumber("NaN")).isNull()
        assertThat(ExtraWorkController.parseNumber("12 hours")).isNull()
        assertThat(ExtraWorkController.plainNumber(1850.0)).isEqualTo("1850")
        assertThat(ExtraWorkController.plainNumber(2.5)).isEqualTo("2.5")
    }
}
