package app.skein.field.net

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in: sends the app's real request through a running Mac gateway to a
 * real model. Skipped unless FIELD_LIVE_GATEWAY (a loopback http URL) and
 * FIELD_LIVE_MODEL are set, so it never runs in an ordinary build.
 */
class LiveGatewayTest {
    @Test
    fun `the real client's request is accepted by the gateway and answered by the model`() {
        val url = System.getenv("FIELD_LIVE_GATEWAY")
        val model = System.getenv("FIELD_LIVE_MODEL")
        assumeTrue("set FIELD_LIVE_GATEWAY and FIELD_LIVE_MODEL to run", !url.isNullOrBlank() && !model.isNullOrBlank())
        val schema =
            """{"type":"object","properties":{"word":{"type":"string"}},"required":["word"],""" +
                """"additionalProperties":false}"""
        val client =
            OllamaChatClient(MacEndpoint(url!!, model!!), 10_000, 170_000, allowInsecureLoopbackForTests = true)

        val outcome =
            runBlocking { client.extract("Answer with the single word the user gives.", "The word is: plumb", schema) }

        assertTrue("expected Success but was ${outcome::class.simpleName}", outcome is ExtractionOutcome.Success)
        val word = Json.parseToJsonElement((outcome as ExtractionOutcome.Success).json).jsonObject.getValue("word")
        assertEquals(
            "plumb",
            word.jsonPrimitive.content
                .trim()
                .lowercase(),
        )
    }
}
