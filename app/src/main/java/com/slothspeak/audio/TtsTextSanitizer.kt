package com.slothspeak.audio

/**
 * Strips Markdown, code blocks, URLs, images, and citation markers from LLM answers
 * right before [com.slothspeak.util.TextChunker] splits them for TTS synthesis.
 *
 * Plain prose without Markdown passes through unchanged so TTS chunking behaves identically
 * on unformatted speech text.
 */
object TtsTextSanitizer {

    // Fenced code blocks: ```lang ... ``` or ~~~lang ... ~~~ (including unclosed trailing fences).
    private val FENCED_CODE_BLOCK_REGEX = Regex(
        """(?m)^[ \t]*(`{3,}|~{3,})[^\n]*\n[\s\S]*?(?:^[ \t]*\1[ \t]*$|\z)"""
    )
    private val INLINE_FENCE_REGEX = Regex("""```[^`\n]*```""")

    // Markdown images: ![alt](url) or ![alt][ref]
    private val MARKDOWN_IMAGE_REGEX = Regex(
        """!\[[^\]]*\]\((?:[^()\s]+|\([^()]*\))+(?:\s+"[^"]*")?\)|!\[[^\]]*\]\([^)]*\)|!\[[^\]]*\]\[[^\]]*\]"""
    )

    // Reference-style link definitions: [id]: https://...
    private val REFERENCE_DEF_REGEX = Regex("""(?m)^[ \t]*\[[^\]]+\]:[ \t]+\S+.*$""")

    // Numeric citations like [1], [2], [1][2], [1, 2], [1-3].
    private val CITATION_BRACKET_REGEX = Regex("""\[\s*\d+(?:\s*[-,]\s*\d+)*\s*\]""")

    // URLs: parenthesized (https://...), angle-bracketed <https://...>, or bare http(s):// / www.
    private val PAREN_URL_REGEX = Regex("""\(\s*(?:https?://|www\.)[^\s)]+\s*\)""")
    private val ANGLE_URL_REGEX = Regex("""<(?:https?://|mailto:)[^\s>]+>""")
    private val BARE_URL_REGEX = Regex("""(?:https?://|www\.)[^\s<>()\[\]]+""")

    // Inline code backticks: `foo` or ``foo``
    private val INLINE_CODE_REGEX = Regex("""(`+)([^`\n]+?)\1""")

    // Table separator lines: |---|---| or :--- | ---:
    private val TABLE_SEPARATOR_REGEX = Regex(
        """^[ \t]*\|?(?:[ \t]*:?-{2,}:?[ \t]*\|)+[ \t]*:?-{2,}:?[ \t]*\|?[ \t]*$"""
    )
    private val TABLE_ROW_REGEX = Regex("""^[ \t]*\|.*$""")

    // Horizontal rules: ---, ***, ___ (with optional spaces)
    private val HORIZONTAL_RULE_REGEX = Regex("""(?m)^[ \t]*(?:[-*_][ \t]*){3,}$""")

    // ATX headings: # Title ###
    private val HEADING_PREFIX_REGEX = Regex("""(?m)^[ \t]*#{1,6}[ \t]+""")
    private val HEADING_SUFFIX_REGEX = Regex("""(?m)[ \t]+#+[ \t]*$""")

    // Blockquotes: > quote or > > nested
    private val BLOCKQUOTE_REGEX = Regex("""(?m)^[ \t]*(?:>[ \t]?)+""")

    // Unordered list bullets (including optional task list checkbox)
    private val LIST_BULLET_REGEX = Regex("""(?m)^[ \t]*[-*+][ \t]+(?:\[[ xX]\][ \t]+)?""")

    // Emphasis & strikethrough
    private val STRIKETHROUGH_REGEX = Regex("""~~(.+?)~~""")
    private val BOLD_ITALIC_STAR_REGEX = Regex("""\*\*\*(.+?)\*\*\*""")
    private val BOLD_ITALIC_UNDERSCORE_REGEX = Regex("""(?<![\p{L}\p{N}_])___(.+?)___(?![\p{L}\p{N}_])""")
    private val BOLD_STAR_REGEX = Regex("""\*\*(.+?)\*\*""")
    private val BOLD_UNDERSCORE_REGEX = Regex("""(?<![\p{L}\p{N}_])__(.+?)__(?![\p{L}\p{N}_])""")
    private val ITALIC_STAR_REGEX = Regex("""(?<!\*)\*(\S(?:[^*\n]*?\S)?)\*(?!\*)""")
    private val ITALIC_UNDERSCORE_REGEX = Regex("""(?<![\p{L}\p{N}_])_(\S(?:[^_\n]*?\S)?)_(?![\p{L}\p{N}_])""")

    // Whitespace normalization
    private val TRAILING_SPACE_REGEX = Regex("""(?m)[ \t]+$""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t]{2,}""")
    private val SPACE_BEFORE_PUNCT_REGEX = Regex("""[ \t]+([.,;!?](?:\s|$))""")
    private val EXCESS_NEWLINES_REGEX = Regex("""\n{3,}""")

