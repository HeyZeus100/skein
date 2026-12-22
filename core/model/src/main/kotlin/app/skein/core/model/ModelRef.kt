// skein-3lal — Skein Field step 2. Additive only: [Model] and the five
// original `InferenceEngine` methods in `Inference.kt` are untouched.
//
// [Model] describes a file on this device (absolute path + sha256). A model
// served from somewhere else has neither, so it cannot be a [Model] without
// inventing an empty path or a sentinel hash — values that would then reach
// file-handling code and the hash gates. [ModelRef] is the wider description:
// either today's [Model], unchanged, or a [ModelRef.Remote].
//
// This file is pure data. It contains no network code and names no host,
// URL or credential: a [ModelRef.Remote] points at a connection by id only,
// and that connection lives in the app that owns it (Skein Field). Private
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
     * Stable identity used to bind a prepared prompt and cached token counts
     * to one model. For a local file it is the file's sha256, exactly the
     * value those call sites use today. A remote identity always starts with
     * [REMOTE_IDENTITY_PREFIX], so it can never equal a sha256.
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
            require(contextLength > 0) { "contextLength must be positive" }
        }

        override val identity: String get() = "$REMOTE_IDENTITY_PREFIX$endpointId:$remoteModelName"
    }

    public companion object {
        public const val REMOTE_IDENTITY_PREFIX: String = "remote:"
        private val ENDPOINT_ID = Regex("[A-Za-z0-9_-]+")
    }
}
