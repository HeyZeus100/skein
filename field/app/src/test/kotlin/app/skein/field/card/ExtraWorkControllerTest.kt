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

    /** An in-memory vault that records the order things happened in. */
    private class FakeStore(
        private val log: MutableList<String>,
    ) : CardStore {
        var draft: String? = null
        val records = mutableListOf<Pair<String, String>>()
        var failSaves = false
        var failDraft = false
        var failLoad = false

        override suspend fun loadDraft(): String? {
            if (failLoad) error("vault refused")
            return draft
        }

        override suspend fun saveDraft(note: String) {
            if (failDraft) error("vault refused: $note")
            draft = note
            log += "draft"
        }

        override suspend fun clearDraft() {
            draft = null
            log += "clear"
        }

        override suspend fun saveRecord(
            title: String,
            bodyMd: String,
        ) {
            if (failSaves) error("disk full: $bodyMd")
            records += title to bodyMd
            draft = null
            log += "record"
        }
    }

    private class Recording(
        private val log: MutableList<String>,
        private val outcome: () -> ExtractionOutcome,
    ) : Extractor {
        val calls = mutableListOf<Triple<String, String, String>>()

        override suspend fun extract(
            system: String,
            user: String,
            schemaJson: String,
        ): ExtractionOutcome {
            calls += Triple(system, user, schemaJson)
            log += "send"
            return outcome()
        }
    }

    private class Rig(
        outcome: () -> ExtractionOutcome,
    ) {
        val log = mutableListOf<String>()
        val store = FakeStore(log)
        val extractor = Recording(log, outcome)
        var configured = true
        var label = "gemma4:26b on your Mac"
        val controller =
            ExtraWorkController(
                extractor = { extractor.takeIf { configured } },
                modelLabel = { label },
                store = store,
                today = { "2026-11-03" },
            )

        suspend fun extract(text: String) {
            controller.restoreDraft()
            controller.updateNote(text)
            controller.extract()
        }
    }

    private fun rig(outcome: ExtractionOutcome) = Rig { outcome }

    private fun CardState.field(name: String) = (this as CardState.Review).fields.single { it.name == name }

    @Test
    fun `the note is in the vault before it is sent, and only approval turns it into a record`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))

            rig.extract(note)

            assertThat(rig.log).containsExactly("draft", "send").inOrder()
            assertThat(
                rig.extractor.calls
                    .single()
                    .second,
            ).contains(note)
            assertThat(rig.store.draft).isEqualTo(note)
            assertThat(
                rig.controller.state.value
                    .field("amount_usd")
                    .text,
            ).isEqualTo("1850")
            assertThat(rig.store.records).isEmpty()

            rig.controller.approve()

            assertThat(rig.controller.state.value).isInstanceOf(CardState.Saved::class.java)
            assertThat(rig.store.draft).isNull()
            val body =
                rig.store.records
                    .single()
                    .second
            assertThat(body).contains("Dana Whitlock")
            assertThat(body).contains("gemma4:26b on your Mac")
            note.lines().forEach { assertThat(body).contains(it) }
        }

    @Test
    fun `if the vault cannot take the note it is not sent`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.store.failDraft = true

            rig.extract(note)

            assertThat(rig.extractor.calls).isEmpty()
            val writing = rig.controller.state.value as CardState.Writing
            assertThat(writing.note).isEqualTo(note)
            assertThat(writing.message).doesNotContain("Dana")
        }

    @Test
    fun `a value the note does not back up starts empty and is left out unless the person types it`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson(amount = field("9999", "\$9,999"))))

            rig.extract(note)

            val amount =
                rig.controller.state.value
                    .field("amount_usd")
            assertThat(amount.grounded).isFalse()
            assertThat(amount.suggested).isEqualTo("9999")
            assertThat(amount.text).isEmpty()

            rig.controller.approve()

            assertThat(
                rig.store.records
                    .single()
                    .second,
            ).doesNotContain("9,999")
            assertThat(
                rig.store.records
                    .single()
                    .second,
            ).doesNotContain("9999")
        }

    @Test
    fun `a number whose quote is in the note but does not contain it is not backed up`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson(amount = field("1850", "level 2"))))

            rig.extract(note)

            assertThat(
                rig.controller.state.value
                    .field("amount_usd")
                    .grounded,
            ).isFalse()
            assertThat(
                rig.controller.state.value
                    .field("amount_usd")
                    .text,
            ).isEmpty()
        }

    @Test
    fun `an unbacked value typed in by the person is saved, marked as entered by hand, with no source`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson(amount = field("9999", "\$9,999"))))
            rig.extract(note)

            rig.controller.edit("amount_usd", "9999")
            val review = rig.controller.state.value as CardState.Review
            val approved = rig.controller.buildApproved(review.draft, review.fields)

            assertThat(approved.amountUsd).isEqualTo(9999.0)
            assertThat(approved.edited).contains("amount_usd")
            assertThat(approved.quotes).doesNotContainKey("amount_usd")
        }

    @Test
    fun `an edited value is saved as typed, marked, and its old quote is no longer its source`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.extract(note)

            rig.controller.edit("requested_by", "Dana W.")
            val review = rig.controller.state.value as CardState.Review
            val approved = rig.controller.buildApproved(review.draft, review.fields)

            assertThat(approved.requestedBy).isEqualTo("Dana W.")
            assertThat(approved.edited).containsExactly("requested_by")
            assertThat(approved.quotes).doesNotContainKey("requested_by")
            assertThat(approved.quotes).containsKey("amount_usd")
            assertThat(approved.toMarkdown()).contains("Dana W. (entered by hand)")
        }

    @Test
    fun `a bad number or date blocks the save and says which field`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.extract(note)

            rig.controller.edit("amount_usd", "about two grand")
            rig.controller.edit("requested_date", "last Tuesday")
            rig.controller.approve()

            assertThat(rig.store.records).isEmpty()
            assertThat(
                rig.controller.state.value
                    .field("amount_usd")
                    .error,
            ).isNotNull()
            assertThat(
                rig.controller.state.value
                    .field("requested_date")
                    .error,
            ).isNotNull()

            rig.controller.edit("amount_usd", "\$2,000")
            rig.controller.edit("requested_date", "2026-11-03")
            rig.controller.approve()

            assertThat(rig.store.records).hasSize(1)
        }

    @Test
    fun `every kind of failure keeps the note in the vault and on screen, with one attempt and keep-for-later`() =
        runTest {
            val outcomes =
                listOf(
                    ExtractionOutcome.Unreachable("timeout"),
                    ExtractionOutcome.Refused(502),
                    ExtractionOutcome.Malformed("not json"),
                    ExtractionOutcome.Success("{not json"),
                    ExtractionOutcome.Success("""{"requested_by":"Dana"}"""),
                )
            for (outcome in outcomes) {
                val rig = rig(outcome)

                rig.extract(note)

                val writing = rig.controller.state.value as CardState.Writing
                assertThat(writing.note).isEqualTo(note)
                assertThat(writing.message).isNotNull()
                assertThat(rig.store.draft).isEqualTo(note)
                assertThat(rig.extractor.calls).hasSize(1)
                assertThat(rig.store.records).isEmpty()

                rig.controller.keepForLater()

                assertThat((rig.controller.state.value as CardState.Saved).extracted).isFalse()
                val (title, body) = rig.store.records.single()
                assertThat(title).contains("to extract")
                note.lines().forEach { assertThat(body).contains(it) }
                assertThat(rig.store.draft).isNull()
            }
        }

    @Test
    fun `an exception from the connection is a failure like any other and its text is not shown`() =
        runTest {
            val rig = Rig { throw IllegalStateException("boom: $note") }

            rig.extract(note)

            val writing = rig.controller.state.value as CardState.Writing
            assertThat(writing.note).isEqualTo(note)
            assertThat(writing.message).doesNotContain("boom")
            assertThat(rig.store.draft).isEqualTo(note)
        }

    @Test
    fun `a failed save keeps the card on screen so it can be retried, and the draft stays`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.store.failSaves = true
            rig.extract(note)

            rig.controller.approve()

            val review = rig.controller.state.value as CardState.Review
            assertThat(review.saving).isFalse()
            assertThat(review.message).doesNotContain("Dana")
            assertThat(rig.store.draft).isEqualTo(note)

            rig.store.failSaves = false
            rig.controller.approve()

            assertThat(rig.store.records).hasSize(1)
        }

    @Test
    fun `typing is written to the vault, restored into an empty card, and never over what was typed`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.controller.restoreDraft()

            rig.controller.updateNote("half a no")
            rig.controller.persistDraft()

            assertThat(rig.store.draft).isEqualTo("half a no")

            val reopened = Rig { ExtractionOutcome.Unreachable("x") }
            reopened.store.draft = "half a no"
            reopened.controller.restoreDraft()
            assertThat((reopened.controller.state.value as CardState.Writing).note).isEqualTo("half a no")
        }

    @Test
    fun `discarding clears the vault draft, and clearing the text clears it too`() =
        runTest {
            val rig = rig(ExtractionOutcome.Unreachable("x"))
            rig.extract(note)
            assertThat(rig.store.draft).isEqualTo(note)

            rig.controller.discard()

            assertThat(rig.store.draft).isNull()
            assertThat((rig.controller.state.value as CardState.Writing).note).isEmpty()

            rig.controller.restoreDraft()
            rig.controller.updateNote("x")
            rig.controller.persistDraft()
            rig.controller.updateNote("")
            rig.controller.persistDraft()
            assertThat(rig.store.draft).isNull()
        }

    @Test
    fun `a blank or over-long note, or a missing Mac, sends nothing`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))

            rig.extract("   ")
            rig.extract("x".repeat(ExtraWorkController.MAX_NOTE_CHARS + 1))
            rig.configured = false
            rig.extract(note)

            assertThat(rig.extractor.calls).isEmpty()
            assertThat((rig.controller.state.value as CardState.Writing).message).contains("Mac")
        }

    @Test
    fun `until the saved note has been read, the card takes no typing and never clears or overwrites it`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.store.draft = "yesterday's note"

            rig.controller.updateNote("typed too early")
            rig.controller.persistDraft()
            rig.controller.extract()
            rig.controller.keepForLater()

            assertThat(rig.store.draft).isEqualTo("yesterday's note")
            assertThat(rig.log).isEmpty()
            assertThat((rig.controller.state.value as CardState.Writing).ready).isFalse()

            rig.controller.restoreDraft()

            val writing = rig.controller.state.value as CardState.Writing
            assertThat(writing.ready).isTrue()
            assertThat(writing.note).isEqualTo("yesterday's note")
        }

    @Test
    fun `a draft that cannot be read is reported and left alone`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.store.draft = "yesterday's note"
            rig.store.failLoad = true

            rig.controller.restoreDraft()
            rig.controller.updateNote("x")
            rig.controller.persistDraft()

            val writing = rig.controller.state.value as CardState.Writing
            assertThat(writing.ready).isFalse()
            assertThat(writing.message).isNotNull()
            assertThat(rig.store.draft).isEqualTo("yesterday's note")
        }

    @Test
    fun `a draft removed elsewhere is written again before the note is sent`() =
        runTest {
            val rig = rig(ExtractionOutcome.Unreachable("x"))
            rig.controller.restoreDraft()
            rig.controller.updateNote(note)
            rig.controller.persistDraft()
            rig.store.draft = null
            rig.log.clear()

            rig.controller.extract()

            assertThat(rig.log).containsExactly("draft", "send").inOrder()
            assertThat(rig.store.draft).isEqualTo(note)
        }

    @Test
    fun `the record names the model that answered, even if the Mac setting changes during review`() =
        runTest {
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.extract(note)
            rig.label = "other-model on your Mac"

            rig.controller.approve()

            assertThat(
                rig.store.records
                    .single()
                    .second,
            ).contains("gemma4:26b on your Mac")
            assertThat(
                rig.store.records
                    .single()
                    .second,
            ).doesNotContain("other-model")
        }

    @Test
    fun `a card with nothing new typed writes nothing, so an edit made elsewhere is not undone`() =
        runTest {
            val rig = rig(ExtractionOutcome.Unreachable("x"))
            rig.store.draft = "as left yesterday"
            rig.controller.restoreDraft()
            rig.store.draft = "edited in the notes screen"

            rig.controller.persistDraft()

            assertThat(rig.store.draft).isEqualTo("edited in the notes screen")
            assertThat(rig.log).isEmpty()
        }

    @Test
    fun `an over-long note and a missing Mac still put the note in the vault first`() =
        runTest {
            val long = "x".repeat(ExtraWorkController.MAX_NOTE_CHARS + 1)
            val rig = rig(ExtractionOutcome.Success(modelJson()))
            rig.extract(long)
            assertThat(rig.store.draft).isEqualTo(long)

            val noMac = rig(ExtractionOutcome.Success(modelJson()))
            noMac.configured = false
            noMac.extract(note)
            assertThat(noMac.store.draft).isEqualTo(note)
            assertThat(noMac.extractor.calls).isEmpty()
        }

    @Test
    fun `a failed autosave is shown as not saved, and clears once a save works`() =
        runTest {
            val rig = rig(ExtractionOutcome.Unreachable("x"))
            rig.controller.restoreDraft()
            rig.store.failDraft = true
            rig.controller.updateNote("typed")

            rig.controller.persistDraft()
            assertThat((rig.controller.state.value as CardState.Writing).unsaved).isTrue()

            rig.store.failDraft = false
            rig.controller.persistDraft()
            assertThat((rig.controller.state.value as CardState.Writing).unsaved).isFalse()
            assertThat(rig.store.draft).isEqualTo("typed")
        }

    @Test
    fun `a failed read can be retried`() =
        runTest {
            val rig = rig(ExtractionOutcome.Unreachable("x"))
            rig.store.draft = "yesterday's note"
            rig.store.failLoad = true
            rig.controller.restoreDraft()

            rig.store.failLoad = false
            rig.controller.restoreDraft()

            val writing = rig.controller.state.value as CardState.Writing
            assertThat(writing.ready).isTrue()
            assertThat(writing.note).isEqualTo("yesterday's note")
        }

    @Test
    fun `a busy Mac is explained`() {
        assertThat(ExtraWorkController.refused(503)).contains("busy")
        assertThat(ExtraWorkController.refused(500)).contains("HTTP 500")
    }

    @Test
    fun `typed numbers accept a dollar sign and proper thousands commas, and nothing ambiguous`() {
        assertThat(ExtraWorkController.parseNumber("\$1,850.50")).isEqualTo(1850.5)
        assertThat(ExtraWorkController.parseNumber("-450")).isEqualTo(-450.0)
        assertThat(ExtraWorkController.parseNumber("-\$450")).isEqualTo(-450.0)
        assertThat(ExtraWorkController.parseNumber("1234567")).isEqualTo(1234567.0)
        assertThat(ExtraWorkController.parseNumber(".5")).isEqualTo(0.5)
        for (bad in listOf("1.850,00", "12,50", "1 2", "1,2345", "1e9", "NaN", "12 hours", "", "\$")) {
            assertThat(ExtraWorkController.parseNumber(bad)).isNull()
        }
        assertThat(ExtraWorkController.plainNumber(1850.0)).isEqualTo("1850")
        assertThat(ExtraWorkController.plainNumber(2.5)).isEqualTo("2.5")
        val amount = CardField("amount_usd", "Amount", "1850", null, true, "1,850")
        assertThat(ExtraWorkController.reading(amount)).contains("\$1,850.00")
    }
}
