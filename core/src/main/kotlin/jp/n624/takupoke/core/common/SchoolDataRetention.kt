package jp.n624.takupoke.core.common

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import jp.n624.takupoke.core.l10n.tr
import kotlinx.serialization.json.Json

/**
 * Deletes the school data of an earlier half year. The marker is committed only after all deletions
 * succeed; public events and settings live elsewhere.
 */
class SchoolDataRetention(private val root: File, private val releaseGrants: () -> Unit = {}) {
    private val marker = File(root, "school-data-period.json")
    private val proof = File(root, "school-data-period-proof.json")
    private val unverified = File(root, "SchoolDataUnverifiedPeriod")
    private val pendingArchive = File(unverified, "pending")

    sealed class Failure(private val key: String) : IOException(key) {
        val errorDescription: String get() = tr(key)

        class InvalidMarker : Failure("保存期間の管理情報が破損しています。学校データの利用を停止しています。")
        class UnreadableMarker : Failure("保存期間の管理情報を読み込めませんでした。端末のロック状態と保存先を確認して再試行してください。")
        class Cleanup : Failure("保存データを削除できませんでした。古いデータの利用を停止しています。")
        class MarkerWrite : Failure("保存期間の管理情報を保存できませんでした。学校データの利用を停止しています。")
        class Recovery : Failure("保存期間の管理情報を隔離できませんでした。保存データは利用せず、復旧を中止しました。")
    }

    val hasPrivateData: Boolean get() = privatePaths.any { File(root, it).exists() }

    fun installedPeriod(read: (File) -> ByteArray = File::readBytes): SchoolDataPeriod? = readPeriod(marker, read)

    private fun readPeriod(file: File, read: (File) -> ByteArray = File::readBytes): SchoolDataPeriod? {
        if (!Files.exists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null
        if (!Files.isRegularFile(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw Failure.UnreadableMarker()
        val bytes = try {
            read(file)
        } catch (_: IOException) {
            throw Failure.UnreadableMarker()
        }
        val period = try {
            Json.decodeFromString(SchoolDataPeriod.serializer(), bytes.decodeToString())
        } catch (_: IllegalArgumentException) {
            throw Failure.InvalidMarker()
        }
        if (period.schoolYear !in 1..9998 || period.half !in 1..2) throw Failure.InvalidMarker()
        return period
    }

    private fun proves(period: SchoolDataPeriod): Boolean = try {
        readPeriod(proof) == period
    } catch (_: Failure) {
        false
    }

    private fun encoded(period: SchoolDataPeriod) =
        Json.encodeToString(SchoolDataPeriod.serializer(), period).encodeToByteArray()

    fun saveProofForInstalledPeriod(period: SchoolDataPeriod) {
        if (installedPeriod() != period || proves(period)) return
        orThrow(Failure::MarkerWrite) { proof.writeAtomically(encoded(period)) }
    }

    /**
     * Rebuilds a damaged marker with the separately stored proof (returns true). Without a proof of the
     * current period, unverified files are set aside and a clean period starts.
     */
    fun restoreInvalidPeriod(period: SchoolDataPeriod, move: (File, File) -> Unit = ::moveFile): Boolean {
        val preserveCurrent = !pendingArchive.exists() && proves(period)
        val archive = if (preserveCurrent) File(unverified, UUID.randomUUID().toString()) else pendingArchive
        orThrow(Failure::Recovery) {
            Files.createDirectories(archive.toPath())
            if (marker.exists()) {
                val bytes = marker.readBytes()
                val snapshot = File(archive, marker.name)
                if (!snapshot.exists()) snapshot.writeAtomically(bytes)
                else if (!snapshot.readBytes().contentEquals(bytes)) throw Failure.Recovery()
            }
            if (!preserveCurrent) {
                privatePaths.map { File(root, it) }.filter(File::exists).forEach { move(it, File(archive, it.name)) }
                releaseGrants()
            }
            proof.writeAtomically(encoded(period))
            marker.writeAtomically(encoded(period))
            finalizeUnverifiedArchive()
        }
        return preserveCurrent
    }

    fun finalizeUnverifiedArchive() {
        if (!pendingArchive.exists()) return
        orThrow(Failure::Recovery) { moveFile(pendingArchive, File(unverified, UUID.randomUUID().toString())) }
    }

    fun replace(
        period: SchoolDataPeriod,
        remove: (File) -> Unit = ::removeFile,
        write: (ByteArray, File) -> Unit = { bytes, file -> file.writeAtomically(bytes) },
    ) {
        orThrow(Failure::Cleanup) {
            privatePaths.map { File(root, it) }.filter(File::exists).forEach(remove)
            val installed = try {
                installedPeriod()
            } catch (_: Failure) {
                null
            }
            if (installed != null && installed != period && unverified.exists()) remove(unverified)
            releaseGrants()
        }
        orThrow(Failure::MarkerWrite) {
            Files.createDirectories(root.toPath())
            proof.writeAtomically(encoded(period))
            write(encoded(period), marker)
        }
    }

    private inline fun orThrow(failure: () -> Failure, block: () -> Unit) = try {
        block()
    } catch (_: IOException) {
        throw failure()
    }

    companion object {
        /** Everything an area keeps below the root and that must not outlive the half year. */
        val privatePaths = listOf(
            "SchoolDocuments", "SchoolFileJobs", "SchoolMaterials", "SpecialSchedules", "NameMappings", "LinksAPI",
            "Syllabus", "ScheduleNotifications", "TimetableTimes", "SchoolCountdownProgress",
        )

        private fun moveFile(source: File, target: File) {
            Files.move(source.toPath(), target.toPath())
        }

        private fun removeFile(file: File) {
            if (!file.deleteRecursively()) throw IOException("Could not delete")
        }
    }
}
