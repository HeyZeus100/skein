package app.skein.feature.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.skein.core.designsystem.components.SkeinTextButton
import app.skein.core.designsystem.theme.SkeinSize
import app.skein.core.designsystem.theme.SkeinSpacing

public const val MERMAID_CARD_TEST_TAG: String = "app.skein.feature.chat.MermaidCard"
public const val MATH_CARD_TEST_TAG: String = "app.skein.feature.chat.MathCard"

/** Rich structured blocks parsed out of assistant replies alongside normal Markdown. */
public sealed interface RichBlock {
    public data class Markdown(
        val text: String,
    ) : RichBlock

    public data class Mermaid(
        val source: String,
        val diagram: MermaidDiagram,
    ) : RichBlock

    public data class Math(
        val tex: String,
        val formatted: String,
    ) : RichBlock

    public data class NoteEdit(
        val proposal: ProposedNoteEdit,
    ) : RichBlock
}

public data class MermaidEdge(
    val from: String,
    val to: String,
    val label: String? = null,
)

public data class MermaidDiagram(
    val kind: String,
    val nodes: Map<String, String>,
    val edges: List<MermaidEdge>,
)

private val FENCE_START = Regex("^(`{3,}|~{3,})([a-zA-Z0-9_-]*)(.*)$")
private val EDIT_NOTE_ATTR = Regex("""note\s*=\s*"([^"]{1,200})"""")
private val DISPLAY_MATH_DOLLAR = Regex("""\$\$([\s\S]+?)\$\$""")
private val DISPLAY_MATH_BRACKET = Regex("""\\\[([\s\S]+?)\\]""")
private val INLINE_MATH_DOLLAR = Regex("""(?<!\\)\$(?!\s)(?!\d[\d,.]*(?:\s|$))([^$\n]+?)(?<!\s)\$""")
private val INLINE_MATH_PAREN = Regex("""\\\(([^\n]+?)\\\)""")
private val LATEX_FRAC = Regex("""\\frac\{([^{}]+)\}\{([^{}]+)\}""")
private val LATEX_SQRT = Regex("""\\sqrt\{([^{}]+)\}""")
private val LATEX_TEXT = Regex("""\\text\{([^{}]+)\}""")
private val LATEX_COMMAND = Regex("""\\([A-Za-z]+)""")
private val LATEX_SUP_GROUP = Regex("""\^\{([^{}]+)\}""")
private val LATEX_SUP_SINGLE = Regex("""\^([0-9n+-])""")
private val LATEX_SUB_GROUP = Regex("""_\{([^{}]+)\}""")
private val LATEX_SUB_SINGLE = Regex("""_([0-9ijn])""")
private val MULTISPACE = Regex("""\s+""")

private val FLOW_EDGE_REGEX =
    Regex(
        """^\s*([A-Za-z0-9_]+)(?:\s*[\[\(\{]"?([^\]\)\}"]+)"?[\]\)\}])?\s*(?:-->|==>|-.->|->)\s*(?:\|([^|]+)\|\s*)?([A-Za-z0-9_]+)(?:\s*[\[\(\{]"?([^\]\)\}"]+)"?[\]\)\}])?""",
    )
private val SEQ_EDGE_REGEX = Regex("""^\s*([^:\n\r>-]+?)\s*(?:->>|-->>|->|-->)\s*([^:\n\r>-]+?)\s*:\s*(.+)$""")

private val SPECIAL_FENCE_LANGS = setOf("mermaid", "math", "latex", "tex", "note-edit", "edit-note")
private const val MAX_RENDERED_EDGES = 30

/**
 * Splits [text] into ordinary Markdown segments and structured Mermaid, Math,
 * and Note-Edit proposal blocks. Tracks regular fenced code blocks so examples
 * inside code fences (such as ` ```markdown ` containing ` ```note-edit ` or `$$...$$`)
 * are preserved verbatim as Markdown.
 */
public fun splitRichBlocks(text: String): List<RichBlock> {
    if (text.isEmpty()) return emptyList()
    val blocks = mutableListOf<RichBlock>()
    val lines = text.split('\n')
    val mdBuf = StringBuilder()

    fun flushMarkdown(processMath: Boolean) {
        val raw = mdBuf.toString()
        mdBuf.setLength(0)
        if (raw.isEmpty()) return
        if (processMath) {
            extractDisplayMath(raw, blocks)
        } else {
            blocks += RichBlock.Markdown(raw)
        }
    }

    var i = 0
    var activeCodeFenceChar: Char? = null
    var activeCodeFenceLen = 0
    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.trim()
        if (activeCodeFenceChar != null) {
            if (mdBuf.isNotEmpty()) mdBuf.append('\n')
            mdBuf.append(line)
            if (trimmed.length >= activeCodeFenceLen && trimmed.all { it == activeCodeFenceChar }) {
                activeCodeFenceChar = null
                activeCodeFenceLen = 0
                flushMarkdown(processMath = false)
            }
            i++
            continue
        }
        val match = FENCE_START.matchEntire(trimmed)
        if (match != null) {
            val fence = match.groupValues[1]
            val lang = match.groupValues[2].lowercase()
            val rest = match.groupValues[3].trim()
            if (fence[0] == '`' && lang in SPECIAL_FENCE_LANGS) {
                val bodyLines = mutableListOf<String>()
                var closed = false
                var j = i + 1
                while (j < lines.size) {
                    val closeCandidate = lines[j].trim()
                    if (closeCandidate.length >= fence.length && closeCandidate.all { it == '`' }) {
                        closed = true
                        break
                    }
                    bodyLines += lines[j]
                    j++
                }
                if (closed) {
                    flushMarkdown(processMath = true)
                    val body = bodyLines.joinToString("\n")
                    when (lang) {
                        "mermaid" -> blocks += RichBlock.Mermaid(body, parseMermaidDiagram(body))
                        "math", "latex", "tex" -> blocks += RichBlock.Math(body.trim(), formatLatexMath(body.trim()))
                        "note-edit", "edit-note" -> {
                            val title =
                                EDIT_NOTE_ATTR
                                    .find(rest)
                                    ?.groupValues
                                    ?.get(1)
                                    ?.trim() ?: "Proposed note"
                            blocks += RichBlock.NoteEdit(ProposedNoteEdit(noteTitle = title, proposedBody = body))
                        }
                    }
                    i = j + 1
                    continue
                }
            } else {
                // Entering an ordinary fenced code block: flush prose above it, then preserve verbatim.
                flushMarkdown(processMath = true)
                activeCodeFenceChar = fence[0]
                activeCodeFenceLen = fence.length
                mdBuf.append(line)
                i++
                continue
            }
        }
        if (mdBuf.isNotEmpty()) mdBuf.append('\n')
        mdBuf.append(line)
        i++
    }
    flushMarkdown(processMath = activeCodeFenceChar == null)
    return mergeAdjacentMarkdownBlocks(blocks)
}

