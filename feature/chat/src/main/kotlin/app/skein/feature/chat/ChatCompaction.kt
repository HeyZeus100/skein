package app.skein.feature.chat

import app.skein.core.model.AnswerScope
import app.skein.core.model.DocId
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.Message
import app.skein.core.model.NewDocument
import app.skein.core.model.NewMessage
import app.skein.core.model.Role
import app.skein.core.model.VaultRepository
import app.skein.core.rag.chat.Segment
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Non-destructive `/compact` conversation compaction (T3 Code style):
 * condenses earlier messages into a concise encrypted handoff summary inside a
 * fresh branch linked to [sourceChatId] via [ChatThreadMetadata.FORKED_FROM_CHAT_ID_KEY],
 * keeping the original conversation intact and retaining the latest exchange verbatim.
 */
public object ChatCompaction {
    private const val RETAINED_RECENT_MESSAGES = 2
    private const val MAX_SUMMARY_CHARS = 2_800
    private const val MAX_TRANSCRIPT_INPUT_CHARS = 8_000

    public suspend fun compactThread(
        repository: VaultRepository,
        sourceChatId: DocId,
        pipeline: SendPipeline? = null,
    ): Document {
        val source = requireNotNull(repository.getDocument(sourceChatId)) { "Chat no longer exists" }
        require(source.kind == DocumentKind.CHAT)
        val initialMessages = repository.listMessages(sourceChatId)
        require(initialMessages.isNotEmpty()) { "Nothing to compact yet" }

        val olderCount =
            if (initialMessages.size > RETAINED_RECENT_MESSAGES) {
                initialMessages.size - RETAINED_RECENT_MESSAGES
            } else {
                initialMessages.size
            }
        val older = initialMessages.take(olderCount)

        val modelSummary =
            if (pipeline != null) {
                summarizeWithModel(pipeline, source, older)
            } else {
                null
            }
        val summaryMd = modelSummary ?: buildDeterministicSummary(source.title, older)

        var compacted: Document? = null
        repository.transaction {
            val fresh = requireNotNull(repository.getDocument(sourceChatId)) { "Chat no longer exists" }
            // Re-read inside the commit transaction so any messages appended while the model
            // was summarizing are retained verbatim rather than dropped.
            val currentMessages = repository.listMessages(sourceChatId)
            val retainedRaw = currentMessages.drop(olderCount.coerceAtMost(currentMessages.size))
            // Keep clean USER -> ASSISTANT alternation after the compacted ASSISTANT summary.
            val firstUserIdx = retainedRaw.indexOfFirst { it.role == Role.USER }
            val recent = if (firstUserIdx >= 0) retainedRaw.drop(firstUserIdx) else emptyList()
            val meta =
                buildMap {
                    put(ChatKnowledge.KEY, JsonPrimitive(ChatKnowledge.enabled(fresh)))
                    put(ChatThreadMetadata.FORKED_FROM_CHAT_ID_KEY, JsonPrimitive(sourceChatId))
                    ChatThreadMetadata.modelId(fresh)?.let {
                        put(ChatThreadMetadata.MODEL_ID_KEY, JsonPrimitive(it))
                    }
                    val mode = ChatThreadMetadata.interactionMode(fresh)
                    if (mode != ChatInteractionMode.CHAT) {
                        put(ChatThreadMetadata.INTERACTION_MODE_KEY, JsonPrimitive(mode.wire))
                    }
                }
            val newDoc =
                repository.createDocument(
                    NewDocument(
                        kind = DocumentKind.CHAT,
                        title = ChatBranching.buildBranchTitle(fresh.title.ifBlank { "Chat" }, " (compacted)"),
                        bodyMd = "",
                        personaId = fresh.personaId,
                        frontmatter = JsonObject(meta),
                    ),
                )
            repository.appendMessage(
                newDoc.id,
                NewMessage(
                    role = Role.USER,
                    contentMd = "Compacted summary of earlier conversation (${older.size} messages).",
                ),
            )
            repository.appendMessage(
                newDoc.id,
                NewMessage(
                    role = Role.ASSISTANT,
                    contentMd = summaryMd,
                ),
            )
            for (msg in recent) {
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
            compacted = newDoc
        }
        return requireNotNull(compacted)
    }

    private suspend fun summarizeWithModel(
        pipeline: SendPipeline,
        source: Document,
        older: List<Message>,
    ): String? {
        val transcript =
            older
                .joinToString("\n\n") { msg ->
                    val speaker = if (msg.role == Role.USER) "User" else "Assistant"
                    "$speaker: ${stripInterruptedMarker(msg.contentMd).trim()}"
                }.take(MAX_TRANSCRIPT_INPUT_CHARS)
        val prompt =
            "Produce a concise Markdown handoff summary of the conversation below. " +
                "Include: (1) Goal, (2) Key decisions & facts, (3) Open questions / next steps. " +
                "Keep exact names, dates, numbers, and [[note links]].\n\n$transcript"
        return try {
            val buf = StringBuilder()
            pipeline
                .runEphemeral(
                    priorHistory = emptyList(),
                    text = prompt,
                    spaceId = source.personaId,
                    answerScope = AnswerScope.GENERAL,
                    modelId = ChatThreadMetadata.modelId(source),
                ).collect { seg ->
                    if (seg is Segment.Text) buf.append(seg.text)
                }
            buf
                .toString()
                .trim()
                .take(MAX_SUMMARY_CHARS)
                .takeIf { it.isNotBlank() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    internal fun buildDeterministicSummary(
        title: String,
        messages: List<Message>,
    ): String {
        val sb = StringBuilder()
        sb.appendLine("### Compacted context — ${title.ifBlank { "Conversation" }}")
        sb.appendLine()
        val userPoints =
            messages
                .filter { it.role == Role.USER }
                .takeLast(6)
                .map { stripInterruptedMarker(it.contentMd).trim().replace('\n', ' ').take(180) }
                .filter { it.isNotEmpty() }
        val assistantPoints =
            messages
                .filter { it.role == Role.ASSISTANT }
                .takeLast(6)
                .map { stripInterruptedMarker(it.contentMd).trim().replace('\n', ' ').take(220) }
                .filter { it.isNotEmpty() }
        if (userPoints.isNotEmpty()) {
            sb.appendLine("**Questions & requests**")
            userPoints.forEach { sb.appendLine("- $it") }
            sb.appendLine()
        }
        if (assistantPoints.isNotEmpty()) {
            sb.appendLine("**Key conclusions**")
            assistantPoints.forEach { sb.appendLine("- $it") }
        }
        return sb.toString().trim().take(MAX_SUMMARY_CHARS)
    }
}
