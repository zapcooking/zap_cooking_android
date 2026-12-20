package cooking.zap.app.ui.component

import cooking.zap.app.relay.DownloadTooLargeException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class ThumbnailOutcomeTest {
    private val notThere = IOException("HTTP 404")
    private val tooLarge = DownloadTooLargeException(32)

    /** What is on screen once the retries are over, and how many times the file was asked for. */
    private fun settle(error: Throwable, isVideo: Boolean): Pair<ThumbnailOutcome, Int> {
        var attempt = 0
        while (true) {
            val outcome = thumbnailOutcome(error, isVideo, attempt, maxAttempts = 3)
            if (outcome != ThumbnailOutcome.RETRY) return outcome to attempt + 1
            attempt++
        }
    }

    @Test fun `an uploaded video over the limit becomes a plain tile after one try`() {
        assertEquals(ThumbnailOutcome.PLAIN to 1, settle(tooLarge, isVideo = true))
        assertEquals(ThumbnailOutcome.PLAIN to 1, settle(IOException("wrapped", tooLarge), isVideo = true))
    }

    @Test fun `a video that fails for another reason is retried, then a plain tile`() {
        assertEquals(ThumbnailOutcome.PLAIN to 4, settle(notThere, isVideo = true))
    }

    @Test fun `a picture that fails is retried, then shows the error`() {
        assertEquals(ThumbnailOutcome.FAILED to 4, settle(notThere, isVideo = false))
    }

    @Test fun `a picture over the limit shows the error after one try`() {
        assertEquals(ThumbnailOutcome.FAILED to 1, settle(tooLarge, isVideo = false))
    }
}
