package app.skein.feature.chat.entries

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import app.skein.core.designsystem.components.SkeinAlertDialog
import app.skein.core.designsystem.components.SkeinDialogDefaults
import app.skein.core.designsystem.components.SkeinDialogPartition
import app.skein.core.designsystem.components.SkeinTextButton
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

public data class SnoozeOption(
    val id: String,
    val label: String,
    val subtitle: String,
    val untilMillis: Long,
)

/** Deterministic snooze duration presets relative to [nowMillis] and [zone]. */
public fun snoozePresets(
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): List<SnoozeOption> {
    val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
    val laterToday = now.plusHours(3)
    val tomorrowMorning =
        now
            .toLocalDate()
            .plusDays(1)
            .atTime(9, 0)
            .atZone(zone)
    val nextWeek =
        now
            .toLocalDate()
            .plusDays(7)
            .atTime(9, 0)
            .atZone(zone)

    val timeFmt = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
    val dayTimeFmt = DateTimeFormatter.ofPattern("EEE, h:mm a", locale)
    val dateFmt = DateTimeFormatter.ofPattern("EEE d MMM", locale)

    return listOf(
        SnoozeOption(
            id = "later_today",
            label = "Later today",
            subtitle = laterToday.format(timeFmt),
            untilMillis = laterToday.toInstant().toEpochMilli(),
        ),
        SnoozeOption(
            id = "tomorrow",
            label = "Tomorrow morning",
            subtitle = tomorrowMorning.format(dayTimeFmt),
            untilMillis = tomorrowMorning.toInstant().toEpochMilli(),
        ),
        SnoozeOption(
            id = "next_week",
            label = "Next week",
            subtitle = nextWeek.format(dateFmt),
            untilMillis = nextWeek.toInstant().toEpochMilli(),
        ),
    )
}

public const val CHAT_SNOOZE_DIALOG_TEST_TAG: String = "chat_snooze_dialog"

/** Snooze picker dialog for deferring a chat thread into the collapsible Snoozed group. */
@Composable
public fun ChatSnoozeDialog(
    chatTitle: String,
    isSnoozed: Boolean,
    onSnoozeUntil: (Long?) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    nowMillis: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val options = snoozePresets(nowMillis, zone)
    SkeinAlertDialog(
        onDismissRequest = onDismiss,
        partition = SkeinDialogPartition.READING,
        modifier = modifier.testTag(CHAT_SNOOZE_DIALOG_TEST_TAG),
        shape = SkeinDialogDefaults.shape,
        containerColor = SkeinDialogDefaults.containerColor,
        tonalElevation = SkeinDialogDefaults.tonalElevation,
        title = { Text(if (isSnoozed) "Snoozed thread" else "Snooze chat") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    text = chatTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = SkeinSpacing.space8),
                )
                if (isSnoozed) {
                    SnoozeChoiceRow(
                        label = "Wake now",
                        subtitle = "Return to active chats",
                        tag = "snooze_option_wake",
                        onClick = { onSnoozeUntil(null) },
                    )
                    HorizontalDivider(
                        thickness = SkeinSize.hairline,
                        color = MaterialTheme.colorScheme.outlineVariant,
                    )
                }
                options.forEach { option ->
                    SnoozeChoiceRow(
                        label = option.label,
                        subtitle = option.subtitle,
                        tag = "snooze_option_${option.id}",
                        onClick = { onSnoozeUntil(option.untilMillis) },
                    )
                }
            }
        },
        confirmButton = {
            SkeinTextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun SnoozeChoiceRow(
    label: String,
    subtitle: String,
    tag: String,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = SkeinSize.touchTarget)
                .clickable(role = Role.Button, onClick = onClick)
                .testTag(tag)
                .padding(vertical = SkeinSpacing.space8),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
