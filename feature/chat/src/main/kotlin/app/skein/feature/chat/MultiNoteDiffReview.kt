package app.skein.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.skein.core.designsystem.components.SkeinButton
import app.skein.core.designsystem.components.SkeinOutlinedButton
import app.skein.core.designsystem.components.SkeinTextButton
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.DocId
import app.skein.core.model.PersonaId
import app.skein.core.model.VaultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

public const val MULTI_DIFF_BAR_TEST_TAG: String = "app.skein.feature.chat.MultiNoteDiffBar"
public const val MULTI_DIFF_REVIEW_ALL_TEST_TAG: String = "app.skein.feature.chat.MultiNoteDiffReviewAll"
public const val MULTI_DIFF_APPROVE_ALL_TEST_TAG: String = "app.skein.feature.chat.MultiNoteDiffApproveAll"
public const val MULTI_DIFF_DIALOG_TEST_TAG: String = "app.skein.feature.chat.MultiNoteDiffDialog"

/** One indexed proposed note edit inside an assistant message with multiple edits. */
public data class IndexedNoteEdit(
    val stateKey: String,
    val proposal: ProposedNoteEdit,
)

/**
 * Compact summary bar shown above an assistant bubble's cards when 2+ notes
 * are proposed for edit in a single turn: offers "Review all" (full diff sheet)
 * and "Approve all" with Space-scoped baseline conflict verification.
 */
@Composable
internal fun MultiNoteDiffReviewBar(
    edits: List<IndexedNoteEdit>,
    persistedStates: MutableMap<String, NoteEditCardState>?,
    vaultRepository: VaultRepository?,
    spaceId: PersonaId?,
    onOpenSource: ((DocId) -> Unit)?,
    modifier: Modifier = Modifier,
    defaultSpaceId: PersonaId? = null,
    onApprovalResolved: (() -> Unit)? = null,
) {
    if (edits.size < 2) return
    val fallbackStates = remember(edits) { mutableStateMapOf<String, NoteEditCardState>() }
    val states = persistedStates ?: fallbackStates
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    var showReviewSheet by remember(edits) { mutableStateOf(false) }

    val approvedCount =
        edits.count { states[it.stateKey]?.decision == NoteEditDecision.APPROVED }
    val rejectedCount =
        edits.count { states[it.stateKey]?.decision == NoteEditDecision.REJECTED }
    val pendingCount = edits.size - approvedCount - rejectedCount

    Column(
        verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(MULTI_DIFF_BAR_TEST_TAG)
                .clip(shape)
                .background(colors.surfaceContainerHigh)
                .border(SkeinSize.hairline, colors.outlineVariant, shape)
                .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                painter = painterResource(SkeinIcons.Note),
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(SkeinSize.iconChip),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = "${edits.size} note edits proposed",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$approvedCount saved · $pendingCount pending",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            SkeinOutlinedButton(
                onClick = { showReviewSheet = true },
                modifier = Modifier.testTag(MULTI_DIFF_REVIEW_ALL_TEST_TAG),
            ) {
                Text("Review all")
            }
        }
    }

    if (showReviewSheet) {
        MultiNoteDiffReviewDialog(
            edits = edits,
            persistedStates = states,
            vaultRepository = vaultRepository,
            spaceId = spaceId,
            onOpenSource = onOpenSource,
            onDismiss = { showReviewSheet = false },
            defaultSpaceId = defaultSpaceId,
            onApprovalResolved = onApprovalResolved,
        )
    }
}

/**
 * Full-screen T3-style Multi-File Diff Review dialog listing every proposed note
 * edit in the turn, loading Space-scoped baselines, and allowing batch "Approve all"
 * or per-note Approve / Reject without clobbering concurrent edits.
 */
