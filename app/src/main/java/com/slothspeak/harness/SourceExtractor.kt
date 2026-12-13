package com.slothspeak.harness

import com.slothspeak.tools.UrlSafetyValidator
import com.slothspeak.tools.plugins.BraveSearchPlugin
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONException
import java.security.MessageDigest
import java.util.Locale

/**
 * Extracts deduplicated web [SourceItem]s and inline Markdown [MediaAttachment]s from a
 * [TurnTimeline] or raw Markdown text while enforcing [UrlSafetyValidator] checks.
 *
 * Security invariants:
 * - Source URLs must pass [UrlSafetyValidator.isSafeClickUrl] and use `http` or `https`.
 * - MCP resource URLs and all image/thumbnail URLs must pass
 *   [UrlSafetyValidator.isSafeExternalHttpsUrl] (HTTPS-only, public host/IP).
 */
object SourceExtractor {

    /**
     * Extracts deduplicated [SourceItem]s from [timeline] (merging any validated pre-existing
     * [TurnTimeline.sources] with sources parsed from tool call blocks and text blocks).
     */
    fun extract(timeline: TurnTimeline): List<SourceItem> {
        val merged = LinkedHashMap<String, SourceItem>()
        for (existing in timeline.sources) {
            mergeCandidate(merged, existing)
        }
        extractBlocksInto(timeline.blocks, merged)
        return merged.values.toList()
    }

    /**
     * Extracts deduplicated [SourceItem]s from [blocks] and optional raw [markdown] text.
     */
    fun extract(blocks: List<TurnBlock>, markdown: String? = null): List<SourceItem> {
        val merged = LinkedHashMap<String, SourceItem>()
        extractBlocksInto(blocks, merged)
        if (!markdown.isNullOrBlank()) {
            extractMarkdownInto(markdown, merged)
        }
        return merged.values.toList()
    }

    /**
     * Extracts deduplicated [SourceItem]s from Markdown links (`[title](url)`, excluding
     * images `![alt](url)`) and bare `https://` URLs in [markdown].
     */
    fun extractFromMarkdown(markdown: String): List<SourceItem> {
        if (markdown.isBlank()) return emptyList()
        val merged = LinkedHashMap<String, SourceItem>()
        extractMarkdownInto(markdown, merged)
        return merged.values.toList()
    }

    /**
     * Extracts Markdown images (`![alt](https://...)`) from [markdown] whose URLs pass
     * [UrlSafetyValidator.isSafeExternalHttpsUrl], deduplicated by normalized URL.
     */
    fun extractMarkdownImages(markdown: String): List<MediaAttachment> {
        if (markdown.isBlank()) return emptyList()
        val deduped = LinkedHashMap<String, MediaAttachment>()
        extractMarkdownImagesInto(markdown, deduped)
        return deduped.values.toList()
    }

    /**
     * Extracts Markdown images across all [TurnBlock.Text] blocks in [timeline].
     */
    fun extractMarkdownImages(timeline: TurnTimeline): List<MediaAttachment> {
        val deduped = LinkedHashMap<String, MediaAttachment>()
        for (block in timeline.blocks) {
            if (block is TurnBlock.Text && block.markdown.isNotBlank()) {
                extractMarkdownImagesInto(block.markdown, deduped)
            }
        }
        return deduped.values.toList()
    }

    private fun extractBlocksInto(
        blocks: List<TurnBlock>,
        target: LinkedHashMap<String, SourceItem>
    ) {
        for (block in blocks) {
            when (block) {
                is TurnBlock.ToolCall -> extractToolCallInto(block, target)
                is TurnBlock.Text -> {
                    if (block.markdown.isNotBlank()) {
                        extractMarkdownInto(block.markdown, target)
                    }
                }
                is TurnBlock.Thinking, is TurnBlock.Steer -> Unit
            }
        }
    }

    private fun extractToolCallInto(
        block: TurnBlock.ToolCall,
        target: LinkedHashMap<String, SourceItem>
    ) {
        if (block.isError || block.status != ToolBlockStatus.SUCCESS) return

        when (block.kind) {
            ToolBlockKind.WEB_SEARCH -> extractBraveSearchInto(block.resultPreview, target)
            ToolBlockKind.HTTP -> extractHttpGetInto(block, target)
            ToolBlockKind.MCP -> extractMcpInto(block.resultPreview, target)
            ToolBlockKind.MEMORY, ToolBlockKind.OTHER -> Unit
        }
    }

