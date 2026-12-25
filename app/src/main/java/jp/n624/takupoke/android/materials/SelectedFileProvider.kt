package jp.n624.takupoke.android.materials

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import java.io.File
import java.time.Instant
import jp.n624.takupoke.android.pdf.PDFKitReader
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
            val received = AutoCloseInputStream(descriptor).use { control.read(it, to, workbook) }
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
        for (permission in resolver.persistedUriPermissions) {
            if (!permission.isReadPermission || permission.uri.toString() in used) continue
            runCatching { resolver.releasePersistableUriPermission(permission.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }
}

/** What both file models need on a device. Create it once. */
fun createFileServices(context: Context): FileServices {
    val resolver = context.applicationContext.contentResolver
    val reads = DocumentReads()
    return FileServices(
        root = context.applicationContext.noBackupFilesDir,
        provider = SelectedFileProvider(resolver, reads),
        analyzer = SavedPDFAnalyzer(PDFKitReader),
        observe = { source, events -> SelectedFileObservation(resolver, reads, source, events) },
    )
}
