package jp.n624.takupoke.core.materials

import java.io.File
import java.nio.file.Files

/** Keeps the saved original chosen for a PDF viewer until it closes, even when a newer file replaces it. */
class SavedPDFLease private constructor(val url: File) : AutoCloseable {
    private var closed = false

    override fun close() {
        synchronized(entries) {
            if (closed) return
            closed = true
            val entry = entries[url] ?: return
            entry.readers -= 1
            if (entry.readers > 0) return
            entries.remove(url)
            if (entry.retired) url.delete()
        }
    }

    private class Entry(var readers: Int = 0, var retired: Boolean = false)

    companion object {
        private val entries = mutableMapOf<File, Entry>()

        fun open(url: File): SavedPDFLease? {
            val file = url.absoluteFile.normalize()
            return synchronized(entries) {
                if (entries[file]?.retired == true || !file.isFile) return null
                entries.getOrPut(file, ::Entry).readers += 1
                SavedPDFLease(file)
            }
        }

        /** Deletes the file now, or when its last viewer closes. */
        fun retire(url: File) {
            val file = url.absoluteFile.normalize()
            synchronized(entries) {
                val entry = entries[file]
                if (entry != null) entry.retired = true else Files.deleteIfExists(file.toPath())
            }
        }
    }
}
