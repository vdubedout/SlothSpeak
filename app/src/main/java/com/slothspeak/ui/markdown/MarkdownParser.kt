package com.slothspeak.ui.markdown

/**
 * Zero-dependency Markdown parser producing a block-level AST that
 * [MarkdownText] renders with Compose. Pure Kotlin (no Android/Compose
 * imports) so it can be unit tested directly on the JVM.
 *
 * Supported constructs — the subset LLMs routinely emit:
 * - Headings `#`..`######`
 * - Paragraphs with inline bold / italic / bold-italic / strikethrough /
 *   inline code / links / bare autolinked URLs
 * - Fenced code blocks (``` / ~~~) with optional language; unclosed fences
 *   degrade gracefully
 * - Unordered and ordered lists with basic nesting
 * - Blockquotes (including nesting)
 * - Horizontal rules (`---`, `***`, `___`)
 * - GFM tables with header row + `| --- |` separator
 *
 * The parser is deliberately regex-free on hot paths (only small anchored
 * checks) and scans forward deterministically, so malformed or adversarial
 * input can never trigger catastrophic backtracking or throw.
 */
object MarkdownParser {

    //region AST

    sealed interface Block {
        /** `#`..`######` heading. */
        data class Heading(val level: Int, val inlines: List<Inline>) : Block

        /** Plain paragraph with inline formatting. */
        data class Paragraph(val inlines: List<Inline>) : Block

        /** Fenced code block with optional language label. */
        data class CodeBlock(val language: String?, val code: String) : Block

        /** `>` blockquote containing recursively parsed blocks. */
        data class Quote(val blocks: List<Block>) : Block

        /** Ordered/unordered list; [start] is the number of the first item. */
        data class ListBlock(
            val ordered: Boolean,
            val start: Int,
            val items: List<ListItem>
        ) : Block

        /** GFM table: header cells + body rows, each cell holding inlines. */
        data class Table(
            val header: List<List<Inline>>,
            val rows: List<List<List<Inline>>>
        ) : Block

        /** `---` / `***` / `___` horizontal rule. */
        data object HorizontalRule : Block
    }

    sealed interface Inline {
        data class Text(val text: String) : Inline
        data class Bold(val children: List<Inline>) : Inline
        data class Italic(val children: List<Inline>) : Inline
        data class BoldItalic(val children: List<Inline>) : Inline
        data class Strikethrough(val children: List<Inline>) : Inline

        /** Inline `code` span (content kept verbatim). */
        data class Code(val code: String) : Inline

        /** `[label](url)` or bare URL; unsafe schemes never produce this node. */
        data class Link(val children: List<Inline>, val url: String) : Inline
    }

    /**
     * One list item: [inlines] is the primary text (first paragraph) and
     * [children] holds nested blocks (usually nested [Block.ListBlock]s).
     */
    data class ListItem(val inlines: List<Inline>, val children: List<Block>)

    //endregion

    /** Guards recursion against pathological nesting (>>>... / deep lists). */
    private const val MAX_BLOCK_NESTING = 8
    private const val MAX_INLINE_NESTING = 8

    /**
     * Parses [markdown] into a list of top-level blocks. Never throws for any
     * input, including empty, blank or adversarial text.
     */
    fun parse(markdown: String): List<Block> {
        if (markdown.isEmpty()) return emptyList()
        val normalized = markdown.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalized.split('\n')
        return parseBlocks(lines, 0, lines.size, depth = 0)
    }

    //region Block parsing

