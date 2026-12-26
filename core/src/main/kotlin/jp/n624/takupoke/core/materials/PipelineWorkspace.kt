package jp.n624.takupoke.core.materials

import java.io.File
import java.io.IOException
import java.util.UUID

/** Private directories for running jobs. Those of earlier processes are removed before the first use. */
class PipelineWorkspace(private val base: File) {
    inner class Lease {
        private val roots = mutableListOf<File>()

        fun create(): File = this@PipelineWorkspace.create().also { synchronized(roots) { roots += it } }

        fun removeAll() {
            val owned = synchronized(roots) { roots.toList().also { roots.clear() } }
            owned.forEach { it.deleteRecursively() }
        }
    }

    private val process = File(base, UUID.randomUUID().toString())
    private var prepared = false

    private fun create(): File {
        val reclaim = synchronized(this) { !prepared.also { prepared = true } }
        if (reclaim) base.listFiles()?.filter { it != process && isOwned(it) }?.forEach { it.deleteRecursively() }
        val root = File(process, UUID.randomUUID().toString())
        if (!root.mkdirs()) throw IOException("The job directory could not be created.")
        return root
    }

    companion object {
        /** Every process directory is named by a UUID. Anything else was not made here. */
        private fun isOwned(file: File): Boolean =
            file.isDirectory && runCatching { UUID.fromString(file.name).toString() == file.name }.getOrDefault(false)

        /** A missing private copy can be repaired by reading the selected original again. */
        fun copyIfPresent(input: File, output: File) {
            if (input.isFile) input.copyTo(output)
        }
    }
}
