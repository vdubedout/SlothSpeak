package com.slothspeak.service

import java.io.File

/**
 * Orphan backstop for progressive TTS sessions: directories named after a
 * timestamp (`<millis>` / `<millis>-<n>`) under `files/audio/` that are older
 * than [minAgeMs] and contain no file referenced by the database. Covers
 * process death mid-synthesis, where the run's own `finally` never ran.
 */
internal object TtsSessionSweeper {

    private val SESSION_DIR = Regex("^\\d+(-\\d+)?$")

    /**
     * Deletes stale, unreferenced session directories from [audioRoot] and
     * returns how many were removed. Referenced files and recent directories
     * are always kept; unrelated files/dirs under [audioRoot] are never touched.
     *
     * [referencedPaths] holds raw `audioFilePaths` column values, which are
     * comma-joined absolute paths (one chunk file per comma) — they are split
     * and flattened here so a committed multi-chunk directory is recognized.
     */
    fun staleDirs(
        audioRoot: File,
        referencedPaths: List<String>,
        nowMs: Long,
        minAgeMs: Long = 60_000L
    ): Int {
        if (!audioRoot.isDirectory) return 0
        val referenced = referencedPaths
            .flatMap { it.split(',') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        var removed = 0
        val dirs = audioRoot.listFiles { file -> file.isDirectory && SESSION_DIR.matches(file.name) }
            ?.sortedBy { it.name } ?: return 0
        for (dir in dirs) {
            val age = nowMs - (dir.name.substringBefore('-').toLongOrNull() ?: 0L)
            if (age < minAgeMs) continue
            val containsReferenced = dir.walkTopDown().any { it.isFile && it.absolutePath in referenced }
            if (containsReferenced) continue
            if (dir.deleteRecursively()) removed++
        }
        return removed
    }
}
