package app.skein.field.net

import java.net.URI
import java.net.URISyntaxException

/**
 * Where the model runs. Exactly one endpoint; there is no fallback anywhere.
 *
 * Build it with [parse]. The constructor does not validate, but
 * [OllamaChatClient] refuses an endpoint that [parse] would have rejected.
 */
data class MacEndpoint(
    val baseUrl: String,
    val model: String,
    val bearerToken: String? = null,
) {
    override fun toString(): String {
        val token = if (bearerToken == null) "none" else "<redacted>"
        return "MacEndpoint(baseUrl=$baseUrl, model=$model, bearerToken=$token)"
    }

    companion object {
        private const val MAX_MODEL_LENGTH = 200
        private const val MAX_PORT = 65_535
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost")
        private val VISIBLE_ASCII = '!'..'~'

        /** Validates and normalises; returns failure with a human-readable reason. */
        fun parse(
            baseUrl: String,
            model: String,
            bearerToken: String? = null,
        ): Result<MacEndpoint> = validate(baseUrl, model, bearerToken, allowInsecureLoopback = false)

        /** Internal so that no other module can ask for the plain-http loopback exception. */
        internal fun validate(
            baseUrl: String,
            model: String,
            bearerToken: String?,
            allowInsecureLoopback: Boolean,
        ): Result<MacEndpoint> =
            try {
                Result.success(
                    MacEndpoint(
                        baseUrl = normaliseUrl(baseUrl.trim(), allowInsecureLoopback),
                        model = model.trim().also(::checkModel),
                        bearerToken = bearerToken?.also(::checkToken),
                    ),
                )
            } catch (e: IllegalArgumentException) {
                Result.failure(e)
            }

        private fun normaliseUrl(
            text: String,
            allowInsecureLoopback: Boolean,
        ): String {
            val uri =
                try {
                    URI(text)
                } catch (_: URISyntaxException) {
                    // The original message repeats the input, which could hold a password.
                    throw IllegalArgumentException("The address is not a valid URL")
                }
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase()
            val insecureAllowed = allowInsecureLoopback && scheme == "http" && host in LOOPBACK_HOSTS
            require(scheme != "http" || insecureAllowed) {
                "The address must start with https://, because http:// would send notes unencrypted"
            }
            require(scheme == "https" || insecureAllowed) { "The address must start with https://" }
            require('@' !in uri.rawAuthority.orEmpty()) { "The address must not contain a user name or password" }
            require(!host.isNullOrEmpty()) { "The address must include a valid host name" }
            require(uri.port == -1 || uri.port in 1..MAX_PORT) { "The address has an invalid port" }
            require(uri.rawQuery == null) { "The address must not contain a query (?)" }
            require(uri.rawFragment == null) { "The address must not contain a fragment (#)" }
            val port = if (uri.port == -1) "" else ":${uri.port}"
            return "$scheme://$host$port${uri.rawPath.orEmpty().trimEnd('/')}"
        }

        private fun checkModel(model: String) {
            require(model.isNotBlank()) { "The model name is empty" }
            require(model.length <= MAX_MODEL_LENGTH) { "The model name is longer than $MAX_MODEL_LENGTH characters" }
            require(model.none { it.isISOControl() }) { "The model name contains control characters" }
        }

        /**
         * Visible ASCII only. HTTP stacks throw on other characters in a
         * header, and some repeat the whole header, token included, in the
         * exception message.
         */
        private fun checkToken(token: String) {
            require(token.isNotEmpty()) { "The access token is empty" }
            require(token.all { it in VISIBLE_ASCII }) {
                "The access token contains spaces, control characters or non-ASCII characters"
            }
        }
    }
}
