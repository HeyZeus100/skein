package app.skein.feature.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.skein.core.designsystem.components.SkeinButton
import app.skein.core.designsystem.components.SkeinDropdownMenu
import app.skein.core.designsystem.components.SkeinOutlinedButton
import app.skein.core.designsystem.components.SkeinTextButton
import app.skein.core.designsystem.components.rememberSkeinMenuAnchor
import app.skein.core.designsystem.components.skeinMenuAnchor
import app.skein.core.designsystem.icons.SkeinIcons
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing
import app.skein.core.model.AnswerScope
import app.skein.core.model.Document
import app.skein.core.model.DocumentKind
import app.skein.core.model.NewDocument
import app.skein.core.model.NewMessage
import app.skein.core.model.PersonaId
import app.skein.core.model.VaultRepository
import app.skein.core.rag.chat.Segment
import app.skein.feature.shell.input.SecureTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

public const val COMPARE_DIALOG_TEST_TAG: String = "app.skein.feature.chat.CompareModelsDialog"
public const val COMPARE_PROMPT_TEST_TAG: String = "app.skein.feature.chat.ComparePrompt"
public const val COMPARE_RUN_BUTTON_TEST_TAG: String = "app.skein.feature.chat.CompareRun"
public const val COMPARE_KEEP_LEFT_TEST_TAG: String = "app.skein.feature.chat.CompareKeepLeft"
public const val COMPARE_KEEP_RIGHT_TEST_TAG: String = "app.skein.feature.chat.CompareKeepRight"

public data class CompareSlotConfig(
    val modelId: String?,
    val modelLabel: String,
    val knowledgeEnabled: Boolean,
    val temperature: Float,
)

internal data class CompareSlotOutput(
    val text: String = "",
    val running: Boolean = false,
    val elapsedMs: Long? = null,
    val error: String? = null,
)

/**
 * Computes sensible Left vs Right defaults for `/compare`:
 * - When 2+ models are registered (e.g. local Qwen vs `Mac · gemma4:26b`), compares model A vs model B.
 * - When only 1 model is registered, compares Knowledge on (temp 0.2) vs Knowledge off (temp 0.8).
 */
public fun defaultCompareConfigs(availableModels: List<ChatModelChoice>): Pair<CompareSlotConfig, CompareSlotConfig> {
    val first = availableModels.firstOrNull { it.isSelected } ?: availableModels.firstOrNull()
    val second = availableModels.firstOrNull { it.id != first?.id }
    return if (first != null && second != null) {
        CompareSlotConfig(first.id, first.displayName, knowledgeEnabled = true, temperature = 0.5f) to
            CompareSlotConfig(second.id, second.displayName, knowledgeEnabled = true, temperature = 0.5f)
    } else {
        val label = first?.displayName ?: "Default model"
        CompareSlotConfig(first?.id, label, knowledgeEnabled = true, temperature = 0.2f) to
            CompareSlotConfig(first?.id, label, knowledgeEnabled = false, temperature = 0.8f)
    }
}

/**
 * Adaptive side-by-side dual-model / A-B comparison dialog (`/compare`).
 * Unfolded Fold (≥ 600 dp) renders two parallel columns; closed Fold renders
 * a compact Left/Right switcher. Runs slots sequentially through [SendPipeline.runEphemeral]
 * so the single inference engine never contends, and lets the user promote either
 * answer into a real encrypted chat with one tap.
 */
