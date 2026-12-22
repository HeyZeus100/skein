package app.skein.field.card

import android.content.Context
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.DocumentTitles
import app.skein.core.model.NewDocument
import app.skein.core.model.VaultRepository

/** Where the card keeps things. Everything goes into Field's encrypted vault and nowhere else. */
internal interface CardStore {
    /** The note that was being written when the card was last left, if any. */
    suspend fun loadDraft(): String?

    /** Makes the vault's draft equal [note], checking the vault itself every time. */
    suspend fun saveDraft(note: String)

    suspend fun clearDraft()

    /** Saves a finished note and removes the draft in one transaction. */
    suspend fun saveRecord(
        title: String,
        bodyMd: String,
    )
}

/** Remembers which note is the draft. An id only: no title and no content ever leaves the vault. */
internal interface DraftIds {
    fun get(): String?

    fun set(id: String?)
}

internal class PrefsDraftIds(
    context: Context,
) : DraftIds {
    private val prefs = context.getSharedPreferences("field_card", Context.MODE_PRIVATE)

    override fun get(): String? = prefs.getString(KEY, null)

    override fun set(id: String?) {
        prefs
            .edit()
            .apply { if (id == null) remove(KEY) else putString(KEY, id) }
            .apply()
    }

    private companion object {
        const val KEY = "draft_note_id"
    }
}

/**
 * The draft is one ordinary note, so a note in progress survives a lock, a
 * closed card, a killed process or an unreachable Mac, and can always be found
 * in Field's notes even if the card never reopens. It is found by its id, never
 * by its title, so it can never be mistaken for a note the person wrote.
 */
internal class VaultCardStore(
    private val repository: VaultRepository,
    private val ids: DraftIds,
) : CardStore {
    /** The draft body this store last read or wrote. A draft that no longer matches was changed elsewhere. */
    @Volatile
    private var known: String? = null

    private suspend fun draft(): Document? =
        ids.get()?.let { repository.getDocument(it) }?.takeIf { it.kind == DocumentKind.NOTE }

    /** The draft, but only while it is still exactly what the card left there. */
    private suspend fun ownDraft(): Document? = draft()?.takeIf { known == null || it.bodyMd == known }

    override suspend fun loadDraft(): String? {
        val body = draft()?.bodyMd
        known = body
        return body?.takeIf { it.isNotBlank() }
    }

    /**
     * If the draft note was edited somewhere else (the notes editor), that
     * note is left exactly as it is and the card starts a new draft.
     */
    override suspend fun saveDraft(note: String) {
        val existing = draft()
        when {
            existing != null && existing.bodyMd == note -> Unit
            existing != null && (known == null || existing.bodyMd == known) -> repository.replaceBody(existing.id, note)
            else -> ids.set(repository.createDocument(NewDocument(DocumentKind.NOTE, DRAFT_TITLE, note)).id)
        }
        known = note
    }

    override suspend fun clearDraft() {
        ownDraft()?.let { repository.deleteDocument(it.id) }
        ids.set(null)
        known = null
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
            ownDraft()?.let { repository.deleteDocument(it.id) }
        }
        ids.set(null)
        known = null
    }

    internal companion object {
        const val DRAFT_TITLE = "Extra work note in progress"
    }
}