    private fun extractBraveSearchInto(
        resultPreview: String,
        target: LinkedHashMap<String, SourceItem>
    ) {
        val trimmed = resultPreview.trim()
        if (trimmed.isEmpty()) return

        // 1. Structured Brave JSON response (when raw JSON is present)
        if (trimmed.startsWith("{")) {
            val parsedJson = try {
                BraveSearchPlugin.parseResults(trimmed)
            } catch (_: JSONException) {
                null
            }
            if (!parsedJson.isNullOrEmpty()) {
                for (item in parsedJson) {
                    val snippet = item.description.ifBlank { item.extraSnippets.firstOrNull().orEmpty() }
                    mergeCandidate(
                        target,
                        SourceItem(
                            title = item.title,
                            url = item.url,
                            domain = domainOf(item.url),
                            snippet = snippet.ifBlank { null },
                            age = item.age.ifBlank { null },
                            thumbnailUrl = item.thumbnailUrl
                        )
                    )
                }
                return
            }
        }

        // 2. Formatted Brave text output ("1. Title (age)\n   URL: https://...\n   Snippet")
        val textItems = parseBraveFormattedText(trimmed)
        if (textItems.isNotEmpty()) {
            for (item in textItems) {
                mergeCandidate(target, item)
            }
            return
        }

        // 3. Fallback: extract any markdown links or bare URLs from preview text
        extractMarkdownInto(trimmed, target)
    }

    private fun parseBraveFormattedText(text: String): List<SourceItem> {
        val results = mutableListOf<SourceItem>()
        var currentTitle: String? = null
        var currentAge: String? = null
        var currentUrl: String? = null
        var currentThumbnail: String? = null
        val snippetLines = mutableListOf<String>()
        val extraSnippets = mutableListOf<String>()

        fun flush() {
            val url = currentUrl?.trim()
            if (!url.isNullOrBlank()) {
                val snippet = snippetLines.joinToString(" ").trim()
                    .ifBlank { extraSnippets.firstOrNull().orEmpty() }
                    .ifBlank { null }
                results += SourceItem(
                    title = currentTitle.orEmpty(),
                    url = url,
                    domain = domainOf(url),
                    snippet = snippet,
                    age = currentAge?.ifBlank { null },
                    thumbnailUrl = currentThumbnail
                )
            }
            currentTitle = null
            currentAge = null
            currentUrl = null
            currentThumbnail = null
            snippetLines.clear()
            extraSnippets.clear()
        }

        for (rawLine in text.lines()) {
            val entryMatch = BRAVE_ENTRY_HEADER_REGEX.matchEntire(rawLine)
            if (entryMatch != null) {
                flush()
                val rawHeader = entryMatch.groupValues[2].trim()
                val (parsedTitle, parsedAge) = splitTitleAndAge(rawHeader)
                currentTitle = parsedTitle
                currentAge = parsedAge
                continue
            }

            if (currentTitle == null) continue

            val trimmedLine = rawLine.trim()
            if (trimmedLine.isEmpty()) continue

            val urlMatch = BRAVE_URL_LINE_REGEX.matchEntire(trimmedLine)
            if (urlMatch != null) {
                currentUrl = urlMatch.groupValues[1].trim()
                continue
            }

            val thumbMatch = BRAVE_THUMBNAIL_LINE_REGEX.matchEntire(trimmedLine)
            if (thumbMatch != null) {
                currentThumbnail = thumbMatch.groupValues[1].trim()
                continue
            }

            if (trimmedLine.startsWith("- ")) {
                val extra = trimmedLine.removePrefix("- ").trim()
                if (extra.isNotEmpty()) extraSnippets += extra
            } else {
                snippetLines += trimmedLine
            }
        }
        flush()
        return results
    }

    private fun splitTitleAndAge(header: String): Pair<String, String?> {
        val match = TRAILING_PAREN_REGEX.find(header) ?: return header to null
        val candidateAge = match.groupValues[1].trim()
        if (!looksLikeAge(candidateAge)) return header to null
        val title = header.substring(0, match.range.first).trim()
        return title.ifBlank { header } to candidateAge
    }

    private fun looksLikeAge(value: String): Boolean {
        if (value.isBlank() || value.length > 40) return false
        return AGE_HINT_REGEX.containsMatchIn(value)
    }

