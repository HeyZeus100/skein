package app.skein.feature.chat

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import app.skein.core.designsystem.theme.SkeinTheme
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantBubbleTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val citationOne =
        ChatCitation(
            marker = 1,
            docId = "doc-1",
            label = "Doc 1",
            excerpt = "excerpt one",
        )

    @Test
    fun `oversized citation marker does not crash and stays literal text alongside valid chips`() {
        composeRule.setContent {
            SkeinTheme {
                MarkdownWithCitations(
                    messageId = "msg-overflow",
                    text = "see [2147483648] and [1]",
                    citations = mapOf(1 to citationOne),
                    isExcerptExpanded = { false },
                    onCitationTap = {},
                )
            }
        }

        composeRule.onNodeWithTag(assistantTextTestTag("msg-overflow")).assertIsDisplayed()
        composeRule.onNodeWithTag(citationChipTestTag(1)).assertIsDisplayed()
    }

    @Test
    fun `leading-zero citation markers do not render as clickable chips`() {
        composeRule.setContent {
            SkeinTheme {
                MarkdownWithCitations(
                    messageId = "msg-leading-zero",
                    text = "see [000000001] and [01]",
                    citations = mapOf(1 to citationOne),
                    isExcerptExpanded = { false },
                    onCitationTap = {},
                )
            }
        }

        composeRule.onNodeWithTag(assistantTextTestTag("msg-leading-zero")).assertIsDisplayed()
        assertThat(composeRule.onAllNodesWithTag(citationChipTestTag(1)).fetchSemanticsNodes()).isEmpty()
    }

    @Test
    fun `splitOnCitationMarkers preserves non-canonical and overflowing markers as literal text`() {
        val segments = splitOnCitationMarkers("see [2147483648] and [000000001] and [01] then [1] and [12345678] end")

        assertThat(segments)
            .containsExactly(
                TextOrMarker.Text("see [2147483648] and [000000001] and [01] then "),
                TextOrMarker.Marker(1),
                TextOrMarker.Text(" and "),
                TextOrMarker.Marker(12345678),
                TextOrMarker.Text(" end"),
            ).inOrder()
    }

    @Test
    fun `spaced single citation markers match CitationFilter and CitationParser semantics`() {
        val segments =
            splitOnCitationMarkers(
                "see [ 1 ] and [1 ] and [ 1] and [ 01 ] and [        1] and [\t1\t] end",
            )

        assertThat(segments)
            .containsExactly(
                TextOrMarker.Text("see "),
                TextOrMarker.Marker(1, "[ 1 ]"),
                TextOrMarker.Text(" and "),
                TextOrMarker.Marker(1, "[1 ]"),
                TextOrMarker.Text(" and "),
                TextOrMarker.Marker(1, "[ 1]"),
                TextOrMarker.Text(" and [ 01 ] and [        1] and [\t1\t] end"),
            ).inOrder()
    }

    @Test
    fun `spaced citation marker renders clickable chip matching CitationParser`() {
        composeRule.setContent {
            SkeinTheme {
                MarkdownWithCitations(
                    messageId = "msg-spaced",
                    text = "see [ 1 ] and [ 9 ]",
                    citations = mapOf(1 to citationOne),
                    isExcerptExpanded = { false },
                    onCitationTap = {},
                )
            }
        }

        composeRule.onNodeWithTag(assistantTextTestTag("msg-spaced")).assertIsDisplayed()
        composeRule.onNodeWithTag(assistantTextTestTag("msg-spaced")).assertTextContains("[ 9 ]", substring = true)
        composeRule.onNodeWithTag(citationChipTestTag(1)).assertIsDisplayed()
        assertThat(composeRule.onAllNodesWithTag(citationChipTestTag(9)).fetchSemanticsNodes()).isEmpty()
    }
}
