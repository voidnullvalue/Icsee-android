package com.voidnullvalue.icseelocal.storage

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.recordingIndexStore by preferencesDataStore(name = "recording_downloads")

@Serializable
data class DownloadedClipRecord(
    val cameraId: String,
    val fileName: String,
    val beginTime: String,
    /** Empty when only a thumbnail was cached (clip still on the camera). */
    val uri: String = "",
    val thumbPath: String? = null,
    val savedAtMs: Long = System.currentTimeMillis(),
    /** Null marks an ambiguous legacy record; never attach it to an NVR channel. */
    val channelIndex: Int? = null,
    val endTime: String? = null,
)

/**
 * Persists which SD-card clips have already been downloaded to the phone,
 * and/or which first-frame thumbnails have been cached, keyed by
 * cameraId + fileName + beginTime.
 */
class RecordingDownloadIndex(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }
    private val key = stringPreferencesKey("entries")

    val entries: Flow<List<DownloadedClipRecord>> = context.recordingIndexStore.data.map { prefs ->
        val raw = prefs[key] ?: return@map emptyList()
        runCatching { json.decodeFromString<List<DownloadedClipRecord>>(raw) }.getOrDefault(emptyList())
    }

    suspend fun all(): List<DownloadedClipRecord> = entries.first()

    suspend fun put(record: DownloadedClipRecord) {
        context.recordingIndexStore.edit { prefs ->
            val current = runCatching {
                json.decodeFromString<List<DownloadedClipRecord>>(prefs[key] ?: "[]")
            }.getOrDefault(emptyList())
            val existing = current.firstOrNull {
                it.cameraId == record.cameraId && it.channelIndex == record.channelIndex && it.endTime == record.endTime && it.fileName == record.fileName && it.beginTime == record.beginTime
            }
            val merged = DownloadedClipRecord(
                cameraId = record.cameraId,
                fileName = record.fileName,
                beginTime = record.beginTime,
                uri = record.uri.ifBlank { existing?.uri.orEmpty() },
                thumbPath = record.thumbPath ?: existing?.thumbPath,
                savedAtMs = record.savedAtMs,
                channelIndex = record.channelIndex, endTime = record.endTime,
            )
            val updated = current.filterNot {
                it.cameraId == record.cameraId && it.channelIndex == record.channelIndex && it.endTime == record.endTime && it.fileName == record.fileName && it.beginTime == record.beginTime
            } + merged
            prefs[key] = json.encodeToString(updated)
        }
    }

    suspend fun find(identity: com.voidnullvalue.icseelocal.recordings.RecordingIdentity): DownloadedClipRecord? {
        val record = all().firstOrNull {
            it.cameraId == identity.cameraId && it.channelIndex == identity.channel &&
                it.fileName == identity.fileName && it.beginTime == identity.begin.format(com.voidnullvalue.icseelocal.recordings.CAMERA_TIME) &&
                it.endTime == identity.end.format(com.voidnullvalue.icseelocal.recordings.CAMERA_TIME)
        } ?: return null
        val validUri = record.uri.takeIf { uri ->
            uri.isNotBlank() && runCatching {
                context.contentResolver.openAssetFileDescriptor(android.net.Uri.parse(uri), "r")?.use { true } ?: false
            }.getOrDefault(false)
        }.orEmpty()
        return record.copy(uri = validUri, thumbPath = record.thumbPath?.takeIf { File(it).isFile })
    }

    fun thumbFile(identity: com.voidnullvalue.icseelocal.recordings.RecordingIdentity): File =
        com.voidnullvalue.icseelocal.recordings.RecordingCache(File(context.cacheDir,"recordings-v2")).let { cache ->
            cache.evict(); cache.file(identity,thumbnail=true)
        }

    fun thumbDir(): File = File(context.cacheDir, "recordings-v2/thumbs").also { it.mkdirs() }
}
