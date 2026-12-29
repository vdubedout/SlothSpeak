package com.slothspeak.tools

import android.content.Context
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * App-private media storage for MCP base64 image payloads so SQLite never persists large blobs.
 *
 * Files are written atomically under `<filesDir>/media/<conversationId>/<uuid>.<ext>` and
 * addressed by relative path (`media/<conversationId>/<uuid>.<ext>`).
 */
class MediaStorage(private val filesDir: File) {

    constructor(context: Context) : this(context.filesDir)

    /**
     * Decodes [base64Data] (validating [mimeType] against [ALLOWED_MIME_EXTENSIONS] and enforcing
     * [MAX_DECODED_BYTES]), writes it atomically under `<filesDir>/media/<conversationId>/`,
     * and returns the relative path (`media/<conversationId>/<uuid>.<ext>`), or `null` on invalid
     * MIME, malformed/oversized data, or write error.
     */
    fun saveBase64Image(conversationId: Long, base64Data: String, mimeType: String?): String? {
        if (conversationId < 0) return null

        val trimmedInput = base64Data.trim()
        if (trimmedInput.isEmpty()) return null

        val (resolvedMime, rawPayload) = extractMimeAndPayload(trimmedInput, mimeType) ?: return null
        val extension = ALLOWED_MIME_EXTENSIONS[resolvedMime] ?: return null

        val cleanedPayload = rawPayload.filterNot { it.isWhitespace() }
        if (cleanedPayload.isEmpty()) return null

        // Pre-check encoded length so huge payloads are rejected before allocating decoded bytes.
        val maxEncodedLength = ((MAX_DECODED_BYTES + 2L) / 3L) * 4L + 4L
        if (cleanedPayload.length.toLong() > maxEncodedLength) return null

        val decoded = decodeBase64(cleanedPayload) ?: return null
        if (decoded.isEmpty() || decoded.size > MAX_DECODED_BYTES) return null

        val mediaDir = File(File(filesDir, MEDIA_DIR_NAME), conversationId.toString())
        if (!mediaDir.exists() && !mediaDir.mkdirs()) return null

        val fileName = "${UUID.randomUUID()}.$extension"
        val targetFile = File(mediaDir, fileName)
        val tempFile = File(mediaDir, "$fileName.tmp")

        return try {
            tempFile.outputStream().use { out ->
                out.write(decoded)
                out.fd.sync()
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            "$MEDIA_DIR_NAME/$conversationId/$fileName"
        } catch (_: IOException) {
            tempFile.delete()
            targetFile.delete()
            null
        } catch (_: SecurityException) {
            tempFile.delete()
            targetFile.delete()
            null
        }
    }

    /**
     * Resolves a stored [relativePath] strictly within `<filesDir>/media/`.
     * Rejects empty paths, absolute paths, `..` traversal, backslashes, and symlinks/canonical
     * paths that escape `<filesDir>/media/`.
     */
    fun resolveFile(relativePath: String): File? {
        if (relativePath.isBlank()) return null
        if ('\u0000' in relativePath || '\\' in relativePath) return null
        if (relativePath.startsWith("/")) return null
        if (!relativePath.startsWith("$MEDIA_DIR_NAME/")) return null

        val segments = relativePath.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null

        return try {
            val mediaRoot = File(filesDir, MEDIA_DIR_NAME).canonicalFile
            val candidate = File(filesDir, relativePath).canonicalFile
            val mediaRootPath = mediaRoot.toPath()
            val candidatePath = candidate.toPath()
            if (candidatePath == mediaRootPath || !candidatePath.startsWith(mediaRootPath)) {
                null
            } else {
                candidate
            }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /**
     * Recursively deletes `<filesDir>/media/<conversationId>/` when a conversation is deleted.
     * Returns `true` if the directory did not exist or was deleted cleanly.
     */
    fun deleteConversationMedia(conversationId: Long): Boolean {
        if (conversationId < 0) return false
        val mediaDir = File(File(filesDir, MEDIA_DIR_NAME), conversationId.toString())
        if (!mediaDir.exists()) return true
        return mediaDir.deleteRecursively()
    }

    /**
     * Recursively deletes `<filesDir>/media/` cleanly when clearing all conversation history.
     * Returns `true` if the directory did not exist or was deleted cleanly.
     */
    fun deleteAllMedia(): Boolean {
        val mediaRoot = File(filesDir, MEDIA_DIR_NAME)
        if (!mediaRoot.exists()) return true
        return mediaRoot.deleteRecursively()
    }

    private fun extractMimeAndPayload(trimmedInput: String, explicitMime: String?): Pair<String, String>? {
        val normalizedExplicit = explicitMime
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.US)
            ?.ifEmpty { null }

        if (trimmedInput.startsWith("data:", ignoreCase = true)) {
            val commaIndex = trimmedInput.indexOf(',')
            if (commaIndex <= 5) return null
            val header = trimmedInput.substring(5, commaIndex)
            if (!header.contains(";base64", ignoreCase = true)) return null
            val dataUriMime = header.substringBefore(';').trim().lowercase(Locale.US).ifEmpty { null }
            val effectiveMime = normalizedExplicit ?: dataUriMime ?: return null
            return effectiveMime to trimmedInput.substring(commaIndex + 1)
        }

        val effectiveMime = normalizedExplicit ?: return null
        return effectiveMime to trimmedInput
    }

    private fun decodeBase64(cleaned: String): ByteArray? {
        return try {
            if ('-' in cleaned || '_' in cleaned) {
                Base64.getUrlDecoder().decode(cleaned)
            } else {
                Base64.getDecoder().decode(cleaned)
            }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    companion object {
        const val MEDIA_DIR_NAME = "media"
        const val MAX_DECODED_BYTES = 10 * 1024 * 1024 // 10 MB

        val ALLOWED_MIME_EXTENSIONS: Map<String, String> = mapOf(
            "image/png" to "png",
            "image/jpeg" to "jpg",
            "image/jpg" to "jpg",
            "image/webp" to "webp",
            "image/gif" to "gif"
        )
    }
}
