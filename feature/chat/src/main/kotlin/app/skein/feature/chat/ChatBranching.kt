package app.skein.feature.chat

import app.skein.core.model.DocId
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.core.model.NewMessage
import app.skein.core.model.Role
import app.skein.core.model.VaultRepository
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Atomic non-destructive branching, edit-and-fork (rewind), and side-chat creation
 * over Skein's append-only encrypted vault. Existing history is never mutated or lost.
 */
public object ChatBranching {
    /**
     * Forks [sourceChatId] into a new conversation in the same Space containing all
     * messages up to and including [inclusiveMessageId] (or all messages when null).
     * Copies Knowledge and per-chat model preferences; clears pin/archive/parent flags.
     */
    public suspend fun forkUpTo(
        repository: VaultRepository,
        sourceChatId: DocId,
        inclusiveMessageId: String? = null,
    ): Document {
        var created: Document? = null
        repository.transaction {
            val source = requireNotNull(repository.getDocument(sourceChatId)) { "Chat no longer exists" }
            require(source.kind == DocumentKind.CHAT)
            val all = repository.listMessages(sourceChatId)
            val cutoff =
                if (inclusiveMessageId == null) {
                    all
                } else {
                    val idx = all.indexOfFirst { it.id == inclusiveMessageId }
                    require(idx >= 0) { "Message not found in chat" }
                    all.take(idx + 1)
                }
            val newDoc = createBranchedDocument(repository, source, suffix = " (branch)")
            for (msg in cutoff) {
                repository.appendMessage(
                    newDoc.id,
                    NewMessage(
                        role = msg.role,
                        contentMd = msg.contentMd,
                        modelId = msg.modelId,
                        citations = msg.citations,
                    ),
                )
            }
            created = newDoc
        }
        return requireNotNull(created)
    }

    /**
     * Edit & rewind from a prior user message: creates a new branched chat containing
     * every message strictly BEFORE [userMessageId], and returns `(forkedChat, originalUserText)`
     * so the UI can open the branch with the user prompt ready to edit and re-send.
     */
    public suspend fun forkBeforeForEdit(
        repository: VaultRepository,
        sourceChatId: DocId,
        userMessageId: String,
    ): Pair<Document, String> {
        var created: Document? = null
        var originalText = ""
        repository.transaction {
            val source = requireNotNull(repository.getDocument(sourceChatId)) { "Chat no longer exists" }
            require(source.kind == DocumentKind.CHAT)
            val all = repository.listMessages(sourceChatId)
            val idx = all.indexOfFirst { it.id == userMessageId && it.role == Role.USER }
            require(idx >= 0) { "User message not found in chat" }
            originalText = stripInterruptedMarker(all[idx].contentMd)
            val prior = all.take(idx)
            val newDoc = createBranchedDocument(repository, source, suffix = " (edited)")
            for (msg in prior) {
                repository.appendMessage(
                    newDoc.id,
                    NewMessage(
                        role = msg.role,
                        contentMd = msg.contentMd,
                        modelId = msg.modelId,
                        citations = msg.citations,
                    ),
                )
            }
            created = newDoc
        }
        return requireNotNull(created) to originalText
    }

    /**
     * Creates a side chat anchored to [parentChatId] (hidden from the main sidebar via
     * [ChatThreadMetadata.PARENT_CHAT_ID_KEY]), inheriting the parent's Space, Knowledge
     * toggle, and model choice.
     */
    public suspend fun createSideChat(
        repository: VaultRepository,
        parentChatId: DocId,
    ): Document {
        var created: Document? = null
        repository.transaction {
            val parent = requireNotNull(repository.getDocument(parentChatId)) { "Parent chat no longer exists" }
            require(parent.kind == DocumentKind.CHAT)
            val meta =
                buildMap {
                    put(ChatKnowledge.KEY, JsonPrimitive(ChatKnowledge.enabled(parent)))
                    put(ChatThreadMetadata.PARENT_CHAT_ID_KEY, JsonPrimitive(parentChatId))
                    ChatThreadMetadata.modelId(parent)?.let {
                        put(ChatThreadMetadata.MODEL_ID_KEY, JsonPrimitive(it))
                    }
                }
            val title = buildBranchTitle(parent.title.ifBlank { "Chat" }, " · side")
            created =
                repository.createDocument(
                    NewDocument(
                        kind = DocumentKind.CHAT,
                        title = title,
                        bodyMd = "",
                        personaId = parent.personaId,
                        frontmatter = JsonObject(meta),
                    ),
                )
        }
        return requireNotNull(created)
    }

    /** Deletes an unused side chat (0 messages) atomically when closed, matching T3 Code's side-chat lifecycle. */
    public suspend fun deleteIfUnusedSideChat(
        repository: VaultRepository,
        sideChatId: DocId,
    ) {
        repository.transaction {
            val doc = repository.getDocument(sideChatId) ?: return@transaction
            if (ChatThreadMetadata.parentChatId(doc) == null) return@transaction
            if (repository.listMessages(sideChatId).isEmpty()) {
                repository.deleteDocument(sideChatId)
            }
        }
    }

    private suspend fun createBranchedDocument(
        repository: VaultRepository,
        source: Document,
        suffix: String,
    ): Document {
        val meta =
            buildMap {
                put(ChatKnowledge.KEY, JsonPrimitive(ChatKnowledge.enabled(source)))
                put(ChatThreadMetadata.FORKED_FROM_CHAT_ID_KEY, JsonPrimitive(source.id))
                ChatThreadMetadata.modelId(source)?.let {
                    put(ChatThreadMetadata.MODEL_ID_KEY, JsonPrimitive(it))
                }
                val mode = ChatThreadMetadata.interactionMode(source)
                if (mode != ChatInteractionMode.CHAT) {
                    put(ChatThreadMetadata.INTERACTION_MODE_KEY, JsonPrimitive(mode.wire))
                }
            }
        return repository.createDocument(
            NewDocument(
                kind = DocumentKind.CHAT,
                title = buildBranchTitle(source.title.ifBlank { "Chat" }, suffix),
                bodyMd = "",
                personaId = source.personaId,
                frontmatter = JsonObject(meta),
            ),
        )
    }

    internal fun buildBranchTitle(
        base: String,
        suffix: String,
    ): String {
        val trimmed = base.trim().ifEmpty { "Chat" }
        val maxBase = (MAX_TITLE_LEN - suffix.length).coerceAtLeast(1)
        return trimmed.take(maxBase) + suffix
    }

    private const val MAX_TITLE_LEN = 200
}
