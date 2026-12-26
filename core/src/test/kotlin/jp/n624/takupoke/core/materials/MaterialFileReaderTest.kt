package jp.n624.takupoke.core.materials

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail

class MaterialFileReaderTest {
    private val root = Files.createTempDirectory("reader").toFile()
    private val bytes = "%PDF-fictional".encodeToByteArray()
    private val receipt = MaterialFileReader.Receipt(14, "e604a9e2526224c5bddcfba54526a87aa865443e5967c35f05675c532f332060")

    @AfterTest fun clean() {
        root.deleteRecursively()
    }

    @Test fun stagingAndReplacingTheFileKeepsTheOriginalUntilBothViewersClose() {
        val source = root.resolve("fictional.pdf").apply { writeBytes(bytes) }
        val staged = root.resolve("staged")
        assertEquals(receipt, source.inputStream().use { MaterialFileReader.copy(it, staged, false, {}) })
        assertContentEquals(bytes, source.readBytes())
        assertContentEquals(bytes, staged.readBytes())
        val first = assertNotNull(SavedPDFLease.open(staged))
        val second = assertNotNull(SavedPDFLease.open(root.resolve("./staged")))
        first.use {
            second.use {
                SavedPDFLease.retire(staged)
                assertNull(SavedPDFLease.open(staged))
                assertEquals(staged, first.url)
                assertEquals(staged, second.url)
                assertContentEquals(bytes, first.url.readBytes())
                assertNotNull(SavedPDFLease.open(source)).close()
                first.close()
                first.close()
                assertContentEquals(bytes, second.url.readBytes())
            }
        }
        assertFalse(staged.exists())
        assertContentEquals(bytes, source.readBytes())
    }

    @Test fun splitHeadersAndExactSizeAreAccepted() {
        val written = ByteArrayOutputStream()
        var syncs = 0
        val chunks = bytes.iterator()
        val result = MaterialFileReader.read(false, bytes.size, {},
            next = { if (chunks.hasNext()) byteArrayOf(chunks.nextByte()) else null },
            write = written::write, synchronize = { syncs++ },
        )
        assertEquals(receipt, result)
        assertContentEquals(bytes, written.toByteArray())
        assertEquals(1, syncs)
        val zip = ArrayDeque(listOf(byteArrayOf(0x50), byteArrayOf(0x4b, 3), byteArrayOf(4)))
        assertEquals(4, MaterialFileReader.read(true, check = {}, next = { zip.removeFirstOrNull() }, write = {}, synchronize = {}).count)
    }

    @Test fun invalidOrOversizedInputNeverSynchronizes() {
        for ((workbook, input) in listOf(false to byteArrayOf(), false to "invalid".encodeToByteArray(),
            true to bytes, false to byteArrayOf(0x50, 0x4b, 3, 4))) {
            val chunks = ArrayDeque(listOf(input))
            val error = assertFailsWith<MaterialError> {
                MaterialFileReader.read(workbook, check = {}, next = { chunks.removeFirstOrNull() }, write = {}, synchronize = { fail() })
            }
            assertEquals(MaterialError.Code.invalidFile, error.code)
        }
        var reads = 0
        val error = assertFailsWith<MaterialError> {
            MaterialFileReader.read(false, bytes.size - 1, {}, { reads++; bytes }, { fail() }, { fail() })
        }
        assertEquals(MaterialError.Code.tooLarge, error.code)
        assertEquals(1, reads)
    }

    @Test fun cancellationWinsBeforeReadingAndAfterBytesEndOfStreamWriteOrSyncEvenOnFailure() {
        val steps = listOf("read", "write", "end", "sync")
        for (stop in listOf("before") + steps) for (throws in listOf(false, true)) {
            val visited = mutableListOf<String>()
            var cancelled = stop == "before"
            fun visit(step: String) {
                visited += step
                if (step == stop) {
                    cancelled = true
                    if (throws) throw IOException()
                }
            }
            assertFailsWith<CancellationException> {
                MaterialFileReader.read(false, check = { if (cancelled) throw CancellationException() },
                    next = {
                        if (visited.isEmpty()) bytes.also { visit("read") } else {
                            visit("end")
                            null
                        }
                    },
                    write = { visit("write") }, synchronize = { visit("sync") }, digesting = { fail() },
                )
            }
            assertEquals(steps.take(steps.indexOf(stop) + 1), visited)
        }
    }
}
