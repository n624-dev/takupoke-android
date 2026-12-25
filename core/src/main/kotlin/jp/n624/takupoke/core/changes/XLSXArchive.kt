package jp.n624.takupoke.core.changes

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import jp.n624.takupoke.core.changes.ChangeParseError.Code

/** Reads single ZIP entries into memory, with limits. Nothing is ever extracted to a file. */
internal class XLSXArchive(file: File, private val check: () -> Unit) : Closeable {
    private val archive: ZipFile
    private val entries = mutableMapOf<String, ZipEntry>()

    init {
        check()
        if (!file.isFile) throw ChangeParseError(Code.invalidArchive)
        if (file.length() !in 1..MAXIMUM_FILE_BYTES) throw ChangeParseError(Code.limit)
        refuseLinks(file)
        archive = ZipFile(file)
        try {
            index()
        } catch (error: Throwable) {
            archive.close()
            throw error
        }
    }

    private fun index() {
        var total = 0L
        for (entry in archive.entries()) {
            check()
            if (entries.size >= MAXIMUM_ENTRIES || entry.size > MAXIMUM_ENTRY_BYTES) throw ChangeParseError(Code.limit)
            total += entry.size
            if (total > MAXIMUM_TOTAL_BYTES) throw ChangeParseError(Code.limit)
            val path = entry.name
            val parts = path.split("/")
            if (entry.size < 0 || path in entries || path.startsWith("/") || "\\" in path || ".." in parts || "." in parts) {
                throw ChangeParseError(Code.invalidArchive)
            }
            entries[path] = entry
        }
    }

    operator fun contains(path: String): Boolean = path in entries

    fun read(path: String, maximumBytes: Int): ByteArray {
        val entry = entries[path]?.takeUnless { it.isDirectory } ?: throw ChangeParseError(Code.invalidArchive)
        if (entry.size > maximumBytes) throw ChangeParseError(Code.limit)
        val output = ByteArrayOutputStream(entry.size.toInt())
        val checksum = CRC32()
        val buffer = ByteArray(64 * 1024)
        archive.getInputStream(entry).use { input ->
            while (true) {
                check()
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > maximumBytes) throw ChangeParseError(Code.limit)
                output.write(buffer, 0, count)
                checksum.update(buffer, 0, count)
            }
        }
        if (output.size().toLong() != entry.size || checksum.value != entry.crc) throw ChangeParseError(Code.invalidArchive)
        return output.toByteArray()
    }

    override fun close() = archive.close()

    private companion object {
        const val MAXIMUM_FILE_BYTES = 50L * 1024 * 1024
        const val MAXIMUM_ENTRIES = 2048
        const val MAXIMUM_ENTRY_BYTES = 32L * 1024 * 1024
        const val MAXIMUM_TOTAL_BYTES = 64L * 1024 * 1024

        const val END_SIGNATURE = 0x06054b50
        const val END_SIZE = 22
        const val DIRECTORY_SIGNATURE = 0x02014b50
        const val DIRECTORY_ENTRY_SIZE = 46
        const val MAXIMUM_DIRECTORY_BYTES = 4L * 1024 * 1024
        const val FILE_TYPE_MASK = 0xF000
        const val SYMBOLIC_LINK = 0xA000

        /** ZipFile does not tell links from files, so the central directory is checked first. */
        fun refuseLinks(file: File) {
            val directory = RandomAccessFile(file, "r").use(::centralDirectory)
            var count = 0
            while (directory.remaining() >= DIRECTORY_ENTRY_SIZE && directory.getInt(directory.position()) == DIRECTORY_SIGNATURE) {
                val start = directory.position()
                count += 1
                if (count > MAXIMUM_ENTRIES) throw ChangeParseError(Code.limit)
                fun short(offset: Int) = directory.getShort(start + offset).toInt() and 0xFFFF
                if (short(offset = 40) and FILE_TYPE_MASK == SYMBOLIC_LINK) throw ChangeParseError(Code.invalidArchive)
                val next = start + DIRECTORY_ENTRY_SIZE + short(offset = 28) + short(offset = 30) + short(offset = 32)
                if (next > directory.limit()) throw ChangeParseError(Code.invalidArchive)
                directory.position(next)
            }
            if (directory.hasRemaining()) throw ChangeParseError(Code.invalidArchive)
        }

        private fun centralDirectory(input: RandomAccessFile): ByteBuffer {
            val tail = read(input, maxOf(0, input.length() - END_SIZE - 0xFFFF), input.length())
            val end = (tail.limit() - END_SIZE downTo 0).firstOrNull {
                tail.getInt(it) == END_SIGNATURE && it + END_SIZE + (tail.getShort(it + 20).toInt() and 0xFFFF) == tail.limit()
            } ?: throw ChangeParseError(Code.invalidArchive)
            val size = tail.getInt(end + 12).toLong() and 0xFFFFFFFFL
            val position = input.length() - tail.limit() + end
            if (size > position) throw ChangeParseError(Code.invalidArchive)
            if (size > MAXIMUM_DIRECTORY_BYTES) throw ChangeParseError(Code.limit)
            return read(input, position - size, position)
        }

        private fun read(input: RandomAccessFile, from: Long, to: Long): ByteBuffer {
            val bytes = ByteArray((to - from).toInt())
            input.seek(from)
            input.readFully(bytes)
            return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        }
    }
}