    private fun extractHttpGetInto(
        block: TurnBlock.ToolCall,
        target: LinkedHashMap<String, SourceItem>
    ) {
        val details = block.httpDetails ?: deriveHttpCallDetails(block.argumentsJson) ?: return
        if (!details.method.equals("GET", ignoreCase = true)) return
        val url = details.url.trim()
        if (!isSafeSourceUrl(url)) return

        mergeCandidate(
            target,
            SourceItem(
                title = formatHostAndPath(url),
                url = url,
                domain = domainOf(url)
            )
        )
    }

    private fun extractMcpInto(
        resultPreview: String,
        target: LinkedHashMap<String, SourceItem>
    ) {
        if (resultPreview.isBlank()) return
        // First extract structured JSON resource objects (uri/url + title/name/description) if JSON.
        extractMcpJsonResources(resultPreview.trim(), target)

        // Unescape JSON-escaped forward slashes so URLs embedded in JSON payloads parse cleanly.
        val normalized = resultPreview.replace("\\/", "/")
        val unmasked = StringBuilder(normalized)

        for (span in scanMarkdownLinkSpans(normalized)) {
            maskRange(unmasked, span.start, span.endExclusive)
            if (!span.isImage && UrlSafetyValidator.isSafeExternalHttpsUrl(span.destination)) {
                mergeCandidate(
                    target,
                    SourceItem(
                        title = cleanMarkdownLabel(span.label).ifBlank { formatHostAndPath(span.destination) },
                        url = span.destination,
                        domain = domainOf(span.destination)
                    )
                )
            }
        }

        for (url in extractBareHttpsUrls(unmasked.toString())) {
            if (UrlSafetyValidator.isSafeExternalHttpsUrl(url)) {
                mergeCandidate(
                    target,
                    SourceItem(
                        title = formatHostAndPath(url),
                        url = url,
                        domain = domainOf(url)
                    )
                )
            }
        }
    }

    private fun extractMcpJsonResources(
        trimmed: String,
        target: LinkedHashMap<String, SourceItem>
    ) {
        val root: Any = when {
            trimmed.startsWith("{") -> try {
                org.json.JSONObject(trimmed)
            } catch (_: JSONException) {
                return
            }
            trimmed.startsWith("[") -> try {
                org.json.JSONArray(trimmed)
            } catch (_: JSONException) {
                return
            }
            else -> return
        }

        fun walk(node: Any?, depth: Int) {
            if (node == null || depth > 8) return
            when (node) {
                is org.json.JSONObject -> {
                    val rawUrl = listOf("url", "uri", "href", "link")
                        .firstNotNullOfOrNull { key ->
                            if (node.isNull(key)) null else node.optString(key).trim().ifBlank { null }
                        }
                    if (rawUrl != null && UrlSafetyValidator.isSafeExternalHttpsUrl(rawUrl)) {
                        val rawTitle = listOf("title", "name")
                            .firstNotNullOfOrNull { key ->
                                if (node.isNull(key)) null else node.optString(key).trim().ifBlank { null }
                            }
                        val rawSnippet = listOf("description", "snippet", "summary")
                            .firstNotNullOfOrNull { key ->
                                if (node.isNull(key)) null else node.optString(key).trim().ifBlank { null }
                            }
                        mergeCandidate(
                            target,
                            SourceItem(
                                title = rawTitle ?: formatHostAndPath(rawUrl),
                                url = rawUrl,
                                domain = domainOf(rawUrl),
                                snippet = rawSnippet
                            )
                        )
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        walk(node.opt(key), depth + 1)
                    }
                }
                is org.json.JSONArray -> {
                    for (i in 0 until node.length()) {
                        walk(node.opt(i), depth + 1)
                    }
                }
            }
        }
        walk(root, 0)
    }

    private fun extractMarkdownInto(
        markdown: String,
        target: LinkedHashMap<String, SourceItem>
    ) {
        val withoutFences = maskFencedCodeBlocks(markdown)
        val unmasked = StringBuilder(withoutFences)

        for (span in scanMarkdownLinkSpans(withoutFences)) {
            // Mask both images and links so image URLs are never re-picked as bare URL sources.
            maskRange(unmasked, span.start, span.endExclusive)
            if (span.isImage) continue

            val url = span.destination
            if (!isSafeSourceUrl(url)) continue
            val cleanTitle = cleanMarkdownLabel(span.label).ifBlank { formatHostAndPath(url) }
            mergeCandidate(
                target,
                SourceItem(
                    title = cleanTitle,
                    url = url,
                    domain = domainOf(url)
                )
            )
        }

        for (url in extractBareHttpsUrls(unmasked.toString())) {
            if (!isSafeSourceUrl(url)) continue
            mergeCandidate(
                target,
                SourceItem(
                    title = formatHostAndPath(url),
                    url = url,
                    domain = domainOf(url)
                )
            )
        }
    }

