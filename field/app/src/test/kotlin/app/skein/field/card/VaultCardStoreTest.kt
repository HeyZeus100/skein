package app.skein.field.card

import app.skein.core.model.DocumentKind
import app.skein.core.model.TimelineFilter
import app.skein.testing.InMemoryVaultRepository
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The card's storage against the project's in-memory vault. */
class VaultCardStoreTest {
    private class Ids : DraftIds {
        var id: String? = null

        override fun get(): String? = id

        override fun set(id: String?) {
            this.id = id
        }
    }

    private val repository = InMemoryVaultRepository()
    private val ids = Ids()
    private val store = VaultCardStore(repository, ids)

    private suspend fun notes() =
        repository.observeTimeline(TimelineFilter()).first().filter {
            it.kind ==
                DocumentKind.NOTE
        }

    @Test
    fun `typing keeps one draft note, and a record replaces it`() =
        runTest {
            store.saveDraft("first words")
            store.saveDraft("first words and more")

            assertThat(notes().map { it.bodyMd }).containsExactly("first words and more")
            assertThat(VaultCardStore(repository, ids).loadDraft()).isEqualTo("first words and more")

            store.saveRecord("Extra work: soffit", "the record")

            assertThat(notes().map { it.title }).containsExactly("Extra work: soffit")
            assertThat(ids.id).isNull()
            assertThat(store.loadDraft()).isNull()
        }

    @Test
    fun `a draft edited elsewhere is left alone by typing, by a record and by discard`() =
        runTest {
            store.saveDraft("typed in the card")
            repository.replaceBody(ids.id!!, "rewritten in the notes screen")

            store.saveDraft("typed in the card, continued")

            assertThat(notes().map { it.bodyMd })
                .containsExactly("rewritten in the notes screen", "typed in the card, continued")

            repository.replaceBody(ids.id!!, "changed again elsewhere")
            store.saveRecord("Extra work: soffit", "the record")
            assertThat(notes().map { it.bodyMd })
                .containsExactly("rewritten in the notes screen", "changed again elsewhere", "the record")

            store.saveDraft("another")
            repository.replaceBody(ids.id!!, "and edited")
            store.clearDraft()
            assertThat(notes().map { it.bodyMd }).contains("and edited")
        }

    @Test
    fun `a user's own note with the draft's title is never touched`() =
        runTest {
            val own =
                repository.createDocument(
                    app.skein.core.model
                        .NewDocument(DocumentKind.NOTE, VaultCardStore.DRAFT_TITLE, "mine"),
                )

            assertThat(store.loadDraft()).isNull()
            store.saveDraft("card text")
            store.clearDraft()

            assertThat(repository.getDocument(own.id)?.bodyMd).isEqualTo("mine")
        }

    @Test
    fun `a stale id finds nothing and a new draft is made`() =
        runTest {
            ids.id = "no-such-document"

            assertThat(store.loadDraft()).isNull()
            store.saveDraft("fresh")

            assertThat(notes().map { it.bodyMd }).containsExactly("fresh")
        }
}
