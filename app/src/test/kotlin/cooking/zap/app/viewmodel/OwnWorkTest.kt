package cooking.zap.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Issue #350: work of one test that ended after the main thread was put back failed a later test. */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnWorkTest {
    private class Screen : ViewModel()

    /** Like a request that is under way: closing the screen doesn't stop it, and it ends on the main thread. */
    private fun Screen.request(answer: CountDownLatch): CountDownLatch {
        val asked = CountDownLatch(1)
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                asked.countDown()
                answer.await(20, TimeUnit.SECONDS)
            }
        }
        return asked
    }

    @Test fun `a request that ends late has ended before the main thread is put back`() {
        Dispatchers.setMain(Dispatchers.Default)
        val ownWork = OwnWork(this)
        val screen = ownWork.of(Screen())
        val answer = CountDownLatch(1)
        assertTrue(screen.request(answer).await(10, TimeUnit.SECONDS))
        val late = Thread { Thread.sleep(300); answer.countDown() }.apply { start() }

        ownWork.endThenResetMain()
        val answered = answer.count == 0L
        late.join()
        Thread.sleep(200) // without the wait, the request ends now, with no main thread

        assertTrue("didn't wait for the request", answered)
        runTest { } // reports what earlier work left behind
    }

    @Test fun `a request that doesn't end fails its own test and names it`() {
        Dispatchers.setMain(Dispatchers.Default)
        val ownWork = OwnWork(this)
        val screen = ownWork.of(Screen())
        val answer = CountDownLatch(1)
        assertTrue(screen.request(answer).await(10, TimeUnit.SECONDS))

        val error = assertThrows(AssertionError::class.java) { ownWork.endThenResetMain(limitMs = 200) }
        // This one is ended by hand, on a main thread, so that nothing is left behind here either.
        Dispatchers.setMain(Dispatchers.Default)
        ownWork.of(screen)
        answer.countDown()
        ownWork.endThenResetMain()

        val message = error.message!!
        assertTrue(message, message.startsWith("OwnWorkTest: still at work 200 ms after the test ended: Screen ["))
        assertEquals(message, 1, Regex("Coroutine").findAll(message).count())
    }
}
