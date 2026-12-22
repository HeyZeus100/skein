package app.skein.field.card

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.skein.SkeinApplication
import app.skein.core.vault.session.LockObserver
import app.skein.core.vault.session.LockObserverPriority
import app.skein.field.net.OllamaChatClient
import app.skein.vault.VaultSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The card for one unlocked session. It lives outside the composition, so
 * closing the card, switching panes or recreating the Activity neither cancels
 * a request to the Mac nor drops what was typed.
 *
 * What is typed reaches the vault a moment after typing pauses, every few
 * seconds while it does not pause, when the card closes, when the app goes to
 * the background, and, last of all, while the vault is locking and its key is
 * still live. Only after the lock completes is the card dropped with whatever
 * it holds in memory.
 */
internal class FieldCard(
    val controller: ExtraWorkController,
    val endpoints: MacEndpointStore,
    private val scope: CoroutineScope,
    private val poke: () -> Unit,
) {
    private var pause: Job? = null
    private var ceiling: Job? = null

    /** Runs one of the card's actions. A pending autosave is dropped: every action saves what it needs. */
    fun launch(block: suspend () -> Unit) {
        poke()
        cancelTimers()
        scope.launch { block() }
    }

    /** Editing the card counts as activity, so the vault does not idle-lock under the person's hands. */
    fun touched() = poke()

    fun noteChanged(text: String) {
        poke()
        controller.updateNote(text)
        pause?.cancel()
        pause =
            scope.launch {
                delay(PAUSE_MILLIS)
                flush()
            }
        if (ceiling == null) {
            ceiling =
                scope.launch {
                    delay(CEILING_MILLIS)
                    flush()
                }
        }
    }

    /** Writes what is typed to the vault now. */
    fun flush() {
        cancelTimers()
        scope.launch { controller.persistDraft() }
    }

    private fun cancelTimers() {
        val (a, b) = pause to ceiling
        pause = null
        ceiling = null
        a?.cancel()
        b?.cancel()
    }

    private companion object {
        const val PAUSE_MILLIS = 1_500L
        const val CEILING_MILLIS = 5_000L
    }
}

/** Main-thread only: one [FieldCard] for the current session. */
internal object FieldCards {
    private class Live(
        val session: VaultSession,
        val card: FieldCard,
        val scope: CoroutineScope,
        val lockHandle: DisposableHandle,
        val stopObserver: DefaultLifecycleObserver,
    )

    private var live: Live? = null

    fun forSession(
        session: VaultSession,
        context: Context,
    ): FieldCard {
        live?.let { if (it.session === session) return it.card }
        drop()
        val app = context.applicationContext as SkeinApplication
        val unlock = app.vault.unlockManager
        val endpoints = MacEndpointStore(app)
        val cardScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller =
            ExtraWorkController(
                extractor = { endpoints.load()?.let(::OllamaChatClient) },
                modelLabel = { endpoints.load()?.let { "${it.model} on your Mac" } ?: "a model on your Mac" },
                store = VaultCardStore(session.repository, PrefsDraftIds(app)),
            )
        val card = FieldCard(controller, endpoints, cardScope, unlock::poke)
        val lockHandle =
            unlock.addLockObserver(
                object : LockObserver {
                    override val priority = LockObserverPriority.LOW

                    // The key is still live here: the last chance to put what is typed into the vault.
                    override suspend fun onLocking(
                        epoch: Long,
                        budgetMillis: Long,
                    ) {
                        withTimeoutOrNull(budgetMillis) { controller.persistDraft() }
                    }

                    override fun onLocked(epoch: Long) {
                        cardScope.launch { if (live?.card === card) drop() }
                    }

                    override fun onUnlocked(epoch: Long) = Unit
                },
            )
        val stopObserver =
            object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) = card.flush()
            }
        ProcessLifecycleOwner.get().lifecycle.addObserver(stopObserver)
        live = Live(session, card, cardScope, lockHandle, stopObserver)
        cardScope.launch { controller.restoreDraft() }
        return card
    }

    private fun drop() {
        val current = live ?: return
        live = null
        current.lockHandle.dispose()
        ProcessLifecycleOwner.get().lifecycle.removeObserver(current.stopObserver)
        current.scope.cancel()
    }
}