    fun sanitize(text: String): String {
        if (text.isBlank()) return ""

        var result = text
            .replace("\r\n", "\n")
            .replace('\r', '\n')

        // 1. Remove fenced code blocks before anything inside them is misinterpreted as Markdown.
        result = FENCED_CODE_BLOCK_REGEX.replace(result, "\n")
        result = INLINE_FENCE_REGEX.replace(result, " ")

        // 2. Strip Markdown images before Markdown links so `![alt](url)` never leaks `!alt`.
        result = MARKDOWN_IMAGE_REGEX.replace(result, "")

        // 3. Unwrap Markdown links `[label](url)` -> `label` (handling balanced parentheses in URLs).
        result = unwrapMarkdownLinks(result)
        result = REFERENCE_DEF_REGEX.replace(result, "")

        // 4. Strip numeric citation brackets `[1]`, `[1][2]`, `[1, 2]`.
        result = CITATION_BRACKET_REGEX.replace(result, "")

        // 5. Strip parenthesized, angle-bracketed, and bare URLs (preserving trailing sentence punctuation).
        result = PAREN_URL_REGEX.replace(result, "")
        result = ANGLE_URL_REGEX.replace(result, "")
        result = stripBareUrls(result)

        // 6. Strip inline code backticks while preserving the identifier.
        result = INLINE_CODE_REGEX.replace(result, "$2")

        // 7. Convert Markdown tables and strip block-level markers.
        result = sanitizeTablesAndLines(result)
        result = HORIZONTAL_RULE_REGEX.replace(result, "")
        result = HEADING_PREFIX_REGEX.replace(result, "")
        result = HEADING_SUFFIX_REGEX.replace(result, "")
        result = BLOCKQUOTE_REGEX.replace(result, "")
        result = LIST_BULLET_REGEX.replace(result, "")

        // 8. Strip inline formatting punctuation while preserving snake_case and math operators.
        result = STRIKETHROUGH_REGEX.replace(result, "$1")
        result = BOLD_ITALIC_STAR_REGEX.replace(result, "$1")
        result = BOLD_ITALIC_UNDERSCORE_REGEX.replace(result, "$1")
        result = BOLD_STAR_REGEX.replace(result, "$1")
        result = BOLD_UNDERSCORE_REGEX.replace(result, "$1")
        result = ITALIC_STAR_REGEX.replace(result, "$1")
        result = ITALIC_UNDERSCORE_REGEX.replace(result, "$1")

        // 9. Collapse leftover whitespace and excessive blank lines while keeping paragraph breaks.
        result = MULTI_SPACE_REGEX.replace(result, " ")
        result = SPACE_BEFORE_PUNCT_REGEX.replace(result, "$1")
        result = TRAILING_SPACE_REGEX.replace(result, "")
        result = EXCESS_NEWLINES_REGEX.replace(result, "\n\n")

        return result.trim()
    }

    /**
     * Converts `[label](url)` into `label` while supporting nested parentheses inside URLs
     * such as Wikipedia links `https://en.wikipedia.org/wiki/Foo_(bar)`.
     */
    private fun unwrapMarkdownLinks(input: String): String {
        if ('[' !in input || "](" !in input) return input

        val out = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            if (input[i] == '[' && (i == 0 || input[i - 1] != '!')) {
                val closeBracket = findClosingBracket(input, i + 1)
                if (closeBracket != -1 && closeBracket + 1 < input.length && input[closeBracket + 1] == '(') {
                    val closeParen = findClosingParen(input, closeBracket + 2)
                    if (closeParen != -1) {
                        val label = input.substring(i + 1, closeBracket)
                        out.append(label)
                        i = closeParen + 1
                        continue
                    }
                }
            }
            out.append(input[i])
            i++
        }
        return out.toString()
    }

    private fun findClosingBracket(text: String, start: Int): Int {
        var depth = 1
        var i = start
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\n') return -1
            if (ch == '\\' && i + 1 < text.length) {
                i += 2
                continue
            }
            if (ch == '[') depth++
            else if (ch == ']') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return -1
    }

    private fun findClosingParen(text: String, start: Int): Int {
        var depth = 1
        var i = start
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\n') return -1
            if (ch == '\\' && i + 1 < text.length) {
                i += 2
                continue
            }
            if (ch == '(') depth++
            else if (ch == ')') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return -1
    }

    private fun stripBareUrls(input: String): String = BARE_URL_REGEX.replace(input) { match ->
        val raw = match.value
        var end = raw.length
        while (end > 0 && raw[end - 1] in charArrayOf('.', ',', ';', ':', '!', '?')) {
            end--
        }
        if (end < raw.length) raw.substring(end) else ""
    }

    private fun sanitizeTablesAndLines(input: String): String {
        if ('|' !in input) return input

        val lines = input.split('\n')
        val out = ArrayList<String>(lines.size)
        for (index in lines.indices) {
            val line = lines[index]
            if (TABLE_SEPARATOR_REGEX.matches(line)) {
                continue
            }
            val isTableRow = TABLE_ROW_REGEX.matches(line) || (
                '|' in line && (
                    (index + 1 < lines.size && TABLE_SEPARATOR_REGEX.matches(lines[index + 1])) ||
                        (index > 0 && TABLE_SEPARATOR_REGEX.matches(lines[index - 1]))
                    )
                )
            if (isTableRow) {
                val cells = line.trim()
                    .removePrefix("|")
                    .removeSuffix("|")
                    .split('|')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                if (cells.isNotEmpty()) {
                    out += cells.joinToString(", ")
                }
            } else {
                out += line
            }
        }
        return out.joinToString("\n")
    }
}
