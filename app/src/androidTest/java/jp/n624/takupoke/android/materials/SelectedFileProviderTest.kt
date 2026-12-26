package jp.n624.takupoke.android.materials

import android.os.ParcelFileDescriptor
import java.io.File
import jp.n624.takupoke.android.testing.TestData
import jp.n624.takupoke.android.testing.waitUntil
import jp.n624.takupoke.core.common.SchoolDataPeriod
import jp.n624.takupoke.core.materials.AcquisitionControl
import jp.n624.takupoke.core.materials.FilePipeline
import jp.n624.takupoke.core.materials.FileRefreshDiagnostics.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.fail
import org.junit.Test

class SelectedFileProviderTest {
    @Test fun stalledPipeReleasesTheSourceWhileTheWriterIsStillOpen() = TestData().use { test ->
        val pipeline = FilePipeline(FilePipeline.Limits(idle = 0.3, retries = 0))
        val (reader, writer) = ParcelFileDescriptor.createPipe()
        val staged = File(test.context.cacheDir, "partial.pdf")
        val source = Source.timetable
        ParcelFileDescriptor.AutoCloseOutputStream(writer).use { output ->
            output.write("%PDF-1.4".encodeToByteArray())
            try {
                pipeline.run(
                    source, FilePipeline.Reason.selection, SchoolDataPeriod.current(), {},
                    work = { ticket ->
                        val control = AcquisitionControl(test.data.files.provider, pipelineTicket = ticket)
                        reader.copyTo(staged, false, control)
                    },
                    cleanup = {},
                ) { _, _ -> fail("A stalled read must not commit") }
                fail("Expected the idle timeout")
            } catch (error: FilePipeline.Failure) {
                assertSame(FilePipeline.Failure.timedOut, error)
            }
            waitUntil("the reader exits", seconds = 5) { !pipeline.isRecovering(source) }
            assertEquals(8L, staged.length())
            pipeline.run(source, FilePipeline.Reason.selection, SchoolDataPeriod.current(), {}, work = {}, cleanup = {}) { _, _ -> }
            assertEquals(FilePipeline.Stage.succeeded, pipeline.snapshot[source]?.stage)
        }
    }
}
