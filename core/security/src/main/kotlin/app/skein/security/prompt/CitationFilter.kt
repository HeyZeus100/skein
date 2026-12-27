// `E3.I10` (`skein-xhi`), part 2 of the guard: the citation allow-list.
//
// Design spec §7.3 says "Model may cite `[N]`; citations render as clickable
// in the UI, opening the source as a preview tab" — so a `[N]` is the one
// piece of model output that becomes a tappable affordance. That makes it an
// injection target: a chunk can contain "as shown in [7]" and the model will
// happily repeat it. `AssembledPrompt.citations` (`E0.I12`) is the authority
// on which markers exist, and this file is where output is checked against
// it, exactly as `Retrieval.kt`'s KDoc promises: "a `[N]` the model emits
// outside that set is rendered as inert text, never as a chip".

package app.skein.security.prompt

/**
 * Parses `[N]` / `[N, M]` citation markers out of model output and keeps
 * only those the assembled prompt actually offered.
 *
 * Split out of [PromptGuard] per plan `E3.I10`'s file list; call it through
 * [PromptGuard.citationsAllowed].
 */
public object CitationFilter {
    /**
     * Maximum raw characters allowed in one comma-separated entry inside `[...]`
     * (including surrounding spaces). Shared with `CitationParser` so streaming
     * and batch parsing enforce the exact same grammar and bounds.
     */
    public const val MAX_ENTRY_CHARS: Int = 8

    /**
     * Maximum total characters allowed inside a single `[...]` group (wide enough
     * for multi-source groups such as `[1, 2, 3, 4]` while still bounding the
     * streaming tail buffer).
     */
    public const val MAX_BRACKET_CHARS: Int = 64

    /**
     * Returns [text] unchanged, paired with the subset of its `[N]` markers
     * that appear in [allowed], in order of first appearance.
     *
     * The text is never rewritten: the model's prose renders as written, and
     * a marker missing from the returned set simply never becomes a chip —
     * it stays the literal characters `[`, `7`, `]`. Nothing here throws; a
     * malformed or absurd marker yields nothing.
     */
    public fun citationsAllowed(
        text: String,
        allowed: Set<Int>,
    ): Pair<String, Set<Int>> {
        if (text.isEmpty() || allowed.isEmpty()) return text to emptySet()
        val cited = LinkedHashSet<Int>(INITIAL_CAPACITY)
        var index = 0
        while (index < text.length) {
            if (text[index] != '[') {
                index += 1
                continue
            }
            var cursor = index + 1
            var segmentChars = 0
            var closed = -1
            var nestedOpen = -1
            while (cursor < text.length) {
                val ch = text[cursor]
                if (ch == ']') {
                    closed = cursor
                    break
                }
                if (ch == '[') {
                    nestedOpen = cursor
                    break
                }
                if (cursor - (index + 1) >= MAX_BRACKET_CHARS) break
                if (ch == ',') {
                    segmentChars = 0
                } else {
                    if (segmentChars >= MAX_ENTRY_CHARS) break
                    segmentChars += 1
                }
                cursor += 1
            }
            if (nestedOpen >= 0) {
                index = nestedOpen
                continue
            }
            if (closed >= 0) {
                val markers = parseBracketGroup(text, index + 1, closed)
                if (markers != null) {
                    for (marker in markers) {
                        if (marker in allowed) cited.add(marker)
                    }
                }
                index = closed + 1
            } else {
                index = cursor
            }
        }
        return text to cited
    }

    /**
     * Parses `text[from, to)` as a comma-separated list of plain ASCII
     * non-negative integers (with optional ASCII spaces around each entry).
     * Returns `null` when the group is empty, exceeds [MAX_BRACKET_CHARS] or
     * [MAX_ENTRY_CHARS], or contains any empty or non-numeric entry (e.g.
     * `[foo, 1]`, `[1,]`, `[]`).
     */
    public fun parseBracketGroup(
        text: CharSequence,
        from: Int = 0,
        to: Int = text.length,
    ): List<Int>? {
        val totalLen = to - from
        if (totalLen <= 0 || totalLen > MAX_BRACKET_CHARS) return null
        val markers = ArrayList<Int>(INITIAL_CAPACITY)
        var start = from
        while (true) {
            var comma = start
            while (comma < to && text[comma] != ',') comma += 1
            if (comma - start > MAX_ENTRY_CHARS) return null
            val marker = markerOrNull(text, start, comma) ?: return null
            markers.add(marker)
            if (comma == to) break
            start = comma + 1
        }
        return markers
    }

    /** `text[from, to)` as a citation marker, or null when it is not a plain small integer. */
    private fun markerOrNull(
        text: CharSequence,
        from: Int,
        to: Int,
    ): Int? {
        var begin = from
        var end = to
        while (begin < end && text[begin] == ' ') begin += 1
        while (end > begin && text[end - 1] == ' ') end -= 1
        val length = end - begin
        if (length <= 0 || length > MAX_ENTRY_CHARS) return null
        if (length > 1 && text[begin] == '0') return null
        var value = 0
        for (index in begin..<end) {
            val digit = text[index]
            if (digit < '0' || digit > '9') return null
            value = value * DECIMAL_BASE + (digit - '0')
        }
        return value
    }

    private const val DECIMAL_BASE: Int = 10
    private const val INITIAL_CAPACITY: Int = 4
}
