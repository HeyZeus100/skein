// skein-xtov.24.7 (AL-08): what the shell hoists ABOVE `VaultGate`
// (ADAPTIVE_LAYOUT_SPEC.md §7.1, §8.1): T1 (the navigation state, ids and
// enums only, saved through `:core:navigation`'s total codec — never
// `rememberNavBackStack`, §8.9 item 1), T2 (one entry `SaveableStateHolder`
// per destination) and T3 (`SessionEntryStores`). A lock disposes the entries
// but keeps all three, so unlocking lands the user where they were (§7.7).
package app.skein.feature.shell.host

import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import app.skein.core.model.VaultRepository
import app.skein.core.navigation.Destination
import app.skein.core.navigation.Navigator
import app.skein.core.navigation.ObjectKind
import app.skein.core.navigation.SkeinId
import app.skein.core.navigation.SkeinNavCodec
import app.skein.core.navigation.SkeinNavigationState
import app.skein.core.navigation.contentKey
import app.skein.core.vault.session.UnlockManager

/**
 * The hoisted shell state. [nav] is T1: every transition goes through
 * [navigate], so the [Navigator]'s rules are the only way it changes. The
 * transient raw ids it may hold and [sheets] are cleared by the lock (M1a, M12).
 */
@Stable
class SkeinShellState internal constructor(
    initial: SkeinNavigationState,
    internal val entryState: Map<Destination, SaveableStateHolder>,
    val stores: SessionEntryStores,
    private val onReset: () -> Unit = {},
    val ownerKey: String = "primary",
) {
    internal val navigator = Navigator()

    var nav: SkeinNavigationState by mutableStateOf(initial)
        private set

    val sheets = SheetPresentation()

    /** Content-free namespace for the root composer; explicit draft keys take precedence. */
    val rootDraftId: String =
        if (ownerKey == "primary") "00000000-0000-0000-0000-000000000001" else "00000000-0000-0000-0000-000000000002"

    internal var collapsedLists by mutableStateOf(setOf<Destination>())
    internal var newChatKnowledgeChoices by mutableStateOf(mapOf<Pair<String, String>, Boolean>())

    fun newChatKnowledgeEnabled(
        spaceId: String,
        draftId: String,
    ): Boolean = newChatKnowledgeChoices[spaceId to draftId] ?: true

    fun setNewChatKnowledgeEnabled(
        spaceId: String,
        draftId: String,
        enabled: Boolean,
    ) {
        require(
            SkeinId.parse(spaceId) != null && validDraftPreferenceId(draftId),
        ) { "Invalid draft preference identity" }
        val identity = spaceId to draftId
        newChatKnowledgeChoices =
            (newChatKnowledgeChoices - identity + (identity to enabled))
                .entries
                .toList()
                .takeLast(MAX_DRAFT_CHOICES)
                .associate { it.toPair() }
    }

    fun isListExpanded(destination: Destination): Boolean = destination !in collapsedLists

    fun toggleList(destination: Destination) {
        if (destination != Destination.CHAT && destination != Destination.KNOWLEDGE) return
        collapsedLists =
            if (destination in collapsedLists) collapsedLists - destination else collapsedLists + destination
    }

    internal var navigationGuard: ((SkeinNavigationState) -> Boolean)? = null

    internal fun replaceNavigation(state: SkeinNavigationState) {
        nav = state
    }

    @Suppress("DEPRECATION") // Inspect optional UI fields by type; malformed saved input must remain total.
    internal fun restorePreferences(saved: Bundle) {
        val bits = runCatching { saved.get(LIST_VISIBILITY) as? Int }.getOrNull() ?: 0
        collapsedLists =
            setOf(Destination.CHAT, Destination.KNOWLEDGE).filterTo(mutableSetOf()) {
                bits and (1 shl it.ordinal) != 0
            }
        val choices =
            runCatching {
                saved.get(
                    DRAFT_CHOICES,
                ) as? List<*>
            }.getOrNull().orEmpty().takeLast(MAX_DRAFT_CHOICES)
        choices.forEach { raw ->
            val choice = raw as? Bundle ?: return@forEach
            runCatching {
                val space = choice.get("space") as? String
                val draft = choice.get("draft") as? String
                val enabled = choice.get("enabled") as? Int
                if (space != null &&
                    draft != null &&
                    SkeinId.parse(space) != null &&
                    validDraftPreferenceId(draft) &&
                    enabled != null &&
                    enabled in 0..1
                ) {
                    setNewChatKnowledgeEnabled(space, draft, enabled == 1)
                }
            }
        }
    }

    /** The search / command palette overlay (`SkeinSearch.kt`) is open. Composition-scoped (T8): the lock closes it. */
    var searchOpen: Boolean by mutableStateOf(false)
        private set

    /** Initial query seeded when opening the palette (e.g. `"/"` from the composer). Composition-only; never saved. */
    var searchInitialQuery: String by mutableStateOf("")
        private set

    /** Content-free event counter for opening in-thread Find in the active chat. */
    var chatFindRequest: Int by mutableIntStateOf(0)
        private set

    /** Content-free event counter for opening a Side chat anchored to the active chat. */
    var sideChatRequest: Int by mutableIntStateOf(0)
        private set

    /** A content-free, unsaved event for the container's composition-owned drawer. */
    internal var drawerCloseRequest: Int by mutableIntStateOf(0)
        private set

    fun openSearch(initialQuery: String = "") {
        searchInitialQuery = initialQuery
        searchOpen = true
    }

    fun closeSearch() {
        searchOpen = false
        searchInitialQuery = ""
    }

    fun requestChatFind() {
        chatFindRequest++
    }

    fun requestSideChat() {
        sideChatRequest++
    }

    /** External navigation must reveal its destination even when a drawer, search or sheet is open. */
    fun dismissTransientSurfaces() {
        closeSearch()
        sheets.collapseAll()
        drawerCloseRequest++
    }

    /** Applies one [Navigator] transition; a null result (Back not consumed) changes nothing. */
    fun navigate(transition: Navigator.(SkeinNavigationState) -> SkeinNavigationState?) {
        navigator.transition(nav)?.let { if (navigationGuard?.invoke(it) != false) nav = it }
    }

    /** Committed deletion bypasses the other workspace's selection guard and clears every removed holder. */
    fun pruneDocument(id: String) {
        val before = nav
        // New-note editors retain their draft key after saving. Only a confirmed stored object
        // reaches this method; unsaved drafts and every NewChat composer stay untouched.
        val after = navigator.prune(before, id, includeSavedNoteDraft = true)
        nav = after
        for (destination in Destination.entries) {
            val surviving = after.stack(destination).mapTo(HashSet()) { it.contentKey }
            before.stack(destination).filter { it.contentKey !in surviving }.forEach {
                stores.clear(destination, it.contentKey)
                entryState[destination]?.removeState(it.contentKey)
            }
        }
        if (before != after) sheets.collapseAll()
    }

    /** The lock's hook: transient entries close and their raw ids leave memory; sheets fall back to the peek. */
    internal fun onLocked() {
        nav = navigator.dropTransient(nav)
        sheets.collapseAll()
        searchOpen = false
        searchInitialQuery = ""
        chatFindRequest = 0
        sideChatRequest = 0
        drawerCloseRequest = 0
    }

    /**
     * M4e (SECURITY_REVIEW_D7.md): the vault was reset, so no id from it may
     * survive. Every stack returns to its root and every session store is
     * cleared now; [rememberSkeinShellState] then replaces this state with a
     * fresh generation, which drops these T2 holders and unregisters this
     * generation's saved-state entries, so the next saved Bundle holds none of them.
     */
    fun resetForNewVault() {
        nav = SkeinNavigationState.initial()
        sheets.collapseAll()
        searchOpen = false
        searchInitialQuery = ""
        chatFindRequest = 0
        sideChatRequest = 0
        drawerCloseRequest = 0
        stores.clearAll()
        collapsedLists = emptySet()
        newChatKnowledgeChoices = emptyMap()
        onReset()
    }
}

