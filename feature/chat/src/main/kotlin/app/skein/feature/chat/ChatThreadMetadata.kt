package app.skein.feature.chat

import app.skein.core.model.DocId
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.ModelId
import app.skein.core.model.VaultRepository
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Per-chat thread metadata stored inside the chat document's encrypted frontmatter:
 * pinned/archived/snoozed state for sidebar organization, optional per-chat model
 * choice, and optional parent link for side chats. Preserves all unrelated frontmatter keys.
 */
public object ChatThreadMetadata {
    public const val PINNED_KEY: String = "skein_pinned"
    public const val ARCHIVED_KEY: String = "skein_archived"
    public const val MODEL_ID_KEY: String = "skein_model_id"
    public const val PARENT_CHAT_ID_KEY: String = "skein_parent_chat_id"
    public const val SNOOZED_UNTIL_KEY: String = "skein_snoozed_until"

    public fun isPinned(document: Document): Boolean =
        (document.frontmatter[PINNED_KEY] as? JsonPrimitive)?.booleanOrNull ?: false

    public fun isArchived(document: Document): Boolean =
        (document.frontmatter[ARCHIVED_KEY] as? JsonPrimitive)?.booleanOrNull ?: false

    public fun modelId(document: Document): ModelId? =
        (document.frontmatter[MODEL_ID_KEY] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** Non-null when [document] is a side chat anchored to another conversation. */
    public fun parentChatId(document: Document): DocId? =
        (document.frontmatter[PARENT_CHAT_ID_KEY] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** Epoch millis until which this thread is snoozed, or null when not snoozed. */
    public fun snoozedUntilMillis(document: Document): Long? =
        (document.frontmatter[SNOOZED_UNTIL_KEY] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }

    /** True only while [snoozedUntilMillis] is strictly in the future relative to [nowMillis]. */
    public fun isSnoozed(
        document: Document,
        nowMillis: Long,
    ): Boolean {
        val until = snoozedUntilMillis(document) ?: return false
        return until > nowMillis
    }

    /** Pinning an archived or snoozed chat restores it to active; unpinning leaves archive/snooze untouched. */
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
            if (pinned) {
                updated[ARCHIVED_KEY] = JsonPrimitive(false)
                updated.remove(SNOOZED_UNTIL_KEY)
            }
            repository.updateFrontmatter(chatId, JsonObject(updated))
        }
    }

    /** Archiving a pinned or snoozed chat clears pin/snooze so it moves cleanly into Archived. */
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
            if (archived) {
                updated[PINNED_KEY] = JsonPrimitive(false)
                updated.remove(SNOOZED_UNTIL_KEY)
            }
            repository.updateFrontmatter(chatId, JsonObject(updated))
        }
    }

    /** Snoozes a thread until [untilMillis] (or wakes it when null). Snoozing unpins and unarchives. */
    public suspend fun setSnoozedUntil(
        repository: VaultRepository,
        chatId: String,
        untilMillis: Long?,
    ) {
        repository.transaction {
            val chat = repository.getDocument(chatId) ?: return@transaction
            require(chat.kind == DocumentKind.CHAT)
            val updated = chat.frontmatter.toMutableMap()
            if (untilMillis == null || untilMillis <= 0L) {
                updated.remove(SNOOZED_UNTIL_KEY)
            } else {
                updated[SNOOZED_UNTIL_KEY] = JsonPrimitive(untilMillis)
                updated[PINNED_KEY] = JsonPrimitive(false)
                updated[ARCHIVED_KEY] = JsonPrimitive(false)
            }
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