@Composable
public fun MultiNoteDiffReviewDialog(
    edits: List<IndexedNoteEdit>,
    persistedStates: MutableMap<String, NoteEditCardState>?,
    vaultRepository: VaultRepository?,
    spaceId: PersonaId?,
    onOpenSource: ((DocId) -> Unit)?,
    onDismiss: () -> Unit,
    defaultSpaceId: PersonaId? = null,
    onApprovalResolved: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val fallbackStates = remember(edits) { mutableStateMapOf<String, NoteEditCardState>() }
    val states = persistedStates ?: fallbackStates
    val baselines =
        remember(edits, vaultRepository, spaceId, defaultSpaceId) {
            mutableStateMapOf<String, Pair<DocId?, String?>>()
        }
    var loadingBaselines by remember(edits, vaultRepository, spaceId, defaultSpaceId) {
        mutableStateOf(vaultRepository != null)
    }
    var batchBusy by remember { mutableStateOf(false) }

    LaunchedEffect(edits, vaultRepository, spaceId, defaultSpaceId) {
        if (vaultRepository == null) {
            loadingBaselines = false
            return@LaunchedEffect
        }
        loadingBaselines = true
        try {
            edits.forEach { edit ->
                val existing = findNoteInSpace(vaultRepository, spaceId, edit.proposal.noteTitle, defaultSpaceId)
                baselines[edit.stateKey] = existing?.id to existing?.bodyMd
            }
        } finally {
            loadingBaselines = false
        }
    }

    fun checkAllResolved() {
        val allResolved =
            edits.all { edit ->
                val d = states[edit.stateKey]?.decision
                d == NoteEditDecision.APPROVED || d == NoteEditDecision.REJECTED
            }
        if (allResolved) onApprovalResolved?.invoke()
    }

    suspend fun approveSingle(edit: IndexedNoteEdit) {
        val repo = vaultRepository ?: return
        val currentState = states[edit.stateKey] ?: NoteEditCardState()
        if (currentState.decision == NoteEditDecision.APPROVED ||
            currentState.decision == NoteEditDecision.REJECTED ||
            currentState.decision == NoteEditDecision.SAVING
        ) {
            return
        }
        states[edit.stateKey] = currentState.copy(decision = NoteEditDecision.SAVING)
        val baseline = baselines[edit.stateKey]
        try {
            val doc =
                applyProposedNoteEdit(
                    repository = repo,
                    spaceId = spaceId,
                    proposal = edit.proposal,
                    expectedDocId = baseline?.first,
                    expectedOriginalBody = baseline?.second,
                    checkBaseline = true,
                    defaultSpaceId = defaultSpaceId,
                )
            baselines[edit.stateKey] = doc.id to doc.bodyMd
            states[edit.stateKey] = NoteEditCardState(NoteEditDecision.APPROVED, doc.id)
            checkAllResolved()
        } catch (cancelled: CancellationException) {
            if (states[edit.stateKey]?.decision == NoteEditDecision.SAVING) {
                states[edit.stateKey] = currentState.copy(decision = NoteEditDecision.PENDING)
            }
            throw cancelled
        } catch (_: NoteEditConflictException) {
            val refreshed =
                runCatching { findNoteInSpace(repo, spaceId, edit.proposal.noteTitle, defaultSpaceId) }.getOrNull()
            baselines[edit.stateKey] = refreshed?.id to refreshed?.bodyMd
            states[edit.stateKey] = currentState.copy(decision = NoteEditDecision.CONFLICT)
        } catch (_: Exception) {
            states[edit.stateKey] = currentState.copy(decision = NoteEditDecision.FAILED)
        }
    }

    val pendingEdits =
        edits.filter { edit ->
            val d = states[edit.stateKey]?.decision ?: NoteEditDecision.PENDING
            d != NoteEditDecision.APPROVED && d != NoteEditDecision.REJECTED
        }

    Dialog(
        onDismissRequest = { if (!batchBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(SkeinSpacing.space12)
                    .testTag(MULTI_DIFF_DIALOG_TEST_TAG),
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(SkeinSize.hairline, MaterialTheme.colorScheme.outlineVariant),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 0.dp,
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Review ${edits.size} note edits",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = "Every edit stays inside this Space and checks for conflicts before saving.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (pendingEdits.isNotEmpty() && vaultRepository != null) {
                        SkeinButton(
                            enabled = !loadingBaselines && !batchBusy,
                            onClick = {
                                val snapshotPending = pendingEdits.toList()
                                batchBusy = true
                                scope.launch {
                                    try {
                                        for (edit in snapshotPending) {
                                            approveSingle(edit)
                                        }
                                    } finally {
                                        batchBusy = false
                                    }
                                }
                            },
                            modifier = Modifier.testTag(MULTI_DIFF_APPROVE_ALL_TEST_TAG),
                        ) {
                            Text(if (batchBusy) "Saving…" else "Approve all (${pendingEdits.size})")
                        }
                    }
                    if (pendingEdits.isNotEmpty()) {
                        SkeinTextButton(
                            enabled = !batchBusy,
                            onClick = {
                                pendingEdits.forEach { edit ->
                                    states[edit.stateKey] = NoteEditCardState(NoteEditDecision.REJECTED)
                                }
                                checkAllResolved()
                            },
                        ) {
                            Text("Reject all")
                        }
                    }
                    IconButton(onClick = onDismiss, enabled = !batchBusy) {
                        Icon(
                            painter = painterResource(SkeinIcons.Close),
                            contentDescription = "Close diff review",
                            modifier = Modifier.size(SkeinSize.iconStandard),
                        )
                    }
                }
                HorizontalDivider(thickness = SkeinSize.hairline, color = MaterialTheme.colorScheme.outlineVariant)
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space12),
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(SkeinSpacing.space12),
                ) {
                    itemsIndexed(edits, key = { _, e -> e.stateKey }) { _, edit ->
                        val cardState = states[edit.stateKey] ?: NoteEditCardState()
                        val baseline = baselines[edit.stateKey]
                        NoteEditDiffCard(
                            proposal = edit.proposal,
                            originalBody = baseline?.second,
                            decision = cardState.decision,
                            isLoading = loadingBaselines || batchBusy,
                            onApprove = {
                                if (!batchBusy) scope.launch { approveSingle(edit) }
                            },
                            onReject = {
                                if (!batchBusy) {
                                    states[edit.stateKey] = cardState.copy(decision = NoteEditDecision.REJECTED)
                                    checkAllResolved()
                                }
                            },
                            onOpenNote = onOpenSource,
                            writtenDocId = cardState.writtenDocId,
                        )
                    }
                }
            }
        }
    }
}
