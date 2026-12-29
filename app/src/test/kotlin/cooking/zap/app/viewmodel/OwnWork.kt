package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What a test that replaces the main thread has started, so that all of it has ended before the main
 * thread is put back. Cancelling isn't enough: a request that is under way still ends on the main
 * thread, a moment later. If that is gone by then, the error shows up in whichever test runs next
 * (issue #350).
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class OwnWork(private val test: Any) {
    private val started = CopyOnWriteArrayList<Pair<String, CoroutineScope>>()

    fun <T : ViewModel> of(screen: T): T = screen.also { started += it.javaClass.simpleName to it.viewModelScope }

    fun of(name: String, scope: CoroutineScope) { started += name to scope }

    /** Stops everything, before the test closes its servers. */
    fun cancel() = started.forEach { (_, scope) -> scope.cancel() }

    /**
     * Stops everything, waits until it has ended and puts the main thread back. Work that hasn't
     * ended after [limitMs] fails the test it belongs to. Close servers and give held answers first.
     */
    fun endThenResetMain(limitMs: Long = 5_000) {
        try {
            val jobs = started.map { (name, scope) -> name to scope.coroutineContext.job }
            cancel()
            val ended = runBlocking { withTimeoutOrNull(limitMs) { jobs.forEach { (_, job) -> job.join() } } }
            if (ended == null) {
                val left = jobs.filterNot { it.second.isCompleted }.joinToString { (name, job) -> "$name ${running(job)}" }
                throw AssertionError("${test.javaClass.simpleName}: still at work $limitMs ms after the test ended: $left")
            }
        } finally {
            started.clear()
            Dispatchers.resetMain()
        }
    }

    private fun running(job: Job): List<Job> =
        job.children.toList().flatMap { child -> running(child).ifEmpty { listOf(child) } }
}
