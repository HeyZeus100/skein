package app.skein.field.card

import android.content.Context
import app.skein.SkeinApplication
import app.skein.core.vault.session.UnlockState
import app.skein.field.net.OllamaChatClient
import app.skein.vault.VaultSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The card for one unlocked session. It lives outside the composition, so
 * closing the card, switching panes or recreating the Activity neither cancels
 * a request to the Mac nor drops what was typed. It is dropped, with whatever
 * it holds in memory, the moment the vault stops being unlocked; the note in
 * progress is already in the vault by then (see [CardStore]).
 */
internal class FieldCard(
    val controller: ExtraWorkController,
    val endpoints: MacEndpointStore,
    private val scope: CoroutineScope,
    private val poke: () -> Unit,
) {
    private var autosave: Job? = null

    fun launch(block: suspend () -> Unit) {
        poke()
        scope.launch { block() }
    }

    /** Editing the card counts as activity, so the vault does not idle-lock under the person's hands. */
    fun touched() = poke()

    /** Typing counts as activity, and is written to the vault shortly after it pauses. */
    fun noteChanged(text: String) {
        poke()
        controller.updateNote(text)
        autosave?.cancel()
        autosave =
            scope.launch {
                delay(AUTOSAVE_DELAY_MILLIS)
                controller.persistDraft()
            }
    }

    fun flush() {
        autosave?.cancel()
        scope.launch { controller.persistDraft() }
    }

    private companion object {
        const val AUTOSAVE_DELAY_MILLIS = 1_500L
    }
}

/** Main-thread only: one [FieldCard] for the current session. */
internal object FieldCards {
    private var current: Pair<VaultSession, FieldCard>? = null
    private var scope: CoroutineScope? = null

    fun forSession(
        session: VaultSession,
        context: Context,
    ): FieldCard {
        current?.let { (owner, card) -> if (owner === session) return card }
        drop()
        val app = context.applicationContext as SkeinApplication
        val unlock = app.vault.unlockManager
        val endpoints = MacEndpointStore(app)
        val cardScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller =
            ExtraWorkController(
                extractor = { endpoints.load()?.let(::OllamaChatClient) },
                modelLabel = { endpoints.load()?.let { "${it.model} on your Mac" } ?: "a model on your Mac" },
                store = VaultCardStore(session.repository),
            )
        val card = FieldCard(controller, endpoints, cardScope, unlock::poke)
        current = session to card
        scope = cardScope
        cardScope.launch { controller.restoreDraft() }
        cardScope.launch {
            unlock.state.first { it !is UnlockState.Unlocked }
            if (current?.second === card) drop()
        }
        return card
    }

    private fun drop() {
        scope?.cancel()
        scope = null
        current = null
    }
}
