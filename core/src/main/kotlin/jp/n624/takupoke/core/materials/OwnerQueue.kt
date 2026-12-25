package jp.n624.takupoke.core.materials

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Runs the work on one saved library in order, on its own thread. */
class OwnerQueue(name: String) {
    private val executor = ScheduledThreadPoolExecutor(1) { task -> Thread(task, name).apply { isDaemon = true } }

    fun async(work: () -> Unit) {
        executor.execute(work)
    }

    fun asyncAfter(seconds: Double, work: () -> Unit) {
        executor.schedule(work, (seconds * 1000).toLong(), TimeUnit.MILLISECONDS)
    }
}

/** For blocking calls that must not hold an [OwnerQueue], such as a file provider that never answers. */
internal object BackgroundWork {
    private val threads: ExecutorService = Executors.newCachedThreadPool { task ->
        Thread(task, "takupoke-file-work").apply { isDaemon = true }
    }
    private val timers = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "takupoke-file-timers").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    /** The work is a call to a file provider or its cancellation; its failure must not end the app. */
    fun async(work: () -> Unit) {
        threads.execute { runCatching(work) }
    }

    fun repeating(afterSeconds: Double, everySeconds: Double, work: () -> Unit): Future<*> =
        timers.scheduleWithFixedDelay(
            work, (afterSeconds * 1000).toLong(), (everySeconds * 1000).toLong(), TimeUnit.MILLISECONDS,
        )
}
