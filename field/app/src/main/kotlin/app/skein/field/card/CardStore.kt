package app.skein.field.card

import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.DocumentTitles
import app.skein.core.model.NewDocument
import app.skein.core.model.VaultRepository

/** Where the card keeps things. Everything goes into Field's encrypted vault and nowhere else. */
internal interface CardStore {
    /** The note that was being written when the card was last left, if any. */
    suspend fun loadDraft(): String?

    suspend fun saveDraft(note: String)

    suspend fun clearDraft()

    /** Saves a finished note and removes the draft in one transaction. */
    suspend fun saveRecord(
        title: String,
        bodyMd: String,
    )
}

/**
 * The draft is one ordinary note with a fixed title, so a note in progress
 * survives a lock, a closed card, a killed process or an unreachable Mac, and
 * can always be found in Field's notes even if the card never reopens.
 */
internal class VaultCardStore(
    private val repository: VaultRepository,
) : CardStore {
    private suspend fun draft(): Document? =
        repository.findByTitle(DRAFT_TITLE)?.takeIf { it.kind == DocumentKind.NOTE }

    override suspend fun loadDraft(): String? = draft()?.bodyMd?.takeIf { it.isNotBlank() }

    override suspend fun saveDraft(note: String) {
        val existing = draft()
        when {
            existing == null -> repository.createDocument(NewDocument(DocumentKind.NOTE, DRAFT_TITLE, note))
            existing.bodyMd != note -> repository.replaceBody(existing.id, note)
        }
    }

    override suspend fun clearDraft() {
        draft()?.let { repository.deleteDocument(it.id) }
    }

    override suspend fun saveRecord(
        title: String,
        bodyMd: String,
    ) {
        repository.transaction {
            repository.createDocument(
                NewDocument(
                    kind = DocumentKind.NOTE,
                    title = DocumentTitles.normalize(title.take(DocumentTitles.MAX_LENGTH)),
                    bodyMd = bodyMd,
                ),
            )
            clearDraft()
        }
    }

    internal companion object {
        const val DRAFT_TITLE = "Extra work note in progress"
    }
}
