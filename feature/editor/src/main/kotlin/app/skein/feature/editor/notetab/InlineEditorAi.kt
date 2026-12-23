package app.skein.feature.editor.notetab

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinButton
import app.skein.core.designsystem.components.SkeinDropdownMenu
import app.skein.core.designsystem.components.SkeinOutlinedButton
import app.skein.core.designsystem.components.rememberSkeinMenuAnchor
import app.skein.core.designsystem.components.skeinMenuAnchor
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.LocalSkeinColors
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.PersonaId

public const val INLINE_AI_BUTTON_TEST_TAG: String = "app.skein.feature.editor.notetab.InlineAiButton"
public const val INLINE_AI_DIFF_CARD_TEST_TAG: String = "app.skein.feature.editor.notetab.InlineAiDiffCard"
public const val INLINE_AI_ACCEPT_TEST_TAG: String = "app.skein.feature.editor.notetab.InlineAiAccept"
public const val INLINE_AI_DISCARD_TEST_TAG: String = "app.skein.feature.editor.notetab.InlineAiDiscard"

/** Built-in inline Markdown transformations inside the note editor (approval-gated, zero chat clutter). */
public enum class InlineAiAction(
    public val label: String,
    public val instruction: String,
) {
    IMPROVE(
        label = "Improve writing",
        instruction =
            "Improve clarity, grammar, and flow of the selected Markdown while preserving meaning, " +
                "exact names, dates, numbers, and [[wikilinks]]. Return only the revised Markdown text.",
    ),
    SUMMARIZE(
        label = "Summarize",
        instruction =
            "Summarize the selected Markdown into concise bullet points preserving exact names, " +
                "dates, and numbers. Return only the Markdown summary.",
    ),
    EXTRACT_TASKS(
        label = "Extract tasks",
        instruction =
            "Extract concrete action items from the selected Markdown as a Markdown task list " +
                "using `- [ ] ` checkboxes. Return only the task list.",
    ),
    CLARIFY(
        label = "Clarify & structure",
        instruction =
            "Restructure the selected Markdown with clear headings and concise bullet points " +
                "without losing facts or [[wikilinks]]. Return only the restructured Markdown.",
    ),
}

/**
 * Vault- and inference-agnostic inline AI runner wired by `:app` (backed by `SendPipeline.runEphemeral`).
 * Works offline with local GGUF models in Private Skein and with `Mac · gemma4:26b` in Skein Field.
 */
public fun interface InlineAiRunner {
    public suspend fun transform(
        action: InlineAiAction,
        noteTitle: String,
        selectedText: String,
        fullNoteContext: String,
        spaceId: PersonaId?,
    ): Result<String>
}

internal data class InlineAiProposal(
    val action: InlineAiAction,
    val startOffset: Int,
    val endOffset: Int,
    val originalText: String,
    val proposedText: String,
)

internal enum class InlineDiffKind { CONTEXT, ADDED, REMOVED }

internal data class InlineDiffLine(
    val kind: InlineDiffKind,
    val text: String,
)

/** Strips any leading YAML frontmatter fence when replacing a note body that had no frontmatter. */
internal fun stripLeadingFrontmatterBlock(text: String): String {
    val normalized = text.replace("\r\n", "\n")
    if (!normalized.startsWith("---\n")) return text
    val endIdx = normalized.indexOf("\n---", startIndex = 4)
    if (endIdx < 0) return text
    val after = endIdx + 4
    return when {
        after >= normalized.length -> ""
        normalized[after] == '\n' -> normalized.substring(after + 1).trimStart('\n')
        else -> text
    }
}

internal data class InlineDiffResult(
    val lines: List<InlineDiffLine>,
    val truncatedCount: Int,
)

