package cooking.zap.app.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplashPhotoUrlsTest {
    private val video = "https://blossom.example/7eba0d1b.mp4"
    private val photo = "https://blossom.example/aa11.jpg"
    private val noExtension = "https://blossom.example/aa11"

    private fun imeta(vararg fields: String) = listOf("imeta") + fields

    @Test fun `a video in an imeta tag is not a background photo`() {
        assertEquals(emptyList<String>(), splashPhotoUrls(listOf(imeta("url $video")), ""))
        assertEquals(emptyList<String>(), splashPhotoUrls(listOf(imeta("url $noExtension", "m video/mp4")), ""))
        assertEquals(emptyList<String>(), splashPhotoUrls(listOf(imeta("url $video", "m video/mp4", "image $photo")), ""))
    }

    @Test fun `type and extension must not contradict each other`() {
        assertFalse(isSplashPhoto(video, "image/jpeg"))
        assertFalse(isSplashPhoto(photo, "video/mp4"))
    }

    @Test fun `a link with neither type nor extension is skipped`() {
        assertFalse(isSplashPhoto(noExtension))
        assertFalse(isSplashPhoto(noExtension, " "))
        assertFalse(isSplashPhoto("https://photos.jpg"))
    }

    @Test fun `pictures are still used`() {
        assertTrue(isSplashPhoto(noExtension, "image/webp"))
        assertTrue(isSplashPhoto("https://cdn.example/a.b/PHOTO.JPG?w=600#x"))
        assertEquals(
            listOf(photo, "https://x.example/b.webp", "https://x.example/c.png"),
            splashPhotoUrls(
                listOf(imeta("url $photo", "m image/jpeg"), listOf("image", "https://x.example/b.webp"), listOf("t", "foodstr")),
                "dinner https://x.example/c.png $video"
            )
        )
    }

    @Test fun `a video link that only mentions a picture in its query is skipped`() {
        assertEquals(emptyList<String>(), splashPhotoUrls(emptyList(), "$video?poster=a.jpg"))
    }

    @Test fun `a saved list with a video loads without it`() {
        assertEquals(
            listOf(photo, "https://x.example/b.webp"),
            splashPhotosFromCache("$photo\n$video\n\n$noExtension\nhttps://x.example/b.webp")
        )
        assertEquals(emptyList<String>(), splashPhotosFromCache(null))
    }
}
