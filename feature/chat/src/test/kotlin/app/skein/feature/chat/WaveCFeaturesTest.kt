package app.skein.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.skein.core.designsystem.theme.SkeinTheme
import app.skein.core.designsystem.theme.SkeinThemeMode
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.feature.chat.entries.ChatSnoozeDialog
import app.skein.feature.chat.entries.snoozePresets
import app.skein.testing.InMemoryVaultRepository
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneOffset
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WaveCFeaturesTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `local skills parse JSON frontmatter, inline YAML, and skip regular notes`() {
        val yamlSkill =
            Document(
                id = "d1",
                kind = DocumentKind.NOTE,
                title = "Standup Digest",
                bodyMd =
                    """---
type: workflow
slash: /standup
description: Build a crisp daily standup update
---

Review my notes from yesterday and list:
- Done
- Next
- Blockers""",
                createdAt = 1L,
                updatedAt = 2L,
                personaId = null,
                frontmatter = JsonObject(emptyMap()),
                contentHash = null,
            )
        val jsonSkill =
            Document(
                id = "d2",
                kind = DocumentKind.NOTE,
                title = "Skill: Action Items",
                bodyMd = "Extract all action items with owners and due dates.",
                createdAt = 1L,
                updatedAt = 2L,
                personaId = null,
                frontmatter = JsonObject(mapOf("skein_skill" to JsonPrimitive(true))),
                contentHash = null,
            )
        val regularNote =
            Document(
                id = "d3",
                kind = DocumentKind.NOTE,
                title = "Ordinary Note",
                bodyMd = "Just some meeting notes without skill markers.",
                createdAt = 1L,
                updatedAt = 2L,
                personaId = null,
                frontmatter = JsonObject(emptyMap()),
                contentHash = null,
            )
        val starterNote =
            Document(
                id = "d4",
                kind = DocumentKind.NOTE,
                title = LocalSkills.STARTER_SKILL_TITLE,
                bodyMd = LocalSkills.STARTER_SKILL_BODY,
                createdAt = 1L,
                updatedAt = 2L,
                personaId = null,
                frontmatter = LocalSkills.STARTER_SKILL_FRONTMATTER,
                contentHash = null,
            )

        assertNull(LocalSkills.parse(regularNote))

        val parsed = LocalSkills.parseAll(listOf(yamlSkill, jsonSkill, regularNote, starterNote))
        assertEquals(listOf("/standup", "/action-items", "/summarize-notes"), parsed.map { it.slash })
        assertEquals("Build a crisp daily standup update", parsed[0].description)
        assertFalse(parsed[0].promptTemplate.contains("---"))
        assertTrue(parsed[0].promptTemplate.startsWith("Review my notes"))
    }

    @Test
    fun `snooze presets are deterministic and snooze metadata wakes automatically after expiry`() =
        runTest {
            val now = Instant.parse("2026-09-26T14:00:00Z").toEpochMilli()
            val options = snoozePresets(now, ZoneOffset.UTC, Locale.US)
            assertEquals(listOf("later_today", "tomorrow", "next_week"), options.map { it.id })
            assertEquals(Instant.parse("2026-09-26T17:00:00Z").toEpochMilli(), options[0].untilMillis)
            assertEquals(Instant.parse("2026-09-27T09:00:00Z").toEpochMilli(), options[1].untilMillis)
            assertEquals(Instant.parse("2026-10-03T09:00:00Z").toEpochMilli(), options[2].untilMillis)

            val repo = InMemoryVaultRepository()
            val chat = repo.createDocument(NewDocument(DocumentKind.CHAT, "Follow up", bodyMd = ""))
            ChatThreadMetadata.setPinned(repo, chat.id, true)

            ChatThreadMetadata.setSnoozedUntil(repo, chat.id, options[0].untilMillis)
            val snoozed = repo.getDocument(chat.id)
            assertNotNull(snoozed)
            assertFalse(ChatThreadMetadata.isPinned(snoozed!!))
            assertTrue(ChatThreadMetadata.isSnoozed(snoozed, now))
            assertFalse(ChatThreadMetadata.isSnoozed(snoozed, options[0].untilMillis + 1_000L))

            ChatThreadMetadata.setSnoozedUntil(repo, chat.id, null)
            val woken = repo.getDocument(chat.id)!!
            assertFalse(ChatThreadMetadata.isSnoozed(woken, now))
        }

    @Test
    fun `ChatSnoozeDialog allows picking a snooze preset or waking a snoozed thread`() {
        val now = Instant.parse("2026-09-26T14:00:00Z").toEpochMilli()
        var chosen: Long? = -1L
        composeRule.setContent {
            SkeinTheme(mode = SkeinThemeMode.DARK) {
                ChatSnoozeDialog(
                    chatTitle = "Sprint planning",
                    isSnoozed = true,
                    onSnoozeUntil = { chosen = it },
                    onDismiss = {},
                    nowMillis = now,
                    zone = ZoneOffset.UTC,
                )
            }
        }

        composeRule.onNodeWithText("Wake now").assertExists()
        composeRule.onNodeWithText("Later today").assertExists()
        composeRule.onNodeWithTag("snooze_option_wake").performClick()
        assertNull(chosen)

        composeRule.onNodeWithTag("snooze_option_tomorrow").performClick()
        assertEquals(Instant.parse("2026-09-27T09:00:00Z").toEpochMilli(), chosen)
    }
}
