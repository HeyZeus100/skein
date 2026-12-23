package app.skein.feature.chat

import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.ModelId
import app.skein.core.model.VaultRepository
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Per-chat thread metadata stored inside the chat document's encrypted frontmatter:
 * pinned/archived state for sidebar organization and an optional per-chat model choice.
 * Preserves all unrelated frontmatter keys across concurrent updates.
 */
public object ChatThreadMetadata {
    public const val PINNED_KEY: String = "skein_pinned"
    public const val ARCHIVED_KEY: String = "skein_archived"
    public const val MODEL_ID_KEY: String = "skein_model_id"

    public fun isPinned(document: Document): Boolean =
        (document.frontmatter[PINNED_KEY] as? JsonPrimitive)?.booleanOrNull ?: false

    public fun isArchived(document: Document): Boolean =
        (document.frontmatter[ARCHIVED_KEY] as? JsonPrimitive)?.booleanOrNull ?: false

    public fun modelId(document: Document): ModelId? =
        (document.frontmatter[MODEL_ID_KEY] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** Pinning an archived chat also restores it to active; unpinning leaves archive state untouched. */
    public suspend fun setPinned(
        repository: VaultRepository,
        chatId: String,
        pinned: Boolean,
    ) {
        repository.transaction {
            val chat = repository.getDocument(chatId) ?: return@transaction
            require(chat.kind == DocumentKind.CHAT)
            val updated = chat.frontmatter.toMutableMap()
            updated[PINNED_KEY] = JsonPrimitive(pinned)
            if (pinned) updated[ARCHIVED_KEY] = JsonPrimitive(false)
            repository.updateFrontmatter(chatId, JsonObject(updated))
        }
    }

    /** Archiving a pinned chat automatically unpins it so it moves cleanly into Archived. */
    public suspend fun setArchived(
        repository: VaultRepository,
        chatId: String,
        archived: Boolean,
    ) {
        repository.transaction {
            val chat = repository.getDocument(chatId) ?: return@transaction
            require(chat.kind == DocumentKind.CHAT)
            val updated = chat.frontmatter.toMutableMap()
            updated[ARCHIVED_KEY] = JsonPrimitive(archived)
            if (archived) updated[PINNED_KEY] = JsonPrimitive(false)
            repository.updateFrontmatter(chatId, JsonObject(updated))
        }
    }

    /** Stores or clears a chat's selected model id without modifying global defaults. */
    public suspend fun setModelId(
        repository: VaultRepository,
        chatId: String,
        modelId: ModelId?,
    ) {
        repository.transaction {
            val chat = repository.getDocument(chatId) ?: return@transaction
            require(chat.kind == DocumentKind.CHAT)
            val updated = chat.frontmatter.toMutableMap()
            val cleaned = modelId?.trim()?.takeIf { it.isNotEmpty() }
            if (cleaned == null) {
                updated.remove(MODEL_ID_KEY)
            } else {
                updated[MODEL_ID_KEY] = JsonPrimitive(cleaned)
            }
            repository.updateFrontmatter(chatId, JsonObject(updated))
        }
    }
}
