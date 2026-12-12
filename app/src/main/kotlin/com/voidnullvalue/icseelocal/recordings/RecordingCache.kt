package com.voidnullvalue.icseelocal.recordings

import java.io.File

/** Owns only its private cache tree, never MediaStore or user-saved files. */
class RecordingCache(
    private val root: File,
    private val mediaBudget: Long = 32L * 1024 * 1024,
    private val thumbBudget: Long = 8L * 1024 * 1024,
) {
    private val active = mutableMapOf<String, Int>()

    init {
        require(mediaBudget > 0 && thumbBudget > 0)
        root.mkdirs()
    }

    @Synchronized
    fun file(
        identity: RecordingIdentity,
        thumbnail: Boolean = false,
        begin: java.time.LocalDateTime? = null,
        end: java.time.LocalDateTime? = null,
    ): File {
        require((begin == null) == (end == null))
        if (begin != null && end != null)
            require(begin >= identity.begin && end <= identity.end && end > begin)
        val interval =
            if (begin != null)
                "_${begin.toString().replace(Regex("[^0-9]"),"")}_${end.toString().replace(Regex("[^0-9]"),"")}"
            else ""
        val folder = File(root, if (thumbnail) "thumbs" else "media").also { it.mkdirs() }
        return File(folder, identity.cacheKey + interval + if (thumbnail) ".jpg" else ".cache")
    }

    @Synchronized
    fun protect(file: File): AutoCloseable {
        require(file.canonicalPath.startsWith(root.canonicalPath + File.separator))
        val path = file.canonicalPath
        active[path] = (active[path] ?: 0) + 1
        return AutoCloseable {
            synchronized(this) {
                val count = active[path] ?: 0
                if (count <= 1) active.remove(path) else active[path] = count - 1
            }
        }
    }

    @Synchronized
    fun evict() {
        for ((name, budget) in listOf("media" to mediaBudget, "thumbs" to thumbBudget)) {
            val files =
                File(root, name)
                    .listFiles()
                    ?.filter { it.isFile }
                    ?.sortedBy { it.lastModified() }
                    .orEmpty()
            var total = files.sumOf { it.length() }
            for (file in files) {
                if (total <= budget) break
                if (file.canonicalPath in active) continue
                val bytes = file.length()
                if (file.delete()) total -= bytes
            }
        }
    }
}
