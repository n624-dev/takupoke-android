package jp.n624.takupoke.core.materials

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import jp.n624.takupoke.core.common.storageJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One document per selected file, and the files' private copies.
 *
 * - `<key>.json` is replaced atomically and is the commit point of that key.
 * - `files/` holds the copies; copies no document names are removed after a successful load.
 * - `damaged/` keeps what could not be read while the other keys stay usable. When nothing is readable, opening fails
 *   and nothing is changed.
 */
class SelectedFileStorage<Document : Any>(
    private val root: File,
    private val keys: List<String>,
    private val serializer: KSerializer<Document>,
    private val storedNames: (Document) -> Set<String>,
    private val isValid: (String, Document) -> Boolean,
    private val replace: (File, ByteArray) -> Unit = ::replaceAtomically,
    private val requiredNames: (Document) -> Set<String> = storedNames,
) {
    val files = File(root, "files")
    private val staging = File(root, "staging")
    private val damaged = File(root, "damaged")
    private val marker = File(root, "library.json")
    private val documents = mutableMapOf<String, Document>()

    val wasPartiallyRecovered: Boolean get() = damaged.isDirectory
    val saved: Map<String, Document> get() = documents

    private fun document(key: String) = File(root, "$key.json")

    init {
        try {
            open()
        } catch (error: IOException) {
            throw MaterialError(MaterialError.Code.invalidState, error)
        }
    }

    private fun open() {
        // Left by a process that ended while saving.
        root.listFiles().orEmpty().filter { it.isFile && it.extension == "tmp" }.forEach { it.delete() }
        val existing = keys.filter { document(it).exists() }
        if (marker.exists()) {
            if (marker.readText() != MARKER) throw MaterialError(MaterialError.Code.invalidState)
        } else if (existing.isNotEmpty() || !files.list().isNullOrEmpty()) {
            // Copies without their documents are not assumed disposable.
            throw MaterialError(MaterialError.Code.invalidState)
        }
        val unreadable = mutableListOf<String>()
        for (key in existing) {
            val value = load(key)
            if (value == null) unreadable += key else documents[key] = value
        }
        if (unreadable.isNotEmpty() && documents.isEmpty()) throw MaterialError(MaterialError.Code.invalidState)
        for (directory in listOf(files, staging)) {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("The storage directory could not be created.")
        }
        if (!marker.exists()) replace(marker, MARKER.encodeToByteArray())
        if (unreadable.isNotEmpty()) preserve(unreadable)
        removeUnreferencedFiles()
    }

    private fun load(key: String): Document? {
        val file = document(key)
        if (file.length() > MAXIMUM_DOCUMENT_BYTES) return null
        val bytes = file.readBytes()
        val value = try {
            storageJson.decodeFromString(serializer, bytes.decodeToString())
        } catch (_: IllegalArgumentException) {
            return null
        }
        return value.takeIf { isValid(key, it) && requiredNames(it).all { name -> File(files, name).isFile } }
    }

    /** The documents move last, so an interrupted move is repeated at the next opening. */
    private fun preserve(unreadable: List<String>) {
        val kept = File(damaged, "files")
        if (!kept.isDirectory && !kept.mkdirs()) throw IOException("The storage directory could not be created.")
        val used = usedNames()
        files.listFiles().orEmpty().filter { it.name !in used }
            .forEach { Files.move(it.toPath(), File(kept, it.name).toPath(), REPLACE_EXISTING) }
        unreadable.forEach { Files.move(document(it).toPath(), File(damaged, "$it.json").toPath(), REPLACE_EXISTING) }
    }

    fun save(key: String, value: Document?) {
        if (value == null) {
            Files.deleteIfExists(document(key).toPath())
            documents.remove(key)
            return
        }
        val bytes = storageJson.encodeToString(serializer, value).encodeToByteArray()
        if (bytes.size > MAXIMUM_DOCUMENT_BYTES) throw MaterialError(MaterialError.Code.invalidState)
        replace(document(key), bytes)
        documents[key] = value
    }

    /** Also deletes what [preserve] kept for this key, as far as it can be told apart from the other keys' files. */
    fun forgetDamaged(key: String) {
        val document = File(damaged, "$key.json")
        val names = damagedNames(document) ?: return
        val others = damaged.listFiles().orEmpty().filter { it.isFile && it != document }.map(::damagedNames)
        if (null in others) return
        val retained = others.filterNotNull().flatten().toSet()
        (names - retained).forEach { SavedPDFLease.retire(File(damaged, "files/$it")) }
        Files.deleteIfExists(document.toPath())
        if (others.isEmpty()) damaged.deleteRecursively()
    }

    private fun damagedNames(file: File): Set<String>? {
        if (!file.isFile || file.length() > MAXIMUM_DOCUMENT_BYTES) return null
        val element = runCatching { storageJson.parseToJsonElement(file.readText()) }.getOrNull() ?: return null
        val names = mutableSetOf<String>()
        fun visit(value: JsonElement, key: String?) {
            when (value) {
                is JsonObject -> value.forEach { (name, child) -> visit(child, name) }
                is JsonArray -> value.forEach { visit(it, null) }
                is JsonPrimitive -> if (key != null && key.endsWith("toredName") && isStoredName(value.content)) names += value.content
            }
        }
        visit(element, null)
        return names.takeIf { it.isNotEmpty() }
    }

    fun newStagingURL(): File = File(staging, UUID.randomUUID().toString())
    fun isStaged(file: File): Boolean = file.absoluteFile.parentFile == staging.absoluteFile

    fun discardStaging(file: File) {
        if (isStaged(file)) file.delete()
    }

    fun moveIntoFiles(file: File, name: String): File {
        val destination = File(files, name)
        Files.move(file.toPath(), destination.toPath(), ATOMIC_MOVE)
        return destination
    }

    fun usedNames(): Set<String> = documents.values.flatMap(storedNames).toSet()

    /** Copies shown in a PDF viewer are deleted when it closes. */
    fun retire(names: Set<String>) {
        (names - usedNames()).forEach { name -> runCatching { SavedPDFLease.retire(File(files, name)) } }
    }

    fun removeUnreferencedFiles() {
        staging.listFiles().orEmpty().forEach { it.delete() }
        val used = usedNames()
        files.listFiles().orEmpty().filter { it.name !in used }.forEach(SavedPDFLease::retire)
    }

    companion object {
        private const val MARKER = "{\"schemaVersion\":1}"
        private const val MAXIMUM_DOCUMENT_BYTES = 64L * 1024 * 1024

        fun newStoredName(fileExtension: String): String = "${UUID.randomUUID()}.$fileExtension"

        fun isStoredName(name: String, fileExtension: String? = null): Boolean {
            val id = name.substringBeforeLast('.', "")
            val valid = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
            return valid && (fileExtension == null || name == "$id.$fileExtension") && '/' !in name
        }

        fun replaceAtomically(file: File, bytes: ByteArray) {
            val temporary = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(temporary).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                temporary.delete()
            }
        }
    }
}
