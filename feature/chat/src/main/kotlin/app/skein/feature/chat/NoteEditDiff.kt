package app.skein.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinButton
import app.skein.core.designsystem.components.SkeinOutlinedButton
import app.skein.core.designsystem.components.SkeinTextButton
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.LocalSkeinColors
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.DocId
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.core.model.PersonaId
import app.skein.core.model.TimelineFilter
import app.skein.core.model.VaultRepository
import kotlinx.coroutines.flow.first

public const val NOTE_DIFF_CARD_TEST_TAG: String = "app.skein.feature.chat.NoteEditDiffCard"
public const val NOTE_DIFF_APPROVE_TEST_TAG: String = "app.skein.feature.chat.NoteEditApprove"
public const val NOTE_DIFF_REJECT_TEST_TAG: String = "app.skein.feature.chat.NoteEditReject"

public enum class DiffLineKind {
    CONTEXT,
    REMOVED,
    ADDED,
}

public data class DiffLine(
    val kind: DiffLineKind,
    val text: String,
    val oldLineNumber: Int?,
    val newLineNumber: Int?,
)

public data class ProposedNoteEdit(
    val noteTitle: String,
    val proposedBody: String,
    val summary: String? = null,
)

public enum class NoteEditDecision {
    PENDING,
    SAVING,
    APPROVED,
    REJECTED,
    CONFLICT,
    FAILED,
}

/** Raised when the target note changed between rendering the diff and tapping Approve. */
public class NoteEditConflictException(
    message: String,
) : IllegalStateException(message)

/** Session-lived decision state for one proposed note edit card so LazyColumn recycling preserves it. */
public data class NoteEditCardState(
    val decision: NoteEditDecision = NoteEditDecision.PENDING,
    val writtenDocId: DocId? = null,
)

/** Finds a note by trimmed title strictly within [spaceId] (with default-Space equivalence when provided). */
public suspend fun findNoteInSpace(
    repository: VaultRepository,
    spaceId: PersonaId?,
    rawTitle: String,
    defaultSpaceId: PersonaId? = null,
): Document? {
    val normalizedTitle = normalizeProposedNoteTitle(rawTitle)
    val filterId =
        if (defaultSpaceId != null && (spaceId == defaultSpaceId || spaceId == null)) {
            null
        } else {
            spaceId
        }
    val notes =
        repository
            .observeTimeline(
                TimelineFilter(personaId = filterId, kinds = setOf(DocumentKind.NOTE)),
                limit = SPACE_NOTE_LOOKUP_LIMIT,
            ).first()
    return notes.firstOrNull {
        it.kind == DocumentKind.NOTE &&
            belongsToSpace(it.personaId, spaceId, defaultSpaceId) &&
            it.title.trim() == normalizedTitle
    }
}

internal fun normalizeProposedNoteTitle(rawTitle: String): String = rawTitle.trim().ifEmpty { "Untitled note" }

/**
 * Pure line-level LCS unified diff between [original] and [proposed].
 * Caps LCS table size on very long notes so UI rendering never stalls on-device.
 */
