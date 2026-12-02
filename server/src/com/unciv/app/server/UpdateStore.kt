package com.unciv.app.server

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import java.io.File

/**
 * Unciv Online: the APK published by the host for the in-game update (written by publish-update.ps1).
 * `update.json` in [folder]: `{"build": 12, "versionName": "5.0.1", "file": "UncivOnline-5.0.1-b12.apk",
 * "size": 27923477, "sha256": "...", "publishedAt": "..."}` plus the APK file itself, both in [folder].
 * Unpublishing removes update.json.
 */
@Serializable
data class PublishedUpdate(
    val build: Int,
    val versionName: String = "",
    val file: String,
    val size: Long,
    val sha256: String,
    val publishedAt: String = "",
)

/** What the client gets from GET /update/android */
@Serializable
data class UpdateInfoResponse(val build: Int, val versionName: String, val size: Long, val sha256: String)

/**
 * Reads [MANIFEST_NAME] from [folder] whenever it changed on disk, so a new publication (or unpublishing) takes
 * effect without restarting the server. An invalid manifest or a missing APK counts as "nothing published":
 * players are not refused for an update they could not download anyway (logged as an error).
 */
class UpdateStore(private val folder: File, private val log: Logger) {
    companion object {
        const val MANIFEST_NAME = "update.json"
        private val sha256Regex = Regex("^[0-9a-f]{64}$")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val manifest get() = File(folder, MANIFEST_NAME)

    /** (lastModified, length) of the manifest last read; null = no manifest seen yet */
    private var seenStamp: Pair<Long, Long>? = null
    private var current: PublishedUpdate? = null

    /** The published update, null when nothing (valid) is published */
    @Synchronized
    fun current(): PublishedUpdate? {
        val file = manifest
        val stamp = if (file.isFile) file.lastModified() to file.length() else null
        if (stamp == seenStamp) return current
        seenStamp = stamp
        current = if (stamp == null) {
            log.info("Update manifest {} not found - nothing published, nobody is asked to update", file.absolutePath)
            null
        } else load(file)
        return current
    }

    /** The APK of [update] */
    fun apkFile(update: PublishedUpdate): File = File(folder, update.file)

    private fun load(file: File): PublishedUpdate? {
        val start = System.currentTimeMillis()
        val update = try {
            json.decodeFromString<PublishedUpdate>(file.readText(Charsets.UTF_8).removePrefix("﻿"))
        } catch (ex: Exception) {
            log.error("Update manifest {} is not valid JSON - treating as nothing published: {}", file.absolutePath, ex.message, ex)
            return null
        }
        val problem = when {
            update.build <= 0 -> "build must be positive"
            update.file.isBlank() || update.file.contains('/') || update.file.contains('\\') || update.file.contains("..") -> "file must be a plain file name"
            !update.sha256.lowercase().matches(sha256Regex) -> "sha256 must be 64 hex digits"
            !apkFile(update).isFile -> "APK ${apkFile(update).absolutePath} does not exist"
            apkFile(update).length() != update.size -> "APK size ${apkFile(update).length()} differs from manifest size ${update.size}"
            else -> null
        }
        if (problem != null) {
            log.error("Update manifest {} rejected ({}) - treating as nothing published: {}", file.absolutePath, problem, update)
            return null
        }
        val normalized = update.copy(sha256 = update.sha256.lowercase())
        log.info("Update manifest loaded in {}ms: build={} version={} file={} size={} sha256={} publishedAt={}",
            System.currentTimeMillis() - start, normalized.build, normalized.versionName, normalized.file, normalized.size,
            normalized.sha256, normalized.publishedAt)
        return normalized
    }
}
