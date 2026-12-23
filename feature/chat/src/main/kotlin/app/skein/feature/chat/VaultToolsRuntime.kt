package app.skein.feature.chat

import app.skein.core.agent.tools.AuthorizationToken
import app.skein.core.agent.tools.DocId
import app.skein.core.agent.tools.DocKind
import app.skein.core.agent.tools.Hit
import app.skein.core.agent.tools.Locator
import app.skein.core.agent.tools.Note
import app.skein.core.agent.tools.NoteDraft
import app.skein.core.agent.tools.PatchOp
import app.skein.core.agent.tools.Persona
import app.skein.core.agent.tools.PersonaId
import app.skein.core.agent.tools.RevisionHash
import app.skein.core.agent.tools.SearchFilters
import app.skein.core.agent.tools.SourceKind
import app.skein.core.agent.tools.Tag
import app.skein.core.agent.tools.ToolResult
import app.skein.core.agent.tools.VaultToolError
import app.skein.core.agent.tools.VaultTools
import app.skein.core.agent.tools.VaultWriter
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.EdgeKind
import app.skein.core.model.FrontmatterKeys
import app.skein.core.model.IndexStore
import app.skein.core.model.NewDocument
import app.skein.core.model.RecallSource
import app.skein.core.model.RetrievalService
import app.skein.core.model.TimelineFilter
import app.skein.core.model.VaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.util.UUID

/**
 * Checks whether a document's [docPersonaId] belongs to [allowedSpaceId], treating
 * legacy/unassigned documents (`personaId == null`) as belonging to [defaultSpaceId]
 * when [allowedSpaceId] is the default Space — and NEVER matching a different Space.
 */
public fun belongsToSpace(
    docPersonaId: String?,
    allowedSpaceId: String?,
    defaultSpaceId: String? = null,
): Boolean =
    when {
        docPersonaId == allowedSpaceId -> true
        defaultSpaceId != null && allowedSpaceId == defaultSpaceId && docPersonaId == null -> true
        defaultSpaceId != null && allowedSpaceId == null && docPersonaId == defaultSpaceId -> true
        else -> false
    }

/**
 * Space-scoped runtime implementation of `:core:agent`'s [VaultTools] contract
 * over [VaultRepository], [RetrievalService], and optional [IndexStore].
 *
 * Security invariants:
 * - Every read, search, link, tag, write, and patch call is strictly scoped to
 *   [allowedSpaceId] (with default-Space equivalence for unassigned notes via
 *   [defaultSpaceId]) and restricted to [DocumentKind.NOTE] so an agent turn can
 *   never read another Space or encrypted `CHAT` transcripts / `ATTACHMENT` rows.
 * - Every mutating call requires a non-expired [AuthorizationToken] minted from
 *   an explicit user gesture and protects immutable `id` / `source` frontmatter.
 * - Error messages use fixed product copy only (never raw exception text or note titles).
 */