private fun mergeAdjacentMarkdownBlocks(blocks: List<RichBlock>): List<RichBlock> {
    if (blocks.size <= 1) return blocks
    val merged = mutableListOf<RichBlock>()
    for (block in blocks) {
        val prev = merged.lastOrNull()
        if (prev is RichBlock.Markdown && block is RichBlock.Markdown) {
            merged[merged.lastIndex] = RichBlock.Markdown("${prev.text}\n${block.text}")
        } else {
            merged += block
        }
    }
    return merged
}

private fun extractDisplayMath(
    text: String,
    out: MutableList<RichBlock>,
) {
    val combined =
        (DISPLAY_MATH_DOLLAR.findAll(text) + DISPLAY_MATH_BRACKET.findAll(text))
            .sortedBy { it.range.first }
            .toList()
    if (combined.isEmpty()) {
        val inlineFormatted = formatInlineMath(text)
        if (inlineFormatted.isNotBlank()) out += RichBlock.Markdown(inlineFormatted)
        return
    }
    var cursor = 0
    for (m in combined) {
        if (m.range.first < cursor) continue
        if (m.range.first > cursor) {
            val before = formatInlineMath(text.substring(cursor, m.range.first)).trim()
            if (before.isNotEmpty()) out += RichBlock.Markdown(before)
        }
        val tex = m.groupValues[1].trim()
        if (tex.isNotEmpty()) {
            out += RichBlock.Math(tex, formatLatexMath(tex))
        }
        cursor = m.range.last + 1
    }
    if (cursor < text.length) {
        val after = formatInlineMath(text.substring(cursor)).trim()
        if (after.isNotEmpty()) out += RichBlock.Markdown(after)
    }
}

/**
 * Formats inline `$...$` and `\(...\)` math while leaving literal currency like `$5` and `$1,850` untouched
 * (matching T3 Code's `docs/user/appearance.md` rule).
 */
public fun formatInlineMath(text: String): String {
    if (!text.contains('$') && !text.contains("\\(")) return text
    var s =
        INLINE_MATH_DOLLAR.replace(text) { m ->
            val inner = m.groupValues[1]
            // Guard against two currency figures on the same line, e.g. "$5 and $10".
            if (inner.firstOrNull()?.isDigit() == true && inner.contains(" ")) {
                m.value
            } else {
                formatLatexMath(inner)
            }
        }
    s = INLINE_MATH_PAREN.replace(s) { m -> formatLatexMath(m.groupValues[1]) }
    return s
}