public fun computeUnifiedDiff(
    original: String,
    proposed: String,
): List<DiffLine> {
    val oldLines = if (original.isEmpty()) emptyList() else original.split('\n')
    val newLines = if (proposed.isEmpty()) emptyList() else proposed.split('\n')
    if (oldLines.isEmpty() && newLines.isEmpty()) return emptyList()
    if (oldLines.isEmpty()) {
        return newLines.mapIndexed { idx, line -> DiffLine(DiffLineKind.ADDED, line, null, idx + 1) }
    }
    if (newLines.isEmpty()) {
        return oldLines.mapIndexed { idx, line -> DiffLine(DiffLineKind.REMOVED, line, idx + 1, null) }
    }

    // Trim shared prefix & suffix before building the DP table.
    var prefix = 0
    val minLen = minOf(oldLines.size, newLines.size)
    while (prefix < minLen && oldLines[prefix] == newLines[prefix]) prefix++
    var suffix = 0
    while (suffix < minLen - prefix &&
        oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
    ) {
        suffix++
    }

    val result = mutableListOf<DiffLine>()
    for (i in 0 until prefix) {
        result += DiffLine(DiffLineKind.CONTEXT, oldLines[i], i + 1, i + 1)
    }

    val oldMid = oldLines.subList(prefix, oldLines.size - suffix)
    val newMid = newLines.subList(prefix, newLines.size - suffix)
    val m = oldMid.size
    val n = newMid.size
    if (m.toLong() * n.toLong() > MAX_LCS_CELLS) {
        oldMid.forEachIndexed { i, line -> result += DiffLine(DiffLineKind.REMOVED, line, prefix + i + 1, null) }
        newMid.forEachIndexed { j, line -> result += DiffLine(DiffLineKind.ADDED, line, null, prefix + j + 1) }
    } else {
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] =
                    if (oldMid[i] == newMid[j]) {
                        dp[i + 1][j + 1] + 1
                    } else {
                        maxOf(dp[i + 1][j], dp[i][j + 1])
                    }
            }
        }
        var i = 0
        var j = 0
        while (i < m && j < n) {
            when {
                oldMid[i] == newMid[j] -> {
                    result += DiffLine(DiffLineKind.CONTEXT, oldMid[i], prefix + i + 1, prefix + j + 1)
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> {
                    result += DiffLine(DiffLineKind.REMOVED, oldMid[i], prefix + i + 1, null)
                    i++
                }
                else -> {
                    result += DiffLine(DiffLineKind.ADDED, newMid[j], null, prefix + j + 1)
                    j++
                }
            }
        }
        while (i < m) {
            result += DiffLine(DiffLineKind.REMOVED, oldMid[i], prefix + i + 1, null)
            i++
        }
        while (j < n) {
            result += DiffLine(DiffLineKind.ADDED, newMid[j], null, prefix + j + 1)
            j++
        }
    }

    for (k in 0 until suffix) {
        val oldIdx = oldLines.size - suffix + k
        val newIdx = newLines.size - suffix + k
        result += DiffLine(DiffLineKind.CONTEXT, oldLines[oldIdx], oldIdx + 1, newIdx + 1)
    }
    return result
}

/**
 * Applies an explicitly user-approved [ProposedNoteEdit] atomically to [repository]:
 * updates the matching note in [spaceId] via [VaultRepository.replaceBody], or creates
 * a new note in [spaceId] if no note with that title exists in [spaceId] yet.
 *
 * When [checkBaseline] is true, verifies inside the vault transaction that the target note
 * still matches [expectedDocId] and [expectedOriginalBody] so concurrent edits are never
 * silently clobbered. Never called without user approval.
 */
public suspend fun applyProposedNoteEdit(
    repository: VaultRepository,
    spaceId: PersonaId?,
    proposal: ProposedNoteEdit,
    expectedDocId: DocId? = null,
    expectedOriginalBody: String? = null,
    checkBaseline: Boolean = false,
    defaultSpaceId: PersonaId? = null,
): Document {
    val normalizedTitle = normalizeProposedNoteTitle(proposal.noteTitle)
    var written: Document? = null
    repository.transaction {
        val existing = findNoteInSpace(repository, spaceId, normalizedTitle, defaultSpaceId)
        if (checkBaseline) {
            if (expectedDocId == null) {
                if (existing != null) {
                    throw NoteEditConflictException("A note with this title was created since the diff loaded.")
                }
            } else {
                if (existing == null ||
                    existing.id != expectedDocId ||
                    existing.bodyMd.orEmpty() != expectedOriginalBody.orEmpty()
                ) {
                    throw NoteEditConflictException("This note changed since the diff loaded.")
                }
            }
        }
        written =
            if (existing != null && existing.kind == DocumentKind.NOTE) {
                repository.replaceBody(existing.id, proposal.proposedBody)
            } else {
                repository.createDocument(
                    NewDocument(
                        kind = DocumentKind.NOTE,
                        title = normalizedTitle,
                        bodyMd = proposal.proposedBody,
                        personaId = spaceId,
                    ),
                )
            }
    }
    return requireNotNull(written)
}

