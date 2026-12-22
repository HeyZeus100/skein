package app.skein.shell

import app.skein.core.model.ModelId
import app.skein.core.model.Persona
import app.skein.core.model.PersonaId
import app.skein.core.model.PersonaService
import app.skein.feature.settings.FolderImportStatus
import app.skein.transfer.FolderImportOutcome
import app.skein.transfer.FolderImportState
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class FolderImportUiTest {
    @Test
    fun `idle and running states pass straight through`() {
        assertThat(folderImportStatus(FolderImportState.Idle)).isEqualTo(FolderImportStatus.Idle)
        assertThat(folderImportStatus(FolderImportState.Running(done = 3, total = 10)))
            .isEqualTo(FolderImportStatus.Running(3, 10))
    }

    @Test
    fun `each way an import can end is said plainly with its counts`() {
        fun message(
            imported: Int,
            skipped: Int,
            outcome: FolderImportOutcome,
        ) = (
            folderImportStatus(
                FolderImportState.Finished(imported, skipped, outcome),
            ) as FolderImportStatus.Finished
        ).message

        assertThat(message(1058, 0, FolderImportOutcome.COMPLETED)).isEqualTo("Imported 1058 notes.")
        assertThat(message(1, 2, FolderImportOutcome.COMPLETED)).isEqualTo("Imported 1 note, 2 skipped.")
        assertThat(message(40, 0, FolderImportOutcome.INCOMPLETE)).contains("too large or too deep")
        assertThat(message(40, 0, FolderImportOutcome.CANCELLED)).isEqualTo("Import stopped. Imported 40 notes.")
        assertThat(message(40, 0, FolderImportOutcome.LOCKED)).contains("locked")
    }

    private class FakePersonas : PersonaService {
        val all = MutableStateFlow(listOf(Persona("default", "Default", null, null, 0L)))

        override fun observeAll(): Flow<List<Persona>> = all

        override suspend fun get(id: PersonaId): Persona? = all.value.firstOrNull { it.id == id }

        override suspend fun create(
            name: String,
            systemPrompt: String?,
            defaultModel: ModelId?,
        ): Persona = Persona("id-${all.value.size}", name, systemPrompt, defaultModel, 0L).also { all.value += it }

        override suspend fun update(persona: Persona): Persona = persona

        override suspend fun delete(id: PersonaId) = Unit

        override suspend fun default(): Persona = all.value.first()
    }

    @Test
    fun `a folder gets its own Space, and choosing it again reuses that Space`() =
        runTest {
            val personas = FakePersonas()

            val first = spaceForFolder(personas, "BuildOS-Wiki")
            val again = spaceForFolder(personas, "BuildOS-Wiki")

            assertThat(first).isNotEqualTo("default")
            assertThat(again).isEqualTo(first)
            assertThat(personas.all.value.map { it.name }).containsExactly("Default", "BuildOS-Wiki")
        }

    @Test
    fun `an unnamed or odd folder name still yields a tidy Space name`() =
        runTest {
            val personas = FakePersonas()

            spaceForFolder(personas, null)
            spaceForFolder(personas, "  ")
            spaceForFolder(personas, "line\nbreak " + "x".repeat(200))

            val names = personas.all.value.map { it.name }
            assertThat(names).contains("Imported folder")
            assertThat(names).hasSize(3)
            assertThat(names.last()).hasLength(60)
            assertThat(names.last()).doesNotContain("\n")
        }
}