/** Parses common Mermaid flowchart/graph and sequenceDiagram statements offline with zero JS/WebView. */
public fun parseMermaidDiagram(source: String): MermaidDiagram {
    val lines = source.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("%%") }
    val header = lines.firstOrNull().orEmpty()
    val kind =
        when {
            header.startsWith("sequenceDiagram", ignoreCase = true) -> "Sequence"
            header.startsWith("flowchart", ignoreCase = true) || header.startsWith("graph", ignoreCase = true) ->
                "Flowchart"
            else -> "Diagram"
        }
    val nodes = linkedMapOf<String, String>()
    val edges = mutableListOf<MermaidEdge>()
    for (line in lines.drop(1)) {
        if (kind == "Sequence") {
            val m = SEQ_EDGE_REGEX.matchEntire(line)
            if (m != null) {
                val from = m.groupValues[1].trim()
                val to = m.groupValues[2].trim()
                val msg = m.groupValues[3].trim()
                nodes.putIfAbsent(from, from)
                nodes.putIfAbsent(to, to)
                edges += MermaidEdge(from, to, msg)
            }
        } else {
            val m = FLOW_EDGE_REGEX.matchEntire(line)
            if (m != null) {
                val fromId = m.groupValues[1]
                val fromLabel = m.groupValues[2].takeIf { it.isNotBlank() }
                val edgeLabel = m.groupValues[3].takeIf { it.isNotBlank() }
                val toId = m.groupValues[4]
                val toLabel = m.groupValues[5].takeIf { it.isNotBlank() }
                if (fromLabel != null) nodes[fromId] = fromLabel else nodes.putIfAbsent(fromId, fromId)
                if (toLabel != null) nodes[toId] = toLabel else nodes.putIfAbsent(toId, toId)
                edges += MermaidEdge(fromId, toId, edgeLabel)
            }
        }
    }
    return MermaidDiagram(kind = kind, nodes = nodes, edges = edges)
}

/** Pure-Kotlin LaTeX-to-Unicode math formatter (offline, zero WebView/JS). */
public fun formatLatexMath(tex: String): String {
    var out = tex.trim()
    out = LATEX_FRAC.replace(out, "($1)/($2)")
    out = LATEX_SQRT.replace(out, "√($1)")
    out = LATEX_TEXT.replace(out, "$1")
    out =
        LATEX_COMMAND.replace(out) { m ->
            LATEX_SYMBOL_MAP[m.groupValues[1]] ?: m.value
        }
    out = LATEX_SUP_GROUP.replace(out) { toSuperscript(it.groupValues[1]) }
    out = LATEX_SUP_SINGLE.replace(out) { toSuperscript(it.groupValues[1]) }
    out = LATEX_SUB_GROUP.replace(out) { toSubscript(it.groupValues[1]) }
    out = LATEX_SUB_SINGLE.replace(out) { toSubscript(it.groupValues[1]) }
    return MULTISPACE.replace(out, " ").trim()
}

private fun toSuperscript(s: String): String = s.map { SUPERSCRIPTS[it] ?: it }.joinToString("")

private fun toSubscript(s: String): String = s.map { SUBSCRIPTS[it] ?: it }.joinToString("")

private val SUPERSCRIPTS =
    mapOf(
        '0' to '⁰',
        '1' to '¹',
        '2' to '²',
        '3' to '³',
        '4' to '⁴',
        '5' to '⁵',
        '6' to '⁶',
        '7' to '⁷',
        '8' to '⁸',
        '9' to '⁹',
        '+' to '⁺',
        '-' to '⁻',
        'n' to 'ⁿ',
        'i' to 'ⁱ',
    )

private val SUBSCRIPTS =
    mapOf(
        '0' to '₀',
        '1' to '₁',
        '2' to '₂',
        '3' to '₃',
        '4' to '₄',
        '5' to '₅',
        '6' to '₆',
        '7' to '₇',
        '8' to '₈',
        '9' to '₉',
        '+' to '₊',
        '-' to '₋',
        'i' to 'ᵢ',
        'j' to 'ⱼ',
        'n' to 'ₙ',
    )

private val LATEX_SYMBOL_MAP =
    mapOf(
        "alpha" to "α",
        "beta" to "β",
        "gamma" to "γ",
        "delta" to "δ",
        "epsilon" to "ε",
        "theta" to "θ",
        "lambda" to "λ",
        "mu" to "μ",
        "pi" to "π",
        "sigma" to "σ",
        "omega" to "ω",
        "Delta" to "Δ",
        "Sigma" to "Σ",
        "Omega" to "Ω",
        "sum" to "∑",
        "prod" to "∏",
        "int" to "∫",
        "infty" to "∞",
        "pm" to "±",
        "times" to "×",
        "cdot" to "·",
        "div" to "÷",
        "leq" to "≤",
        "le" to "≤",
        "geq" to "≥",
        "ge" to "≥",
        "neq" to "≠",
        "approx" to "≈",
        "to" to "→",
        "rightarrow" to "→",
        "leftarrow" to "←",
        "Rightarrow" to "⇒",
        "in" to "∈",
        "forall" to "∀",
        "exists" to "∃",
        "left" to "",
        "right" to "",
    )

