package app.skein.field.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MacEndpointTest {
    private fun reason(
        url: String = "https://mac.example",
        model: String = "gemma4:26b",
        token: String? = null,
    ): String {
        val error = MacEndpoint.parse(url, model, token).exceptionOrNull()
        assertTrue("accepted: $url", error != null)
        return error!!.message.orEmpty()
    }

    @Test
    fun `valid addresses are accepted and normalised`() {
        val table =
            mapOf(
                "https://mac.example" to "https://mac.example",
                "https://mac.example/" to "https://mac.example",
                " HTTPS://Mac.Example:8443/ollama// " to "https://mac.example:8443/ollama",
                "https://192.168.1.5:11434" to "https://192.168.1.5:11434",
                "https://[::1]:443/" to "https://[::1]:443",
            )
        for ((input, expected) in table) {
            assertEquals(
                MacEndpoint(expected, "gemma4:26b", "t0ken"),
                MacEndpoint.parse(input, "gemma4:26b", "t0ken").getOrThrow(),
            )
        }
    }

    @Test
    fun `plain http is rejected with the reason, even on loopback`() {
        for (url in listOf("http://mac.example", "http://127.0.0.1:11434", "http://localhost:11434")) {
            assertTrue("unencrypted" in reason(url))
        }
    }

    @Test
    fun `other bad addresses are rejected`() {
        val bad =
            listOf(
                "",
                "mac.example",
                "/api",
                "ftp://mac.example",
                "https://",
                "https:///path",
                "https:mac.example",
                "https://mac example",
                "https://mac.example:0",
                "https://mac.example:70000",
                "https://mac.example?a=b",
                "https://mac.example?",
                "https://mac.example#x",
            )
        for (url in bad) assertTrue(reason(url).isNotEmpty())
    }

    @Test
    fun `user info is rejected without repeating it`() {
        for (url in listOf("https://me:hunter2@mac.example", "https://me:hunter2@mac example", "https://@mac")) {
            assertFalse("hunter2" in reason(url))
        }
        assertTrue("user name" in reason("https://me@mac.example"))
    }

    @Test
    fun `bad model names and tokens are rejected`() {
        assertTrue(MacEndpoint.parse("https://mac.example", "m".repeat(200)).isSuccess)
        for (model in listOf("", "  ", "m".repeat(201), "a\nb", "a\u0000b")) {
            assertTrue("model name" in reason(model = model))
        }
        for (token in listOf("", " ", "hunter 2", "hunter2\n", "hunter2\u0000", "hunter2é")) {
            val reason = reason(token = token)
            assertTrue("access token" in reason)
            assertFalse("hunter" in reason)
        }
    }

    @Test
    fun `toString does not reveal the token`() {
        val text = MacEndpoint("https://mac.example", "m", "hunter2").toString()

        assertFalse("hunter2" in text)
        assertTrue("https://mac.example" in text)
    }

    @Test
    fun `the client refuses endpoints that skipped parse`() {
        for (url in listOf("http://127.0.0.1:1", "http://mac.example", "https://a:b@mac.example")) {
            assertThrows(IllegalArgumentException::class.java) { OllamaChatClient(MacEndpoint(url, "m")) }
        }
        // The test-only exception covers loopback and nothing else.
        assertThrows(IllegalArgumentException::class.java) {
            OllamaChatClient(MacEndpoint("http://mac.example", "m"), 1, 1, allowInsecureLoopbackForTests = true)
        }
    }
}
