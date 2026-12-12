package com.voidnullvalue.icseelocal.video

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

sealed class SavedVideo {
    /** [uri] is a content:// (scoped) or file path string, openable via ACTION_VIEW. */
    data class Success(val uri: String, val label: String) : SavedVideo()

    data class Failure(val reason: String) : SavedVideo()
}

/**
 * Saves a finished MP4 into the device's shared Movies collection so it shows up as a normal
 * downloaded video the user can open/share in any player. Mirrors [SnapshotCapture]'s scoped (API
 * 29+) / legacy split.
 */
object RecordedVideoStore {
    private const val SUBDIR = "iCSeeLocalControl"

    fun save(
        context: Context,
        tempMp4: File,
        displayName: String,
        checkActive: () -> Unit = {},
    ): SavedVideo {
        if (
            displayName.isBlank() ||
                displayName.length > 240 ||
                File(displayName).name != displayName ||
                '\\' in displayName
        ) {
            return SavedVideo.Failure("Invalid saved video name")
        }
        checkActive()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveScoped(context, tempMp4, displayName, checkActive)
        } else {
            saveLegacy(tempMp4, displayName, checkActive)
        }
    }

    private fun copy(source: File, output: java.io.OutputStream, checkActive: () -> Unit) {
        source.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        }
        checkActive()
    }

    private fun saveScoped(
        context: Context,
        tempMp4: File,
        displayName: String,
        checkActive: () -> Unit,
    ): SavedVideo {
        val resolver = context.contentResolver
        val values =
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$SUBDIR")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        val uri: Uri =
            resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return SavedVideo.Failure("MediaStore insert failed")
        return try {
            resolver.openOutputStream(uri)?.use { out -> copy(tempMp4, out, checkActive) }
                ?: throw java.io.IOException("could not open output stream")
            checkActive()
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1) {
                "MediaStore finalization failed"
            }
            SavedVideo.Success(uri.toString(), "Movies/$SUBDIR/$displayName")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            if (e is kotlinx.coroutines.CancellationException) throw e
            SavedVideo.Failure("save failed: ${e.message}")
        }
    }

    private fun saveLegacy(
        tempMp4: File,
        displayName: String,
        checkActive: () -> Unit,
    ): SavedVideo {
        val dir =
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                SUBDIR,
            )
        if (!dir.exists() && !dir.mkdirs()) {
            return SavedVideo.Failure("could not create $dir")
        }
        var out = File(dir, displayName)
        while (out.exists()) {
            out =
                File(dir, File(displayName).nameWithoutExtension + "_" + System.nanoTime() + ".mp4")
        }
        val pending = File.createTempFile(".pending_", ".mp4", dir)
        return try {
            pending.outputStream().use { copy(tempMp4, it, checkActive) }
            checkActive()
            check(pending.renameTo(out)) { "Could not finalize saved video" }
            SavedVideo.Success(out.absolutePath, out.absolutePath)
        } catch (e: Exception) {
            pending.delete()
            if (e is kotlinx.coroutines.CancellationException) throw e
            SavedVideo.Failure("save failed: ${e.message}")
        }
    }
}
