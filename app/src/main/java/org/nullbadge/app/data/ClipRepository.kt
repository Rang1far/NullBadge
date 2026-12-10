package org.nullbadge.app.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.nullbadge.app.media.EncodedClip
import java.io.File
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

class ClipRepository(context: Context) {
    private val clipsDir = File(context.filesDir, "clips").apply { mkdirs() }
    private val indexFile = File(clipsDir, "index.json")

    suspend fun loadAll(): List<SavedClip> = withContext(Dispatchers.IO) {
        if (!indexFile.exists()) return@withContext emptyList()
        val text = runCatching { indexFile.readText() }.getOrNull() ?: return@withContext emptyList()
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return@withContext emptyList()
        val out = mutableListOf<SavedClip>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val aviPath = o.optString("aviPath")
            if (!File(aviPath).exists()) continue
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
        out.sortedByDescending { it.createdAt }
    }

    suspend fun saveClip(
        title: String,
        remoteName: String,
        sourceType: String,
        encoded: EncodedClip
    ): SavedClip = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString().take(8)
        val normalizedRemote = sanitizeRemoteAviName(remoteName)
        val aviFile = File(clipsDir, "$id.avi").apply { writeBytes(encoded.aviBytes) }
        val thumbFile = File(clipsDir, "$id.jpg").apply { writeBytes(encoded.thumbnailJpeg) }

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
        val current = loadAll().toMutableList().apply { add(0, saved) }
        writeIndex(current)
        saved
    }

    suspend fun renameClip(id: String, newRemoteName: String): List<SavedClip> = withContext(Dispatchers.IO) {
        val clean = sanitizeRemoteAviName(newRemoteName)
        val updated = loadAll().map {
            if (it.id == id) it.copy(remoteName = clean, title = clean.removeSuffix(".avi")) else it
        }
        writeIndex(updated)
        updated
    }

    suspend fun deleteClip(id: String): List<SavedClip> = withContext(Dispatchers.IO) {
        val current = loadAll()
        val victim = current.find { it.id == id }
        if (victim != null) {
            runCatching { File(victim.aviPath).delete() }
            runCatching { File(victim.thumbPath).delete() }
        }
        val remaining = current.filterNot { it.id == id }
        writeIndex(remaining)
        remaining
    }

    suspend fun readAviBytes(clip: SavedClip): ByteArray = withContext(Dispatchers.IO) {
        File(clip.aviPath).readBytes()
    }

    private fun writeIndex(list: List<SavedClip>) {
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
        indexFile.writeText(arr.toString())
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
