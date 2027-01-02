package cooking.zap.app.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPreviewRequestTest {

    /** Sites look for "bot" in the name to send the preview of the link itself. */
    @Test
    fun `a link's page is asked for as a bot`() {
        val request = linkPreviewRequest("https://example.com/with/npub1")
        val agent = request.header("User-Agent").orEmpty()
        assertEquals("https://example.com/with/npub1", request.url.toString())
        assertTrue(agent, agent.contains("ZapCookingBot/"))
    }
}
