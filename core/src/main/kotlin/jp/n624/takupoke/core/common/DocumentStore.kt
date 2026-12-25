package jp.n624.takupoke.core.common

import kotlinx.serialization.KSerializer

/**
 * Small saved values of one retention class, by key. Every area uses keys starting with its own name
 * (`links/saved`). Calls block: use them off the main thread. Failures throw and change nothing.
 */
interface DocumentStore {
    fun read(key: String): ByteArray?
    fun write(key: String, value: ByteArray)
    fun remove(key: String)
    fun keys(prefix: String): List<String>

    /** All writes in [block] are kept together, or none when it throws. A failed inner transaction fails the outer one. */
    fun <T> transaction(block: () -> T): T

    fun removeAll(prefix: String) = transaction { keys(prefix).forEach(::remove) }
}

fun <T> DocumentStore.read(key: String, serializer: KSerializer<T>): T? =
    read(key)?.let { storageJson.decodeFromString(serializer, it.decodeToString()) }

fun <T> DocumentStore.write(key: String, serializer: KSerializer<T>, value: T) =
    write(key, storageJson.encodeToString(serializer, value).encodeToByteArray())

/** For tests. */
class MemoryDocumentStore : DocumentStore {
    private var values = sortedMapOf<String, ByteArray>()
    private var depth = 0
    private var nestedFailure = false

    /** Tests can make a write fail. */
    var beforeWrite: (String) -> Unit = {}

    @Synchronized override fun read(key: String): ByteArray? = values[key]?.copyOf()

    @Synchronized override fun write(key: String, value: ByteArray) {
        beforeWrite(key)
        values[key] = value.copyOf()
    }

    @Synchronized override fun remove(key: String) {
        values.remove(key)
    }

    @Synchronized override fun keys(prefix: String): List<String> = values.keys.filter { it.startsWith(prefix) }

    @Synchronized override fun <T> transaction(block: () -> T): T {
        val before = values.toSortedMap()
        if (depth++ == 0) nestedFailure = false
        try {
            return block().also { check(!nestedFailure) { "A nested transaction failed" } }
        } catch (error: Throwable) {
            nestedFailure = true
            values = before
            throw error
        } finally {
            depth--
        }
    }
}
