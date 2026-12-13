package com.slothspeak.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Locale

data class OpenGraphMetadata(
    val url: String,
    val domain: String,
    val title: String?,
    val description: String?,
    val imageUrl: String?
)

/**
 * Lightweight HTTPS-only OpenGraph metadata fetcher for opt-in website preview cards.
 *
 * Guarantees:
 * - Validates page and extracted image URLs via [UrlSafetyValidator].
 * - Reads at most [MAX_HEAD_BYTES] (128 KB) and stops early once `</head>` is reached.
 * - Caches results in a thread-safe bounded LRU cache ([maxCacheEntries], default 64).
 * - Returns `null` cleanly on network/HTTP/parse errors while propagating [CancellationException].
 */
class OpenGraphFetcher(
    private val httpClient: OkHttpClient = UrlSafetyValidator.createSsrfSafeOkHttpClient(),
    private val maxCacheEntries: Int = DEFAULT_CACHE_SIZE,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pageUrlValidator: (String) -> Boolean = UrlSafetyValidator::isSafeExternalHttpsUrl
) {
    private val cacheLock = Any()
    private val lruCache = object : LinkedHashMap<String, OpenGraphMetadata>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OpenGraphMetadata>?): Boolean {
            return size > maxCacheEntries
        }
    }

    init {
        require(maxCacheEntries > 0) { "maxCacheEntries must be positive, was $maxCacheEntries" }
    }

    suspend fun fetch(rawUrl: String): OpenGraphMetadata? {
        val trimmedUrl = rawUrl.trim()
        if (!pageUrlValidator(trimmedUrl)) return null

        synchronized(cacheLock) {
            lruCache[trimmedUrl]?.let { return it }
        }

        val metadata = withContext(ioDispatcher) {
            fetchUncached(trimmedUrl)
        } ?: return null

        synchronized(cacheLock) {
            lruCache[trimmedUrl] = metadata
        }
        return metadata
    }

    private suspend fun fetchUncached(rawUrl: String): OpenGraphMetadata? {
        return try {
            val request = Request.Builder()
                .url(rawUrl)
                .get()
                .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.1")
                .header("User-Agent", USER_AGENT)
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val contentTypeHeader = response.header("Content-Type")
                if (!isHtmlContentType(contentTypeHeader)) return null

                val body = response.body ?: return null
                val html = readHeadBounded(body, extractCharset(contentTypeHeader)) ?: return null
                parseHtmlHead(html, response.request.url)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readHeadBounded(body: ResponseBody, charset: Charset): String? {
        val out = ByteArrayOutputStream(8192)
        val buffer = ByteArray(READ_CHUNK_BYTES)
        body.byteStream().use { input ->
            var totalRead = 0
            while (totalRead < MAX_HEAD_BYTES) {
                currentCoroutineContext().ensureActive()
                val toRead = minOf(buffer.size, MAX_HEAD_BYTES - totalRead)
                val read = input.read(buffer, 0, toRead)
                if (read == -1) break
                out.write(buffer, 0, read)
                totalRead += read

                if (containsHeadEnd(out)) {
                    break
                }
            }
        }
        val bytes = out.toByteArray()
        if (bytes.isEmpty()) return null
        return String(bytes, charset)
    }

    private fun containsHeadEnd(out: ByteArrayOutputStream): Boolean {
        val snapshot = out.toString(Charsets.ISO_8859_1.name())
        val searchFrom = (snapshot.length - READ_CHUNK_BYTES - HEAD_END_OVERLAP).coerceAtLeast(0)
        return snapshot.indexOf("</head>", startIndex = searchFrom, ignoreCase = true) >= 0
    }

    internal fun parseHtmlHead(html: String, pageUrl: HttpUrl): OpenGraphMetadata {
        val headEndIdx = html.indexOf("</head>", ignoreCase = true)
        val headSlice = if (headEndIdx >= 0) html.substring(0, headEndIdx + "</head>".length) else html

        var ogTitle: String? = null
        var ogDescription: String? = null
        var ogImage: String? = null
        var metaDescription: String? = null

        for (match in META_TAG_REGEX.findAll(headSlice)) {
            val attrs = parseAttributes(match.groupValues[1])
            val key = (attrs["property"] ?: attrs["name"])?.lowercase(Locale.US) ?: continue
            val content = cleanMetaText(attrs["content"]) ?: continue

            when (key) {
                "og:title" -> if (ogTitle == null) ogTitle = content
                "og:description" -> if (ogDescription == null) ogDescription = content
                "og:image", "og:image:secure_url", "og:image:url" -> if (ogImage == null) ogImage = content
                "description" -> if (metaDescription == null) metaDescription = content
            }
        }

        val htmlTitle = TITLE_TAG_REGEX.find(headSlice)?.groupValues?.get(1)?.let(::cleanMetaText)
        val safeImageUrl = ogImage?.let { rawImg ->
            pageUrl.resolve(rawImg)?.toString()?.takeIf { UrlSafetyValidator.isSafeExternalHttpsUrl(it) }
        }

        return OpenGraphMetadata(
            url = pageUrl.toString(),
            domain = pageUrl.host.lowercase(Locale.US).removePrefix("www."),
            title = ogTitle ?: htmlTitle,
            description = ogDescription ?: metaDescription,
            imageUrl = safeImageUrl
        )
    }

    private fun parseAttributes(rawAttrs: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (match in ATTRIBUTE_REGEX.findAll(rawAttrs)) {
            val name = match.groupValues[1].lowercase(Locale.US)
            val value = match.groupValues[2].ifEmpty {
                match.groupValues[3].ifEmpty { match.groupValues[4] }
            }
            if (value.isNotEmpty()) {
                map[name] = value
            }
        }
        return map
    }

    private fun cleanMetaText(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val decoded = decodeHtmlEntities(raw)
        val normalized = WHITESPACE_REGEX.replace(decoded, " ").trim()
        return normalized.ifEmpty { null }
    }

    private fun decodeHtmlEntities(text: String): String = HTML_ENTITY_REGEX.replace(text) { match ->
        val body = match.groupValues[1]
        val replacement = when {
            body.startsWith("#x", ignoreCase = true) ->
                body.substring(2).toIntOrNull(16)?.let(::codePointToString)
            body.startsWith("#") ->
                body.substring(1).toIntOrNull()?.let(::codePointToString)
            else -> NAMED_ENTITIES[body.lowercase(Locale.US)]
        }
        replacement ?: match.value
    }

    private fun codePointToString(codePoint: Int): String? {
        val isSurrogate = codePoint in Char.MIN_SURROGATE.code..Char.MAX_SURROGATE.code
        return if (isSurrogate) null else runCatching { String(Character.toChars(codePoint)) }.getOrNull()
    }

    private fun isHtmlContentType(header: String?): Boolean {
        if (header.isNullOrBlank()) return true
        val mime = header.substringBefore(';').trim().lowercase(Locale.US)
        return mime.isEmpty() || mime == "text/html" || mime == "application/xhtml+xml"
    }

    private fun extractCharset(contentType: String?): Charset {
        if (contentType.isNullOrBlank()) return Charsets.UTF_8
        val match = CHARSET_REGEX.find(contentType) ?: return Charsets.UTF_8
        val name = match.groupValues[1].trim().trim('"', '\'')
        return runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
    }

    companion object {
        const val MAX_HEAD_BYTES = 131_072
        const val DEFAULT_CACHE_SIZE = 64

        private const val READ_CHUNK_BYTES = 4096
        private const val HEAD_END_OVERLAP = 16
        private const val USER_AGENT = "SlothSpeak/1.0 (+https://github.com/slothspeak)"

        private val META_TAG_REGEX = Regex("""(?is)<meta\b([^>]*)>""")
        private val TITLE_TAG_REGEX = Regex("""(?is)<title\b[^>]*>(.*?)</title>""")
        private val ATTRIBUTE_REGEX = Regex(
            """([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))"""
        )
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val CHARSET_REGEX = Regex("""(?i)charset\s*=\s*([^\s;]+)""")
        private val HTML_ENTITY_REGEX = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);""")

        private val NAMED_ENTITIES = mapOf(
            "amp" to "&",
            "lt" to "<",
            "gt" to ">",
            "quot" to "\"",
            "apos" to "'",
            "nbsp" to " ",
            "mdash" to "—",
            "ndash" to "–",
            "hellip" to "…",
            "lsquo" to "‘",
            "rsquo" to "’",
            "ldquo" to "“",
            "rdquo" to "”"
        )
    }
}
