package app.skein.field.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class OllamaChatClientTest {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val envelope = """{"model":"m","message":{"role":"assistant","content":"{\"a\":\"é\"}"},"done":true}"""

    private fun client(
        baseUrl: String,
        token: String? = null,
        readTimeoutMillis: Int = 10_000,
    ) = OllamaChatClient(
        MacEndpoint(baseUrl, "gemma4:26b", token),
        connectTimeoutMillis = 5_000,
        readTimeoutMillis = readTimeoutMillis,
        allowInsecureLoopbackForTests = true,
    )

    private fun OllamaChatClient.run(): ExtractionOutcome =
        runBlocking { extract("Be \"strict\".", "SECRET note é\nline 2", """{"type":"object"}""") }

    private fun assertMalformed(outcome: ExtractionOutcome) {
        assertTrue("$outcome", outcome is ExtractionOutcome.Malformed)
        assertFalse("SECRET" in outcome.toString())
    }

    private fun assertUnreachable(outcome: ExtractionOutcome) {
        assertTrue("$outcome", outcome is ExtractionOutcome.Unreachable)
        assertFalse("SECRET" in outcome.toString())
    }

    @Test
    fun `sends exactly the expected request once and returns the message content`() {
        RecordingServer.replying(200, envelope).use { server ->
            assertEquals(ExtractionOutcome.Success("""{"a":"é"}"""), client(server.baseUrl).run())

            val request = server.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/api/chat", request.uri)
            assertEquals(listOf("application/json"), request.headers["content-type"])
            // Everything besides Content-Type is what HttpURLConnection itself always adds.
            assertEquals(
                setOf("content-type", "content-length", "host", "connection", "user-agent", "accept"),
                request.headers.keys,
            )
            assertEquals(
                Json.parseToJsonElement(
                    """
                    {"model":"gemma4:26b","stream":false,"think":false,"format":{"type":"object"},
                     "options":{"temperature":0,"num_ctx":4096},
                     "messages":[{"role":"system","content":"Be \"strict\"."},
                                 {"role":"user","content":"SECRET note é\nline 2"}]}
                    """,
                ),
                Json.parseToJsonElement(request.body),
            )
        }
    }

    @Test
    fun `a path prefix is kept and the token is sent only when configured`() {
        RecordingServer.replying(200, envelope).use { server ->
            client("${server.baseUrl}/ollama/", token = "t0ken").run()

            val request = server.requests.single()
            assertEquals("/ollama/api/chat", request.uri)
            assertEquals(listOf("Bearer t0ken"), request.headers["authorization"])
        }
    }

    @Test
    fun `error statuses are refused after one request`() {
        for (status in listOf(400, 401, 404, 407, 500, 503)) {
            RecordingServer.replying(status, "SECRET").use { server ->
                assertEquals(ExtractionOutcome.Refused(status), client(server.baseUrl, token = "t0ken").run())
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun `redirects are refused and never followed`() {
        RecordingServer.replying(200, envelope).use { other ->
            for (status in listOf(302, 307, 308)) {
                RecordingServer.replying(status, "", "Location" to "${other.baseUrl}/api/chat").use { server ->
                    assertEquals(ExtractionOutcome.Refused(status), client(server.baseUrl).run())
                    assertEquals(1, server.requests.size)
                }
            }
            assertEquals(0, other.requests.size)
        }
    }

    @Test
    fun `a success status without the expected envelope is malformed`() {
        val bodies =
            listOf(
                "",
                "SECRET garbage",
                "[]",
                "{}",
                """{"message":"SECRET"}""",
                """{"message":{}}""",
                """{"message":{"content":null}}""",
                """{"message":{"content":{"a":1}}}""",
                """{"message":{"content":5}}""",
            )
        for (body in bodies) {
            RecordingServer.replying(200, body).use { assertMalformed(client(it.baseUrl).run()) }
        }
    }

    @Test
    fun `a body over one mebibyte is malformed and one at the limit is not`() {
        val limit = 1024 * 1024
        RecordingServer.replying(200, envelope.padEnd(limit - 1)).use { server ->
            // The envelope holds one two-byte character, so this is exactly the limit.
            assertTrue(client(server.baseUrl).run() is ExtractionOutcome.Success)
        }
        RecordingServer.replying(200, envelope.padEnd(limit)).use { assertMalformed(client(it.baseUrl).run()) }
    }

    @Test
    fun `a closed port is unreachable`() {
        val port = ServerSocket(0, 1, loopback).use { it.localPort }

        assertUnreachable(client("http://127.0.0.1:$port").run())
    }

    @Test
    fun `a slow answer is unreachable after one request`() {
        val release = CountDownLatch(1)
        RecordingServer { release.await(10, TimeUnit.SECONDS) }.use { server ->
            assertUnreachable(client(server.baseUrl, readTimeoutMillis = 200).run())
            assertEquals(1, server.requests.size)
            release.countDown()
        }
    }

    @Test
    fun `a server that hangs up without answering is not asked again`() {
        val connections = AtomicInteger()
        ServerSocket(0, 5, loopback).use { server ->
            thread(isDaemon = true) {
                try {
                    while (true) {
                        server.accept().use { socket ->
                            connections.incrementAndGet()
                            socket.getInputStream().read(ByteArray(64 * 1024))
                        }
                    }
                } catch (_: IOException) {
                    // The test closed the server.
                }
            }

            assertUnreachable(client("http://127.0.0.1:${server.localPort}").run())
            // A retry would happen inside the call, so it would be counted by now.
            assertEquals(1, connections.get())
        }
    }

    @Test
    fun `cancelling the coroutine closes the connection`() {
        val received = CountDownLatch(1)
        val closed = CountDownLatch(1)
        ServerSocket(0, 5, loopback).use { server ->
            thread(isDaemon = true) {
                server.accept().use { socket ->
                    val buffer = ByteArray(64 * 1024)
                    try {
                        while (socket.getInputStream().read(buffer) != -1) received.countDown()
                    } catch (_: IOException) {
                        // A reset also means the client is gone.
                    }
                    closed.countDown()
                }
            }
            runBlocking {
                val client = client("http://127.0.0.1:${server.localPort}", readTimeoutMillis = 60_000)
                val job = launch(Dispatchers.Default) { client.extract("s", "u", "{}") }
                assertTrue(received.await(5, TimeUnit.SECONDS))
                job.cancelAndJoin()
            }
            assertTrue(closed.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `chat sends multi-turn messages without format constraint and parses token counts`() {
        val chatEnvelope =
            """{"model":"gemma4:26b","message":{"role":"assistant","content":"Answer [1]"},"prompt_eval_count":42,"eval_count":15,"done":true}"""
        RecordingServer.replying(200, chatEnvelope).use { server ->
            val outcome =
                runBlocking {
                    client(server.baseUrl).chat(
                        messages =
                            listOf(
                                OllamaMessage(OllamaRole.SYSTEM, "Be helpful."),
                                OllamaMessage(OllamaRole.USER, "Hi"),
                                OllamaMessage(OllamaRole.ASSISTANT, "Hello!"),
                                OllamaMessage(OllamaRole.USER, "Follow up"),
                            ),
                        temperature = 0.7f,
                        maxTokens = 512,
                        contextTokens = 8192,
                    )
                }
            assertEquals(ChatOutcome.Success("Answer [1]", promptTokens = 42, generatedTokens = 15), outcome)
            val request = server.requests.single()
            assertEquals("/api/chat", request.uri)
            val parsed = Json.parseToJsonElement(request.body)
            assertFalse("format" in parsed.toString())
            assertTrue("Follow up" in request.body)
        }
    }

    @Test
    fun `chat refuses redirects and never leaks message text on errors`() {
        RecordingServer.replying(302, "", "Location" to "http://127.0.0.1:9999/api/chat").use { server ->
            val outcome =
                runBlocking {
                    client(server.baseUrl).chat(
                        messages = listOf(OllamaMessage(OllamaRole.USER, "SECRET prompt")),
                        temperature = 0.7f,
                        maxTokens = 256,
                        contextTokens = 4096,
                    )
                }
            assertEquals(ChatOutcome.Refused(302), outcome)
            assertFalse("SECRET" in outcome.toString())
        }
    }

    @Test
    fun `chatStream emits NDJSON deltas incrementally and parses final token counts`() {
        val ndjson =
            listOf(
                """{"model":"gemma4:26b","message":{"role":"assistant","content":"Hel"},"done":false}""",
                """{"model":"gemma4:26b","message":{"role":"assistant","content":"lo "},"done":false}""",
                """{"model":"gemma4:26b","message":{"role":"assistant","content":"world"},"done":false}""",
                """{"model":"gemma4:26b","message":{"role":"assistant","content":""},"prompt_eval_count":19,"eval_count":7,"done":true}""",
            ).joinToString("\n", postfix = "\n")
        RecordingServer.replying(200, ndjson).use { server ->
            val deltas = mutableListOf<String>()
            val outcome =
                runBlocking {
                    client(server.baseUrl).chatStream(
                        messages = listOf(OllamaMessage(OllamaRole.USER, "Say hello")),
                        temperature = 0.5f,
                        maxTokens = 128,
                        contextTokens = 4096,
                        onToken = { deltas += it },
                    )
                }
            assertEquals(listOf("Hel", "lo ", "world"), deltas)
            assertEquals(ChatOutcome.Success("Hello world", promptTokens = 19, generatedTokens = 7), outcome)
            val req = server.requests.single()
            assertTrue("stream must be true", "\"stream\":true" in req.body)
            assertFalse("format must be absent", "format" in req.body)
        }
    }

    @Test
    fun `chatStream fails closed when stream ends without done=true or exceeds cap`() {
        val truncated = """{"message":{"role":"assistant","content":"halfway"},"done":false}""" + "\n"
        RecordingServer.replying(200, truncated).use { server ->
            val outcome =
                runBlocking {
                    client(server.baseUrl).chatStream(
                        messages = listOf(OllamaMessage(OllamaRole.USER, "Hi")),
                        temperature = 0.5f,
                        maxTokens = 128,
                        contextTokens = 4096,
                        onToken = {},
                    )
                }
            assertTrue("$outcome", outcome is ChatOutcome.Malformed)
        }

        val hugeLine =
            """{"message":{"role":"assistant","content":"${"a".repeat(1024 * 1024 + 16)}"},"done":true}""" + "\n"
        RecordingServer.replying(200, hugeLine).use { server ->
            val outcome =
                runBlocking {
                    client(server.baseUrl).chatStream(
                        messages = listOf(OllamaMessage(OllamaRole.USER, "Hi")),
                        temperature = 0.5f,
                        maxTokens = 128,
                        contextTokens = 4096,
                        onToken = {},
                    )
                }
            assertTrue("$outcome", outcome is ChatOutcome.Malformed)
        }
    }

    @Test
    fun `checkHealth reports Reachable on 200 and Refused on 421 without sending any note`() {
        RecordingServer.replying(200, "skein field gateway\n").use { server ->
            assertEquals(MacHealthOutcome.Reachable, runBlocking { client(server.baseUrl).checkHealth() })
            val req = server.requests.single()
            assertEquals("GET", req.method)
            assertEquals("/", req.uri)
            assertEquals("", req.body)
        }
        RecordingServer.replying(421, "").use { server ->
            assertEquals(MacHealthOutcome.Refused(421), runBlocking { client(server.baseUrl).checkHealth() })
        }
    }
}