/** Compact line diff between [original] and [proposed] for inline approval preview. */
internal fun computeInlineDiff(
    original: String,
    proposed: String,
    maxLines: Int = 80,
): InlineDiffResult {
    val a = if (original.isEmpty()) emptyList() else original.split('\n')
    val b = if (proposed.isEmpty()) emptyList() else proposed.split('\n')
    if (a.size * b.size > 16_000) {
        val fallback = mutableListOf<InlineDiffLine>()
        a.take(maxLines / 2).forEach { fallback += InlineDiffLine(InlineDiffKind.REMOVED, it) }
        b.take(maxLines / 2).forEach { fallback += InlineDiffLine(InlineDiffKind.ADDED, it) }
        val total = a.size + b.size
        return InlineDiffResult(fallback, (total - fallback.size).coerceAtLeast(0))
    }
    val dp = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in a.lastIndex downTo 0) {
        for (j in b.lastIndex downTo 0) {
            dp[i][j] = if (a[i] == b[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
    }
    val all = mutableListOf<InlineDiffLine>()
    var i = 0
    var j = 0
    while (i < a.size || j < b.size) {
        when {
            i < a.size && j < b.size && a[i] == b[j] -> {
                all += InlineDiffLine(InlineDiffKind.CONTEXT, a[i])
                i++
                j++
            }
            j < b.size && (i == a.size || dp[i][j + 1] >= dp[i + 1][j]) -> {
                all += InlineDiffLine(InlineDiffKind.ADDED, b[j])
                j++
            }
            else -> {
                all += InlineDiffLine(InlineDiffKind.REMOVED, a[i])
                i++
            }
        }
    }
    return if (all.size > maxLines) {
        InlineDiffResult(all.take(maxLines), all.size - maxLines)
    } else {
        InlineDiffResult(all, 0)
    }
}

@Composable
internal fun InlineAiMenuButton(
    enabled: Boolean,
    busy: Boolean,
    hasSelection: Boolean,
    canTransform: Boolean,
    onRunAction: (InlineAiAction) -> Unit,
    onAskInChat: (() -> Unit)?,
) {
    var expanded by remember { mutableStateOf(false) }
    val anchor = rememberSkeinMenuAnchor()
    Box(Modifier.skeinMenuAnchor(anchor)) {
        IconButton(
            onClick = { expanded = true },
            enabled = enabled && !busy,
            modifier = Modifier.size(40.dp).testTag(INLINE_AI_BUTTON_TEST_TAG),
        ) {
            Icon(
                painter = painterResource(SkeinIcons.AiOutput),
                contentDescription = "Inline AI actions",
                tint = if (busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SkeinDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            anchorBounds = anchor.boundsInWindow,
        ) {
            if (canTransform) {
                val scopeHint = if (hasSelection) "Selection" else "Entire note"
                InlineAiAction.entries.forEach { action ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(action.label, style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    scopeHint,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        leadingIcon = { Icon(painterResource(SkeinIcons.AiOutput), contentDescription = null) },
                        onClick = {
                            expanded = false
                            onRunAction(action)
                        },
                    )
                }
            }
            if (onAskInChat != null) {
                if (canTransform) HorizontalDivider()
                DropdownMenuItem(
                    text = {
                        Text(
                            if (hasSelection) "Ask Skein about selection" else "Ask Skein about note",
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    },
                    leadingIcon = { Icon(painterResource(SkeinIcons.Chat), contentDescription = null) },
                    onClick = {
                        expanded = false
                        onAskInChat()
                    },
                )
            }
        }
    }
}

/** Flat, approval-gated inline diff preview banner shown above [SkeinEditor] before applying AI edits. */
@Composable
internal fun InlineAiDiffCard(
    actionLabel: String,
    originalText: String,
    proposedText: String,
    onAccept: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val extended = LocalSkeinColors.current
    val shape = MaterialTheme.shapes.small
    val diffResult = remember(originalText, proposedText) { computeInlineDiff(originalText, proposedText) }
    val diffLines = diffResult.lines
    val addedCount = diffLines.count { it.kind == InlineDiffKind.ADDED }
    val removedCount = diffLines.count { it.kind == InlineDiffKind.REMOVED }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8)
                .testTag(INLINE_AI_DIFF_CARD_TEST_TAG)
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
                painter = painterResource(SkeinIcons.AiOutput),
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(SkeinSize.iconChip),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    text = "AI preview · $actionLabel",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "+$addedCount / -$removedCount lines · Review before replacing",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = SkeinSpacing.space4),
        ) {
            diffLines.forEach { line ->
                val bg =
                    when (line.kind) {
                        InlineDiffKind.ADDED -> extended.success.copy(alpha = 0.12f)
                        InlineDiffKind.REMOVED -> colors.errorContainer.copy(alpha = 0.55f)
                        InlineDiffKind.CONTEXT -> colors.surfaceContainerLow
                    }
                val fg =
                    when (line.kind) {
                        InlineDiffKind.ADDED -> extended.success
                        InlineDiffKind.REMOVED -> colors.error
                        InlineDiffKind.CONTEXT -> colors.onSurfaceVariant
                    }
                val prefix =
                    when (line.kind) {
                        InlineDiffKind.ADDED -> "+"
                        InlineDiffKind.REMOVED -> "-"
                        InlineDiffKind.CONTEXT -> " "
                    }
                Text(
                    text = "$prefix ${line.text}",
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = fg,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(bg)
                            .padding(horizontal = SkeinSpacing.space12, vertical = 1.dp),
                )
            }
            if (diffResult.truncatedCount > 0) {
                Text(
                    text = "… ${diffResult.truncatedCount} more lines",
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = SkeinSpacing.space12, vertical = 4.dp),
                )
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
        ) {
            SkeinButton(
                onClick = onAccept,
                modifier = Modifier.testTag(INLINE_AI_ACCEPT_TEST_TAG),
            ) {
                Text("Accept & replace")
            }
            SkeinOutlinedButton(
                onClick = onDiscard,
                modifier = Modifier.testTag(INLINE_AI_DISCARD_TEST_TAG),
            ) {
                Text("Discard")
            }
        }
    }
}
