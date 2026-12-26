package jp.n624.takupoke.android.materials

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.time.Instant
import jp.n624.takupoke.android.pdf.PDFKitReader
import jp.n624.takupoke.core.common.PreferenceStore
import jp.n624.takupoke.core.materials.AcquisitionControl
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import jp.n624.takupoke.core.materials.FileServices
import jp.n624.takupoke.core.materials.MaterialError
import jp.n624.takupoke.core.materials.SavedPDFAnalyzer
import jp.n624.takupoke.core.materials.SelectedFileCopy
import jp.n624.takupoke.core.materials.SelectedFileProviding
import jp.n624.takupoke.core.materials.SourceGrant

/** Reads documents selected with the system's file picker. Nothing is written to them. */
internal class SelectedFileProvider(
    private val resolver: ContentResolver,
    private val reads: DocumentReads,
) : SelectedFileProviding {
    override fun copy(url: String, to: File, source: Source?, workbook: Boolean, control: AcquisitionControl): SelectedFileCopy {
        val uri = Uri.parse(url)
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw MaterialError(MaterialError.Code.invalidFile)
        val signal = CancellationSignal()
        control.attach(signal::cancel)
        try {
            val before = resolver.describe(uri, signal)
            val descriptor = resolver.openFileDescriptor(uri, "r", signal)
                ?: throw MaterialError(MaterialError.Code.providerReadFailed)
            val received = descriptor.copyTo(to, workbook, control)
            val after = resolver.describe(uri, signal)
            // A document that changed while it was read is read again at its next notification.
            val version = before.version.takeIf { it == after.version }
            return SelectedFileCopy(
                name = after.name ?: before.name ?: throw MaterialError(MaterialError.Code.invalidFile),
                count = received.count,
                digest = received.digest,
                modifiedAt = after.modifiedAt?.let(Instant::ofEpochMilli),
                receipt = reads.receipt(url, version),
            )
        } catch (error: SecurityException) {
            throw MaterialError(MaterialError.Code.accessExpired, error)
        } finally {
            control.attach(null)
        }
    }

    /** The picker's result already asked for the lasting permission; without it the file could not be read again. */
    override fun grant(url: String, name: String): SourceGrant {
        val uri = Uri.parse(url)
        if (resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission }) {
            throw MaterialError(MaterialError.Code.bookmarkFailed)
        }
        return SourceGrant(url, name)
    }

    override fun releaseGrants(used: Set<String>) {
        val unused = resolver.persistedUriPermissions.filter { it.isReadPermission && it.uri.toString() !in used }
        if (unused.isEmpty()) return
        for (permission in unused) {
            runCatching { resolver.releasePersistableUriPermission(permission.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        if (resolver.persistedUriPermissions.any { it.isReadPermission && it.uri.toString() !in used }) {
            throw IOException("Could not release document permissions")
        }
    }
}

internal fun ParcelFileDescriptor.copyTo(to: File, workbook: Boolean, control: AcquisitionControl) =
    AutoCloseInputStream(this).use { input ->
        val mode = Os.fstat(fileDescriptor).st_mode
        if (!OsConstants.S_ISFIFO(mode) && !OsConstants.S_ISSOCK(mode)) return@use control.read(input, to, workbook)

        // Cancelling the provider signal does not interrupt a pipe after openFileDescriptor returns.
        val poll = arrayOf(StructPollfd().apply {
            fd = fileDescriptor
            events = OsConstants.POLLIN.toShort()
        })
        val stream = object : FilterInputStream(input) {
            override fun read(buffer: ByteArray): Int = read(buffer, 0, buffer.size)

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                while (Os.poll(poll, 100) == 0) control.check()
                control.check()
                return super.read(buffer, offset, length)
            }
        }
        control.read(stream, to, workbook)
    }

/** What both file models need on a device. Create it once. */
fun createFileServices(context: Context, preferences: PreferenceStore): FileServices {
    val resolver = context.applicationContext.contentResolver
    val reads = DocumentReads()
    return FileServices(
        root = context.applicationContext.noBackupFilesDir,
        provider = SelectedFileProvider(resolver, reads),
        analyzer = SavedPDFAnalyzer(PDFKitReader),
        observe = { source, events -> SelectedFileObservation(resolver, reads, source, events) },
        preferences = preferences,
    )
}
