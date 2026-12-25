package jp.n624.takupoke.android.pdf

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.io.File
import jp.n624.takupoke.android.shell.InlineWarning
import jp.n624.takupoke.android.shell.LoadingRow
import jp.n624.takupoke.android.shell.ScreenScaffold
import jp.n624.takupoke.core.l10n.tr
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Shows a saved PDF. The caller keeps the file in place until [dismiss]. [title] is a displayed text. */
@Composable
fun SavedPDFView(file: File, title: String, dismiss: () -> Unit) {
    ScreenScaffold(title, close = dismiss) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            val loaded by produceState<Result<SavedPDFPages>?>(null, file) {
                value = null
                var opened: Result<SavedPDFPages>? = null
                try {
                    withContext(Dispatchers.IO) { opened = runCatching { SavedPDFPages(file) } }
                    withContext(Dispatchers.Main.immediate) { value = opened }
                    awaitCancellation()
                } finally {
                    opened?.getOrNull()?.close()
                }
            }
            val result = loaded
            val pages = result?.getOrNull()
            when {
                result == null -> LoadingRow(tr("PDFを読み込み中⋯"))
                pages == null -> InlineWarning(tr("PDFを開けませんでした。元の画面に戻ってファイルを確認してください。"), Modifier.padding(16.dp))
                else -> PDFPages(pages)
            }
        }
    }
}

private const val maximumZoom = 5f

/** Where a zoom keeps the content in place: the fingers' position and the change of the scale. */
private class ZoomStep(val centre: Offset, val ratio: Float)

@Composable
private fun PDFPages(pages: SavedPDFPages) {
    var zoom by rememberSaveable { mutableFloatStateOf(1f) }
    val steps = remember { Channel<ZoomStep>(Channel.UNLIMITED) }
    val list = rememberLazyListState()
    val horizontal = rememberScrollState()

    fun zoomTo(value: Float, centre: Offset) {
        val next = value.coerceIn(1f, maximumZoom)
        if (next == zoom) return
        steps.trySend(ZoomStep(centre, next / zoom))
        zoom = next
    }
    LaunchedEffect(steps) {
        for (step in steps) {
            // The new width must be laid out before the content can scroll that far.
            withFrameNanos { }
            horizontal.scrollBy((horizontal.value + step.centre.x) * (step.ratio - 1))
            list.scrollBy((list.firstVisibleItemScrollOffset + step.centre.y) * (step.ratio - 1))
        }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .testTag("saved-pdf-document")
            .pointerInput(Unit) {
                // One finger scrolls. Two fingers zoom before the lists see the movement.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } > 1) {
                            zoomTo(zoom * event.calculateZoom(), event.calculateCentroid(useCurrent = false))
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { zoomTo(if (zoom > 1f) 1f else 2.5f, it) })
            },
    ) {
        val width = maxWidth * zoom
        Box(Modifier.fillMaxSize().horizontalScroll(horizontal)) {
            LazyColumn(Modifier.width(width).fillMaxHeight(), list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(pages.ratios.size) { index ->
                    PDFPage(pages, index, with(LocalDensity.current) { width.roundToPx() })
                }
            }
        }
    }
}

@Composable
private fun PDFPage(pages: SavedPDFPages, index: Int, width: Int) {
    var bitmap by remember(pages, index) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(pages, index, width) {
        // Keep the scaled image while a zoom is in progress.
        if (bitmap != null) delay(200)
        val rendered = pages.render(index, width)
        withContext(Dispatchers.Main.immediate) { bitmap = rendered ?: bitmap }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(pages.ratios[index])
            .background(Color.White)
            .semantics { contentDescription = tr("%lldページ目", index + 1) },
        contentAlignment = Alignment.Center,
    ) {
        bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds) }
    }
}

/** The system renderer allows one open page at a time and must not be closed during a rendering. */
private class SavedPDFPages(file: File) {
    private val mutex = Mutex()
    private val renderer: PdfRenderer
    private var closed = false

    /** Width divided by height of each page. */
    val ratios: List<Float>

    init {
        val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        renderer = try {
            PdfRenderer(descriptor)
        } catch (error: Exception) {
            descriptor.close()
            throw error
        }
        try {
            require(renderer.pageCount > 0)
            ratios = (0 until renderer.pageCount).map { index ->
                renderer.openPage(index).use { it.width.coerceAtLeast(1).toFloat() / it.height.coerceAtLeast(1) }
            }
        } catch (error: Exception) {
            renderer.close()
            throw error
        }
    }

    suspend fun render(index: Int, width: Int): Bitmap? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (closed) return@withLock null
            val height = width / ratios[index]
            val reduction = sqrt(maximumPixels / (width * height)).coerceAtMost(1f)
            val size = maxOf(1, (width * reduction).toInt()) to maxOf(1, (height * reduction).toInt())
            runCatching {
                Bitmap.createBitmap(size.first, size.second, Bitmap.Config.ARGB_8888).also { bitmap ->
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    renderer.openPage(index).use { it.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                }
            }.getOrNull()
        }
    }

    fun close() {
        // Waits for a running rendering on a background thread, never on the main thread.
        CoroutineScope(Dispatchers.IO).launch {
            mutex.withLock {
                closed = true
                renderer.close()
            }
        }
    }

    private companion object {
        const val maximumPixels = 12_000_000f
    }
}
