package jp.n624.takupoke.core.materials

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source

/** Cancellation can be requested from the UI while the worker waits for the file provider. */
class AcquisitionControl(
    val provider: SelectedFileProviding,
    val intentSnapshot: Map<Source, Long> = emptyMap(),
    val period: SchoolDataPeriod = SchoolDataPeriod.current(),
    val operationID: UUID = UUID.randomUUID(),
    /** Set only for the isolated part of a pipeline job. */
    val pipelineTicket: FilePipeline.Ticket? = null,
) {
    private val lock = ReentrantLock()
    private val cancellationTargets = mutableListOf<FilePipeline.Ticket>()
    private var cancelled = false
    private val skipped = mutableSetOf<Source>()
    private val acquiredProviders = mutableSetOf<Source>()

    val usedPipeline: Boolean get() = lock.withLock { cancellationTargets.isNotEmpty() }
    val pipelineSources: Set<Source> get() = lock.withLock { cancellationTargets.map { it.source }.toSet() }
    val acquiredProviderSources: Set<Source> get() = lock.withLock { acquiredProviders.toSet() }

    /** Set by the opening operation on the owner queue, read when it finishes. */
    internal var deferredUpgrades: Set<Source>? = null
        private set
    internal var attemptedUpgrades: Set<Source> = emptySet()
        private set

    internal fun upgradeStored(
        outdated: Set<Source>, diagnostics: FileRefreshDiagnostics, upgrade: (Source) -> Unit,
    ) {
        val waiting = mutableSetOf<Source>()
        deferredUpgrades = waiting
        attemptedUpgrades = outdated
        SelectedFileRefresher.refresh(outdated.toList(), diagnostics, ::check) { source ->
            try {
                upgrade(source)
            } catch (error: FilePipeline.Failure) {
                if (error !== FilePipeline.Failure.recovering) throw error
                waiting += source
            }
        }
    }

    fun registerCancellationTarget(target: FilePipeline.Ticket) {
        val stop = lock.withLock {
            cancellationTargets += target
            cancelled
        }
        if (stop) target.cancel()
    }

    /** The user stopped this operation's check of these files; other requests for them go on. */
    fun skip(sources: Set<Source>) {
        lock.withLock { skipped += sources }
    }

    fun isSkipped(source: Source): Boolean = lock.withLock { source in skipped }

    fun recordProviderAcquisition(source: Source) {
        pipelineTicket?.acquired()
        lock.withLock { acquiredProviders += source }
    }

    fun cancel() {
        val targets = lock.withLock {
            cancelled = true
            cancellationTargets.toList()
        }
        pipelineTicket?.cancel()
        targets.forEach { it.cancel() }
    }

    fun check() {
        pipelineTicket?.check()
        if (lock.withLock { cancelled }) throw MaterialError(MaterialError.Code.cancelled)
    }

    /** What ends the provider's blocking call; null when the call has returned. */
    fun attach(abort: (() -> Unit)?) {
        pipelineTicket?.onAbort(abort)
        if (abort != null && lock.withLock { cancelled }) abort()
    }

    /** Copies what the provider sends, reporting progress to the running job. */
    fun read(input: InputStream, to: File, workbook: Boolean): MaterialFileReader.Receipt {
        pipelineTicket?.enter(FilePipeline.Stage.acquiring)
        return MaterialFileReader.copy(
            input, to, workbook, ::check,
            progress = { pipelineTicket?.progress() },
            digesting = { pipelineTicket?.enter(FilePipeline.Stage.checkingDigest) },
        )
    }
}

/** Confirms, after saving, which version of the original was read. */
fun interface ReadReceipt {
    fun acknowledge()

    companion object {
        val unobserved = ReadReceipt {}
    }
}

data class SelectedFileCopy(
    val name: String,
    val count: Int,
    val digest: String,
    val modifiedAt: Instant?,
    val receipt: ReadReceipt = ReadReceipt.unobserved,
)

/** Access to the documents the user selected. Every call may block and throws [MaterialError]. */
interface SelectedFileProviding {
    fun copy(url: String, to: File, source: Source?, workbook: Boolean, control: AcquisitionControl): SelectedFileCopy

    /** Makes the permission last over restarts. Called after the file was read once. */
    fun grant(url: String, name: String): SourceGrant

    fun persistedGrants(): Set<String>
    fun releaseGrant(url: String)
    fun takeGrant(url: String)

    /** Retention and routine cleanup share the same permissions. A new pick can arrive during any provider call. */
    fun releaseGrants(used: () -> Set<String>): Unit = synchronized(this) {
        val unused = persistedGrants() - used()
        if (unused.isEmpty()) return@synchronized
        for (url in unused) {
            if (url in used()) continue
            runCatching { releaseGrant(url) }
            // The picker may have taken this permission while release was already in flight.
            if (url in used()) takeGrant(url)
        }
        if ((persistedGrants() - used()).isNotEmpty()) throw IOException("Could not release document permissions")
    }
}

/** Reads the document and gives provider failures one meaning, unless the user stopped the work. */
internal fun AcquisitionControl.copyProviderFile(url: String, to: File, source: Source, fileExtension: String): SelectedFileCopy {
    pipelineTicket?.attemptedAcquisition = true
    pipelineTicket?.enter(FilePipeline.Stage.access)
    check()
    val copy = try {
        provider.copy(url, to, source, workbook = fileExtension == MaterialKind.changes.fileExtension, control = this)
    } catch (error: Exception) {
        check()
        throw error as? MaterialError ?: MaterialError(MaterialError.Code.providerReadFailed, error)
    }
    check()
    if (!copy.name.substringAfterLast('.', "").equals(fileExtension, ignoreCase = true)) {
        throw MaterialError(MaterialError.Code.invalidFile)
    }
    return copy
}
