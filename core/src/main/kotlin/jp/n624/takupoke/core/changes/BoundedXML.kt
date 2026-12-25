package jp.n624.takupoke.core.changes

import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import javax.xml.parsers.SAXParserFactory
import jp.n624.takupoke.core.changes.ChangeParseError.Code
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** An attribute with a prefix has the key `{namespace}name`. */
class XMLNode(val name: String, val namespace: String, val attributes: Map<String, String>) {
    internal val allChildren = mutableListOf<XMLNode>()
    internal val content = StringBuilder()
    internal var contentBytes = 0

    val text: String get() = content.toString()

    /** Elements of another namespace are extensions and never part of the table. */
    val children: List<XMLNode> get() = allChildren.filter { it.namespace == namespace }

    fun child(name: String): XMLNode? = allChildren.firstOrNull { it.name == name && it.namespace == namespace }
}

/** Reads a small XML document into memory, without document types or entity declarations. */
class BoundedXML private constructor(private val check: () -> Unit, private val retainFormulaText: Boolean) : DefaultHandler() {
    private val stack = ArrayDeque<XMLNode>()
    private var root: XMLNode? = null
    private var count = 0

    override fun startElement(uri: String?, localName: String, qName: String?, attributes: Attributes) {
        check()
        count += 1
        if (count > MAXIMUM_ELEMENTS || stack.size >= MAXIMUM_DEPTH) throw ChangeParseError(Code.limit)
        val named = (0 until attributes.length).associate { index ->
            val namespace = attributes.getURI(index).orEmpty()
            val name = attributes.getLocalName(index).orEmpty().ifEmpty { attributes.getQName(index) }
            (if (namespace.isEmpty()) name else "{$namespace}$name") to attributes.getValue(index)
        }
        val node = XMLNode(localName, uri.orEmpty(), named)
        val parent = stack.lastOrNull()
        if (parent == null) {
            root = node
        } else {
            // Taking the first of two such elements would be a guess.
            if (node.namespace == parent.namespace && node.name in singletons && parent.child(node.name) != null) {
                throw ChangeParseError(Code.invalidXML)
            }
            parent.allChildren.add(node)
        }
        stack.addLast(node)
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        stack.removeLast()
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        val node = stack.lastOrNull() ?: return
        val isFormula = node.name == "f"
        if (node.name != "t" && node.name != "v" && !(isFormula && retainFormulaText)) return
        val text = String(ch, start, length)
        node.contentBytes += text.utf8Size
        if (node.contentBytes > (if (isFormula) MAXIMUM_FORMULA_BYTES else ChangeNormalizer.maximumCellBytes)) {
            throw ChangeParseError(Code.limit)
        }
        node.content.append(text)
    }

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw ChangeParseError(Code.unsupported)

    companion object {
        private const val MAXIMUM_ELEMENTS = 200_000
        private const val MAXIMUM_DEPTH = 64
        private const val MAXIMUM_FORMULA_BYTES = 32_768
        private val singletons = setOf("workbookPr", "sheets", "sheetData", "v", "is", "f", "mergeCells")

        fun parse(
            data: ByteArray,
            root: String,
            namespace: String,
            retainFormulaText: Boolean = false,
            check: () -> Unit,
        ): XMLNode {
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString().removePrefix("\uFEFF")
            } catch (_: CharacterCodingException) {
                throw ChangeParseError(Code.unsupported)
            }
            // Refuse declarations before parsing, so that no entity is ever expanded.
            if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) {
                throw ChangeParseError(Code.unsupported)
            }
            val handler = BoundedXML(check, retainFormulaText)
            try {
                val factory = SAXParserFactory.newInstance().apply { isNamespaceAware = true }
                factory.newSAXParser().parse(InputSource(StringReader(text)), handler)
            } catch (_: SAXException) {
                throw ChangeParseError(Code.invalidXML)
            } catch (_: IOException) {
                throw ChangeParseError(Code.invalidXML)
            }
            val node = handler.root
            if (node == null || node.name != root || node.namespace != namespace || handler.stack.isNotEmpty()) {
                throw ChangeParseError(Code.invalidXML)
            }
            return node
        }
    }
}