/**
 * T3 Code-style unified diff card for a proposed vault note edit, with explicit
 * Approve and Reject buttons. Nothing writes to the vault until Approve is tapped.
 */
@Composable
public fun NoteEditDiffCard(
    proposal: ProposedNoteEdit,
    originalBody: String?,
    decision: NoteEditDecision,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenNote: ((DocId) -> Unit)? = null,
    writtenDocId: DocId? = null,
    isLoading: Boolean = false,
) {
    val diff =
        remember(
            originalBody,
            proposal.proposedBody,
        ) { computeUnifiedDiff(originalBody.orEmpty(), proposal.proposedBody) }
    val addedCount = remember(diff) { diff.count { it.kind == DiffLineKind.ADDED } }
    val removedCount = remember(diff) { diff.count { it.kind == DiffLineKind.REMOVED } }
    val colors = MaterialTheme.colorScheme
    val extended = LocalSkeinColors.current
    val shape = MaterialTheme.shapes.small
    var expanded by remember(proposal) { mutableStateOf(true) }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(NOTE_DIFF_CARD_TEST_TAG)
                .clip(shape)
                .background(colors.surfaceContainerLow)
                .border(SkeinSize.hairline, colors.outlineVariant, shape),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
        ) {
            Icon(
                painter = painterResource(SkeinIcons.Note),
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(SkeinSize.iconChip),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = proposal.noteTitle,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val originLabel =
                    when {
                        isLoading -> "Checking note…"
                        originalBody == null -> "New note"
                        else -> "Update note"
                    }
                Text(
                    text = if (isLoading) originLabel else "$originLabel · +$addedCount / -$removedCount",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
            if (decision == NoteEditDecision.APPROVED && writtenDocId != null && onOpenNote != null) {
                SkeinOutlinedButton(onClick = { onOpenNote(writtenDocId) }) {
                    Text("Open")
                }
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
        if (expanded) {
            var showAllDiffLines by remember(proposal, originalBody) { mutableStateOf(false) }
            val focusedRows = remember(diff) { buildFocusedDiffRows(diff) }
            val visibleRows =
                if (showAllDiffLines) focusedRows else focusedRows.take(MAX_PREVIEW_LINES)
            Column(Modifier.fillMaxWidth().padding(vertical = SkeinSpacing.space4)) {
                visibleRows.forEach { row ->
                    when (row) {
                        is FocusedDiffRow.Skipped -> {
                            Text(
                                text = "… ${row.count} unchanged lines",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                modifier =
                                    Modifier.padding(
                                        horizontal = SkeinSpacing.space12,
                                        vertical = 2.dp,
                                    ),
                            )
                        }
                        is FocusedDiffRow.Line -> {
                            val line = row.line
                            val bg =
                                when (line.kind) {
                                    DiffLineKind.ADDED -> extended.successContainer.copy(alpha = 0.45f)
                                    DiffLineKind.REMOVED -> colors.errorContainer.copy(alpha = 0.55f)
                                    DiffLineKind.CONTEXT -> Color.Transparent
                                }
                            val fg =
                                when (line.kind) {
                                    DiffLineKind.ADDED -> extended.onSuccessContainer
                                    DiffLineKind.REMOVED -> colors.onErrorContainer
                                    DiffLineKind.CONTEXT -> colors.onSurfaceVariant
                                }
                            val prefix =
                                when (line.kind) {
                                    DiffLineKind.ADDED -> "+"
                                    DiffLineKind.REMOVED -> "-"
                                    DiffLineKind.CONTEXT -> " "
                                }
                            Text(
                                text = "$prefix ${line.text}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = fg,
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .background(bg)
                                        .padding(horizontal = SkeinSpacing.space12, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (focusedRows.size > MAX_PREVIEW_LINES) {
                    SkeinTextButton(
                        onClick = { showAllDiffLines = !showAllDiffLines },
                        modifier = Modifier.padding(horizontal = SkeinSpacing.space4),
                    ) {
                        Text(
                            if (showAllDiffLines) {
                                "Show fewer lines"
                            } else {
                                "Show all ${focusedRows.size} diff lines"
                            },
                        )
                    }
                }
            }
            HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
        ) {
            when (decision) {
                NoteEditDecision.PENDING,
                NoteEditDecision.SAVING,
                NoteEditDecision.CONFLICT,
                NoteEditDecision.FAILED,
                -> {
                    val busy = isLoading || decision == NoteEditDecision.SAVING
                    SkeinButton(
                        onClick = onApprove,
                        enabled = !busy,
                        modifier = Modifier.testTag(NOTE_DIFF_APPROVE_TEST_TAG),
                    ) {
                        Text(if (decision == NoteEditDecision.SAVING) "Saving…" else "Approve & save")
                    }
                    SkeinOutlinedButton(
                        onClick = onReject,
                        enabled = decision != NoteEditDecision.SAVING,
                        modifier = Modifier.testTag(NOTE_DIFF_REJECT_TEST_TAG),
                    ) {
                        Text("Reject")
                    }
                    if (decision == NoteEditDecision.CONFLICT) {
                        Text(
                            text = "Note changed — diff refreshed",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.error,
                        )
                    } else if (decision == NoteEditDecision.FAILED) {
                        Text(
                            text = "Couldn't save",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.error,
                        )
                    }
                }
                NoteEditDecision.APPROVED -> {
                    Icon(
                        painter = painterResource(SkeinIcons.Check),
                        contentDescription = null,
                        tint = extended.success,
                        modifier = Modifier.size(SkeinSize.iconChip),
                    )
                    Text(
                        text = "Saved to vault",
                        style = MaterialTheme.typography.labelMedium,
                        color = extended.success,
                    )
                }
                NoteEditDecision.REJECTED -> {
                    Text(
                        text = "Edit rejected — vault unchanged",
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal sealed interface FocusedDiffRow {
    data class Line(
        val line: DiffLine,
    ) : FocusedDiffRow

    data class Skipped(
        val count: Int,
    ) : FocusedDiffRow
}

/**
 * Collapses long unchanged `CONTEXT` stretches while keeping every changed line
 * plus [contextRadius] surrounding lines visible, so edits past line 40 are never hidden.
 */
internal fun buildFocusedDiffRows(
    diff: List<DiffLine>,
    contextRadius: Int = 2,
): List<FocusedDiffRow> {
    if (diff.isEmpty()) return emptyList()
    val hasChanges = diff.any { it.kind != DiffLineKind.CONTEXT }
    if (!hasChanges) return diff.map { FocusedDiffRow.Line(it) }
    val keep = BooleanArray(diff.size)
    for (i in diff.indices) {
        if (diff[i].kind != DiffLineKind.CONTEXT) {
            val from = (i - contextRadius).coerceAtLeast(0)
            val to = (i + contextRadius).coerceAtMost(diff.lastIndex)
            for (k in from..to) keep[k] = true
        }
    }
    val out = mutableListOf<FocusedDiffRow>()
    var i = 0
    while (i < diff.size) {
        if (keep[i]) {
            out += FocusedDiffRow.Line(diff[i])
            i++
        } else {
            val start = i
            while (i < diff.size && !keep[i]) i++
            out += FocusedDiffRow.Skipped(i - start)
        }
    }
    return out
}

private const val MAX_LCS_CELLS = 40_000L
private const val MAX_PREVIEW_LINES = 40
private const val SPACE_NOTE_LOOKUP_LIMIT = 500