    private fun extractMarkdownImagesInto(
        markdown: String,
        target: LinkedHashMap<String, MediaAttachment>
    ) {
        val withoutFences = maskFencedCodeBlocks(markdown)
        for (span in scanMarkdownImageSpans(withoutFences)) {
            val url = span.destination
            if (!UrlSafetyValidator.isSafeExternalHttpsUrl(url)) continue
            val key = normalizeUrl(url)
            val altText = span.label.trim().ifBlank { null }
            val existing = target[key]
            if (existing == null) {
                target[key] = MediaAttachment(
                    id = stableImageId(key),
                    kind = MediaKind.REMOTE_IMAGE,
                    uri = url,
                    altText = altText
                )
            } else if (existing.altText.isNullOrBlank() && altText != null) {
                target[key] = existing.copy(altText = altText)
            }
        }
    }

    private fun mergeCandidate(
        target: LinkedHashMap<String, SourceItem>,
        raw: SourceItem
    ) {
        val url = raw.url.trim()
        if (!isSafeSourceUrl(url)) return

        val domain = raw.domain.trim().lowercase(Locale.US).removePrefix("www.")
            .ifBlank { domainOf(url) }
        val safeThumb = raw.thumbnailUrl?.trim()?.takeIf { UrlSafetyValidator.isSafeExternalHttpsUrl(it) }
        val cleanTitle = raw.title.trim().takeUnless { it.equals("(no title)", ignoreCase = true) }
            .orEmpty()
            .ifBlank { formatHostAndPath(url) }
        val cleanSnippet = raw.snippet?.trim()?.ifBlank { null }
        val cleanAge = raw.age?.trim()?.ifBlank { null }

        val candidate = SourceItem(
            title = cleanTitle,
            url = url,
            domain = domain,
            snippet = cleanSnippet,
            age = cleanAge,
            thumbnailUrl = safeThumb
        )

        val key = normalizeUrl(url)
        val existing = target[key]
        if (existing == null) {
            target[key] = candidate
        } else {
            val mergedTitle = if (isGenericTitle(existing.title, existing.url, existing.domain) &&
                !isGenericTitle(candidate.title, candidate.url, candidate.domain)
            ) {
                candidate.title
            } else {
                existing.title.ifBlank { candidate.title }
            }

            val mergedUrl = if (existing.url.startsWith("http://", ignoreCase = true) &&
                candidate.url.startsWith("https://", ignoreCase = true)
            ) {
                candidate.url
            } else {
                existing.url
            }

            target[key] = existing.copy(
                title = mergedTitle,
                url = mergedUrl,
                domain = existing.domain.ifBlank { candidate.domain },
                snippet = existing.snippet?.ifBlank { null } ?: candidate.snippet,
                age = existing.age?.ifBlank { null } ?: candidate.age,
                thumbnailUrl = existing.thumbnailUrl?.takeIf { UrlSafetyValidator.isSafeExternalHttpsUrl(it) }
                    ?: candidate.thumbnailUrl
            )
        }
    }

    private fun isGenericTitle(title: String, url: String, domain: String): Boolean {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return true
        return trimmed.equals(url, ignoreCase = true) ||
            trimmed.equals(domain, ignoreCase = true) ||
            trimmed.equals(formatHostAndPath(url), ignoreCase = true) ||
            trimmed.equals("(no title)", ignoreCase = true)
    }

