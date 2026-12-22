package app.skein.field.extrawork

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class ExtraWorkPromptTest {
    private val names =
        listOf(
            "requested_by",
            "approved_by",
            "relayed_by",
            "requested_date",
            "location",
            "amount_usd",
            "labor_hours",
            "change",
        )

    @Test
    fun `the schema requires all eight fields and allows no others`() {
        val schema = Json.parseToJsonElement(ExtraWorkPrompt.SCHEMA_JSON).jsonObject

        assertEquals(names, schema.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(JsonPrimitive(false), schema["additionalProperties"])
        val properties = schema.getValue("properties").jsonObject
        assertEquals(names, properties.keys.toList())
        for ((name, property) in properties) {
            val type = if (name == "amount_usd" || name == "labor_hours") "number" else "string"
            assertEquals(name, fieldSchema(type), property)
        }
    }

    private fun fieldSchema(type: String): JsonObject =
        Json
            .parseToJsonElement(
                """{"type":"object","properties":{
                "value":{"anyOf":[{"type":"$type"},{"type":"null"}]},
                "quote":{"anyOf":[{"type":"string"},{"type":"null"}]}},
                "required":["value","quote"],"additionalProperties":false}""",
            ).jsonObject

    @Test
    fun `the system prompt is the tested prototype wording plus the two new fields`() {
        val approvedBy =
            "approved_by: name of the person who approved or signed off on the change, " +
                "only when the note says someone approved it. "
        val relayedBy =
            "relayed_by: name of a person who passed the request on from someone else, only when the note says so. "
        assertTrue(approvedBy in ExtraWorkPrompt.SYSTEM)
        assertTrue(relayedBy in ExtraWorkPrompt.SYSTEM)

        val original = ExtraWorkPrompt.SYSTEM.replace(approvedBy, "").replace(relayedBy, "")
        val hash = MessageDigest.getInstance("SHA-256").digest(original.toByteArray())
        // SHA-256 of SYS in the prototype's run.py.
        val expected = "276475068a4edbc57d19c7cea1566205ed72c286da43d5d5a7872584235236a8"
        assertEquals(expected, hash.joinToString("") { "%02x".format(it) })
    }

    @Test
    fun `the user prompt wraps the note with its date`() {
        assertEquals(
            "Note written on: 2026-11-03\n<note>\nPatch it.\n</note>",
            ExtraWorkPrompt.user("Patch it.", "2026-11-03"),
        )
    }
}