/**
 * Call once, above `VaultGate`, in the Activity's content (§8.8). Restores T1
 * from the saved-state Bundle only (M4b), never from the Intent.
 */
@Composable
fun rememberSkeinShellState(
    unlockManager: UnlockManager,
    ownerKey: String = "primary",
): SkeinShellState {
    require(ownerKey == "primary" || ownerKey == "secondary") { "Unknown workspace owner" }
    val stores = viewModel(key = "skein.session.entries.$ownerKey") { SessionEntryStores(unlockManager) }
    // M4e: a vault reset starts a new generation. Everything saveable below is keyed by it, so the old
    // generation's T1 and T2 leave composition and their saved-state entries are unregistered with them.
    var generation by rememberSaveable { mutableIntStateOf(0) }
    return key(ownerKey, generation) { rememberShellGeneration(stores, ownerKey) { generation++ } }
}

@Composable
private fun rememberShellGeneration(
    stores: SessionEntryStores,
    ownerKey: String,
    onReset: () -> Unit,
): SkeinShellState {
    val entryState = Destination.entries.associateWith { key(it) { rememberSaveableStateHolder() } }
    val shell =
        rememberSaveable(saver = shellSaver(entryState, stores, onReset, ownerKey)) {
            SkeinShellState(SkeinNavigationState.initial(), entryState, stores, onReset, ownerKey)
        }
    DisposableEffect(shell) {
        val hook = stores.doOnLocked(shell::onLocked)
        onDispose { hook.dispose() }
    }
    return shell
}

