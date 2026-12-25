package jp.n624.takupoke.core.mapping

import jp.n624.takupoke.core.common.DocumentStore
import jp.n624.takupoke.core.common.InstantSerializer
import jp.n624.takupoke.core.common.read
import jp.n624.takupoke.core.common.write
import kotlinx.serialization.Serializable
import java.time.Instant

/** Each observation belongs to the exact installation inspected by the request. */
@Serializable
data class DistributedRevisionConfirmation(
    val installation: Installation,
    val lastSuccess: Observation? = null,
    @Serializable(with = InstantSerializer::class) val lastAttemptAt: Instant,
    val outcome: Outcome,
) {
    @Serializable
    data class Installation(
        val revision: String? = null,
        @Serializable(with = InstantSerializer::class) val acquiredAt: Instant,
    )

    @Serializable
    data class Observation(
        val revision: String,
        @Serializable(with = InstantSerializer::class) val checkedAt: Instant,
    )

    enum class Outcome { unchanged, updateAvailable, adopted, failed }

    val hasNewerRevision: Boolean get() = lastSuccess != null && lastSuccess.revision != installation.revision

    private val isValid: Boolean
        get() {
            val revisions = listOfNotNull(installation.revision, lastSuccess?.revision)
            if (!revisions.all(MappingRevisionResult::isValidRevision)) return false
            return when (outcome) {
                Outcome.unchanged -> lastSuccess != null && lastSuccess.revision == installation.revision
                Outcome.updateAvailable -> hasNewerRevision
                Outcome.adopted -> installation.revision != null && lastSuccess == null
                Outcome.failed -> true
            }
        }

    /** An invalid record is not stored. A write error is ignored: the record only describes the last check. */
    fun save(documents: DocumentStore, key: String) {
        if (isValid) runCatching { documents.write(key, serializer(), this) }
    }

    companion object {
        fun checked(installation: Installation, result: MappingRevisionResult, at: Instant): DistributedRevisionConfirmation =
            when (result) {
                is MappingRevisionResult.Unchanged -> DistributedRevisionConfirmation(
                    installation, installation.revision?.let { Observation(it, at) }, at, Outcome.unchanged,
                )
                is MappingRevisionResult.Available ->
                    DistributedRevisionConfirmation(installation, Observation(result.revision, at), at, Outcome.updateAvailable)
            }

        fun adopted(installation: Installation, at: Instant): DistributedRevisionConfirmation =
            DistributedRevisionConfirmation(installation, null, at, Outcome.adopted)

        fun failed(
            installation: Installation,
            previous: DistributedRevisionConfirmation?,
            at: Instant,
        ): DistributedRevisionConfirmation {
            val lastSuccess = previous?.takeIf { it.installation == installation }?.lastSuccess
            return DistributedRevisionConfirmation(installation, lastSuccess, at, Outcome.failed)
        }

        fun load(documents: DocumentStore, key: String, installation: Installation): DistributedRevisionConfirmation? =
            runCatching { documents.read(key, serializer()) }.getOrNull()
                ?.takeIf { it.installation == installation && it.isValid }
    }
}
