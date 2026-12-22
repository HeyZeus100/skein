package app.skein.field.extrawork

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApprovedExtraWorkTest {
    private val sparse =
        ApprovedExtraWork(
            note = "We patched it.",
            writtenOn = "2026-11-06",
            requestedBy = null,
            approvedBy = null,
            relayedBy = null,
            requestedDate = null,
            location = null,
            amountUsd = null,
            laborHours = null,
            change = null,
            quotes = emptyMap(),
            edited = emptySet(),
            modelLabel = "gemma4:26b on your Mac",
            approvedOn = "2026-11-07",
        )

    @Test
    fun `a full record renders every field, its sources and the note`() {
        val record =
            sparse.copy(
                note = "Ken asked, Rosa passed it on.\n\nQuoted \$1,850.",
                requestedBy = "Ken",
                approvedBy = "Lena Ortiz",
                relayedBy = "Rosa",
                requestedDate = "2026-11-05",
                location = "office 12",
                amountUsd = 1850.0,
                laborHours = 2.5,
                change = "move door",
                quotes = mapOf("amount_usd" to "Quoted \$1,850", "requested_by" to "Ken asked"),
                edited = setOf("location"),
            )

        assertEquals(
            """
            |# Extra work: move door
            |
            |This is a record of what was said. It is not a price or a change order.
            |
            |- **Requested by:** Ken
            |- **Approved by:** Lena Ortiz
            |- **Relayed by:** Rosa
            |- **Requested on:** 2026-11-05
            |- **Location:** office 12 (edited)
            |- **Amount:** $1,850.00
            |- **Labor hours:** 2.5
            |- **Change:** move door
            |- **Note written on:** 2026-11-06
            |
            |## Sources
            |
            |**Requested by**
            |
            |> Ken asked
            |
            |**Amount**
            |
            |> Quoted $1,850
            |
            |## Original note
            |
            |> Ken asked, Rosa passed it on.
            |>${" "}
            |> Quoted $1,850.
            |
            |Extracted by gemma4:26b on your Mac, approved 2026-11-07.
            |
            """.trimMargin(),
            record.toMarkdown(),
        )
    }

    @Test
    fun `a sparse record omits what is unknown`() {
        assertEquals(
            """
            |# Extra work: 2026-11-06
            |
            |This is a record of what was said. It is not a price or a change order.
            |
            |- **Note written on:** 2026-11-06
            |
            |## Sources
            |
            |No supporting quotes.
            |
            |## Original note
            |
            |> We patched it.
            |
            |Extracted by gemma4:26b on your Mac, approved 2026-11-07.
            |
            """.trimMargin(),
            sparse.toMarkdown(),
        )
    }

    @Test
    fun `amounts and hours are formatted for people`() {
        assertTrue("**Amount:** -$450.00\n" in sparse.copy(amountUsd = -450.0).toMarkdown())
        assertTrue("**Amount:** $84,000.50\n" in sparse.copy(amountUsd = 84_000.5).toMarkdown())
        assertTrue("**Amount:** $0.00\n" in sparse.copy(amountUsd = -0.0).toMarkdown())
        assertTrue("**Labor hours:** 10\n" in sparse.copy(laborHours = 10.0).toMarkdown())
    }

    @Test
    fun `a note, quote or value containing markdown cannot leave its place`() {
        val hostile = "a\n# one\r\n## two\r- three\n\n```\n> four\n---"
        val markdown =
            sparse
                .copy(note = hostile, change = hostile, location = hostile, quotes = mapOf("change" to hostile))
                .toMarkdown()

        val outside = markdown.split(Regex("\r\n|\r|\n")).filterNot { it.startsWith("> ") }
        assertEquals(
            listOf("# Extra work: a # one ## two - three ``` > four ---", "## Sources", "## Original note"),
            outside.filter { it.startsWith("#") },
        )
        assertFalse(outside.any { it.startsWith("```") || it.startsWith("---") || it.startsWith("- three") })
        assertTrue("> # one\n> ## two\n> - three\n> \n> ```\n> > four\n> ---\n\nExtracted by" in markdown)
    }

    @Test
    fun `the title is one short line`() {
        val title = sparse.copy(change = "move\nthe door ".repeat(20)).title()

        assertTrue(title.startsWith("Extra work: move the door"))
        assertTrue(title.length <= 80)
        assertFalse('\n' in title)
        assertEquals("Extra work: lobby", sparse.copy(change = " ", location = "lobby").title())
    }

    @Test
    fun `approving as is keeps values but only grounded quotes`() {
        val none = SourcedField<String>(null, null, true)
        val draft =
            ExtraWorkDraft(
                note = "Ken asked.",
                writtenOn = "2026-11-06",
                requestedBy = SourcedField("Ken", "Ken asked", true),
                approvedBy = none,
                relayedBy = none,
                requestedDate = none,
                location = SourcedField(null, "stray", true),
                amountUsd = SourcedField(500.0, "$500", false),
                laborHours = SourcedField(null, null, true),
                change = none,
            )

        val expected =
            sparse.copy(
                note = "Ken asked.",
                requestedBy = "Ken",
                amountUsd = 500.0,
                quotes = mapOf("requested_by" to "Ken asked"),
            )
        assertEquals(expected, draft.approveAsIs("gemma4:26b on your Mac", "2026-11-07"))
    }
}
