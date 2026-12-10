package org.nullbadge.app.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.nullbadge.app.media.EncodedClip
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

data class SavedClip(
    val id: String,
    val title: String,
    val remoteName: String,
    val sourceType: String,
    val aviPath: String,
    val thumbPath: String,
    val sizeBytes: Int,
    val fps: Int,
    val frameCount: Int,
    val durationMs: Int,
    val createdAt: Long
) {
    val sizeKb: Int get() = (sizeBytes + 1023) / 1024
}

/**
 * Thread-safe, crash-atomic JSON clip index store backed by `index.json`, `index.json.bak`, and
 * `index.json.tmp` with fsync + rename so interrupted writes never wipe existing saved clips.
 */
internal class ClipIndexStore(
    private val clipsDir: File,
    private val serializeFn: (List<SavedClip>) -> String = { list -> serializeList(list).toString() },
    private val parseFn: (String) -> List<SavedClip> = { text -> parseListJson(text) }
) {
    private val indexFile = File(clipsDir, "index.json")
    private val backupFile = File(clipsDir, "index.json.bak")
    private val tmpFile = File(clipsDir, "index.json.tmp")
    private val mutex = Mutex()

    suspend fun <T> withLock(block: () -> T): T = mutex.withLock { block() }

    fun readUnlocked(): List<SavedClip> {
        if (!indexFile.exists() && !backupFile.exists()) return emptyList()

        val primaryResult = if (indexFile.exists()) runCatching { parseFn(indexFile.readText(Charsets.UTF_8)) } else null
        if (primaryResult != null && primaryResult.isSuccess) {
            return primaryResult.getOrThrow()
        }

        val backupResult = if (backupFile.exists()) runCatching { parseFn(backupFile.readText(Charsets.UTF_8)) } else null
        if (backupResult != null && backupResult.isSuccess) {
            return backupResult.getOrThrow()
        }

        val cause = primaryResult?.exceptionOrNull() ?: backupResult?.exceptionOrNull()
        throw IllegalStateException("Clip library index is unreadable or corrupted", cause)
    }

    fun writeUnlocked(list: List<SavedClip>) {
        clipsDir.mkdirs()
        val json = serializeFn(list)

        if (indexFile.exists() && indexFile.length() > 0L) {
            runCatching { parseFn(indexFile.readText(Charsets.UTF_8)) }.onSuccess {
                indexFile.copyTo(backupFile, overwrite = true)
            }
        }

        FileOutputStream(tmpFile).use { fos ->
            fos.write(json.toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }

        if (!tmpFile.renameTo(indexFile)) {
            tmpFile.copyTo(indexFile, overwrite = true)
            tmpFile.delete()
        }
    }

    companion object {
        private fun parseListJson(text: String): List<SavedClip> {
            val arr = JSONArray(text)
            val out = mutableListOf<SavedClip>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val aviPath = o.optString("aviPath")
                if (aviPath.isBlank() || !File(aviPath).exists()) continue
                out += SavedClip(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    remoteName = o.optString("remoteName"),
                    sourceType = o.optString("sourceType", "Clip"),
                    aviPath = aviPath,
                    thumbPath = o.optString("thumbPath"),
                    sizeBytes = o.optInt("sizeBytes"),
                    fps = o.optInt("fps", 12),
                    frameCount = o.optInt("frameCount", 1),
                    durationMs = o.optInt("durationMs", 1000),
                    createdAt = o.optLong("createdAt")
                )
            }
            return out.sortedByDescending { it.createdAt }
        }

        private fun serializeList(list: List<SavedClip>): JSONArray {
            val arr = JSONArray()
            for (c in list) {
                arr.put(
                    JSONObject().apply {
                        put("id", c.id)
                        put("title", c.title)
                        put("remoteName", c.remoteName)
                        put("sourceType", c.sourceType)
                        put("aviPath", c.aviPath)
                        put("thumbPath", c.thumbPath)
                        put("sizeBytes", c.sizeBytes)
                        put("fps", c.fps)
                        put("frameCount", c.frameCount)
                        put("durationMs", c.durationMs)
                        put("createdAt", c.createdAt)
                    }
                )
            }
            return arr
        }
    }
}

class ClipRepository(context: Context) {
    private val clipsDir = File(context.filesDir, "clips").apply { mkdirs() }
    private val store = ClipIndexStore(clipsDir)

    suspend fun loadAll(): List<SavedClip> = withContext(Dispatchers.IO) {
        store.withLock { store.readUnlocked() }
    }

    suspend fun saveClip(
        title: String,
        remoteName: String,
        sourceType: String,
        encoded: EncodedClip
    ): SavedClip = withContext(Dispatchers.IO) {
        store.withLock {
            val existing = store.readUnlocked()
            val id = UUID.randomUUID().toString().take(8)
            val normalizedRemote = sanitizeRemoteAviName(remoteName)
            val aviFile = File(clipsDir, "$id.avi")
            val thumbFile = File(clipsDir, "$id.jpg")

            try {
                aviFile.writeBytes(encoded.aviBytes)
                thumbFile.writeBytes(encoded.thumbnailJpeg)
                val saved = SavedClip(
                    id = id,
                    title = title.ifBlank { normalizedRemote.removeSuffix(".avi") },
                    remoteName = normalizedRemote,
                    sourceType = sourceType,
                    aviPath = aviFile.absolutePath,
                    thumbPath = thumbFile.absolutePath,
                    sizeBytes = encoded.aviBytes.size,
                    fps = encoded.fps,
                    frameCount = encoded.frameCount,
                    durationMs = encoded.durationMs,
                    createdAt = System.currentTimeMillis()
                )
                val current = existing.toMutableList().apply { add(0, saved) }
                store.writeUnlocked(current)
                saved
            } catch (t: Throwable) {
                runCatching { aviFile.delete() }
                runCatching { thumbFile.delete() }
                throw t
            }
        }
    }

    suspend fun renameClip(id: String, newRemoteName: String): List<SavedClip> = withContext(Dispatchers.IO) {
        store.withLock {
            val clean = sanitizeRemoteAviName(newRemoteName)
            val updated = store.readUnlocked().map {
                if (it.id == id) it.copy(remoteName = clean, title = clean.removeSuffix(".avi")) else it
            }
            store.writeUnlocked(updated)
            updated
        }
    }

    suspend fun deleteClip(id: String): List<SavedClip> = withContext(Dispatchers.IO) {
        store.withLock {
            val current = store.readUnlocked()
            val victim = current.find { it.id == id }
            val remaining = current.filterNot { it.id == id }
            store.writeUnlocked(remaining)
            if (victim != null) {
                runCatching { File(victim.aviPath).delete() }
                runCatching { File(victim.thumbPath).delete() }
            }
            remaining
        }
    }

    suspend fun readAviBytes(clip: SavedClip): ByteArray = withContext(Dispatchers.IO) {
        File(clip.aviPath).readBytes()
    }

    companion object {
        fun sanitizeRemoteAviName(raw: String): String {
            val cleaned = raw.trim()
                .replace(Regex("[/\\\\:*?\"<>|]"), "_")
                .ifBlank { "clip_${System.currentTimeMillis() % 100000}" }
            return if (cleaned.lowercase().endsWith(".avi")) cleaned else "$cleaned.avi"
        }
    }
}