private fun shellSaver(
    entryState: Map<Destination, SaveableStateHolder>,
    stores: SessionEntryStores,
    onReset: () -> Unit,
    ownerKey: String,
): Saver<SkeinShellState, Bundle> =
    Saver(
        save = {
            bundleOf(SkeinNavCodec.encode(it.nav)).apply {
                putInt(
                    LIST_VISIBILITY,
                    it.collapsedLists.fold(0) { bits, destination ->
                        bits or
                            (1 shl destination.ordinal)
                    },
                )
                putParcelableArrayList(
                    DRAFT_CHOICES,
                    it.newChatKnowledgeChoices.mapTo(ArrayList()) { (identity, enabled) ->
                        Bundle().apply {
                            putString("space", identity.first)
                            putString("draft", identity.second)
                            putInt("enabled", if (enabled) 1 else 0)
                        }
                    },
                )
            }
        },
        // Total (M4c): an unreadable Bundle restores the root stacks.
        restore = { saved ->
            val navigation =
                Bundle(saved).apply {
                    remove(LIST_VISIBILITY)
                    remove(DRAFT_CHOICES)
                }
            val nav =
                runCatching {
                    SkeinNavCodec.decode(
                        treeOf(navigation),
                    )
                }.getOrElse { SkeinNavigationState.initial() }
            SkeinShellState(nav, entryState, stores, onReset, ownerKey).apply {
                restorePreferences(saved)
            }
        },
    )

private const val LIST_VISIBILITY = "skein_list_visibility"
private const val DRAFT_CHOICES = "skein_draft_choices"
private const val MAX_DRAFT_CHOICES = 16

private fun validDraftPreferenceId(value: String): Boolean =
    value == "00000000-0000-0000-0000-000000000001" ||
        value == "00000000-0000-0000-0000-000000000002" ||
        SkeinId.parse(value) != null

/** The codec's saved form, 1:1: a map is a Bundle, a list an `ArrayList<Bundle>`, leaves `String`/`Int`. */
private fun bundleOf(tree: Map<*, *>): Bundle =
    Bundle().apply {
        for ((k, v) in tree) {
            val name = k as String
            when (v) {
                is String -> putString(name, v)
                is Int -> putInt(name, v)
                is List<*> -> putParcelableArrayList(name, v.mapTo(ArrayList()) { bundleOf(it as Map<*, *>) })
            }
        }
    }

@Suppress("DEPRECATION") // Bundle.get: the codec, not the Bundle, decides what a value may be.
private fun treeOf(value: Any?): Any? =
    when (value) {
        is Bundle -> value.keySet().associateWith { treeOf(value.get(it)) }
        is List<*> -> value.map(::treeOf)
        else -> value
    }

/**
 * B8's content-free batch kind lookup, with [spaceIds] read once for the
 * current Space. Missing or changed document kinds are sanitised by Navigator.
 * ponytail: a message focus degrades to the latest answer and model details
 * fall back to their root, until B8/B9 answer them.
 */
fun navKindsOf(
    repository: VaultRepository,
    spaceIds: suspend () -> Collection<String> = { emptyList() },
): suspend (Set<SkeinId>) -> Map<SkeinId, ObjectKind> =
    { ids ->
        val kinds = repository.kindsOf(ids.mapTo(linkedSetOf()) { it.value })
        val spaces = spaceIds().toSet()
        ids
            .mapNotNull { id ->
                kinds[id.value]?.let { id to it.objectKind }
                    ?: id.takeIf { it.value in spaces }?.let { it to ObjectKind.SPACE }
            }.toMap()
    }