/** Flat hairline-bordered native Compose Mermaid diagram card with Source toggle. */
@Composable
internal fun MermaidCard(
    block: RichBlock.Mermaid,
    modifier: Modifier = Modifier,
) {
    var showSource by remember(block.source) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(MERMAID_CARD_TEST_TAG)
                .clip(shape)
                .background(colors.surfaceContainerLow)
                .border(SkeinSize.hairline, colors.outlineVariant, shape),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier =
                Modifier.fillMaxWidth().padding(
                    horizontal = SkeinSpacing.space12,
                    vertical = SkeinSpacing.space4,
                ),
        ) {
            Text(
                text = "Mermaid · ${block.diagram.kind}",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            SkeinTextButton(onClick = { showSource = !showSource }) {
                Text(if (showSource) "Diagram" else "Source")
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
        if (showSource || block.diagram.edges.isEmpty()) {
            Text(
                text = block.source,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = colors.onSurface,
                modifier = Modifier.padding(SkeinSpacing.space12),
            )
        } else {
            Column(
                verticalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                modifier = Modifier.fillMaxWidth().padding(SkeinSpacing.space12),
            ) {
                val visibleEdges = block.diagram.edges.take(MAX_RENDERED_EDGES)
                visibleEdges.forEach { edge ->
                    val fromLabel = block.diagram.nodes[edge.from] ?: edge.from
                    val toLabel = block.diagram.nodes[edge.to] ?: edge.to
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SkeinSpacing.space8),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        DiagramNodeBox(fromLabel, Modifier.weight(1f, fill = false))
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            edge.label?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            val arrowColor = colors.onSurfaceVariant
                            Canvas(modifier = Modifier.size(width = 20.dp, height = 10.dp)) {
                                val midY = size.height / 2f
                                val stroke = 1.5.dp.toPx()
                                drawLine(
                                    color = arrowColor,
                                    start = Offset(0f, midY),
                                    end = Offset(size.width - stroke, midY),
                                    strokeWidth = stroke,
                                    cap = StrokeCap.Round,
                                )
                                drawLine(
                                    color = arrowColor,
                                    start = Offset(size.width - 5.dp.toPx(), midY - 3.5.dp.toPx()),
                                    end = Offset(size.width - stroke, midY),
                                    strokeWidth = stroke,
                                    cap = StrokeCap.Round,
                                )
                                drawLine(
                                    color = arrowColor,
                                    start = Offset(size.width - 5.dp.toPx(), midY + 3.5.dp.toPx()),
                                    end = Offset(size.width - stroke, midY),
                                    strokeWidth = stroke,
                                    cap = StrokeCap.Round,
                                )
                            }
                        }
                        DiagramNodeBox(toLabel, Modifier.weight(1f, fill = false))
                    }
                }
                if (block.diagram.edges.size > MAX_RENDERED_EDGES) {
                    Text(
                        text = "… ${block.diagram.edges.size - MAX_RENDERED_EDGES} more edges",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiagramNodeBox(
    label: String,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = colors.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier =
            modifier
                .clip(shape)
                .background(colors.surfaceContainerHigh)
                .border(SkeinSize.hairline, colors.outlineVariant, shape)
                .padding(horizontal = SkeinSpacing.space8, vertical = 6.dp),
    )
}

/** Flat hairline-bordered native math card with raw TeX toggle. */
@Composable
internal fun MathBlockCard(
    block: RichBlock.Math,
    modifier: Modifier = Modifier,
) {
    var showRaw by remember(block.tex) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.small
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .testTag(MATH_CARD_TEST_TAG)
                .clip(shape)
                .background(colors.surfaceContainerLow)
                .border(SkeinSize.hairline, colors.outlineVariant, shape),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = SkeinSpacing.space12, vertical = 2.dp),
        ) {
            Text(
                text = "Math",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            SkeinTextButton(onClick = { showRaw = !showRaw }) {
                Text(if (showRaw) "Rendered" else "TeX")
            }
        }
        HorizontalDivider(thickness = SkeinSize.hairline, color = colors.outlineVariant)
        Text(
            text = if (showRaw) block.tex else block.formatted,
            style =
                if (showRaw) {
                    MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                } else {
                    MaterialTheme.typography.titleMedium.copy(fontStyle = FontStyle.Italic)
                },
            color = colors.onSurface,
            modifier = Modifier.padding(SkeinSpacing.space12),
        )
    }
}
