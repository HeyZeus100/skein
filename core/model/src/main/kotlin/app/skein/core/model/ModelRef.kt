// skein-3lal — Skein Field step 2. Additive only: [Model] and the five
// original `InferenceEngine` methods in `Inference.kt` are untouched.
//
// [Model] describes a file on this device (absolute path + sha256). A model
// served from somewhere else has neither, so it cannot be a [Model] without
// inventing an empty path or a sentinel hash — values that would then reach
// file-handling code and the hash gates. [ModelRef] is the wider description:
// either today's [Model], unchanged, or a [ModelRef.Remote].
//
// This file is pure data and contains no network code. A [ModelRef.Remote]
// points at a connection by id only; the host, URL and credential of that
// connection live in the app that owns it (Skein Field), and the fields here
// refuse anything URL-shaped. Private
// Skein never constructs a [ModelRef.Remote], and every engine it ships
// refuses one (see `InferenceEngine.load(ref)`).

package app.skein.core.model

/** Where a model's computation happens. Shown to the user; never inferred. */
public enum class RunsOn(
    public val db: String,
) {
    PHONE("phone"),
    MAC("mac"),
    CLOUD("cloud"),
}

public sealed interface ModelRef {
    public val id: ModelId
    public val name: String
    public val contextLength: Int
    public val capabilities: Set<Capability>
    public val runsOn: RunsOn

    /**
     * Identity used to bind a prepared prompt and cached token counts to one
     * model. For a local file it is the file's sha256, exactly the value
     * those call sites use today, and so a proof of content.
     *
     * A remote identity is weaker: it is a LABEL (where it runs, which
     * connection, which name), not a content hash. The server can change the
     * weights behind a name without this string changing, so it must not be
     * relied on to detect a swapped model; a remote engine needs a
     * server-reported digest or revision for that. It always starts with
     * [REMOTE_IDENTITY_PREFIX], so it can never equal a sha256, and it
     * includes [runsOn], so moving a model between the Mac and the cloud
     * changes it.
     */
    public val identity: String

    /** Today's model, unchanged: a verified file on this device. */
    public data class LocalFile(
        public val model: Model,
    ) : ModelRef {
        override val id: ModelId get() = model.id
        override val name: String get() = model.name
        override val contextLength: Int get() = model.contextLength
        override val capabilities: Set<Capability> get() = model.capabilities
        override val runsOn: RunsOn get() = RunsOn.PHONE
        override val identity: String get() = model.sha256
    }

    /**
     * A model served over a connection the owning app configured.
     *
     * @param endpointId id of that connection; letters, digits, `_` and `-`
     *   only, so [identity] splits unambiguously.
     * @param remoteModelName the name the server knows the model by.
     * @param runsOn [RunsOn.MAC] or [RunsOn.CLOUD]; [RunsOn.PHONE] is refused.
     */
    public data class Remote(
        override val id: ModelId,
        override val name: String,
        public val endpointId: String,
        public val remoteModelName: String,
        override val runsOn: RunsOn,
        override val contextLength: Int,
        override val capabilities: Set<Capability> = setOf(Capability.TEXT),
    ) : ModelRef {
        init {
            require(runsOn != RunsOn.PHONE) { "a remote model does not run on the phone" }
            require(ENDPOINT_ID.matches(endpointId)) { "endpointId must be letters, digits, _ or -" }
            require(remoteModelName.isNotBlank()) { "remoteModelName must not be blank" }
            require(remoteModelName.length <= MAX_REMOTE_NAME_LENGTH) { "remoteModelName is too long" }
            val urlShaped = "://" in remoteModelName || '@' in remoteModelName
            require(!urlShaped && remoteModelName.none { it.isISOControl() }) {
                "remoteModelName must be a model name, not a URL or credential"
            }
            require(contextLength >= MIN_CONTEXT_LENGTH) {
                "contextLength must be at least $MIN_CONTEXT_LENGTH"
            }
        }

        override val identity: String get() = "$REMOTE_IDENTITY_PREFIX${runsOn.db}:$endpointId:$remoteModelName"
    }

    public companion object {
        public const val REMOTE_IDENTITY_PREFIX: String = "remote:"
        public const val MAX_REMOTE_NAME_LENGTH: Int = 200
        public const val MIN_CONTEXT_LENGTH: Int = 512
        private val ENDPOINT_ID = Regex("[A-Za-z0-9_-]+")
    }
}
