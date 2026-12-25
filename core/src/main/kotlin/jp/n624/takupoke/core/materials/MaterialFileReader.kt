package jp.n624.takupoke.core.materials

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

/** Shared byte acquisition for all four selected files. Nothing is saved here except the staged copy. */
object MaterialFileReader {
    data class Receipt(val count: Int, val digest: String)

    fun matchesStoredCopy(file: File, byteCount: Int, digest: String, isWorkbook: Boolean): Boolean {
        val path = file.toPath()
        if (!Files.isRegularFile(path) || Files.isSymbolicLink(path) || file.length() != byteCount.toLong()) return false
        return try {
            file.inputStream().use { copy(it, null, isWorkbook, check = {}).digest == digest }
        } catch (error: MaterialError) {
            if (error.code == MaterialError.Code.invalidFile || error.code == MaterialError.Code.tooLarge) false else throw error
        }
    }

    fun copy(
        input: InputStream,
        to: File?,
        isWorkbook: Boolean,
        check: () -> Unit,
        progress: () -> Unit = {},
        digesting: () -> Unit = {},
        maximumBytes: Int = MaterialLibrary.maximumBytes,
    ): Receipt {
        check()
        val buffer = ByteArray(64 * 1024)
        fun transfer(write: (ByteArray) -> Unit, synchronize: () -> Unit) = read(
            isWorkbook, maximumBytes, check,
            next = { input.read(buffer).takeIf { it > 0 }?.let(buffer::copyOf) },
            write = {
                write(it)
                progress()
            },
            synchronize, digesting,
        )
        if (to == null) return transfer({}, {})
        return FileOutputStream(to).use { output -> transfer(output::write) { output.fd.sync() } }
    }

    fun read(
        isWorkbook: Boolean,
        maximumBytes: Int = MaterialLibrary.maximumBytes,
        check: () -> Unit,
        next: () -> ByteArray?,
        write: (ByteArray) -> Unit,
        synchronize: () -> Unit,
        digesting: () -> Unit = {},
    ): Receipt {
        // A provider can return, or fail, long after cancellation: cancellation then wins over its answer.
        fun <T> checked(body: () -> T): T {
            check()
            val result = runCatching(body)
            check()
            return result.getOrThrow()
        }

        val hasher = MessageDigest.getInstance("SHA-256")
        var count = 0
        var header = ByteArray(0)
        while (true) {
            val chunk = checked(next)
            if (chunk == null || chunk.isEmpty()) break
            if (chunk.size > maximumBytes - count) throw MaterialError(MaterialError.Code.tooLarge)
            count += chunk.size
            if (header.size < 8) header += chunk.copyOf(minOf(chunk.size, 8 - header.size))
            hasher.update(chunk)
            checked { write(chunk) }
        }
        val signature = if (isWorkbook) byteArrayOf(0x50, 0x4b, 0x03, 0x04) else "%PDF-".encodeToByteArray()
        val matches = header.size >= signature.size && header.copyOf(signature.size).contentEquals(signature)
        if (!matches) throw MaterialError(MaterialError.Code.invalidFile)
        checked(synchronize)
        digesting()
        check()
        return Receipt(count, hasher.digest().joinToString("") { "%02x".format(it) })
    }
}
