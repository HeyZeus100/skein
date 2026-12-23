// skein-xtov.24.6 (AL-07, UX Wave 3): pure grouping for the drawer/rail-pane
// chat history (`CHAT_UX_SPEC.md` §12.2, extended with T3 Code's Pinned,
// Space-grouped, and Archived sections). No Compose, no Android — testable on
// the plain JVM, mirroring `feature/timeline/.../TimelineFormatting.kt`'s rule:
// [nowMillis]/[zone] are parameters, never read from the wall clock, so bucket
// boundaries are deterministic in tests and screenshots.
package app.skein.feature.shell.container

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

enum class ChatHistoryGroupKind {
    PINNED,
    SPACE,
    DATE,
    SNOOZED,
    ARCHIVED,
}

/** One drawer/rail-pane section: a header label, kind, collapse defaults, and its rows newest-first. */
data class ChatHistoryGroup(
    val label: String,
    val items: List<ChatHistoryItem>,
    val kind: ChatHistoryGroupKind = ChatHistoryGroupKind.DATE,
    val collapsible: Boolean = false,
    val defaultCollapsed: Boolean = false,
    val id: String = "${kind.name.lowercase()}:$label",
)

/**
 * Organises [items] into T3 Code-style sections:
 * 1. **Pinned** (non-archived, non-snoozed pinned threads, newest first)
 * 2. **Active** (non-archived, non-snoozed, non-pinned): grouped by Space into collapsible
 *    folders when [groupBySpace] is true, otherwise bucketed by date
 *    (Today / Yesterday / Previous 7 days / Previous 30 days / month)
 * 3. **Snoozed** (snoozed non-archived threads, newest first, starting collapsed)
 * 4. **Archived** (archived threads, newest first, starting collapsed)
 *
 * Empty sections are omitted by construction.
 */
fun groupChatHistory(
    items: List<ChatHistoryItem>,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
    groupBySpace: Boolean = false,
): List<ChatHistoryGroup> {
    val sorted = items.sortedByDescending { it.lastMessageAtMillis }
    val pinned = mutableListOf<ChatHistoryItem>()
    val active = mutableListOf<ChatHistoryItem>()
    val snoozed = mutableListOf<ChatHistoryItem>()
    val archived = mutableListOf<ChatHistoryItem>()
    for (item in sorted) {
        when {
            item.isArchived -> archived += item
            item.isSnoozed -> snoozed += item
            item.isPinned -> pinned += item
            else -> active += item
        }
    }

    val groups = mutableListOf<ChatHistoryGroup>()
    if (pinned.isNotEmpty()) {
        groups +=
            ChatHistoryGroup(
                label = "Pinned",
                items = pinned,
                kind = ChatHistoryGroupKind.PINNED,
                collapsible = true,
                defaultCollapsed = false,
            )
    }

    if (groupBySpace && active.any { !it.spaceName.isNullOrBlank() }) {
        val bySpace = linkedMapOf<String, Pair<String, MutableList<ChatHistoryItem>>>()
        for (item in active) {
            val label = item.spaceName?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SPACE_GROUP_LABEL
            val key = item.spaceId?.takeIf { it.isNotBlank() } ?: "label:$label"
            bySpace.getOrPut(key) { label to mutableListOf() }.second += item
        }
        for ((key, entry) in bySpace) {
            groups +=
                ChatHistoryGroup(
                    label = entry.first,
                    items = entry.second,
                    kind = ChatHistoryGroupKind.SPACE,
                    collapsible = true,
                    defaultCollapsed = false,
                    id = "space:$key",
                )
        }
    } else {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val buckets = linkedMapOf<String, MutableList<ChatHistoryItem>>()
        for (item in active) {
            val day = Instant.ofEpochMilli(item.lastMessageAtMillis).atZone(zone).toLocalDate()
            val label = chatHistoryGroupLabel(day, today, locale)
            buckets.getOrPut(label) { mutableListOf() }.add(item)
        }
        for ((label, group) in buckets) {
            groups +=
                ChatHistoryGroup(
                    label = label,
                    items = group,
                    kind = ChatHistoryGroupKind.DATE,
                    collapsible = false,
                    defaultCollapsed = false,
                )
        }
    }

    if (snoozed.isNotEmpty()) {
        groups +=
            ChatHistoryGroup(
                label = "Snoozed",
                items = snoozed,
                kind = ChatHistoryGroupKind.SNOOZED,
                collapsible = true,
                defaultCollapsed = true,
            )
    }

    if (archived.isNotEmpty()) {
        groups +=
            ChatHistoryGroup(
                label = "Archived",
                items = archived,
                kind = ChatHistoryGroupKind.ARCHIVED,
                collapsible = true,
                defaultCollapsed = true,
            )
    }

    return groups
}

/**
 * "Today" / "Yesterday" / "Previous 7 days" (2–7 days ago) / "Previous 30
 * days" (8–30 days ago) / the month name ("August"; "July 2025" once the
 * month falls in an earlier year than [today]). A [day] after [today]
 * (clock skew, a restored backup) clamps to "Today" rather than going
 * negative.
 */
internal fun chatHistoryGroupLabel(
    day: LocalDate,
    today: LocalDate,
    locale: Locale,
): String {
    val age = ChronoUnit.DAYS.between(day, today)
    return when {
        age <= 0 -> "Today"
        age == 1L -> "Yesterday"
        age <= 7 -> "Previous 7 days"
        age <= 30 -> "Previous 30 days"
        day.year == today.year -> day.format(DateTimeFormatter.ofPattern("MMMM", locale))
        else -> day.format(DateTimeFormatter.ofPattern("MMMM yyyy", locale))
    }
}

private const val DEFAULT_SPACE_GROUP_LABEL = "General"
