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

    /**
     * Parses `lines[start, end)` into blocks. [nestedInList] lifts the 3-column
     * cap on list-marker indentation: inside a list item, `2`/`4`/`8`+ space
     * indented markers must nest relative to the enclosing list instead of being
     * swallowed as paragraph text.
     */
    private fun parseBlocks(
        lines: List<String>,
        start: Int,
        end: Int,
        depth: Int,
        nestedInList: Boolean = false
    ): List<Block> {
        val blocks = mutableListOf<Block>()
        val maxListIndent = if (nestedInList) Int.MAX_VALUE else 3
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
                matchListItem(line, maxListIndent) != null && canNest ->
                    i = consumeList(lines, i, end, blocks, depth, maxListIndent)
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
        depth: Int,
        maxIndent: Int = 3
    ): Int {
        val first = matchListItem(lines[i], maxIndent) ?: return i + 1
        val listIndent = first.indent
        val rawItems = mutableListOf<MutableList<String>>()
        var current: MutableList<String>? = null
        var j = i
        while (j < end) {
            val line = lines[j]
            if (line.isBlank()) break
            val marker = matchListItem(line, maxIndent)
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
            val parsed = parseBlocks(raw, 0, raw.size, depth + 1, nestedInList = true)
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

    /**
     * Recognizes a list marker. [maxIndent] caps how far the marker may be
     * indented: at the top level it stays at 3 columns (deeper indentation is
     * prose/code-ish), while recursion inside a list item lifts the cap so
     * `2`, `4` or `8`+ space nested lists parse relative to their parent list.
     */
    private fun matchListItem(line: String, maxIndent: Int = 3): ListMarker? {
        val indent = indentWidth(line)
        if (indent > maxIndent) return null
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
        appendInlines(InlineScanner(text), 0, text.length, out, 0)
        return out
    }

    /**
     * Appends the inline nodes of `text[start, end)` to [out]. Scanning is
     * strictly linear: forward searches use [InlineScanner]'s precomputed
     * next-candidate tables and failed delimiter searches are remembered per
     * nesting level in [CloseMemo], so adversarial input such as
     * `"[".repeat(100_000)` or `"._a".repeat(30_000)` can never degrade to
     * O(n²) (which would block the UI thread).
     */
    private fun appendInlines(
        scanner: InlineScanner,
        start: Int,
        end: Int,
        out: MutableList<Inline>,
        depth: Int
    ) {
        val text = scanner.text
        val plain = StringBuilder()
        val memo = CloseMemo()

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
                    val close = findRun(scanner, i + run, end, '`', run, memo)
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
                    val close = closingMarker(scanner, i + 2, end, 2, '~', memo)
                    if (close > 0) {
                        flush()
                        out.add(
                            Inline.Strikethrough(inlineChildren(scanner, i + 2, close, depth))
                        )
                        i = close + 2
                    } else {
                        plain.append("~~")
                        i += 2
                    }
                }
                c == '*' || c == '_' -> {
                    val emphasis = consumeEmphasis(scanner, i, end, depth, memo)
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
                    val link = tryParseLink(scanner, i, end, depth)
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

    private fun inlineChildren(
        scanner: InlineScanner,
        start: Int,
        end: Int,
        depth: Int
    ): List<Inline> {
        val children = mutableListOf<Inline>()
        appendInlines(scanner, start, end, children, depth + 1)
        return children
    }

    /**
     * Handles a run of `*` or `_` delimiters at [i]. Returns the emphasis node
     * and the next index, or null when the run is literal (e.g. unclosed, or
     * `_` inside a word so snake_case identifiers are never italicized).
     */
    private fun consumeEmphasis(
        scanner: InlineScanner,
        i: Int,
        end: Int,
        depth: Int,
        memo: CloseMemo
    ): Pair<Inline, Int>? {
        val text = scanner.text
        val ch = text[i]
        // `_` inside a word must never emphasize: snake_case stays literal.
        if (ch == '_' && i > 0 && text[i - 1].isLetterOrDigit()) return null
        val run = runLength(text, i, end)

        // Try bold-italic (***/___), then bold, then italic.
        if (run >= 3) {
            val close = closingMarker(scanner, i + 3, end, 3, ch, memo)
            if (close > 0) {
                val node = Inline.BoldItalic(inlineChildren(scanner, i + 3, close, depth))
                return node to (close + 3)
            }
        }
        if (run >= 2) {
            val close = closingMarker(scanner, i + 2, end, 2, ch, memo)
            if (close > 0) {
                val node = Inline.Bold(inlineChildren(scanner, i + 2, close, depth))
                return node to (close + 2)
            }
        }
        val close = closingMarker(scanner, i + 1, end, 1, ch, memo)
        if (close > 0) {
            val node = Inline.Italic(inlineChildren(scanner, i + 1, close, depth))
            return node to (close + 1)
        }
        return null
    }

    /**
     * Closing delimiter for content starting at [from], or -1. Content must
     * start with a non-whitespace character (CommonMark-ish); that is checked
     * before scanning, so an unclosed opener costs O(1).
     */
    private fun closingMarker(
        scanner: InlineScanner,
        from: Int,
        end: Int,
        markerLen: Int,
        ch: Char,
        memo: CloseMemo
    ): Int {
        if (from >= end || scanner.text[from].isWhitespace()) return -1
        return findMarker(scanner, from, end, markerLen, ch, memo)
    }

    /**
     * Finds the index of the closing delimiter at [from] whose run is exactly
     * [markerLen] long and which is not preceded by whitespace. [ch] is the
     * delimiter char (used for the underscore right-boundary rule); returns -1
     * when no valid close exists. A failed search is memoized for the rest of
     * this nesting level, so repeated unclosed delimiters cost O(1) each.
     */
    private fun findMarker(
        scanner: InlineScanner,
        from: Int,
        end: Int,
        markerLen: Int,
        ch: Char,
        memo: CloseMemo
    ): Int {
        val key = memoKey(ch, markerLen)
        if (memo.isBlocked(key, from)) return -1
        val text = scanner.text
        var searchFrom = from
        while (searchFrom <= end - markerLen) {
            val found = scanner.nextChar(ch, searchFrom, end)
            if (found < 0) break
            val run = runLength(text, found, end)
            if (run == markerLen) {
                // `_bold_` closing must not run into a word: `__bold__ly`.
                val boundaryOk = ch != '_' ||
                    found + markerLen >= end ||
                    !text[found + markerLen].isLetterOrDigit()
                if (boundaryOk && found > from && !text[found - 1].isWhitespace()) return found
            }
            searchFrom = found + run
        }
        memo.block(key, from)
        return -1
    }

    /** First index at [from] starting a run of [runLen] identical [ch] chars, or -1. */
    private fun findRun(
        scanner: InlineScanner,
        from: Int,
        end: Int,
        ch: Char,
        runLen: Int,
        memo: CloseMemo
    ): Int {
        val key = memoKey(ch, runLen)
        if (memo.isBlocked(key, from)) return -1
        val text = scanner.text
        var searchFrom = from
        while (searchFrom <= end - runLen) {
            val found = scanner.nextChar(ch, searchFrom, end)
            if (found < 0) break
            if (runLength(text, found, end) == runLen) return found
            searchFrom = found + 1
        }
        memo.block(key, from)
        return -1
    }

    /** Parses `[label](url)` at [i]; returns the node and the next index. */
    private fun tryParseLink(
        scanner: InlineScanner,
        i: Int,
        end: Int,
        depth: Int
    ): Pair<Inline.Link, Int>? {
        val text = scanner.text
        // Closing ']' of the label (escaped brackets never close).
        val k = scanner.nextUnescaped(']', i + 1, end)
        if (k < 0 || k == i + 1) return null // unterminated or empty label
        if (k + 1 >= end || text[k + 1] != '(') return null
        // Closing ')' of the URL (escaped parens never close).
        val m = scanner.nextUnescaped(')', k + 2, end)
        if (m < 0) return null
        val url = text.substring(k + 2, m).trim()
        if (!isSafeUrl(url)) return null // javascript:/data:/unknown schemes rejected
        val label = text.substring(i + 1, k)
        val children = mutableListOf<Inline>()
        appendInlines(InlineScanner(label), 0, label.length, children, depth + 1)
        return Inline.Link(children, url) to (m + 1)
    }

    private fun memoKey(ch: Char, markerLen: Int): Int = (ch.code shl 3) or markerLen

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

    /**
     * Remembers, per delimiter `(char, run length)`, the earliest position from
     * which a forward search already found no valid closing run. Delimiter
     * candidates are validated independently of where the search started, so
     * one failed scan answers every later occurrence in O(1).
     */
    private class CloseMemo {
        private var keys = IntArray(4)
        private var positions = IntArray(4)
        private var size = 0

        fun isBlocked(key: Int, from: Int): Boolean {
            for (index in 0 until size) {
                if (keys[index] == key) return from >= positions[index]
            }
            return false
        }

        fun block(key: Int, from: Int) {
            for (index in 0 until size) {
                if (keys[index] == key) {
                    if (from < positions[index]) positions[index] = from
                    return
                }
            }
            if (size == keys.size) {
                keys = keys.copyOf(size * 2)
                positions = positions.copyOf(size * 2)
            }
            keys[size] = key
            positions[size] = from
            size++
        }
    }

    /**
     * O(1) "next matching position" lookups for one inline text, built lazily.
     *
     * Tables for `]` and `)` account for backslash escapes (a delimiter with an
     * odd number of preceding backslashes is escaped); marker tables are plain
     * char lookups, matching the historical `indexOf` behaviour. Building a
     * table is O(n) and happens at most once per text, so even tens of
     * thousands of unmatched openers stay linear overall.
     */
    private class InlineScanner(val text: String) {
        private val length = text.length
        private var closeBracketTable: IntArray? = null
        private var closeParenTable: IntArray? = null

        /** Next index >= [from] and < [end] of an unescaped [ch], or -1. */
        fun nextUnescaped(ch: Char, from: Int, end: Int): Int {
            if (from < 0 || from >= end) return -1
            val table = when (ch) {
                ']' -> closeBracketTable ?: buildTable(']').also { closeBracketTable = it }
                ')' -> closeParenTable ?: buildTable(')').also { closeParenTable = it }
                else -> return nextChar(ch, from, end)
            }
            val found = table[from]
            return if (found >= from && found < end) found else -1
        }

        /** Next index >= [from] and < [end] of [ch] (escapes ignored), or -1. */
        fun nextChar(ch: Char, from: Int, end: Int): Int {
            if (from < 0 || from >= end) return -1
            val found = text.indexOf(ch, from)
            return if (found >= from && found < end) found else -1
        }

        private fun buildTable(ch: Char): IntArray {
            val table = IntArray(length + 1) { -1 }
            var backslashes = 0
            for (index in 0 until length) {
                val c = text[index]
                if (c == '\\') {
                    backslashes++
                    continue
                }
                if (c == ch && backslashes % 2 == 0) table[index] = index
                backslashes = 0
            }
            for (index in length - 1 downTo 0) {
                if (table[index] < 0) table[index] = table[index + 1]
            }
            return table
        }
    }

    //endregion

    //region Small helpers

    private fun runLength(text: String, from: Int, end: Int): Int {
        val c = text[from]
        var i = from + 1
        while (i < end && text[i] == c) i++
        return i - from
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