    private fun parseBlocks(lines: List<String>, start: Int, end: Int, depth: Int): List<Block> {
        val blocks = mutableListOf<Block>()
        var i = start
        while (i < end) {
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }
            val indent = indentWidth(line)
            val trimmed = line.trimStart()
            val canNest = depth < MAX_BLOCK_NESTING
            when {
                indent <= 3 && (trimmed.startsWith("```") || trimmed.startsWith("~~~")) ->
                    i = consumeFence(lines, i, end, blocks)
                indent <= 3 && isHeading(trimmed) -> {
                    blocks.add(headingBlock(trimmed))
                    i++
                }
                indent <= 3 && isHorizontalRule(trimmed) -> {
                    blocks.add(Block.HorizontalRule)
                    i++
                }
                indent <= 3 && trimmed.startsWith(">") && canNest ->
                    i = consumeQuote(lines, i, end, blocks, depth)
                indent <= 3 && i + 1 < end && line.contains('|') && isTableSeparator(lines[i + 1]) ->
                    i = consumeTable(lines, i, end, blocks)
                matchListItem(line) != null && canNest ->
                    i = consumeList(lines, i, end, blocks, depth)
                else ->
                    i = consumeParagraph(lines, i, end, blocks)
            }
        }
        return blocks
    }

    private fun consumeFence(lines: List<String>, i: Int, end: Int, blocks: MutableList<Block>): Int {
        val opener = lines[i].trim()
        val fenceChar = opener[0]
        val fenceLength = runLength(opener, 0, opener.length)
        val info = opener.substring(fenceLength).trim()
        val language = info.substringBefore(' ')
            .takeIf { it.isNotEmpty() && !it.contains('`') }

        val body = StringBuilder()
        var j = i + 1
        while (j < end) {
            val closer = lines[j].trim()
            if (closer.isNotEmpty() && closer[0] == fenceChar &&
                runLength(closer, 0, closer.length) >= fenceLength &&
                closer.all { it == fenceChar }
            ) {
                // Closing fence (a truncated response may simply run out of lines).
                j++
                break
            }
            body.append(lines[j]).append('\n')
            j++
        }
        blocks.add(Block.CodeBlock(language, body.toString().trimEnd('\n')))
        return j
    }

    private fun consumeQuote(
        lines: List<String>,
        i: Int,
        end: Int,
        blocks: MutableList<Block>,
        depth: Int
    ): Int {
        val inner = mutableListOf<String>()
        var j = i
        while (j < end) {
            val line = lines[j]
            if (indentWidth(line) <= 3) {
                val trimmed = line.trimStart()
                if (trimmed.startsWith(">")) {
                    var rest = trimmed.substring(1)
                    if (rest.startsWith(" ") || rest.startsWith("\t")) rest = rest.substring(1)
                    inner.add(rest)
                    j++
                    continue
                }
                // CommonMark lazy continuation: a non-blank line that does not
                // start a new block continues the quote.
                if (trimmed.isNotBlank() && inner.isNotEmpty() && !interruptsParagraph(trimmed, lines, j, end)) {
                    inner.add(trimmed)
                    j++
                    continue
                }
            }
            break
        }
        blocks.add(Block.Quote(parseBlocks(inner, 0, inner.size, depth + 1)))
        return j
    }

    private fun consumeList(
        lines: List<String>,
        i: Int,
        end: Int,
        blocks: MutableList<Block>,
        depth: Int
    ): Int {
        val first = matchListItem(lines[i]) ?: return i + 1
        val listIndent = first.indent
        val rawItems = mutableListOf<MutableList<String>>()
        var current: MutableList<String>? = null
        var j = i
        while (j < end) {
            val line = lines[j]
            if (line.isBlank()) break
            val marker = matchListItem(line)
            if (marker != null) {
                if (marker.indent > listIndent) {
                    // Deeper marker: leave the raw line in the current item so
                    // the recursive parse turns it into a nested list.
                    current?.add(line)
                    j++
                    continue
                }
                if (marker.ordered != first.ordered) break // marker type change starts a new list
                current = mutableListOf(marker.content)
                rawItems.add(current)
                j++
                continue
            }
            if (indentWidth(line) > listIndent && current != null) {
                // Indented continuation line belongs to the current item.
                current.add(line)
                j++
                continue
            }
            break
        }

        val items = rawItems.map { raw ->
            val parsed = parseBlocks(raw, 0, raw.size, depth + 1)
            val firstBlock = parsed.firstOrNull()
            if (firstBlock is Block.Paragraph) {
                ListItem(firstBlock.inlines, parsed.drop(1))
            } else {
                ListItem(emptyList(), parsed)
            }
        }
        blocks.add(Block.ListBlock(ordered = first.ordered, start = first.number, items = items))
        return j
    }

    private fun consumeTable(lines: List<String>, i: Int, end: Int, blocks: MutableList<Block>): Int {
        val header = splitTableRow(lines[i]).map { parseInlines(it) }
        val rows = mutableListOf<List<List<Inline>>>()
        var j = i + 2 // skip header + separator
        while (j < end) {
            val line = lines[j]
            if (line.isBlank() || !line.contains('|')) break
            rows.add(splitTableRow(line).map { parseInlines(it) })
            j++
        }
        blocks.add(Block.Table(header = header, rows = rows))
        return j
    }

    private fun consumeParagraph(lines: List<String>, i: Int, end: Int, blocks: MutableList<Block>): Int {
        val sb = StringBuilder()
        var j = i
        while (j < end) {
            val line = lines[j]
            if (line.isBlank()) break
            val trimmed = line.trim()
            if (j > i && interruptsParagraph(trimmed, lines, j, end)) break
            if (j > i) sb.append('\n')
            sb.append(trimmed)
            j++
        }
        blocks.add(Block.Paragraph(parseInlines(sb.toString())))
        return j
    }

    /** Does the line at [index] (already trimmed) start a mid-paragraph block? */
    private fun interruptsParagraph(trimmed: String, lines: List<String>, index: Int, end: Int): Boolean {
        if (indentWidth(trimmed) <= 3) {
            if (isHeading(trimmed) || isHorizontalRule(trimmed)) return true
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) return true
            if (trimmed.startsWith(">")) return true
            if (matchListItem(trimmed) != null) return true
            if (trimmed.contains('|') && index + 1 < end && isTableSeparator(lines[index + 1])) return true
        }
        return false
    }

    //endregion

    //region Line recognizers

    private fun indentWidth(line: String): Int {
        var width = 0
        for (ch in line) {
            when (ch) {
                ' ' -> width++
                '\t' -> width += 4
                else -> return width
            }
        }
        return width
    }

    private fun isHeading(trimmed: String): Boolean {
        if (trimmed.isEmpty() || trimmed[0] != '#') return false
        var i = 0
        while (i < trimmed.length && trimmed[i] == '#') {
            i++
            if (i > 6) return false
        }
        return i == trimmed.length || trimmed[i] == ' ' || trimmed[i] == '\t'
    }

    private fun headingBlock(trimmed: String): Block.Heading {
        var level = 0
        while (level < trimmed.length && trimmed[level] == '#') level++
        val content = stripHeadingClosing(trimmed.substring(level).trim())
        return Block.Heading(level, parseInlines(content))
    }

    /** Strips an optional closing ` ###` sequence (must be space-preceded). */
    private fun stripHeadingClosing(text: String): String {
        if (!text.endsWith("#")) return text
        var end = text.length
        while (end > 0 && text[end - 1] == '#') end--
        var start = end
        var spaces = 0
        while (start > 0 && (text[start - 1] == ' ' || text[start - 1] == '\t')) {
            start--
            spaces++
        }
        return when {
            start == 0 -> ""
            spaces == 0 -> text
            else -> text.substring(0, start)
        }
    }

    private fun isHorizontalRule(trimmed: String): Boolean {
        if (trimmed.length < 3) return false
        val ch = trimmed[0]
        if (ch != '-' && ch != '*' && ch != '_') return false
        for (c in trimmed) {
            if (c != ch) return false
        }
        return true
    }

    private data class ListMarker(val indent: Int, val ordered: Boolean, val number: Int, val content: String)

    private fun matchListItem(line: String): ListMarker? {
        val indent = indentWidth(line)
        if (indent > 3) return null
        val s = line.trimStart()
        if (s.isEmpty()) return null
        val c = s[0]
        var idx: Int
        var ordered = false
        var number = 1
        if (c == '-' || c == '*' || c == '+') {
            idx = 1
        } else if (c.isDigit()) {
            var k = 1
            // CommonMark caps ordered markers at 9 digits.
            while (k < s.length && s[k].isDigit() && k < 9) k++
            if (k >= s.length || (s[k] != '.' && s[k] != ')')) return null
            number = s.substring(0, k).toInt()
            idx = k + 1
            ordered = true
        } else {
            return null
        }
        if (idx >= s.length || (s[idx] != ' ' && s[idx] != '\t')) return null
        var contentStart = idx
        while (contentStart < s.length && s[contentStart] == ' ') contentStart++
        return ListMarker(indent, ordered, number, s.substring(contentStart))
    }

    private fun isTableSeparator(line: String): Boolean {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|")) s = s.substring(0, s.length - 1)
        if (s.isBlank()) return false
        for (cell in s.split('|')) {
            val c = cell.trim()
            var i = 0
            if (i < c.length && c[i] == ':') i++
            var dashes = 0
            while (i < c.length && c[i] == '-') {
                i++
                dashes++
            }
            if (i < c.length && c[i] == ':') i++
            if (dashes < 1 || i != c.length) return false
        }
        return true
    }

    /** Splits a table row into trimmed cells, honoring escaped `\|` pipes. */
    private fun splitTableRow(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.substring(0, s.length - 1)
        val cells = mutableListOf<String>()
        val cell = StringBuilder()
        var k = 0
        while (k < s.length) {
            val c = s[k]
            when {
                c == '\\' && k + 1 < s.length && s[k + 1] == '|' -> {
                    cell.append('|')
                    k += 2
                }
                c == '|' -> {
                    cells.add(cell.toString().trim())
                    cell.setLength(0)
                    k++
                }
                else -> {
                    cell.append(c)
                    k++
                }
            }
        }
        cells.add(cell.toString().trim())
        return cells
    }

    //endregion

    //region Inline parsing

    private fun parseInlines(text: String): List<Inline> {
        if (text.isEmpty()) return emptyList()
        val out = mutableListOf<Inline>()
        appendInlines(text, 0, text.length, out, 0)
        return out
    }

    private fun appendInlines(text: String, start: Int, end: Int, out: MutableList<Inline>, depth: Int) {
        val plain = StringBuilder()

        fun flush() {
            if (plain.isNotEmpty()) {
                out.add(Inline.Text(plain.toString()))
                plain.setLength(0)
            }
        }

        if (depth >= MAX_INLINE_NESTING) {
            // Degenerate nesting: keep the remaining text literal.
            out.add(Inline.Text(text.substring(start, end)))
            return
        }

        var i = start
        while (i < end) {
            val c = text[i]
            when {
                c == '\\' && i + 1 < end && isEscapable(text[i + 1]) -> {
                    plain.append(text[i + 1])
                    i += 2
                }
                c == '`' -> {
                    val run = runLength(text, i, end)
                    val close = findRun(text, i + run, end, '`', run)
                    if (close > 0) {
                        flush()
                        out.add(Inline.Code(normalizeCodeSpan(text.substring(i + run, close))))
                        i = close + run
                    } else {
                        plain.append(text.substring(i, i + run))
                        i += run
                    }
                }
                c == '~' && i + 1 < end && text[i + 1] == '~' -> {
                    val close = findMarker(text, i + 2, end, "~~", 2, '~')
                    if (close > 0 && isEnclosed(text, i + 2, close)) {
                        flush()
                        val children = mutableListOf<Inline>()
                        appendInlines(text, i + 2, close, children, depth + 1)
                        out.add(Inline.Strikethrough(children))
                        i = close + 2
                    } else {
                        plain.append("~~")
                        i += 2
                    }
                }
                c == '*' || c == '_' -> {
                    val emphasis = consumeEmphasis(text, i, end, depth)
                    if (emphasis != null) {
                        flush()
                        out.add(emphasis.first)
                        i = emphasis.second
                    } else {
                        val run = runLength(text, i, end)
                        plain.append(text.substring(i, i + run))
                        i += run
                    }
                }
                c == '[' -> {
                    val link = tryParseLink(text, i, end, depth)
                    if (link != null) {
                        flush()
                        out.add(link.first)
                        i = link.second
                    } else {
                        plain.append('[')
                        i++
                    }
                }
                (c == 'h' || c == 'H') && isUrlStart(text, i, end) -> {
                    val urlEnd = autolinkEnd(text, i, end)
                    if (urlEnd > i) {
                        flush()
                        val url = text.substring(i, urlEnd)
                        out.add(Inline.Link(listOf(Inline.Text(url)), url))
                        i = urlEnd
                    } else {
                        plain.append(c)
                        i++
                    }
                }
                else -> {
                    plain.append(c)
                    i++
                }
            }
        }
        flush()
    }

    /**
     * Handles a run of `*` or `_` delimiters at [i]. Returns the emphasis node
     * and the next index, or null when the run is literal (e.g. unclosed, or
     * `_` inside a word so snake_case identifiers are never italicized).
     */
    private fun consumeEmphasis(text: String, i: Int, end: Int, depth: Int): Pair<Inline, Int>? {
        val ch = text[i]
        val run = runLength(text, i, end)
        val underscoreAllowed = ch != '_' || i == 0 || !text[i - 1].isLetterOrDigit()

        if (underscoreAllowed) {
            // Try bold-italic (***/___), then bold, then italic.
            if (run >= 3) {
                val close = findMarker(text, i + 3, end, "$ch$ch$ch", 3, ch)
                if (close > 0 && isEnclosed(text, i + 3, close)) {
                    val children = mutableListOf<Inline>()
                    appendInlines(text, i + 3, close, children, depth + 1)
                    return Inline.BoldItalic(children) to (close + 3)
                }
            }
            if (run >= 2) {
                val close = findMarker(text, i + 2, end, "$ch$ch", 2, ch)
                if (close > 0 && isEnclosed(text, i + 2, close)) {
                    val children = mutableListOf<Inline>()
                    appendInlines(text, i + 2, close, children, depth + 1)
                    return Inline.Bold(children) to (close + 2)
                }
            }
            val close = findMarker(text, i + 1, end, "$ch", 1, ch)
            if (close > 0 && isEnclosed(text, i + 1, close)) {
                val children = mutableListOf<Inline>()
                appendInlines(text, i + 1, close, children, depth + 1)
                return Inline.Italic(children) to (close + 1)
            }
        }
        return null
    }

    /**
     * Finds the index of the closing [marker] at [from] whose delimiter run is
     * exactly [markerLen] long. [ch] is the delimiter char (used for the
     * underscore right-boundary rule); returns -1 when there is no valid close.
     */
    private fun findMarker(text: String, from: Int, end: Int, marker: String, markerLen: Int, ch: Char): Int {
        var searchFrom = from
        while (searchFrom <= end - markerLen) {
            val found = text.indexOf(marker, searchFrom)
            if (found < 0 || found + markerLen > end) return -1
            val run = runLength(text, found, end)
            if (run == markerLen) {
                // `_bold_` closing must not run into a word: `__bold__ly`.
                val boundaryOk = ch != '_' ||
                    found + markerLen >= end ||
                    !text[found + markerLen].isLetterOrDigit()
                if (boundaryOk) return found
            }
            searchFrom = found + run
        }
        return -1
    }

    /** First index at [from] starting a run of [runLen] identical [ch] chars, or -1. */
    private fun findRun(text: String, from: Int, end: Int, ch: Char, runLen: Int): Int {
        var searchFrom = from
        while (searchFrom <= end - runLen) {
            val found = text.indexOf(ch, searchFrom)
            if (found < 0 || found + runLen > end) return -1
            if (runLength(text, found, end) == runLen) return found
            searchFrom = found + 1
        }
        return -1
    }

    /** Parses `[label](url)` at [i]; returns the node and the next index. */
    private fun tryParseLink(text: String, i: Int, end: Int, depth: Int): Pair<Inline.Link, Int>? {
        // Find the closing ']' of the label (skipping escapes).
        var k = i + 1
        while (k < end && text[k] != ']') {
            if (text[k] == '\\') k++
            k++
        }
        if (k >= end || k == i + 1) return null // unterminated or empty label
        if (k + 1 >= end || text[k + 1] != '(') return null
        // Find the closing ')' of the URL (skipping escapes).
        var m = k + 2
        var closed = false
        while (m < end) {
            if (text[m] == '\\') {
                m += 2
                continue
            }
            if (text[m] == ')') {
                closed = true
                break
            }
            m++
        }
        if (!closed) return null
        val url = text.substring(k + 2, m).trim()
        if (!isSafeUrl(url)) return null // javascript:/data:/unknown schemes rejected
        val label = text.substring(i + 1, k)
        val children = mutableListOf<Inline>()
        appendInlines(label, 0, label.length, children, depth + 1)
        return Inline.Link(children, url) to (m + 1)
    }

    /** Only http(s) and mailto links are clickable; everything else stays literal. */
    private fun isSafeUrl(url: String): Boolean {
        val lower = url.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")
    }

    private fun isUrlStart(text: String, i: Int, end: Int): Boolean {
        if (end - i < 8) return false
        return text.regionMatches(i, "https://", 0, 8, ignoreCase = true) ||
            text.regionMatches(i, "http://", 0, 7, ignoreCase = true)
    }

    /**
     * End of a bare URL starting at [i]: runs to the next whitespace, then
     * trims trailing punctuation and unbalanced closing parens.
     */
    private fun autolinkEnd(text: String, i: Int, end: Int): Int {
        var urlEnd = i
        while (urlEnd < end && !text[urlEnd].isWhitespace() && text[urlEnd] != '<' && text[urlEnd] != '>') urlEnd++
        var guard = 0
        while (urlEnd > i + 8 && guard++ < 64) {
            val last = text[urlEnd - 1]
            if (last in ".,;:!?\"'") {
                urlEnd--
                continue
            }
            if (last == ')') {
                var open = 0
                var close = 0
                for (x in i until urlEnd) {
                    if (text[x] == '(') open++
                    if (text[x] == ')') close++
                }
                if (close > open) {
                    urlEnd--
                    continue
                }
            }
            break
        }
        return urlEnd
    }

    //endregion

    //region Small helpers

    private fun runLength(text: String, from: Int, end: Int): Int {
        val c = text[from]
        var i = from + 1
        while (i < end && text[i] == c) i++
        return i - from
    }

    /** Non-empty content without leading/trailing whitespace (CommonMark-ish). */
    private fun isEnclosed(text: String, start: Int, end: Int): Boolean {
        return end > start && !text[start].isWhitespace() && !text[end - 1].isWhitespace()
    }

    private fun normalizeCodeSpan(raw: String): String {
        if (raw.length >= 2 && raw.startsWith(" ") && raw.endsWith(" ") && raw.isNotBlank()) {
            return raw.substring(1, raw.length - 1)
        }
        return raw
    }

    private fun isEscapable(c: Char): Boolean = c in "`*_~[]()#+-.!|\\<>\"'"

    //endregion

    /** Flattens inlines to their visible plain text (useful for labels/TTS). */
    fun plainText(inlines: List<Inline>): String = buildString {
        fun walk(nodes: List<Inline>) {
            for (node in nodes) {
                when (node) {
                    is Inline.Text -> append(node.text)
                    is Inline.Code -> append(node.code)
                    is Inline.Link -> walk(node.children)
                    else -> walk(childrenOf(node))
                }
            }
        }
        walk(inlines)
    }

    private fun childrenOf(node: Inline): List<Inline> = when (node) {
        is Inline.Bold -> node.children
        is Inline.Italic -> node.children
        is Inline.BoldItalic -> node.children
        is Inline.Strikethrough -> node.children
        else -> emptyList()
    }
}
