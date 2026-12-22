package app.skein.field.net

/** What came of one request. No `reason` ever contains the note, a request or response body, or the token. */
sealed interface ExtractionOutcome {
    /** The model's message content. Untrusted: the caller must validate it. */
    data class Success(
        val json: String,
    ) : ExtractionOutcome

    /** DNS, connect, TLS or timeout: the Mac may be asleep. */
    data class Unreachable(
        val reason: String,
    ) : ExtractionOutcome

    /** Any non-2xx status, including redirects, which are never followed. */
    data class Refused(
        val httpStatus: Int,
    ) : ExtractionOutcome

    /** 2xx, but not the expected envelope. */
    data class Malformed(
        val reason: String,
    ) : ExtractionOutcome
}

fun interface Extractor {
    suspend fun extract(
        system: String,
        user: String,
        schemaJson: String,
    ): ExtractionOutcome
}
