package jp.n624.takupoke.core.common

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Replaces the file completely or leaves the earlier contents. */
fun File.writeAtomically(bytes: ByteArray) {
    val temporary = File.createTempFile(".$name", ".tmp", parentFile)
    try {
        FileOutputStream(temporary).use {
            it.write(bytes)
            it.fd.sync()
        }
        Files.move(temporary.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temporary.delete()
    }
}