    internal fun isSafeSourceUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (!UrlSafetyValidator.isSafeClickUrl(trimmed)) return false
        val parsed = trimmed.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "http" || parsed.scheme == "https"
    }

    internal fun normalizeUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed.lowercase(Locale.US)
        val normalizedPath = parsed.encodedPath.trimEnd('/')
        val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
        val portSuffix = if (
            (parsed.scheme == "http" && parsed.port == 80) ||
            (parsed.scheme == "https" && parsed.port == 443)
        ) {
            ""
        } else {
            ":${parsed.port}"
        }
        return "${parsed.scheme.lowercase(Locale.US)}://${parsed.host.lowercase(Locale.US)}$portSuffix$normalizedPath$query"
    }

    internal fun domainOf(rawUrl: String): String {
        val parsed = rawUrl.trim().toHttpUrlOrNull()
        return parsed?.host?.lowercase(Locale.US)?.removePrefix("www.").orEmpty()
    }

    internal fun formatHostAndPath(rawUrl: String): String {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return rawUrl.trim()
        val host = parsed.host.lowercase(Locale.US).removePrefix("www.")
        val path = parsed.encodedPath.takeIf { it.isNotEmpty() && it != "/" }.orEmpty()
        return host + path
    }

    private data class MarkdownLinkSpan(
        val isImage: Boolean,
        val label: String,
        val destination: String,
        val start: Int,
        val endExclusive: Int
    )

    /**
     * Scans top-level Markdown links (`[label](dest)`) and images (`![alt](dest)`), respecting
     * nested brackets (e.g. `[![alt](img)](page)`) and balanced parentheses inside destinations.
     */
    private fun scanMarkdownLinkSpans(text: String): List<MarkdownLinkSpan> {
        val spans = mutableListOf<MarkdownLinkSpan>()
        var i = 0
        while (i < text.length) {
            if (text[i] == '[' && !isEscaped(text, i)) {
                val isImage = i > 0 && text[i - 1] == '!' && !isEscaped(text, i - 1)
                val spanStart = if (isImage) i - 1 else i
                val closeBracket = findMatchingBracket(text, i)
                if (closeBracket > i && closeBracket + 1 < text.length && text[closeBracket + 1] == '(') {
                    val closeParen = findMatchingParen(text, closeBracket + 1)
                    if (closeParen > closeBracket + 1) {
                        val label = text.substring(i + 1, closeBracket)
                        val rawDest = text.substring(closeBracket + 2, closeParen)
                        val destination = parseMarkdownDestination(rawDest)
                        if (destination.isNotEmpty()) {
                            spans += MarkdownLinkSpan(
                                isImage = isImage,
                                label = label,
                                destination = destination,
                                start = spanStart,
                                endExclusive = closeParen + 1
                            )
                            i = closeParen + 1
                            continue
                        }
                    }
                }
            }
            i++
        }
        return spans
    }

    /**
     * Scans all Markdown image spans `![alt](dest)`, including images nested inside links
     * such as `[![alt](https://img.example.com/a.png)](https://example.com)`.
     */
    private fun scanMarkdownImageSpans(text: String): List<MarkdownLinkSpan> {
        val spans = mutableListOf<MarkdownLinkSpan>()
        var i = 0
        while (i < text.length - 1) {
            if (text[i] == '!' && text[i + 1] == '[' && !isEscaped(text, i)) {
                val closeBracket = findMatchingBracket(text, i + 1)
                if (closeBracket > i + 1 && closeBracket + 1 < text.length && text[closeBracket + 1] == '(') {
                    val closeParen = findMatchingParen(text, closeBracket + 1)
                    if (closeParen > closeBracket + 1) {
                        val alt = text.substring(i + 2, closeBracket)
                        val rawDest = text.substring(closeBracket + 2, closeParen)
                        val destination = parseMarkdownDestination(rawDest)
                        if (destination.isNotEmpty()) {
                            spans += MarkdownLinkSpan(
                                isImage = true,
                                label = alt,
                                destination = destination,
                                start = i,
                                endExclusive = closeParen + 1
                            )
                            i = closeParen + 1
                            continue
                        }
                    }
                }
            }
            i++
        }
        return spans
    }

    private fun findMatchingBracket(text: String, openIdx: Int): Int {
        var depth = 0
        var i = openIdx
        while (i < text.length) {
            val c = text[i]
            if (c == '\n' && i + 1 < text.length && text[i + 1] == '\n') return -1
            if (!isEscaped(text, i)) {
                if (c == '[') depth++
                else if (c == ']') {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    private fun findMatchingParen(text: String, openIdx: Int): Int {
        var depth = 0
        var inQuotes: Char? = null
        var i = openIdx
        while (i < text.length) {
            val c = text[i]
            if (c == '\n' || c == '\r') return -1
            if (!isEscaped(text, i)) {
                if (inQuotes != null) {
                    if (c == inQuotes) inQuotes = null
                } else {
                    when (c) {
                        '"', '\'' -> inQuotes = c
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) return i
                        }
                    }
                }
            }
            i++
        }
        return -1
    }

    private fun parseMarkdownDestination(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("<")) {
            val endAngle = trimmed.indexOf('>')
            if (endAngle > 1) return trimmed.substring(1, endAngle).trim()
        }
        val firstSpace = trimmed.indexOfFirst { it.isWhitespace() }
        return if (firstSpace > 0) trimmed.substring(0, firstSpace).trim() else trimmed
    }

    private fun cleanMarkdownLabel(rawLabel: String): String {
        val trimmed = rawLabel.trim()
        // If label is a nested image [![alt](imgUrl)](pageUrl), use the alt text.
        val nestedImg = scanMarkdownImageSpans(trimmed).firstOrNull()
        val base = if (nestedImg != null && nestedImg.start == 0 && nestedImg.endExclusive == trimmed.length) {
            nestedImg.label
        } else {
            trimmed
        }
        return base
            .replace(INLINE_FORMAT_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim()
    }

    private fun extractBareHttpsUrls(text: String): List<String> {
        val urls = mutableListOf<String>()
        var searchFrom = 0
        while (searchFrom < text.length) {
            val start = text.indexOf("https://", startIndex = searchFrom, ignoreCase = true)
            if (start < 0) break

            // Avoid matching inside another token like "foohttps://"
            if (start > 0 && text[start - 1].isLetterOrDigit()) {
                searchFrom = start + 8
                continue
            }

            var end = start + 8
            var openParens = 0
            while (end < text.length) {
                val c = text[end]
                if (c.isWhitespace() || c in BARE_URL_STOP_CHARS) break
                if (c == '(') {
                    openParens++
                } else if (c == ')') {
                    if (openParens == 0) break
                    openParens--
                }
                end++
            }

            var candidate = text.substring(start, end)
            while (candidate.isNotEmpty() && candidate.last() in TRAILING_PUNCTUATION) {
                candidate = candidate.dropLast(1)
            }
            // Strip any remaining unmatched trailing ')' or ']'
            while (candidate.endsWith(')') && candidate.count { it == ')' } > candidate.count { it == '(' }) {
                candidate = candidate.dropLast(1)
            }
            while (candidate.endsWith(']') && candidate.count { it == ']' } > candidate.count { it == '[' }) {
                candidate = candidate.dropLast(1)
            }

            if (candidate.length > "https://".length) {
                urls += candidate
            }
            searchFrom = maxOf(end, start + 8)
        }
        return urls
    }

    private fun maskFencedCodeBlocks(markdown: String): String {
        if (!markdown.contains("```") && !markdown.contains("~~~")) return markdown
        return FENCED_CODE_BLOCK_REGEX.replace(markdown) { match ->
            " ".repeat(match.value.length)
        }
    }

    private fun maskRange(sb: StringBuilder, start: Int, endExclusive: Int) {
        val safeStart = start.coerceIn(0, sb.length)
        val safeEnd = endExclusive.coerceIn(safeStart, sb.length)
        for (idx in safeStart until safeEnd) {
            sb.setCharAt(idx, ' ')
        }
    }

    private fun isEscaped(text: String, index: Int): Boolean {
        var backslashes = 0
        var pos = index - 1
        while (pos >= 0 && text[pos] == '\\') {
            backslashes++
            pos--
        }
        return backslashes % 2 == 1
    }

    private fun stableImageId(normalizedUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalizedUrl.toByteArray(Charsets.UTF_8))
        val hex = digest.take(6).joinToString("") { "%02x".format(it) }
        return "md-img-$hex"
    }

    private val BRAVE_ENTRY_HEADER_REGEX = Regex("""^(\d+)\.\s+(.+)$""")
    private val BRAVE_URL_LINE_REGEX = Regex("""^(?i)URL:\s*(\S+)\s*$""")
    private val BRAVE_THUMBNAIL_LINE_REGEX = Regex("""^(?i)Thumbnail:\s*(\S+)\s*$""")
    private val TRAILING_PAREN_REGEX = Regex("""\s+\(([^()]+)\)$""")
    private val AGE_HINT_REGEX = Regex(
        """(?i)(\bago\b|\byesterday\b|\btoday\b|\bjust now\b|\b\d{4}-\d{2}-\d{2}\b|\b(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\s+\d{1,2}\b|\b\d+\s*(?:sec|second|min|minute|hour|hr|day|week|wk|month|mo|year|yr)s?\b)"""
    )
    private val FENCED_CODE_BLOCK_REGEX = Regex("""(?m)^[ \t]*(?:```|~~~)[^\n]*\n[\s\S]*?^[ \t]*(?:```|~~~)[ \t]*$""")
    private val INLINE_FORMAT_REGEX = Regex("""[*_`~]""")
    private val WHITESPACE_REGEX = Regex("""\s+""")
    private val BARE_URL_STOP_CHARS = setOf('<', '>', '"', '\'', '{', '}', '|', '^', '`', '\\')
    private val TRAILING_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', '\'', '"')
}
