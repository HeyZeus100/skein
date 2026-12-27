// skein-4c7 (E4.I7) — pinned arithmetic for `ContextBudget.computeBudget`.
//
// Coordinator decision, 2026-09-21 (skein-4c7): the AC originally pinned
// "history budget 11 976"; that was a typo. Working the documented formula
// (`contextLength - reserveForAnswer - systemTokens - safetyMargin(128)`,
// then `maxRetrievedTokens = min(3072, 40 %)` of the remainder) with this
// AC's own inputs gives 16384 - 1024 - 200 - 128 = 15032, retrieved =
// min(3072, 40 % x 15032) = 3072, history = 15032 - 3072 = 11 960 — the
// value pinned below (see plan.md E4.I7 and bd note history for the
// corrected AC text).

package app.skein.core.inference

import app.skein.core.model.Model
import app.skein.core.model.ModelFormat
import app.skein.core.model.ModelRef
import app.skein.core.model.RunsOn
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ContextBudgetTest {
    private val systemPrompt = "s".repeat(200)
    private val counter = TokenCounter { text -> if (text == systemPrompt) 200 else text.length }

    @Test
    fun `changing the model clears tokenizer counts and respects its smaller context`() =
        runTest {
            var tokenLength = 5
            val budget = ContextBudget(TokenCounter { tokenLength })
            val first =
                Model(
                    id = "a",
                    name = "A",
                    path = "/a",
                    sha256 = "ab".repeat(32),
                    format = ModelFormat.GGUF,
                    capabilities = emptySet(),
                    sizeBytes = 1,
                    contextLength = 32768,
                )
            budget.useModel(first)
            assertThat(budget.countTokens("same text")).isEqualTo(5)
            tokenLength = 7
            budget.useModel(first)
            assertThat(budget.countTokens("same text")).isEqualTo(5)
            assertThat(budget.computeBudget(1024, "policy").contextLength).isEqualTo(16384 - 128)

            budget.useModel(first.copy(id = "b", sha256 = "cd".repeat(32), contextLength = 4096))
            assertThat(budget.countTokens("same text")).isEqualTo(7)
            assertThat(budget.computeBudget(1024, "policy").contextLength).isEqualTo(4096 - 128)
        }

    @Test
    fun `a model reference keys the cache on its identity, so a local reference equals its model`() =
        runTest {
            var tokenLength = 5
            val budget = ContextBudget(TokenCounter { tokenLength })
            val local =
                Model(
                    id = "a",
                    name = "A",
                    path = "/a",
                    sha256 = "ab".repeat(32),
                    format = ModelFormat.GGUF,
                    capabilities = emptySet(),
                    sizeBytes = 1,
                    contextLength = 32768,
                )
            budget.useModel(local)
            assertThat(budget.countTokens("same text")).isEqualTo(5)
            tokenLength = 7
            budget.useModel(ModelRef.LocalFile(local))
            assertThat(budget.countTokens("same text")).isEqualTo(5)

            val remote = ModelRef.Remote("r", "R", "mac", "gemma4:26b", RunsOn.MAC, contextLength = 4096)
            budget.useModel(remote)
            assertThat(budget.countTokens("same text")).isEqualTo(7)
            assertThat(budget.computeBudget(1024, "policy").contextLength).isEqualTo(4096 - 128)
        }

    @Test
    fun `maxRetrievedTokens is capped at 3072 for the pinned inputs`() =
        runTest {
            // Arrange
            val contextBudget = ContextBudget(counter, InferenceConfig(contextLengthCap = 16_384))

            // Act
            val budget = contextBudget.computeBudget(reserveForAnswer = 1_024, systemPrompt = systemPrompt)

            // Assert
            assertThat(budget.maxRetrievedTokens).isEqualTo(3_072)
        }

    @Test
    fun `history budget derived from contextLength minus reserve minus system minus retrieved is 11960`() =
        runTest {
            // Arrange
            val contextBudget = ContextBudget(counter, InferenceConfig(contextLengthCap = 16_384))

            // Act
            val budget = contextBudget.computeBudget(reserveForAnswer = 1_024, systemPrompt = systemPrompt)
            val promptBudget = budget.contextLength - budget.reserveForAnswer
            val historyBudget = promptBudget - 200 - budget.maxRetrievedTokens

            // Assert
            assertThat(historyBudget).isEqualTo(11_960)
        }

    @Test
    fun `reserveForAnswer is passed through unchanged`() =
        runTest {
            // Arrange
            val contextBudget = ContextBudget(counter, InferenceConfig(contextLengthCap = 16_384))

            // Act
            val budget = contextBudget.computeBudget(reserveForAnswer = 1_024, systemPrompt = systemPrompt)

            // Assert
            assertThat(budget.reserveForAnswer).isEqualTo(1_024)
        }

    @Test
    fun `contextLength folds the safety margin in`() =
        runTest {
            // Arrange
            val contextBudget =
                ContextBudget(counter, InferenceConfig(contextLengthCap = 16_384, safetyMargin = 128))

            // Act
            val budget = contextBudget.computeBudget(reserveForAnswer = 1_024, systemPrompt = systemPrompt)

            // Assert
            assertThat(budget.contextLength).isEqualTo(16_384 - 128)
        }

    @Test
    fun `computeBudget never emits non-positive contextLength when window is smaller than safety margin`() =
        runTest {
            val tinyModel =
                Model(
                    id = "tiny",
                    name = "Tiny",
                    path = "/tiny",
                    sha256 = "ef".repeat(32),
                    format = ModelFormat.GGUF,
                    capabilities = emptySet(),
                    sizeBytes = 1,
                    contextLength = 64,
                )
            val contextBudget = ContextBudget(counter, InferenceConfig(contextLengthCap = 16_384, safetyMargin = 128))
            contextBudget.useModel(tinyModel)

            val budget = contextBudget.computeBudget(reserveForAnswer = 64, systemPrompt = "hi")

            assertThat(budget.contextLength).isGreaterThan(0)
            assertThat(budget.maxRetrievedTokens).isEqualTo(0)
        }

    @Test
    fun `computeBudget does not underflow remainder when reserveForAnswer and systemPrompt exceed Int range`() =
        runTest {
            val largeSystemCounter = TokenCounter { 20_000 }
            val contextBudget =
                ContextBudget(largeSystemCounter, InferenceConfig(contextLengthCap = 16_384, safetyMargin = 128))

            val budget = contextBudget.computeBudget(reserveForAnswer = Int.MAX_VALUE, systemPrompt = "large")

            assertThat(budget.contextLength).isEqualTo(16_384 - 128)
            assertThat(budget.maxRetrievedTokens).isEqualTo(0)
        }
}
