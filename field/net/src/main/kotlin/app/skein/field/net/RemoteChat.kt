package app.skein.field.net

/** Wire role for a multi-turn chat message sent to the Mac gateway. */
enum class OllamaRole(
    val wire: String,
) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
}

data class OllamaMessage(
    val role: OllamaRole,
    val content: String,
)

/** Outcome of one Mac-backed chat turn. Never carries raw prompts, responses, or credentials in error strings. */
sealed interface ChatOutcome {
    data class Success(
        val content: String,
        val promptTokens: Int = 0,
        val generatedTokens: Int = 0,
    ) : ChatOutcome

    data class Unreachable(
        val reason: String,
    ) : ChatOutcome

    data class Refused(
        val httpStatus: Int,
    ) : ChatOutcome

    data class Malformed(
        val reason: String,
    ) : ChatOutcome
}

/** Outcome of a lightweight Mac gateway reachability probe (`GET /`). Never carries vault data. */
sealed interface MacHealthOutcome {
    data object Reachable : MacHealthOutcome

    data class Unreachable(
        val reason: String,
    ) : MacHealthOutcome

    data class Refused(
        val httpStatus: Int,
    ) : MacHealthOutcome
}

/** Sends one multi-turn chat request to the user's configured Mac gateway. */
fun interface RemoteChatClient {
    suspend fun chat(
        messages: List<OllamaMessage>,
        temperature: Float,
        maxTokens: Int,
        contextTokens: Int,
    ): ChatOutcome

    /**
     * Streams one multi-turn chat turn token-by-token via [onToken] as NDJSON chunks arrive.
     * Default falls back to single-shot [chat] for test doubles.
     */
    suspend fun chatStream(
        messages: List<OllamaMessage>,
        temperature: Float,
        maxTokens: Int,
        contextTokens: Int,
        onToken: suspend (String) -> Unit,
    ): ChatOutcome {
        val outcome = chat(messages, temperature, maxTokens, contextTokens)
        if (outcome is ChatOutcome.Success && outcome.content.isNotEmpty()) {
            onToken(outcome.content)
        }
        return outcome
    }
}