public class VaultToolsRuntime(
    private val repository: VaultRepository,
    private val retrievalService: RetrievalService,
    private val allowedSpaceId: String?,
    private val indexStore: IndexStore? = null,
    private val defaultSpaceId: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : VaultTools {
    private fun matchesSpace(docPersonaId: String?): Boolean =
        belongsToSpace(docPersonaId, allowedSpaceId, defaultSpaceId)

    private fun timelinePersonaFilter(): String? =
        if (defaultSpaceId != null && (allowedSpaceId == defaultSpaceId || allowedSpaceId == null)) {
            null
        } else {
            allowedSpaceId
        }

    private suspend fun listAllNotesInSpace(limit: Int): List<Document> {
        val filterId = timelinePersonaFilter()
        // When querying with null SQL filter (default Space or unassigned), fetch a larger window
        // before post-filtering so notes in other Spaces cannot starve this Space's results.
        val sqlLimit = if (filterId == null) maxOf(limit * 4, SPACE_SCAN_MIN_LIMIT) else limit
        return repository
            .observeTimeline(
                TimelineFilter(personaId = filterId, kinds = setOf(DocumentKind.NOTE)),
                limit = sqlLimit,
            ).first()
            .filter { it.kind == DocumentKind.NOTE && matchesSpace(it.personaId) }
            .take(limit)
    }

    public fun mintUserGestureToken(
        label: String,
        ttlMillis: Long = DEFAULT_TOKEN_TTL_MILLIS,
    ): AuthorizationToken =
        AuthorizationToken(
            gestureId = UUID.randomUUID().toString(),
            label = label,
            notAfterMillis = clock() + ttlMillis,
        )

    private fun checkAuth(token: AuthorizationToken): VaultToolError.Unauthorized? {
        if (token.gestureId.isBlank() || token.label.isBlank()) {
            return VaultToolError.Unauthorized("Authorization token is missing gesture identity.")
        }
        if (token.notAfterMillis < clock()) {
            return VaultToolError.Unauthorized("Authorization token has expired.")
        }
        return null
    }

    override suspend fun readNote(id: DocId): ToolResult<Note> =
        safeToolCall {
            val doc =
                repository.getDocument(id.value)
                    ?: return@safeToolCall ToolResult.Err(VaultToolError.NotFound(id, "Note not found."))
            if (doc.kind != DocumentKind.NOTE || !matchesSpace(doc.personaId)) {
                return@safeToolCall ToolResult.Err(VaultToolError.NotFound(id, "Note not found in active Space."))
            }
            ToolResult.Ok(doc.toAgentNote())
        }

    /** Convenience lookup by trimmed title strictly within [allowedSpaceId]. */
    public suspend fun readNoteByTitle(title: String): ToolResult<Note> =
        safeToolCall {
            val doc =
                findNoteInSpace(repository, allowedSpaceId, title, defaultSpaceId)
                    ?: return@safeToolCall ToolResult.Err(
                        VaultToolError.NotFound(DocId("missing"), "Note not found in active Space."),
                    )
            ToolResult.Ok(doc.toAgentNote())
        }

    /** Lists notes strictly within [allowedSpaceId], newest first. */
    public suspend fun listNotesInSpace(limit: Int = MAX_LIST_LIMIT): ToolResult<List<Note>> =
        safeToolCall {
            val bounded = limit.coerceIn(1, MAX_LIST_LIMIT)
            val docs = listAllNotesInSpace(bounded)
            ToolResult.Ok(docs.map { it.toAgentNote() })
        }

    override suspend fun writeNote(
        draft: NoteDraft,
        token: AuthorizationToken,
    ): ToolResult<VaultWriter.WriteResult> =
        safeToolCall {
            checkAuth(token)?.let { return@safeToolCall ToolResult.Err(it) }
            val trimmedTitle = draft.title.trim()
            if (trimmedTitle.isEmpty()) {
                return@safeToolCall ToolResult.Err(VaultToolError.InvalidInput("title", "Title cannot be blank."))
            }
            if (draft.kind != DocKind.NOTE) {
                return@safeToolCall ToolResult.Err(
                    VaultToolError.InvalidInput("kind", "Only note documents can be written."),
                )
            }
            if (draft.personaId?.value != null && !matchesSpace(draft.personaId?.value)) {
                return@safeToolCall ToolResult.Err(
                    VaultToolError.Unauthorized("Cannot write outside the active Space."),
                )
            }
            var result: ToolResult<VaultWriter.WriteResult> =
                ToolResult.Err(VaultToolError.StorageFailure("Write transaction did not complete."))
            repository.transaction {
                val targetId = draft.id?.value
                if (targetId == null) {
                    val sanitizedFm = sanitizeNewFrontmatter(draft.frontmatter)
                    val created =
                        repository.createDocument(
                            NewDocument(
                                kind = DocumentKind.NOTE,
                                title = trimmedTitle,
                                bodyMd = draft.bodyMd,
                                personaId = allowedSpaceId,
                                frontmatter = sanitizedFm,
                            ),
                        )
                    result =
                        ToolResult.Ok(
                            VaultWriter.WriteResult(
                                id = DocId(created.id),
                                revisionHash = RevisionHash(created.contentHash ?: revisionOf(created)),
                                wasNoOp = false,
                            ),
                        )
                } else {
                    val existing = repository.getDocument(targetId)
                    if (existing == null || existing.kind != DocumentKind.NOTE || !matchesSpace(existing.personaId)) {
                        result = ToolResult.Err(VaultToolError.NotFound(DocId(targetId), "Note not found."))
                        return@transaction
                    }
                    val mergedFm = mergeFrontmatterPreservingProtected(existing, draft.frontmatter)
                    val bodyChanged = existing.bodyMd.orEmpty() != draft.bodyMd
                    val titleChanged = existing.title.trim() != trimmedTitle
                    val fmChanged = draft.frontmatter.isNotEmpty() && mergedFm != existing.frontmatter
                    if (!bodyChanged && !titleChanged && !fmChanged) {
                        result =
                            ToolResult.Ok(
                                VaultWriter.WriteResult(
                                    id = DocId(existing.id),
                                    revisionHash = RevisionHash(existing.contentHash ?: revisionOf(existing)),
                                    wasNoOp = true,
                                ),
                            )
                        return@transaction
                    }
                    var updated = existing
                    if (titleChanged) {
                        repository.renameDocument(existing.id, trimmedTitle)
                    }
                    if (fmChanged) {
                        repository.updateFrontmatter(existing.id, mergedFm)
                    }
                    if (bodyChanged) {
                        updated = repository.replaceBody(existing.id, draft.bodyMd)
                    } else {
                        updated = repository.getDocument(existing.id) ?: updated
                    }
                    result =
                        ToolResult.Ok(
                            VaultWriter.WriteResult(
                                id = DocId(updated.id),
                                revisionHash = RevisionHash(updated.contentHash ?: revisionOf(updated)),
                                wasNoOp = false,
                            ),
                        )
                }
            }
            result
        }

    override suspend fun patchNote(
        id: DocId,
        ops: List<PatchOp>,
        token: AuthorizationToken,
    ): ToolResult<VaultWriter.WriteResult> =
        safeToolCall {
            checkAuth(token)?.let { return@safeToolCall ToolResult.Err(it) }
            if (ops.isEmpty()) {
                return@safeToolCall ToolResult.Err(VaultToolError.InvalidInput("ops", "Patch op list is empty."))
            }
            val baseRev = ops.first().baseRevision
            if (ops.any { it.baseRevision != baseRev }) {
                return@safeToolCall ToolResult.Err(
                    VaultToolError.InvalidInput("ops", "All ops must share the same baseRevision."),
                )
            }
            var result: ToolResult<VaultWriter.WriteResult> =
                ToolResult.Err(VaultToolError.StorageFailure("Patch transaction did not complete."))
            repository.transaction {
                val existing = repository.getDocument(id.value)
                if (existing == null || existing.kind != DocumentKind.NOTE || !matchesSpace(existing.personaId)) {
                    result = ToolResult.Err(VaultToolError.NotFound(id, "Note not found."))
                    return@transaction
                }
                val currentRev = RevisionHash(existing.contentHash ?: revisionOf(existing))
                if (currentRev != baseRev) {
                    result =
                        ToolResult.Err(
                            VaultToolError.RevisionConflict(
                                docId = id,
                                expected = baseRev,
                                actual = currentRev,
                                message = "Note changed before patch could be applied.",
                            ),
                        )
                    return@transaction
                }
                val originalBytes = existing.bodyMd.orEmpty().toByteArray(Charsets.UTF_8)
                val bodyOps = ops.withIndex().filter { it.value !is PatchOp.FrontmatterMerge }
                val fmOps = ops.filterIsInstance<PatchOp.FrontmatterMerge>()

                // Validate all body locators up front against the original byte buffer,
                // including UTF-8 character boundaries and overlap checks.
                for (indexed in bodyOps) {
                    val op = indexed.value
                    val (start, end) =
                        when (op) {
                            is PatchOp.Replace -> op.locator.byteStart to op.locator.byteEnd
                            is PatchOp.Insert -> {
                                if (op.locator.byteEnd != op.locator.byteStart) {
                                    result =
                                        ToolResult.Err(
                                            VaultToolError.InvalidInput(
                                                "locator",
                                                "Insert locator must have byteStart == byteEnd.",
                                            ),
                                        )
                                    return@transaction
                                }
                                op.locator.byteStart to op.locator.byteStart
                            }
                            is PatchOp.Delete -> op.locator.byteStart to op.locator.byteEnd
                            is PatchOp.FrontmatterMerge -> continue
                        }
                    if (start < 0 || end < start || end > originalBytes.size) {
                        result =
                            ToolResult.Err(
                                VaultToolError.InvalidInput("locator", "Patch locator out of bounds."),
                            )
                        return@transaction
                    }
                    if (!isUtf8CharBoundary(originalBytes, start) || !isUtf8CharBoundary(originalBytes, end)) {
                        result =
                            ToolResult.Err(
                                VaultToolError.InvalidInput("locator", "Patch locator splits a UTF-8 character."),
                            )
                        return@transaction
                    }
                }

                // Sort descending by byteStart; at identical offsets, apply later indices first
                // so earlier insertions end up before later insertions ("ops apply in order"),
                // and put non-empty spans before zero-width inserts at the same start to detect overlap.
                val sortedBodyOps =
                    bodyOps.sortedWith(
                        compareByDescending<IndexedValue<PatchOp>> { opStart(it.value) }
                            .thenByDescending { opEnd(it.value) }
                            .thenByDescending { it.index },
                    )
                var workingBytes = originalBytes
                var lastStart = Int.MAX_VALUE
                for (indexed in sortedBodyOps) {
                    val op = indexed.value
                    val (start, end, replacement) =
                        when (op) {
                            is PatchOp.Replace ->
                                Triple(
                                    op.locator.byteStart,
                                    op.locator.byteEnd,
                                    op.replacement.toByteArray(Charsets.UTF_8),
                                )
                            is PatchOp.Insert ->
                                Triple(
                                    op.locator.byteStart,
                                    op.locator.byteStart,
                                    op.text.toByteArray(Charsets.UTF_8),
                                )
                            is PatchOp.Delete ->
                                Triple(op.locator.byteStart, op.locator.byteEnd, ByteArray(0))
                            is PatchOp.FrontmatterMerge -> continue
                        }
                    if (end > lastStart) {
                        result =
                            ToolResult.Err(
                                VaultToolError.InvalidInput("locator", "Overlapping patch locators."),
                            )
                        return@transaction
                    }
                    lastStart = start
                    workingBytes =
                        workingBytes.copyOfRange(0, start) +
                        replacement +
                        workingBytes.copyOfRange(end, workingBytes.size)
                }
                var updated = existing
                if (bodyOps.isNotEmpty()) {
                    updated = repository.replaceBody(existing.id, workingBytes.toString(Charsets.UTF_8))
                }
                if (fmOps.isNotEmpty()) {
                    val merged = updated.frontmatter.toMutableMap()
                    for (fm in fmOps) {
                        for ((k, v) in fm.fields) {
                            if (k in PROTECTED_FRONTMATTER_KEYS) continue
                            if (v == null) merged.remove(k) else merged[k] = v.toJsonElement()
                        }
                    }
                    repository.updateFrontmatter(existing.id, JsonObject(merged))
                    updated = repository.getDocument(existing.id) ?: updated
                }
                result =
                    ToolResult.Ok(
                        VaultWriter.WriteResult(
                            id = DocId(updated.id),
                            revisionHash = RevisionHash(updated.contentHash ?: revisionOf(updated)),
                            wasNoOp = false,
                        ),
                    )
            }
            result
        }

    override suspend fun search(
        query: String,
        k: Int,
        filters: SearchFilters,
    ): ToolResult<List<Hit>> =
        safeToolCall {
            val cleaned = query.trim()
            if (cleaned.isEmpty()) return@safeToolCall ToolResult.Ok(emptyList())
            if (filters.personaId != null && !matchesSpace(filters.personaId?.value)) {
                return@safeToolCall ToolResult.Ok(emptyList())
            }
            val boundedK = k.coerceIn(1, MAX_SEARCH_K)
            val retrieved = retrievalService.retrieveContext(cleaned, boundedK, allowedSpaceId)
            val requiredTags =
                filters.tags
                    .map {
                        it.value
                            .trim()
                            .removePrefix("#")
                            .lowercase()
                    }.filter { it.isNotEmpty() }
            val hits =
                retrieved.mapNotNull { item ->
                    val doc = repository.getDocument(item.docId) ?: return@mapNotNull null
                    if (doc.kind != DocumentKind.NOTE || !matchesSpace(doc.personaId)) return@mapNotNull null
                    if (filters.kinds.isNotEmpty() && doc.kind.toAgentKind() !in filters.kinds) {
                        return@mapNotNull null
                    }
                    val since = filters.updatedSinceMillis
                    if (since != null && doc.updatedAt < since) return@mapNotNull null
                    if (requiredTags.isNotEmpty() && requiredTags.any { tag -> !documentHasTag(doc, tag) }) {
                        return@mapNotNull null
                    }
                    Hit(
                        documentId = DocId(item.docId),
                        revisionHash = RevisionHash(item.revisionHash ?: doc.contentHash.orEmpty()),
                        documentTitle = doc.title,
                        locator =
                            Locator(
                                byteStart = item.locator?.byteStart ?: 0,
                                byteEnd = item.locator?.byteEnd ?: item.text.toByteArray(Charsets.UTF_8).size,
                            ),
                        excerpt = item.text,
                        score = item.score,
                        sourceKind =
                            when {
                                RecallSource.VECTOR in item.recalledBy -> SourceKind.VECTOR
                                RecallSource.GRAPH in item.recalledBy -> SourceKind.GRAPH
                                else -> SourceKind.LEXICAL
                            },
                    )
                }
            ToolResult.Ok(hits)
        }

    override suspend fun resolveWikilink(
        text: String,
        contextId: DocId?,
        strict: Boolean,
    ): ToolResult<DocId?> =
        safeToolCall {
            val targetTitle = text.substringBefore('|').substringBefore('#').trim()
            val found = findNoteInSpace(repository, allowedSpaceId, targetTitle, defaultSpaceId)
            when {
                found != null -> ToolResult.Ok(DocId(found.id))
                strict -> ToolResult.Err(VaultToolError.UnresolvedLink(text, "Wikilink target not found."))
                else -> ToolResult.Ok(null)
            }
        }

    override suspend fun listBacklinks(id: DocId): ToolResult<List<DocId>> =
        safeToolCall {
            val target = repository.getDocument(id.value)
            if (target == null || target.kind != DocumentKind.NOTE || !matchesSpace(target.personaId)) {
                return@safeToolCall ToolResult.Err(VaultToolError.NotFound(id, "Note not found in active Space."))
            }
            val backlinks =
                if (indexStore != null) {
                    val edges = indexStore.edgesTo(id.value, EdgeKind.WIKILINK)
                    val out = mutableListOf<DocId>()
                    for (edge in edges) {
                        val src = repository.getDocument(edge.srcId)
                        if (src != null && src.kind == DocumentKind.NOTE && matchesSpace(src.personaId)) {
                            out += DocId(src.id)
                        }
                    }
                    out.distinct()
                } else {
                    val needle = "[[${target.title.trim()}"
                    listAllNotesInSpace(SPACE_SCAN_MIN_LIMIT)
                        .filter {
                            it.id != target.id &&
                                it.bodyMd.orEmpty().contains(needle, ignoreCase = true)
                        }.map { DocId(it.id) }
                }
            ToolResult.Ok(backlinks)
        }

    override suspend fun listByTag(tag: Tag): ToolResult<List<DocId>> =
        safeToolCall {
            val normalized =
                tag.value
                    .trim()
                    .removePrefix("#")
                    .lowercase()
            if (normalized.isEmpty()) return@safeToolCall ToolResult.Ok(emptyList())
            val docs =
                listAllNotesInSpace(SPACE_SCAN_MIN_LIMIT)
                    .filter { doc -> documentHasTag(doc, normalized) }
                    .map { DocId(it.id) }
            ToolResult.Ok(docs)
        }

    override suspend fun enumeratePersona(id: PersonaId): ToolResult<Persona> =
        ToolResult.Err(VaultToolError.Unauthorized("Persona enumeration is restricted outside Settings."))

    private suspend inline fun <T> safeToolCall(block: suspend () -> ToolResult<T>): ToolResult<T> =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            // Fixed copy only; never leak exception details or document identifiers into UI or prompts.
            ToolResult.Err(VaultToolError.StorageFailure("Storage error while running vault tool.", e))
        }

    private fun isUtf8CharBoundary(
        bytes: ByteArray,
        offset: Int,
    ): Boolean = offset == 0 || offset == bytes.size || (bytes[offset].toInt() and 0xC0) != 0x80

    private fun opStart(op: PatchOp): Int =
        when (op) {
            is PatchOp.Replace -> op.locator.byteStart
            is PatchOp.Insert -> op.locator.byteStart
            is PatchOp.Delete -> op.locator.byteStart
            is PatchOp.FrontmatterMerge -> 0
        }

    private fun opEnd(op: PatchOp): Int =
        when (op) {
            is PatchOp.Replace -> op.locator.byteEnd
            is PatchOp.Insert -> op.locator.byteStart
            is PatchOp.Delete -> op.locator.byteEnd
            is PatchOp.FrontmatterMerge -> 0
        }

    private fun sanitizeNewFrontmatter(fields: Map<String, Any?>): JsonObject =
        JsonObject(
            fields
                .filterKeys { it !in PROTECTED_FRONTMATTER_KEYS }
                .entries
                .associate { (k, v) -> k to v.toJsonElement() },
        )

    private fun mergeFrontmatterPreservingProtected(
        existing: Document,
        incoming: Map<String, Any?>,
    ): JsonObject {
        if (incoming.isEmpty()) return existing.frontmatter
        val merged = existing.frontmatter.toMutableMap()
        for ((k, v) in incoming) {
            if (k in PROTECTED_FRONTMATTER_KEYS) continue
            if (v == null) merged.remove(k) else merged[k] = v.toJsonElement()
        }
        return JsonObject(merged)
    }

    private fun Document.toAgentNote(): Note =
        Note(
            id = DocId(id),
            kind = kind.toAgentKind(),
            title = title,
            bodyMd = bodyMd.orEmpty(),
            frontmatter = frontmatter.toPlainMap(),
            revisionHash = RevisionHash(contentHash ?: revisionOf(this)),
            createdAtMillis = createdAt,
            updatedAtMillis = updatedAt,
            personaId = personaId?.let(::PersonaId),
        )

    private fun revisionOf(doc: Document): String = "${doc.id}:${doc.updatedAt}:${doc.bodyMd.orEmpty().hashCode()}"

    private fun documentHasTag(
        doc: Document,
        normalizedTag: String,
    ): Boolean {
        if (hasTagInFrontmatter(doc, normalizedTag)) return true
        val body = doc.bodyMd.orEmpty()
        if (!body.contains('#')) return false
        val pattern =
            Regex("""(?:^|\s)#${Regex.escape(normalizedTag)}(?=$|[\s.,;:!?()\[\]{}"'])""", RegexOption.IGNORE_CASE)
        return pattern.containsMatchIn(body)
    }

    private fun hasTagInFrontmatter(
        doc: Document,
        tag: String,
    ): Boolean {
        val raw = doc.frontmatter["tags"] ?: return false
        return when (raw) {
            is JsonArray ->
                raw.any {
                    (it as? JsonPrimitive)
                        ?.contentOrNull
                        ?.trim()
                        ?.removePrefix("#")
                        ?.lowercase() == tag
                }
            is JsonPrimitive ->
                raw.contentOrNull
                    ?.split(',')
                    ?.any { it.trim().removePrefix("#").lowercase() == tag } == true
            else -> false
        }
    }

    private fun DocumentKind.toAgentKind(): DocKind =
        when (this) {
            DocumentKind.NOTE -> DocKind.NOTE
            DocumentKind.CHAT -> DocKind.CHAT
            DocumentKind.ATTACHMENT -> DocKind.ATTACHMENT
            DocumentKind.AIOUT -> DocKind.AIOUT
        }

    private fun JsonObject.toPlainMap(): Map<String, Any?> = entries.associate { (k, v) -> k to v.toPlainValue() }

    private fun JsonElement.toPlainValue(): Any? =
        when (this) {
            is JsonNull -> null
            is JsonPrimitive ->
                if (isString) content else booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
            is JsonArray -> map { it.toPlainValue() }
            is JsonObject -> toPlainMap()
        }

    private fun Any?.toJsonElement(): JsonElement =
        when (this) {
            null -> JsonNull
            is Boolean -> JsonPrimitive(this)
            is Number -> JsonPrimitive(this)
            is String -> JsonPrimitive(this)
            is Iterable<*> -> JsonArray(map { it.toJsonElement() })
            is Map<*, *> ->
                JsonObject(entries.associate { (k, v) -> k.toString() to v.toJsonElement() })
            else -> JsonPrimitive(toString())
        }

    private companion object {
        const val DEFAULT_TOKEN_TTL_MILLIS = 60_000L
        const val MAX_LIST_LIMIT = 100
        const val MAX_SEARCH_K = 12
        const val SPACE_SCAN_MIN_LIMIT = 200
        val PROTECTED_FRONTMATTER_KEYS = setOf(FrontmatterKeys.ID, FrontmatterKeys.SOURCE)
    }
}
