package cooking.zap.app.ui.screen

import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileGalleryTileTest {
    private val video = "https://media.example/clip.mp4"
    private val poster = "https://media.example/poster.jpg"

    private fun tile(kind: Int, vararg imeta: String) =
        profileGalleryTile(NostrEvent("id", "pk", 1, kind, listOf(listOf("imeta") + imeta), "", "sig"))

    @Test fun `a video post says it is a video and prefers the uploader's picture`() {
        for (kind in listOf(21, 22)) {
            assertEquals(ProfileGalleryTile(poster, true), tile(kind, "url $video", "m video/mp4", "image $poster"))
            assertEquals(ProfileGalleryTile(video, true), tile(kind, "url $video", "m video/mp4"))
        }
    }

    @Test fun `a picture post shows its picture`() {
        assertEquals(ProfileGalleryTile(poster, false), tile(20, "url $poster", "m image/jpeg"))
    }
}
