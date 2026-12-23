package app.skein.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.DocId
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind

public const val BRANCH_TREE_DIALOG_TEST_TAG: String = "app.skein.feature.chat.BranchTreeDialog"

public fun branchTreeNodeTestTag(docId: DocId): String = "app.skein.feature.chat.BranchTreeNode.$docId"

public enum class BranchNodeKind(
    public val label: String,
) {
    ROOT("Root"),
    BRANCH("Branch"),
    COMPACTED("Compacted"),
    SIDE("Side"),
}

public data class BranchTreeNode(
    val docId: DocId,
    val title: String,
    val depth: Int,
    val kind: BranchNodeKind,
    val isCurrent: Boolean,
    val needsApproval: Boolean,
)

/**
 * Pure, cycle-safe conversation tree builder over all chats in the same Space.
 * Walks [ChatThreadMetadata.forkedFromChatId] and [ChatThreadMetadata.parentChatId]
 * up to the family root and returns a depth-ordered DFS listing.
 */
public fun buildConversationTree(
    allChats: List<Document>,
    focusChatId: DocId,
): List<BranchTreeNode> {
    val chatById = allChats.filter { it.kind == DocumentKind.CHAT }.associateBy { it.id }
    val focus = chatById[focusChatId] ?: return emptyList()
    val spaceId = focus.personaId
    val spaceChats = chatById.values.filter { it.personaId == spaceId }.associateBy { it.id }

    fun parentIdOf(doc: Document): DocId? {
        val candidate =
            ChatThreadMetadata.forkedFromChatId(doc)
                ?: ChatThreadMetadata.parentChatId(doc)
                ?: return null
        return candidate.takeIf { it != doc.id && it in spaceChats }
    }

    var rootId = focusChatId
    val seenAncestors = hashSetOf(rootId)
    while (true) {
        val parent = spaceChats[rootId]?.let(::parentIdOf) ?: break
        if (!seenAncestors.add(parent)) break
        rootId = parent
    }

    val childrenByParent = mutableMapOf<DocId, MutableList<Document>>()
    for (doc in spaceChats.values.sortedBy { it.createdAt }) {
        val parent = parentIdOf(doc) ?: continue
        childrenByParent.getOrPut(parent) { mutableListOf() }.add(doc)
    }

    val result = mutableListOf<BranchTreeNode>()
    val visited = hashSetOf<DocId>()

    fun dfs(
        docId: DocId,
        depth: Int,
    ) {
        if (!visited.add(docId)) return
        val doc = spaceChats[docId] ?: return
        val kind =
            when {
                depth == 0 -> BranchNodeKind.ROOT
                ChatThreadMetadata.parentChatId(doc) != null -> BranchNodeKind.SIDE
                doc.title.endsWith("(compacted)") -> BranchNodeKind.COMPACTED
                else -> BranchNodeKind.BRANCH
            }
        result +=
            BranchTreeNode(
                docId = doc.id,
                title = doc.title.ifBlank { "Untitled chat" },
                depth = depth.coerceAtMost(MAX_TREE_DEPTH),
                kind = kind,
                isCurrent = doc.id == focusChatId,
                needsApproval = ChatThreadMetadata.needsApproval(doc),
            )
        childrenByParent[docId].orEmpty().forEach { child ->
            dfs(child.id, depth + 1)
        }
    }

    dfs(rootId, 0)
    return result
}

@Composable
public fun ChatBranchTreeDialog(
    nodes: List<BranchTreeNode>,
    onSelectChat: (DocId) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(SkeinSpacing.space16)
                    .testTag(BRANCH_TREE_DIALOG_TEST_TAG),
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(SkeinSize.hairline, colors.outlineVariant),
            color = colors.surface,
            tonalElevation = 0.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
                ) {
                    Icon(
                        painter = painterResource(SkeinIcons.Graph),
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(SkeinSize.iconStandard),
                    )
                    Column(Modifier.weight(1f)) {
                        Text("Branch tree", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (nodes.size == 1) "No branches from this chat yet" else "${nodes.size} linked threads",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            painter = painterResource(SkeinIcons.Close),
                            contentDescription = "Close branch tree",
                            modifier = Modifier.size(SkeinSize.iconStandard),
                        )
                    }
                }
                HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                            .padding(SkeinSpacing.space12),
                ) {
                    items(nodes, key = { it.docId }) { node ->
                        val shape = MaterialTheme.shapes.small
                        val indent = (node.depth * 16).dp
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(start = indent)
                                    .clip(shape)
                                    .background(
                                        if (node.isCurrent) colors.secondaryContainer else colors.surfaceContainerLow,
                                    ).border(SkeinSize.hairline, colors.outlineVariant, shape)
                                    .clickable(role = Role.Button) {
                                        onSelectChat(node.docId)
                                        onDismiss()
                                    }.testTag(branchTreeNodeTestTag(node.docId))
                                    .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = node.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (node.isCurrent) colors.onSecondaryContainer else colors.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val subtitle =
                                    buildList {
                                        add(node.kind.label)
                                        if (node.isCurrent) add("Current")
                                        if (node.needsApproval) add("Review")
                                    }.joinToString(" · ")
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val MAX_TREE_DEPTH = 6
