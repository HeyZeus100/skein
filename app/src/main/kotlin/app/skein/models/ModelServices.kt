// skein-whg8 — the per-unlocked-session composition root for the ask path:
// `ImmutableModelStore`, `ModelRegistryImpl`, `ModelManager`, `LlamaCppEngine`
// and the chat `SendPipeline`, all built exactly once per session
// (`VaultSession.models`) and torn down on lock. See `bd show skein-whg8`
// for the injection points this wires and `bd show skein-1uw`/`skein-cyq`
// for the constructors it calls.
//
// TESTABILITY (DoD: "unlock -> /chat -> send with a FakeInferenceEngine
// substituted at the composition root"). [ModelServices]'s own constructor
// takes already-built collaborators — [engine] as the locked `InferenceEngine`
// contract, never the concrete `LlamaCppEngine` — so a test builds one over
// `FakeInferenceEngine` wrapped in [ManagedInferenceEngine] directly, with
// the three session-epoch pushes left at their no-op defaults (they are
// `LlamaCppEngine`-only API — LOCK_POLICY_INDEXING.md §5.2/§6.1 — that
// `FakeInferenceEngine` has no reason to implement). [forSession] is the
// ONLY place that constructs a real [LlamaCppEngine] and wires those three
// pushes to it.
//
// REGISTRY REHYDRATION (correctness note, not in any coordinator brief but
// required by `ImmutableModelStore`'s own KDoc): the store's in-memory
// `registry` map is empty on every fresh process start — it is not the
// `models` table, and the store "never persists metadata into the model
// directory". [forSession] rehydrates it from [ModelRegistry.list] before
// anything else touches the store, so a model imported in an earlier
// process lifetime can still be `open()`ed (and therefore loaded) in this
// one. `store.open` would otherwise refuse every previously-imported model
// with `FileMissing` on the first launch after the process that imported it.
package app.skein.models

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.SQLiteConnection
import app.skein.core.inference.ContextBudget
import app.skein.core.inference.InferenceConfig
import app.skein.core.inference.TokenCounter
import app.skein.core.inference.engine.AndroidServiceConnector
import app.skein.core.inference.engine.LlamaCppEngine
import app.skein.core.inference.engine.StoreModelPinSource
import app.skein.core.inference.models.ContentResolverPickedFileReader
import app.skein.core.inference.models.ImmutableModelStore
import app.skein.core.inference.models.ImportOutcome
import app.skein.core.inference.models.ModelBytesSource
import app.skein.core.inference.models.ModelInspector
import app.skein.core.inference.models.ModelManager
import app.skein.core.inference.models.PermissionEnforcement
import app.skein.core.inference.models.StoredFile
import app.skein.core.inference.models.StoredModel
import app.skein.core.model.EngineState
import app.skein.core.model.IndexStore
import app.skein.core.model.InferenceEngine
import app.skein.core.model.InferenceException
import app.skein.core.model.ModelId
import app.skein.core.model.ModelRef
import app.skein.core.model.ModelRegistry
import app.skein.core.model.ModelStatus
import app.skein.core.model.Persona
import app.skein.core.model.PersonaId
import app.skein.core.model.Prompt
import app.skein.core.model.PromptMeasurement
import app.skein.core.model.SamplingParams
import app.skein.core.model.VaultRepository
import app.skein.core.rag.prompt.PromptAssemblerImpl
import app.skein.core.rag.retrieval.RetrievalServiceImpl
import app.skein.core.vault.models.ModelRegistryImpl
import app.skein.core.verify.ModelFileRole
import app.skein.edition.createEditionChatBackend
import app.skein.feature.chat.ChatModelChoice
import app.skein.feature.chat.ChatTurnController
import app.skein.feature.chat.SendPipeline
import app.skein.feature.chat.TemporaryChatController
import app.skein.feature.chat.TurnModelSelection
import app.skein.feature.chat.drafts.SessionDraftStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Everything the ask path needs for one open vault, built by [forSession]
 * (or, in tests, this constructor directly) and owned by
 * [app.skein.vault.VaultSession.models].
 *
 * @param engine the [InferenceEngine] `SendPipeline`/`feature.chat` sees —
 *   always a [ManagedInferenceEngine], wrapping either the real
 *   `LlamaCppEngine` ([forSession]) or a `FakeInferenceEngine` (tests).
 * @param engineStatus [ManagedInferenceEngine.status] — the command-bar
 *   chip's and `ModelNotifier`'s only source of truth (never
 *   `:core:inference` directly; see that class's file header for why).
 * @param pushOnSessionUnlocked/pushOnSessionLocking/pushOnSessionLocked the
 *   `LlamaCppEngine`-only session-epoch pushes (skein-1uw's contract).
 *   No-ops by default so a test composition never has to fabricate them.
 */
public class ModelServices(
    public val store: ImmutableModelStore,
    public val registry: ModelRegistry,
    public val manager: ModelManager,
    public val engine: InferenceEngine,
    public val engineStatus: StateFlow<ModelStatus>,
    public val sendPipeline: SendPipeline,
    public val manifestCache: ManifestCache,
    private val pushOnSessionUnlocked: suspend (epoch: Long) -> Unit = { _ -> },
    private val pushOnSessionLocking: suspend (epoch: Long, budgetMillis: Long) -> Unit = { _, _ -> },
    private val pushOnSessionLocked: suspend (epoch: Long) -> Unit = { _ -> },
    /** Runs [ModelManager.adoptOrphans] off the unlock path; cancelled on lock. */
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    public val turns: ChatTurnController? = null,
    public val tempChat: TemporaryChatController? = null,
    public val drafts: SessionDraftStore? = null,
    private val markLockEpoch: (Long) -> Unit = {},
    private val clearEngineState: () -> Unit = {},
    public val imports: ModelImportCoordinator? = null,
    private val registryAuthorized: () -> Boolean = { true },
    public val editionModels: StateFlow<List<ChatModelChoice>> = MutableStateFlow(emptyList()),
    private val preferredEditionModelState: MutableStateFlow<ModelId?> = MutableStateFlow(null),
) {
    /** Optional user-selected default remote model id (Skein Field only; always null in Private Skein). */
    public val preferredEditionModelId: StateFlow<ModelId?> = preferredEditionModelState.asStateFlow()

    /** Updates the session's preferred remote model (or clears it when a local model is chosen). */
    public fun selectPreferredEditionModel(id: ModelId?) {
        preferredEditionModelState.value = id
    }

    private val rescuedState = MutableStateFlow<List<ModelId>>(emptyList())
    private var rescueJob: Job? = null
    private val importLifecycle = Any()
    private var importsRevoked = false

    /**
     * Ids of sealed store directories that [unlocked] registered this session
     * (skein-gg11.18) — the shell bumps its `/models` list and tells the user.
     * Empty until a rescue lands; never cleared within the session.
     */
    public val rescued: StateFlow<List<ModelId>> = rescuedState.asStateFlow()

    /** Synchronous "is this the model currently loaded" read for `/models`' "delete refused while loaded" row. */
    public fun isLoaded(id: ModelId): Boolean {
        val status = engineStatus.value
        return status.modelId == id && status.state != EngineState.UNLOADED && status.state != EngineState.ERROR
    }

    /**
     * Called once, right after [app.skein.vault.VaultBootstrap] publishes
     * the freshly opened session — "at start-up" per skein-1uw's
     * coordinator note: the engine's `authorizedEpoch` starts at `NONE` and
     * refuses everything until this runs.
     */
    public suspend fun unlocked(epoch: Long) {
        if (!canFinishUnlock()) return
        manifestCache.refresh()
        if (!canFinishUnlock()) return
        pushOnSessionUnlocked(epoch)
        val rescue =
            synchronized(importLifecycle) {
                // The push/cache refresh can resume after HIGH, timeout teardown or a newer session.
                // Check and attach under the SAME gate as revocation; a pre-check alone still races.
                if (importsRevoked || !registryAuthorized()) return
                imports?.attach(
                    manager = manager,
                    onRegistered = { if (canFinishUnlock()) manifestCache.refresh() },
                )
                // Authorisation precedes inspection. Keep the expensive orphan scan off the unlock path.
                rescueJob?.cancel()
                scope
                    .launch(start = CoroutineStart.LAZY) {
                        val checkpoint = imports?.adoptionCheckpoint()
                        val adopted =
                            manager
                                .adoptOrphans()
                                .filter {
                                    it.outcome is ImportOutcome.Imported
                                }.map { it.id }
                        if (adopted.isNotEmpty() && canFinishUnlock()) {
                            manifestCache.refresh()
                            if (checkpoint != null) imports?.acknowledgeAdoption(adopted, checkpoint)
                            synchronized(importLifecycle) {
                                if (!importsRevoked && registryAuthorized()) {
                                    rescuedState.value = rescuedState.value + adopted
                                }
                            }
                        }
                    }.also { rescueJob = it }
            }
        // A lock between publication and start cancels this lazy job before it can touch the vault.
        rescue.start()
    }

    private fun canFinishUnlock(): Boolean = synchronized(importLifecycle) { !importsRevoked && registryAuthorized() }

    private fun revokeImports() {
        val rescue =
            synchronized(importLifecycle) {
                importsRevoked = true
                imports?.detach(manager)
                rescueJob.also { rescueJob = null }
            }
        rescue?.cancel()
    }

    /**
     * Revoke admission, then ask the isolated process to terminate. No two-way
     * unload and no wait for the model/load gate belong on the bounded lock path.
     * The final oneway push also runs when the shared observer budget expires.
     */
    public suspend fun onLocking(
        epoch: Long,
        budgetMillis: Long,
    ) {
        revokeImports()
        clearEngineState()
        try {
            pushOnSessionLocking(epoch, budgetMillis)
        } finally {
            withContext(NonCancellable) { pushOnSessionLocked(epoch) }
        }
    }

    /**
     * The backstop `VaultBootstrap.LockHandler.onLocked` calls only when
     * [onLocking] never ran (its tier's shared budget was exhausted before
     * the mutex). Idempotent: [pushOnSessionLocked] itself no-ops on a
     * repeat call (`LlamaCppEngine.onSessionLocked`'s `compareAndSet`).
     */
    public suspend fun onLocked(epoch: Long) {
        revokeImports()
        clearEngineState()
        pushOnSessionLocked(epoch)
    }

    /** App-owned HIGH observer: freeze publication synchronously; no engine or writer wait. */
    public fun freezeTurns(
        epoch: Long,
        budgetMillis: Long,
    ) {
        markLockEpoch(epoch)
        revokeImports()
        clearEngineState()
        turns?.onLockingHigh(epoch, budgetMillis)
        // skein-4v3c: temporary chat clears synchronously on lock and never flushes to disk.
        tempChat?.close()
        // Stop any in-flight ephemeral runs (Compare, Compact, Inline AI) on lock freeze.
        scope.launch { runCatching { sendPipeline.cancelAllEphemeral() } }
    }

    /** Both LOW writers share the manager's remaining deadline, ahead of repository quiescence. */
    public suspend fun flushTurnsAndDrafts(
        epoch: Long,
        budgetMillis: Long,
    ) = coroutineScope {
        val answers = async { turns?.onLockingLow(epoch, budgetMillis) }
        val composer = async { drafts?.onLocking(epoch, budgetMillis) }
        answers.await()
        composer.await()
        Unit
    }

    /** Pure memory teardown even if the Activity is stopped or normal observer dispatch timed out. */
    public fun closeSessionState() {
        revokeImports()
        clearEngineState()
        turns?.close()
        tempChat?.close()
        drafts?.close()
        sendPipeline.clearSessionState()
        markLockEpoch(0L)
        scope.cancel()
    }

    public companion object {
        /**
         * Production wiring — every constructor here is the one named on
         * `bd show skein-whg8` / `skein-1uw` / `skein-cyq`.
         *
         * @param connection the session's own reader connection, drawn from
         *   `DeviceVaultOpener`'s pool exactly like `IndexStoreImpl`'s and
         *   `PersonaServiceImpl`'s (see that file's edit for this bead).
         * @param prefs `context.getSharedPreferences("ui_prefs", MODE_PRIVATE)`
         *   — `ModelRegistryImpl`'s own file header names this exact name.
         * @param sessionEpoch read FRESH per request, by `LlamaCppEngine`
         *   itself — the caller (`VaultServices.forDevice`) supplies
         *   `{ unlockManager.authorizationToken.value?.epoch ?: 0L }`, never
         *   a captured value.
         * @param personaProvider resolves the default Space for legacy unassigned chats and notes.
         * @param personaById resolves an existing chat's owner independently of shell navigation.
         */
        public suspend fun forSession(
            context: Context,
            connection: SQLiteConnection,
            prefs: SharedPreferences,
            sessionEpoch: () -> Long,
            vaultRepository: VaultRepository,
            indexStore: IndexStore,
            personaProvider: suspend () -> Persona?,
            personaById: suspend (PersonaId) -> Persona?,
            config: InferenceConfig = InferenceConfig(),
            isLocking: () -> Boolean = { false },
        ): ModelServices {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val epoch = sessionEpoch()
            val lockEpoch = AtomicLong(0L)
            val unlockedEpoch = { sessionEpoch().takeIf { it != 0L } }
            val lockingEpoch = { lockEpoch.get().takeIf { it == epoch && isLocking() } }
            val registryAuthorized = { sessionEpoch() == epoch && !isLocking() && lockEpoch.get() != epoch }
            val imports = ModelImportCoordinator.forApplication(context)
            val store = imports.store
            val registry = ModelRegistryImpl(connection = connection, prefs = prefs)
            rehydrate(store, registry)

            val manifestCache = ManifestCache(registry)
            manifestCache.refresh()

            val connector = AndroidServiceConnector(context)
            val pins = StoreModelPinSource(store = store, manifests = manifestCache::get)
            val llamaCppEngine =
                LlamaCppEngine(
                    connector = connector,
                    pins = pins,
                    spillDir = context.cacheDir,
                    sessionEpoch = sessionEpoch,
                    config = config,
                )
            val managed =
                ManagedInferenceEngine(
                    delegate = llamaCppEngine,
                    defaultModel = { defaultModelOf(registry) },
                )

            val manager =
                ModelManager(
                    registry = registry,
                    store = store,
                    modelInspector = ModelInspector { binding -> llamaCppEngine.inspect(binding) },
                    pickedFileReader = ContentResolverPickedFileReader(context.contentResolver),
                    // No bundled default model ships yet (assets/models/ is
                    // empty) — every lookup degrades to "no such asset"
                    // rather than throwing, so `ImportSource.Bundled` is
                    // simply unreachable until a default model ships.
                    bundledSource =
                        ModelBytesSource { file ->
                            try {
                                context.assets.open("$BUNDLED_ASSET_DIR/${file.file}")
                            } catch (e: IOException) {
                                null
                            }
                        },
                    freeBytes = { context.filesDir.usableSpace },
                    isLoaded = { id ->
                        val status = managed.status.value
                        status.modelId == id &&
                            status.state != EngineState.UNLOADED &&
                            status.state != EngineState.ERROR
                    },
                    config = config,
                    canUseRegistry = registryAuthorized,
                )

            val editionBackend = createEditionChatBackend(context)
            val activeRemoteRef = AtomicReference<ModelRef.Remote?>(null)
            val preferredEditionModel = MutableStateFlow<ModelId?>(null)
            val pipelineEngine: InferenceEngine =
                if (editionBackend == null) {
                    managed
                } else {
                    RoutingInferenceEngine(local = managed, remote = editionBackend.remoteEngine)
                }
            val routingTokenCounter =
                if (editionBackend == null) {
                    llamaCppEngine
                } else {
                    TokenCounter { text ->
                        if (activeRemoteRef.get() != null) {
                            editionBackend.countRemoteTokens(text)
                        } else {
                            llamaCppEngine.count(text)
                        }
                    }
                }
            val contextBudget = ContextBudget(tokenCounter = routingTokenCounter, config = config)
            val localCountTokens = syncCountTokens(contextBudget)
            val countTokensFn: (String) -> Int =
                if (editionBackend == null) {
                    localCountTokens
                } else {
                    { text ->
                        if (activeRemoteRef.get() != null) {
                            editionBackend.countRemoteTokens(text)
                        } else {
                            localCountTokens(text)
                        }
                    }
                }
            val measurePromptFn: suspend (Prompt, SamplingParams) -> PromptMeasurement =
                if (editionBackend == null) {
                    llamaCppEngine::measurePrompt
                } else {
                    { prompt, params ->
                        val remote = activeRemoteRef.get()
                        if (remote != null) {
                            editionBackend.measureRemotePrompt(remote, prompt, params)
                        } else {
                            llamaCppEngine.measurePrompt(prompt, params)
                        }
                    }
                }
            val retrievalService =
                RetrievalServiceImpl(
                    index = indexStore,
                    repository = vaultRepository,
                    embedder = null,
                    legacyPersonaId = personaProvider()?.id,
                )
            val promptAssembler = PromptAssemblerImpl()

            val sendPipeline =
                SendPipeline(
                    vaultRepository = vaultRepository,
                    retrievalService = retrievalService,
                    promptAssembler = promptAssembler,
                    engine = pipelineEngine,
                    personaProvider = personaProvider,
                    budgetFor = contextBudget::computeBudget,
                    countTokens = countTokensFn,
                    samplingParams = { SamplingParams() },
                    measurePrompt = measurePromptFn,
                    personaById = personaById,
                    selectModelForChat = { persona, chatModelId ->
                        if (chatModelId != null) {
                            // Explicit per-chat model pin: never cross local/remote or silently fall back.
                            val explicitRemote = editionBackend?.resolveRemoteModel(chatModelId)
                            if (explicitRemote != null) {
                                TurnModelSelection(explicitRemote.id) {
                                    pipelineEngine.load(explicitRemote).getOrThrow()
                                    activeRemoteRef.set(explicitRemote)
                                    contextBudget.useModel(explicitRemote)
                                }
                            } else if (editionBackend != null && chatModelId.startsWith(REMOTE_MODEL_ID_PREFIX)) {
                                throw InferenceException.ModelChanged()
                            } else {
                                val explicitLocal =
                                    registry.get(chatModelId)?.model
                                        ?: throw InferenceException.ModelChanged()
                                TurnModelSelection(explicitLocal.id) {
                                    managed.prepareForTurn(explicitLocal)
                                    pipelineEngine.load(ModelRef.LocalFile(explicitLocal)).getOrThrow()
                                    activeRemoteRef.set(null)
                                    contextBudget.useModel(explicitLocal)
                                }
                            }
                        } else {
                            val preferredRemote =
                                preferredEditionModel.value?.let { editionBackend?.resolveRemoteModel(it) }
                            if (preferredRemote != null) {
                                TurnModelSelection(preferredRemote.id) {
                                    pipelineEngine.load(preferredRemote).getOrThrow()
                                    activeRemoteRef.set(preferredRemote)
                                    contextBudget.useModel(preferredRemote)
                                }
                            } else {
                                val localId =
                                    persona?.defaultModel?.takeIf { registry.get(it) != null }
                                        ?: registry.default()
                                val selectedLocal = localId?.let { registry.get(it)?.model }
                                if (selectedLocal != null) {
                                    TurnModelSelection(selectedLocal.id) {
                                        managed.prepareForTurn(selectedLocal)
                                        pipelineEngine.load(ModelRef.LocalFile(selectedLocal)).getOrThrow()
                                        activeRemoteRef.set(null)
                                        contextBudget.useModel(selectedLocal)
                                    }
                                } else {
                                    val fallbackRemote =
                                        editionBackend?.defaultRemoteModel()
                                            ?: throw InferenceException.ModelNotLoaded()
                                    TurnModelSelection(fallbackRemote.id) {
                                        pipelineEngine.load(fallbackRemote).getOrThrow()
                                        activeRemoteRef.set(fallbackRemote)
                                        contextBudget.useModel(fallbackRemote)
                                    }
                                }
                            }
                        }
                    },
                    indexStore = indexStore,
                )

            val drafts = SessionDraftStore(vaultRepository, epoch, unlockedEpoch, lockingEpoch, scope)
            val tempChat = TemporaryChatController(sendPipeline, scope)
            val turns =
                ChatTurnController(
                    repository = vaultRepository,
                    pipeline = sendPipeline,
                    epoch = epoch,
                    unlockedEpoch = unlockedEpoch,
                    lockingEpoch = lockingEpoch,
                    scope = scope,
                    awaitEngineIdle = {
                        while (true) {
                            val remoteBusy = editionBackend?.isBusy() == true
                            val localBusy =
                                try {
                                    llamaCppEngine.engineStatus().state in setOf("generating", "loading", "verifying")
                                } catch (_: InferenceException.ModelNotLoaded) {
                                    false
                                } catch (_: InferenceException.ServiceDied) {
                                    false
                                }
                            if (!remoteBusy && !localBusy) break
                            delay(20L)
                        }
                    },
                    commitDraft = { key, version, append -> drafts.commitSend(key, version, append) },
                )
            return ModelServices(
                store = store,
                registry = registry,
                manager = manager,
                engine = managed,
                engineStatus = managed.status,
                sendPipeline = sendPipeline,
                manifestCache = manifestCache,
                pushOnSessionUnlocked = llamaCppEngine::onSessionUnlocked,
                pushOnSessionLocking = llamaCppEngine::onSessionLocking,
                pushOnSessionLocked = llamaCppEngine::onSessionLocked,
                scope = scope,
                turns = turns,
                tempChat = tempChat,
                drafts = drafts,
                markLockEpoch = lockEpoch::set,
                clearEngineState = {
                    activeRemoteRef.set(null)
                    preferredEditionModel.value = null
                    editionBackend?.close()
                    managed.closeSession()
                },
                imports = imports,
                registryAuthorized = registryAuthorized,
                editionModels = editionBackend?.extraModels ?: MutableStateFlow(emptyList()),
                preferredEditionModelState = preferredEditionModel,
            )
        }

        /** `ModelId?` of the registry's current default, resolved to its full [app.skein.core.model.Model]. */
        private suspend fun defaultModelOf(registry: ModelRegistry) =
            registry.default()?.let { registry.get(it)?.model }

        /**
         * See file header. Reconstructs one [StoredModel] per row — MAIN
         * file only, matching [ManifestCache]'s own limit (no import path
         * this bead builds ever attaches a companion). A row whose file no
         * longer exists on disk is skipped rather than failing the whole
         * session open — `ModelManager.reconcilePaths` (skein-cyq) is the
         * sanctioned repair path for that case, not this constructor.
         */
        private suspend fun rehydrate(
            store: ImmutableModelStore,
            registry: ModelRegistry,
        ) {
            for (record in registry.list()) {
                val model = record.model
                val mainPath = File(model.path)
                if (!mainPath.isFile) continue
                store.register(
                    StoredModel(
                        id = model.id,
                        directory = mainPath.parentFile ?: continue,
                        files =
                            mapOf(
                                ModelFileRole.MAIN to
                                    StoredFile(
                                        role = ModelFileRole.MAIN,
                                        path = mainPath,
                                        sha256 = model.sha256,
                                        blake3 = record.blake3 ?: "",
                                        sizeBytes = model.sizeBytes,
                                    ),
                            ),
                        permissionEnforcement = PermissionEnforcement.POSIX,
                    ),
                )
            }
        }

        private const val MODELS_DIR_NAME = "models"
        private const val BUNDLED_ASSET_DIR = "models"
        private const val REMOTE_MODEL_ID_PREFIX = "mac:"
    }
}

/**
 * Bridges `ContextBudget.countTokens` (suspend) to `SendPipeline.countTokens`
 * (sync — `PromptAssembler.assemble`'s locked, synchronous contract). Rung
 * chosen, per skein-whg8's own "pre-warmed cache or a bounded blocking call"
 * instruction: a bounded blocking call. [ContextBudget] already memoizes by
 * content hash, so every history turn after its first counting in a
 * conversation is a cache hit and never blocks; only genuinely new text pays
 * the round trip. On a timeout (the isolated-service Binder call taking
 * longer than [timeoutMillis] — a cold `:inference` process start, say) this
 * falls back to a coarse characters/4 estimate rather than hanging
 * indefinitely — an estimate is the wrong token count for one turn's budget
 * math, never a crash or a frozen composer. Tested in `CountTokensBridgeTest`
 * (both the fast path and the timeout fallback).
 */
public fun syncCountTokens(
    contextBudget: ContextBudget,
    timeoutMillis: Long = COUNT_TOKENS_TIMEOUT_MILLIS,
): (String) -> Int =
    { text ->
        runBlocking {
            withTimeoutOrNull(timeoutMillis) { contextBudget.countTokens(text) } ?: estimateTokens(text)
        }
    }

/** Coarse fallback only reached on a [syncCountTokens] timeout. */
internal fun estimateTokens(text: String): Int = if (text.isEmpty()) 0 else (text.length / CHARS_PER_TOKEN_ESTIMATE) + 1

public const val COUNT_TOKENS_TIMEOUT_MILLIS: Long = 3_000L
private const val CHARS_PER_TOKEN_ESTIMATE = 4
