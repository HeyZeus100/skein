package app.skein.feature.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinDropdownMenu
import app.skein.core.designsystem.components.rememberSkeinMenuAnchor
import app.skein.core.designsystem.components.skeinFocusRing
import app.skein.core.designsystem.components.skeinMenuAnchor
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.EngineState

/** Session-only display data. No model ids, paths, or default-model assumptions reach the header. */
public sealed interface ChatModelStatus {
    /** A standalone host has no engine observation; this does not mean the engine is unloaded. */
    public data object Unavailable : ChatModelStatus

    public data class Observed(
        public val state: EngineState,
        public val displayName: String? = null,
    ) : ChatModelStatus
}

/** One installed model selectable from the in-composer picker. */
public data class ChatModelChoice(
    val id: String,
    val displayName: String,
    val isSelected: Boolean,
    val isLoaded: Boolean = false,
)

public const val CHAT_MODEL_STATUS_TEST_TAG: String = "chat_model_status"
public const val CHAT_MODEL_PICKER_MENU_TEST_TAG: String = "chat_model_picker_menu"

/** Only the session controller's active per-chat states establish ownership of generation. */
internal fun ChatModelStatus.Observed.activity(turn: ChatTurnState?): String =
    when (state) {
        EngineState.UNLOADED -> "No model loaded"
        EngineState.LOADING -> "Loading"
        EngineState.READY -> "Loaded"
        EngineState.GENERATING ->
            if (turn is ChatTurnState.Thinking || turn is ChatTurnState.Streaming) "Answering" else "Busy"
        EngineState.ERROR -> "Model unavailable"
    }

/**
 * The model and what it is doing. [compact] is the one-line form shown inside
 * the composer card; when [availableModels] or [onManageModels] are supplied,
 * tapping it opens a T3 Code-style in-composer model picker. The observed
 * activity stays accurate for TalkBack in every form.
 */
@Composable
internal fun ChatModelIndicator(
    status: ChatModelStatus,
    modifier: Modifier = Modifier,
    ownedTurn: ChatTurnState? = null,
    compact: Boolean = false,
    selectedModelName: String? = null,
    availableModels: List<ChatModelChoice> = emptyList(),
    onSelectModel: ((String) -> Unit)? = null,
    onManageModels: (() -> Unit)? = null,
) {
    val observed = status as? ChatModelStatus.Observed
    val interactive = compact && ((onSelectModel != null && availableModels.isNotEmpty()) || onManageModels != null)
    if (observed == null && !interactive) return

    val isRemoteSelection = selectedModelName?.startsWith("Mac · ") == true
    val activity =
        if (isRemoteSelection) {
            if (ownedTurn is ChatTurnState.Thinking || ownedTurn is ChatTurnState.Streaming) "Answering" else "Remote"
        } else {
            observed?.activity(ownedTurn)
        }
    val observedName = observed?.displayName.takeUnless { observed?.state == EngineState.UNLOADED }
    val description =
        when {
            isRemoteSelection -> "$selectedModelName. $activity"
            observed == null -> selectedModelName ?: "Choose model"
            observedName == null -> activity ?: "No model loaded"
            else -> "$observedName. $activity"
        }

    if (compact) {
        val visibleLabel =
            when {
                isRemoteSelection ->
                    if (ownedTurn is ChatTurnState.Thinking || ownedTurn is ChatTurnState.Streaming) {
                        "Answering"
                    } else {
                        selectedModelName ?: "Mac"
                    }
                observed == null -> selectedModelName ?: "Choose model"
                observed.state == EngineState.GENERATING || observed.state == EngineState.LOADING ->
                    activity ?: "Working"
                observedName != null && observed.state == EngineState.READY -> selectedModelName ?: observedName
                selectedModelName != null && observed.state == EngineState.UNLOADED -> selectedModelName
                else -> activity ?: "No model loaded"
            }
        if (!interactive) {
            Text(
                text = visibleLabel,
                modifier =
                    modifier
                        .testTag(CHAT_MODEL_STATUS_TEST_TAG)
                        .clearAndSetSemantics { contentDescription = description }
                        .padding(horizontal = 4.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            return
        }
        var expanded by remember { mutableStateOf(false) }
        val anchor = rememberSkeinMenuAnchor()
        Box(modifier = modifier.skeinMenuAnchor(anchor)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier =
                    Modifier
                        .heightIn(min = 36.dp)
                        .clip(MaterialTheme.shapes.small)
                        .clickable(role = Role.Button) { expanded = true }
                        .skeinFocusRing()
                        .testTag(CHAT_MODEL_STATUS_TEST_TAG)
                        .clearAndSetSemantics {
                            contentDescription = description
                            role = Role.Button
                            onClick(label = "Choose model") {
                                expanded = true
                                true
                            }
                        }.padding(horizontal = SkeinSpacing.space8),
            ) {
                Text(
                    text = visibleLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(
                    painter = painterResource(SkeinIcons.Expand),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp).rotate(90f),
                )
            }
            SkeinDropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                anchorBounds = anchor.boundsInWindow,
                modifier = Modifier.testTag(CHAT_MODEL_PICKER_MENU_TEST_TAG),
            ) {
                if (onSelectModel != null) {
                    availableModels.forEach { choice ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        text = choice.displayName,
                                        style = MaterialTheme.typography.bodyLarge,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (choice.isLoaded) {
                                        Text(
                                            text = "Loaded",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            leadingIcon = {
                                Icon(
                                    painter =
                                        painterResource(
                                            if (choice.isSelected) SkeinIcons.Check else SkeinIcons.Model,
                                        ),
                                    contentDescription = null,
                                    tint =
                                        if (choice.isSelected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                )
                            },
                            onClick = {
                                expanded = false
                                onSelectModel(choice.id)
                            },
                        )
                    }
                }
                if (onManageModels != null) {
                    if (onSelectModel != null && availableModels.isNotEmpty()) {
                        HorizontalDivider(
                            thickness = SkeinSize.hairline,
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Manage models…", style = MaterialTheme.typography.bodyLarge) },
                        leadingIcon = {
                            Icon(
                                painter = painterResource(SkeinIcons.Model),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        onClick = {
                            expanded = false
                            onManageModels()
                        },
                    )
                }
            }
        }
        return
    }

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(CHAT_MODEL_STATUS_TEST_TAG)
                .clearAndSetSemantics { contentDescription = description }
                .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (observedName != null) {
            Text(
                text = observedName,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = activity.orEmpty(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