@Composable
public fun CompareModelsDialog(
    vaultRepository: VaultRepository,
    sendPipeline: SendPipeline,
    availableModels: List<ChatModelChoice>,
    spaceId: PersonaId?,
    onKeepResult: (Document) -> Unit,
    onDismiss: () -> Unit,
    initialPrompt: String = "",
    cleanupScope: CoroutineScope? = null,
) {
    val scope = rememberCoroutineScope()
    val ownerId = remember { "compare-${UUID.randomUUID()}" }
    val defaults = remember(availableModels) { defaultCompareConfigs(availableModels) }
    var leftConfig by remember(defaults) { mutableStateOf(defaults.first) }
    var rightConfig by remember(defaults) { mutableStateOf(defaults.second) }
    var leftRunConfig by remember(defaults) { mutableStateOf(defaults.first) }
    var rightRunConfig by remember(defaults) { mutableStateOf(defaults.second) }
    var prompt by remember { mutableStateOf(initialPrompt) }
    var lastRunPrompt by remember { mutableStateOf("") }
    var leftOutput by remember { mutableStateOf(CompareSlotOutput()) }
    var rightOutput by remember { mutableStateOf(CompareSlotOutput()) }
    var runJob by remember { mutableStateOf<Job?>(null) }
    var isRunning by remember { mutableStateOf(false) }
    var compactTab by remember { mutableIntStateOf(0) }
    var keeping by remember { mutableStateOf(false) }
    var keepError by remember { mutableStateOf<String?>(null) }

    fun cancelCompareRun() {
        runJob?.cancel()
        runJob = null
        isRunning = false
        leftOutput = leftOutput.copy(running = false)
        rightOutput = rightOutput.copy(running = false)
        val cancelTargetScope = cleanupScope ?: compareCleanupScope
        cancelTargetScope.launch { runCatching { sendPipeline.cancelEphemeral(ownerId) } }
    }

    DisposableEffect(sendPipeline, ownerId) {
        onDispose {
            cancelCompareRun()
        }
    }

    fun startCompare() {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty() || isRunning) return
        val snapLeft = leftConfig
        val snapRight = rightConfig
        leftRunConfig = snapLeft
        rightRunConfig = snapRight
        lastRunPrompt = trimmed
        keepError = null
        isRunning = true
        leftOutput = CompareSlotOutput(running = true)
        rightOutput = CompareSlotOutput()
        runJob =
            scope.launch {
                try {
                    leftOutput =
                        runSlot(
                            pipeline = sendPipeline,
                            prompt = trimmed,
                            spaceId = spaceId,
                            config = snapLeft,
                            ownerId = ownerId,
                            onProgress = { text -> leftOutput = leftOutput.copy(text = text) },
                        )
                    rightOutput = CompareSlotOutput(running = true)
                    rightOutput =
                        runSlot(
                            pipeline = sendPipeline,
                            prompt = trimmed,
                            spaceId = spaceId,
                            config = snapRight,
                            ownerId = ownerId,
                            onProgress = { text -> rightOutput = rightOutput.copy(text = text) },
                        )
                } finally {
                    isRunning = false
                    leftOutput = leftOutput.copy(running = false)
                    rightOutput = rightOutput.copy(running = false)
                }
            }
    }

    fun keepWinner(
        config: CompareSlotConfig,
        output: CompareSlotOutput,
    ) {
        if (keeping || isRunning || lastRunPrompt.isBlank() || output.text.isBlank()) return
        keeping = true
        keepError = null
        scope.launch {
            try {
                var created: Document? = null
                vaultRepository.transaction {
                    val meta =
                        buildMap {
                            put(ChatKnowledge.KEY, JsonPrimitive(config.knowledgeEnabled))
                            config.modelId?.takeIf { it.isNotBlank() }?.let {
                                put(ChatThreadMetadata.MODEL_ID_KEY, JsonPrimitive(it))
                            }
                        }
                    val doc =
                        vaultRepository.createDocument(
                            NewDocument(
                                kind = DocumentKind.CHAT,
                                title = lastRunPrompt.lines().first().take(72),
                                bodyMd = "",
                                personaId = spaceId,
                                frontmatter = JsonObject(meta),
                            ),
                        )
                    vaultRepository.appendMessage(
                        doc.id,
                        NewMessage(role = app.skein.core.model.Role.USER, contentMd = lastRunPrompt),
                    )
                    vaultRepository.appendMessage(
                        doc.id,
                        NewMessage(
                            role = app.skein.core.model.Role.ASSISTANT,
                            contentMd = output.text,
                            modelId = config.modelId,
                        ),
                    )
                    created = doc
                }
                created?.let {
                    onKeepResult(it)
                    onDismiss()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                keepError = "Couldn't save this comparison right now."
            } finally {
                keeping = false
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    Dialog(
        onDismissRequest = {
            if (!isRunning) onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(SkeinSpacing.space12)
                    .testTag(COMPARE_DIALOG_TEST_TAG),
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(SkeinSize.hairline, colors.outlineVariant),
            color = colors.surface,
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
                    Icon(
                        painter = painterResource(SkeinIcons.Split),
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(SkeinSize.iconStandard),
                    )
                    Column(Modifier.weight(1f)) {
                        Text("Compare responses", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Run one prompt across two models or settings and keep the better answer.",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = {
                            cancelCompareRun()
                            onDismiss()
                        },
                    ) {
                        Icon(
                            painter = painterResource(SkeinIcons.Close),
                            contentDescription = "Close compare",
                            modifier = Modifier.size(SkeinSize.iconStandard),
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
                    SecureTextField(
                        value = prompt,
                        onValueChange = { if (!isRunning) prompt = it },
                        placeholder = { Text("Enter a prompt to compare…") },
                        maxLines = 3,
                        modifier = Modifier.weight(1f).testTag(COMPARE_PROMPT_TEST_TAG),
                    )
                    if (isRunning) {
                        SkeinOutlinedButton(
                            onClick = ::cancelCompareRun,
                        ) {
                            Text("Stop")
                        }
                    } else {
                        SkeinButton(
                            enabled = prompt.isNotBlank(),
                            onClick = ::startCompare,
                            modifier = Modifier.testTag(COMPARE_RUN_BUTTON_TEST_TAG),
                        ) {
                            Text("Compare")
                        }
                    }
                }
                HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
                keepError?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                        modifier = Modifier.padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space4),
                    )
                }

                BoxWithConstraints(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(SkeinSpacing.space12),
                ) {
                    val sideBySide = maxWidth >= 600.dp
                    if (sideBySide) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space12),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            CompareSlotPane(
                                slotLabel = "Left",
                                config = leftConfig,
                                output = leftOutput,
                                availableModels = availableModels,
                                locked = isRunning || keeping,
                                keepTestTag = COMPARE_KEEP_LEFT_TEST_TAG,
                                onConfigChange = { leftConfig = it },
                                onKeep = { keepWinner(leftRunConfig, leftOutput) },
                                modifier = Modifier.weight(1f).fillMaxSize(),
                            )
                            CompareSlotPane(
                                slotLabel = "Right",
                                config = rightConfig,
                                output = rightOutput,
                                availableModels = availableModels,
                                locked = isRunning || keeping,
                                keepTestTag = COMPARE_KEEP_RIGHT_TEST_TAG,
                                onConfigChange = { rightConfig = it },
                                onKeep = { keepWinner(rightRunConfig, rightOutput) },
                                modifier = Modifier.weight(1f).fillMaxSize(),
                            )
                        }
                    } else {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
                                modifier = Modifier.fillMaxWidth().selectableGroup(),
                            ) {
                                listOf("Left · ${leftConfig.modelLabel}", "Right · ${rightConfig.modelLabel}")
                                    .forEachIndexed { idx, label ->
                                        val selected = compactTab == idx
                                        val tabBg =
                                            if (selected) colors.surfaceContainerHigh else Color.Transparent
                                        Row(
                                            horizontalArrangement = Arrangement.Center,
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier =
                                                Modifier
                                                    .weight(1f)
                                                    .heightIn(min = 36.dp)
                                                    .clip(MaterialTheme.shapes.small)
                                                    .background(tabBg)
                                                    .border(
                                                        SkeinSize.hairline,
                                                        colors.outlineVariant,
                                                        MaterialTheme.shapes.small,
                                                    ).selectable(selected = selected, role = Role.Tab) {
                                                        compactTab = idx
                                                    }.padding(horizontal = SkeinSpacing.space8, vertical = 6.dp),
                                        ) {
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                            }
                            if (compactTab == 0) {
                                CompareSlotPane(
                                    slotLabel = "Left",
                                    config = leftConfig,
                                    output = leftOutput,
                                    availableModels = availableModels,
                                    locked = isRunning || keeping,
                                    keepTestTag = COMPARE_KEEP_LEFT_TEST_TAG,
                                    onConfigChange = { leftConfig = it },
                                    onKeep = { keepWinner(leftRunConfig, leftOutput) },
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                )
                            } else {
                                CompareSlotPane(
                                    slotLabel = "Right",
                                    config = rightConfig,
                                    output = rightOutput,
                                    availableModels = availableModels,
                                    locked = isRunning || keeping,
                                    keepTestTag = COMPARE_KEEP_RIGHT_TEST_TAG,
                                    onConfigChange = { rightConfig = it },
                                    onKeep = { keepWinner(rightRunConfig, rightOutput) },
                                    modifier = Modifier.weight(1f).fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompareSlotPane(
    slotLabel: String,
    config: CompareSlotConfig,
    output: CompareSlotOutput,
    availableModels: List<ChatModelChoice>,
    locked: Boolean,
    keepTestTag: String,
    onConfigChange: (CompareSlotConfig) -> Unit,
    onKeep: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    var modelMenuOpen by remember { mutableStateOf(false) }
    val modelAnchor = rememberSkeinMenuAnchor()

    Column(
        modifier =
            modifier
                .clip(shape)
                .background(colors.surfaceContainerLow)
                .border(SkeinSize.hairline, colors.outlineVariant, shape),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space4),
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SkeinSpacing.space12, vertical = SkeinSpacing.space8),
        ) {
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .skeinMenuAnchor(modelAnchor)
                        .clickable(enabled = !locked && availableModels.size > 1) { modelMenuOpen = true },
            ) {
                Text(
                    text = "$slotLabel · ${config.modelLabel}",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val stats =
                    buildList {
                        add(if (config.knowledgeEnabled) "Knowledge on" else "Knowledge off")
                        add("temp ${config.temperature}")
                        output.elapsedMs?.let { add("${it}ms") }
                    }.joinToString(" · ")
                Text(
                    text = stats,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                SkeinDropdownMenu(
                    expanded = modelMenuOpen,
                    onDismissRequest = { modelMenuOpen = false },
                    anchorBounds = modelAnchor.boundsInWindow,
                ) {
                    availableModels.forEach { choice ->
                        DropdownMenuItem(
                            text = { Text(choice.displayName) },
                            onClick = {
                                modelMenuOpen = false
                                onConfigChange(config.copy(modelId = choice.id, modelLabel = choice.displayName))
                            },
                        )
                    }
                }
            }
            SkeinTextButton(
                enabled = !locked,
                onClick = { onConfigChange(config.copy(knowledgeEnabled = !config.knowledgeEnabled)) },
            ) {
                Text(if (config.knowledgeEnabled) "RAG on" else "RAG off")
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
        Column(
            modifier =
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(SkeinSpacing.space12),
        ) {
            when {
                output.error != null ->
                    Text(
                        text = output.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                output.running && output.text.isEmpty() ->
                    Text(
                        text = "Generating…",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                output.text.isEmpty() ->
                    Text(
                        text = "Ready to run.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                else ->
                    Text(
                        text = output.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurface,
                    )
            }
        }
        if (output.text.isNotBlank() && !output.running) {
            HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth().padding(SkeinSpacing.space8),
            ) {
                SkeinButton(
                    enabled = !locked,
                    onClick = onKeep,
                    modifier = Modifier.testTag(keepTestTag),
                ) {
                    Text("Keep ${slotLabel.lowercase()}")
                }
            }
        }
    }
}

private val compareCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

private suspend fun runSlot(
    pipeline: SendPipeline,
    prompt: String,
    spaceId: PersonaId?,
    config: CompareSlotConfig,
    ownerId: String,
    onProgress: (String) -> Unit,
): CompareSlotOutput {
    val started = System.nanoTime()
    val buf = StringBuilder()
    return try {
        pipeline
            .runEphemeral(
                priorHistory = emptyList(),
                text = prompt,
                spaceId = spaceId,
                answerScope = if (config.knowledgeEnabled) AnswerScope.KNOWLEDGE else AnswerScope.GENERAL,
                modelId = config.modelId,
                temperatureOverride = config.temperature,
                ownerId = ownerId,
            ).collect { segment ->
                when (segment) {
                    is Segment.Text -> {
                        buf.append(segment.text)
                        onProgress(buf.toString())
                    }
                    is Segment.Citation -> {
                        buf.append("[${segment.marker}]")
                        onProgress(buf.toString())
                    }
                }
            }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        CompareSlotOutput(text = buf.toString().trim(), running = false, elapsedMs = elapsedMs)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        CompareSlotOutput(
            text = buf.toString().trim(),
            running = false,
            elapsedMs = elapsedMs,
            error = "Model couldn't complete this response.",
        )
    }
}
