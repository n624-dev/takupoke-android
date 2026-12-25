package jp.n624.takupoke.android.pdf

import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageTree
import java.io.File
import java.io.IOException
import jp.n624.takupoke.core.materials.MaterialKind
import jp.n624.takupoke.core.materials.MaterialPDFReader
import jp.n624.takupoke.core.pdf.PDF239DisplayTransform
import jp.n624.takupoke.core.pdf.PDFDiagnosticRecorder
import jp.n624.takupoke.core.pdf.PDFDiagnosticSnapshot.Step
import jp.n624.takupoke.core.pdf.PDFPageLayout
import jp.n624.takupoke.core.pdf.PDFParseError
import jp.n624.takupoke.core.pdf.PDFParseError.Branch
import jp.n624.takupoke.core.pdf.PDFParseError.Code
import jp.n624.takupoke.core.pdf.PDFParseError.Stage

/**
 * Reads the characters and rules of a saved PDF with PDFBox. Scripts, links, embedded files and
 * actions of a PDF are never executed.
 */
object PDFKitReader : MaterialPDFReader {
    private const val maximumBytes = 50L * 1024 * 1024
    private const val maximumMemory = 64L * 1024 * 1024

    override fun read(file: File, kind: MaterialKind, check: () -> Unit): List<PDFPageLayout> {
        if (kind != MaterialKind.timetable) return readSpecial(file, check)
        val recorder = PDFDiagnosticRecorder()
        try {
            return Reading(file, timetable = true, forRecovery = false, recorder, check).pages()
        } catch (error: PDFParseError) {
            throw recorder.attaching(error)
        }
    }

    /** Exam and return schedules contain marked content and clipping, which a timetable must not. */
    override fun readSpecial(file: File, check: () -> Unit): List<PDFPageLayout> =
        Reading(file, timetable = false, forRecovery = false, null, check).pages()

    /**
     * Also proves that text and rules are visible on what is painted beneath them, that nothing
     * covers them and that they lie on the page. Drawn spaces are kept.
     */
    fun readForRecovery(file: File, timetable: Boolean, check: () -> Unit): List<PDFPageLayout> =
        Reading(file, timetable, forRecovery = true, null, check).pages()

    private class Reading(
        private val file: File,
        private val timetable: Boolean,
        private val forRecovery: Boolean,
        private val diagnostics: PDFDiagnosticRecorder?,
        check: () -> Unit,
    ) {
        /** What [check] threw. It must reach the caller unchanged, whatever its type is. */
        private var stopped: Throwable? = null
        private val check = {
            try {
                check()
            } catch (error: Throwable) {
                stopped = error
                throw error
            }
        }

        fun pages(): List<PDFPageLayout> {
            check()
            val size = file.length()
            diagnostics?.record(Step.file, values = listOf(size.toDouble()))
            if (size !in 1..maximumBytes) throw PDFParseError(Code.unreadable, branch = Branch.b422)
            return protect(Branch.b421) { PDDocument.load(file, MemoryUsageSetting.setupMainMemoryOnly(maximumMemory)) }.use { document ->
                val count = protect(Branch.b421) { document.numberOfPages }
                diagnostics?.record(Step.document, values = listOf(count.toDouble()))
                if (count !in 1..12) throw PDFParseError(Code.unreadable, branch = Branch.b421)
                val pages = (0 until count).map { page(document, it) }
                diagnostics?.record(Step.readComplete, values = listOf(count.toDouble()))
                pages
            }
        }

        private fun page(document: PDDocument, index: Int): PDFPageLayout {
            check()
            diagnostics?.record(Step.page, page = index + 1)
            try {
                val layout = protect(Branch.b420) {
                    val page = document.getPage(index)
                    PDFPageScanner(document, page, transform(page), timetable, forRecovery, check).read()
                }
                val counts = listOf(layout.glyphs.size, layout.lines.size, layout.arrows.orEmpty().size)
                diagnostics?.record(Step.pageComplete, page = index + 1, values = counts.map { it.toDouble() })
                return layout
            } catch (error: PDFParseError) {
                if (error === stopped) throw error
                throw error.copy(page = index + 1)
            }
        }

        private fun transform(page: PDPage): PDF239DisplayTransform {
            // PDPage.getRotation silently ignores angles that are no multiple of 90.
            val angle = (PDPageTree.getInheritableAttribute(page.cosObject, COSName.ROTATE) as? COSNumber)?.intValue() ?: 0
            val rotation = Math.floorMod(angle, 360)
            if (rotation % 90 != 0) throw PDFParseError(Code.unsupported, stage = Stage.pageRotation, branch = Branch.b419)
            val media = page.mediaBox
            return PDF239DisplayTransform(
                media.lowerLeftX.toDouble(), media.lowerLeftY.toDouble(), media.width.toDouble(), media.height.toDouble(), rotation,
            )
        }

        /** PDFBox reports a damaged file with many exception types. */
        private fun <T> protect(branch: Branch, action: () -> T): T {
            try {
                return action()
            } catch (error: PDFParseError) {
                throw error
            } catch (_: IOException) {
                throw stopped ?: PDFParseError(Code.unreadable, branch = branch)
            } catch (_: RuntimeException) {
                throw stopped ?: PDFParseError(Code.unreadable, branch = branch)
            } catch (_: StackOverflowError) {
                throw PDFParseError(Code.unreadable, branch = branch)
            }
        }
    }
}
