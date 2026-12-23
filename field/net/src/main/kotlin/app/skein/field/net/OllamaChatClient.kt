package app.skein.field.net

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpRetryException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Sends one chat request to Ollama at the configured endpoint. One call makes
 * at most one request to one host: no retry, no redirect, no proxy, no fallback.
 */
class OllamaChatClient internal constructor(
    endpoint: MacEndpoint,
    private val connectTimeoutMillis: Int,
    private val readTimeoutMillis: Int,
    allowInsecureLoopbackForTests: Boolean,
) : Extractor,
    RemoteChatClient {
    /** @throws IllegalArgumentException if [MacEndpoint.parse] would reject [endpoint]. */
    constructor(
        endpoint: MacEndpoint,
        connectTimeoutMillis: Int = 10_000,
        readTimeoutMillis: Int = 180_000,
    ) : this(endpoint, connectTimeoutMillis, readTimeoutMillis, allowInsecureLoopbackForTests = false)

    private val endpoint: MacEndpoint =
        MacEndpoint
            .validate(endpoint.baseUrl, endpoint.model, endpoint.bearerToken, allowInsecureLoopbackForTests)
            .getOrThrow()

    override suspend fun extract(
        system: String,
        user: String,
        schemaJson: String,
    ): ExtractionOutcome {
        val schema = requireNotNull(parseObject(schemaJson)) { "schemaJson is not a JSON object" }
        val body = requestBody(system, user, schema).toString().toByteArray(Charsets.UTF_8)
        val io = Dispatchers.IO.asExecutor()
        return suspendCancellableCoroutine { continuation ->
            io.execute {
                if (!continuation.isActive) return@execute
                continuation.resumeWith(
                    runCatching {
                        val connection = open()
                        // Off the cancelling thread: that may be Android's main
                        // thread, and closing a TLS socket there is an error.
                        continuation.invokeOnCancellation { io.execute { connection.disconnect() } }
                        try {
                            exchange(connection, body, continuation)
                        } catch (e: HttpRetryException) {
                            ExtractionOutcome.Refused(e.responseCode())
                        } catch (e: IOException) {
                            ExtractionOutcome.Unreachable(describe(e))
                        } finally {
                            connection.disconnect()
                        }
                    },
                )
            }
        }
    }

    /** Lightweight reachability probe (`GET /`) to verify the Mac gateway is awake over Tailscale. */
    suspend fun checkHealth(): MacHealthOutcome {
        val io = Dispatchers.IO.asExecutor()
        return suspendCancellableCoroutine { continuation ->
            io.execute {
                if (!continuation.isActive) return@execute
                continuation.resumeWith(
                    runCatching {
                        val connection = openHealth()
                        continuation.invokeOnCancellation { io.execute { connection.disconnect() } }
                        try {
                            if (!continuation.isActive) throw IOException("cancelled")
                            val status = connection.responseCode
                            if (status in HTTP_SUCCESS) {
                                connection.inputStream.use(::readCapped)
                                MacHealthOutcome.Reachable
                            } else {
                                MacHealthOutcome.Refused(status)
                            }
                        } catch (e: HttpRetryException) {
                            MacHealthOutcome.Refused(e.responseCode())
                        } catch (e: IOException) {
                            MacHealthOutcome.Unreachable(describe(e))
                        } finally {
                            connection.disconnect()
                        }
                    },
                )
            }
        }
    }

    override suspend fun chat(
        messages: List<OllamaMessage>,
        temperature: Float,
        maxTokens: Int,
        contextTokens: Int,
    ): ChatOutcome {
        require(messages.isNotEmpty()) { "messages must not be empty" }
        val body =
            chatRequestBody(messages, temperature, maxTokens, contextTokens, stream = false)
                .toString()
                .toByteArray(Charsets.UTF_8)
        val io = Dispatchers.IO.asExecutor()
        return suspendCancellableCoroutine { continuation ->
            io.execute {
                if (!continuation.isActive) return@execute
                continuation.resumeWith(
                    runCatching {
                        val connection = open()
                        continuation.invokeOnCancellation { io.execute { connection.disconnect() } }
                        try {
                            exchangeChat(connection, body, continuation)
                        } catch (e: HttpRetryException) {
                            ChatOutcome.Refused(e.responseCode())
                        } catch (e: IOException) {
                            ChatOutcome.Unreachable(describe(e))
                        } finally {
                            connection.disconnect()
                        }
                    },
                )
            }
        }
    }

    override suspend fun chatStream(
        messages: List<OllamaMessage>,
        temperature: Float,
        maxTokens: Int,
        contextTokens: Int,
        onToken: suspend (String) -> Unit,
    ): ChatOutcome {
        require(messages.isNotEmpty()) { "messages must not be empty" }
        val body =
            chatRequestBody(messages, temperature, maxTokens, contextTokens, stream = true)
                .toString()
                .toByteArray(Charsets.UTF_8)
        val io = Dispatchers.IO.asExecutor()
        return suspendCancellableCoroutine { continuation ->
            io.execute {
                if (!continuation.isActive) return@execute
                continuation.resumeWith(
                    runCatching {
                        val connection = open()
                        continuation.invokeOnCancellation { io.execute { connection.disconnect() } }
                        try {
                            exchangeChatStream(connection, body, continuation, onToken)
                        } catch (e: HttpRetryException) {
                            ChatOutcome.Refused(e.responseCode())
                        } catch (e: IOException) {
                            ChatOutcome.Unreachable(describe(e))
                        } finally {
                            connection.disconnect()
                        }
                    },
                )
            }
        }
    }

    private fun chatRequestBody(
        messages: List<OllamaMessage>,
        temperature: Float,
        maxTokens: Int,
        contextTokens: Int,
        stream: Boolean,
    ): JsonObject =
        buildJsonObject {
            put("model", endpoint.model)
            put("stream", stream)
            put("think", false)
            putJsonObject("options") {
                put("temperature", temperature.coerceIn(0f, 2f))
                put("num_ctx", contextTokens.coerceIn(MIN_CONTEXT_TOKENS, MAX_CONTEXT_TOKENS))
                put("num_predict", maxTokens.coerceIn(1, MAX_PREDICT_TOKENS))
            }
            putJsonArray("messages") {
                messages.forEach { message ->
                    addJsonObject {
                        put("role", message.role.wire)
                        put("content", message.content)
                    }
                }
            }
        }

    private fun requestBody(
        system: String,
        user: String,
        schema: JsonObject,
    ): JsonObject =
        buildJsonObject {
            put("model", endpoint.model)
            put("stream", false)
            put("think", false)
            put("format", schema)
            putJsonObject("options") {
                put("temperature", 0)
                put("num_ctx", CONTEXT_TOKENS)
            }
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", system)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", user)
                }
            }
        }

    private fun open(): HttpURLConnection {
        val url = URI("${endpoint.baseUrl}/api/chat").toURL()
        return (url.openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMillis
            readTimeout = readTimeoutMillis
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            endpoint.bearerToken?.let { setRequestProperty("Authorization", "Bearer $it") }
        }
    }

    private fun openHealth(): HttpURLConnection {
        val url = URI("${endpoint.baseUrl}/").toURL()
        return (url.openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMillis
            readTimeout = connectTimeoutMillis
            endpoint.bearerToken?.let { setRequestProperty("Authorization", "Bearer $it") }
        }
    }

    private fun exchange(
        connection: HttpURLConnection,
        body: ByteArray,
        continuation: CancellableContinuation<*>,
    ): ExtractionOutcome {
        // Streaming mode also matters for safety: without it the JDK silently
        // sends a POST a second time if the server hangs up before answering.
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { output ->
            // Disconnecting does nothing while still connecting, so a request
            // cancelled in that window is stopped here, before the note is sent.
            if (!continuation.isActive) throw IOException("cancelled")
            output.write(body)
        }
        val status = connection.responseCode
        if (status !in HTTP_SUCCESS) return ExtractionOutcome.Refused(status)
        val response =
            connection.inputStream.use(::readCapped)
                ?: return ExtractionOutcome.Malformed("the response is too large")
        return readEnvelope(response)
    }

    private fun exchangeChat(
        connection: HttpURLConnection,
        body: ByteArray,
        continuation: CancellableContinuation<*>,
    ): ChatOutcome {
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { output ->
            if (!continuation.isActive) throw IOException("cancelled")
            output.write(body)
        }
        val status = connection.responseCode
        if (status !in HTTP_SUCCESS) return ChatOutcome.Refused(status)
        val response =
            connection.inputStream.use(::readCapped)
                ?: return ChatOutcome.Malformed("the response is too large")
        return readChatEnvelope(response)
    }

    private fun exchangeChatStream(
        connection: HttpURLConnection,
        body: ByteArray,
        continuation: CancellableContinuation<*>,
        onToken: suspend (String) -> Unit,
    ): ChatOutcome {
        connection.setFixedLengthStreamingMode(body.size)
        connection.outputStream.use { output ->
            if (!continuation.isActive) throw IOException("cancelled")
            output.write(body)
        }
        val status = connection.responseCode
        if (status !in HTTP_SUCCESS) return ChatOutcome.Refused(status)
        return connection.inputStream.use { input ->
            val full = StringBuilder()
            val lineBuf = ByteArrayOutputStream()
            val chunkBuf = ByteArray(STREAM_BUFFER_BYTES)
            var totalBytes = 0
            var sawDone = false
            var promptTokens = 0
            var generatedTokens = 0

            fun handleLine(rawLine: String): ChatOutcome? {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty()) return null
                val envelope = parseObject(trimmed) ?: return ChatOutcome.Malformed("the stream contains invalid JSON")
                val message: JsonElement? = envelope["message"]
                val content = (message as? JsonObject)?.get("content") as? JsonPrimitive
                if (content != null && !content.isString) {
                    return ChatOutcome.Malformed("the stream message content is invalid")
                }
                val delta = content?.content.orEmpty()
                if (delta.isNotEmpty()) {
                    full.append(delta)
                    runBlocking { onToken(delta) }
                }
                val done = (envelope["done"] as? JsonPrimitive)?.booleanOrNull == true
                if (done) {
                    sawDone = true
                    promptTokens = ((envelope["prompt_eval_count"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0)
                    generatedTokens = ((envelope["eval_count"] as? JsonPrimitive)?.intOrNull ?: 0).coerceAtLeast(0)
                }
                return null
            }

            while (!sawDone) {
                if (!continuation.isActive) throw IOException("cancelled")
                val count = input.read(chunkBuf)
                if (count == -1) break
                totalBytes += count
                if (totalBytes > MAX_RESPONSE_BYTES) {
                    return@use ChatOutcome.Malformed("the response is too large")
                }
                for (i in 0 until count) {
                    val b = chunkBuf[i]
                    if (b == '\n'.code.toByte()) {
                        val err = handleLine(lineBuf.toString("UTF-8"))
                        lineBuf.reset()
                        if (err != null) return@use err
                        if (sawDone) break
                    } else {
                        lineBuf.write(b.toInt())
                    }
                }
            }
            if (!sawDone && lineBuf.size() > 0) {
                val err = handleLine(lineBuf.toString("UTF-8"))
                if (err != null) return@use err
            }
            if (!sawDone) {
                return@use ChatOutcome.Malformed("the stream ended early")
            }
            ChatOutcome.Success(
                content = full.toString(),
                promptTokens = promptTokens,
                generatedTokens = generatedTokens,
            )
        }
    }

    private fun readChatEnvelope(response: String): ChatOutcome {
        val envelope = parseObject(response) ?: return ChatOutcome.Malformed("the response is not a JSON object")
        val message: JsonElement? = envelope["message"]
        val content = (message as? JsonObject)?.get("content") as? JsonPrimitive
        if (content == null || !content.isString) {
            return ChatOutcome.Malformed("the response has no message content")
        }
        val promptTokens = (envelope["prompt_eval_count"] as? JsonPrimitive)?.intOrNull ?: 0
        val generatedTokens = (envelope["eval_count"] as? JsonPrimitive)?.intOrNull ?: 0
        return ChatOutcome.Success(
            content = content.content,
            promptTokens = promptTokens.coerceAtLeast(0),
            generatedTokens = generatedTokens.coerceAtLeast(0),
        )
    }

    private fun readEnvelope(response: String): ExtractionOutcome {
        val envelope = parseObject(response) ?: return ExtractionOutcome.Malformed("the response is not a JSON object")
        val message: JsonElement? = envelope["message"]
        val content = (message as? JsonObject)?.get("content") as? JsonPrimitive
        if (content == null || !content.isString) {
            return ExtractionOutcome.Malformed("the response has no message content")
        }
        return ExtractionOutcome.Success(content.content)
    }

    /** Null when the body is over the cap. */
    private fun readCapped(input: InputStream): String? {
        val collected = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) return collected.toString("UTF-8")
            if (collected.size() + count > MAX_RESPONSE_BYTES) return null
            collected.write(buffer, 0, count)
        }
    }

    /** Null when [text] is not a JSON object. The library's error is dropped because it quotes the input. */
    private fun parseObject(text: String): JsonObject? =
        try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        }

    /** Fixed wording only; exception messages are never passed on. */
    private fun describe(error: IOException): String =
        when (error) {
            is UnknownHostException -> "the host name was not found"
            is SocketTimeoutException -> "the connection timed out"
            is ConnectException -> "the connection was refused or the host is unreachable"
            is SSLException -> "a secure connection could not be made"
            else -> "the connection failed"
        }

    private companion object {
        const val CONTEXT_TOKENS = 4096
        const val MIN_CONTEXT_TOKENS = 512
        const val MAX_CONTEXT_TOKENS = 8192
        const val MAX_PREDICT_TOKENS = 4096
        const val MAX_RESPONSE_BYTES = 1024 * 1024
        const val BUFFER_BYTES = 8 * 1024
        const val STREAM_BUFFER_BYTES = 1024
        val HTTP_SUCCESS = 200..299
    }
}
