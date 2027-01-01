package cooking.zap.app.bites

import cooking.zap.app.nostr.NostrEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `bites/rules.json` holds made-up clips and the website's answers for them, so both follow
 * the same rules.
 */
class BiteRulesTest {
    private val shared = Json.parseToJsonElement(javaClass.getResource("/bites/rules.json")!!.readText()).jsonObject
    private val now = shared.getValue("now").jsonPrimitive.long
    private val hidden = Json.decodeFromJsonElement(HiddenBites.serializer(), shared.getValue("hidden"))

    private fun cases(name: String) = shared.getValue(name).jsonArray.map { it.jsonObject }
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.contentOrNull
    private fun event(json: JsonElement?) = NostrEvent.fromJson(json.toString())

    private val names = mapOf(
        "kind" to BiteRules.LeftOut.KIND,
        "no video" to BiteRules.LeftOut.NO_VIDEO,
        "no cooking tag" to BiteRules.LeftOut.NO_COOKING_TAG,
        "off topic" to BiteRules.LeftOut.OFF_TOPIC,
        "adult" to BiteRules.LeftOut.ADULT,
        "too many tags" to BiteRules.LeftOut.TOO_MANY_TAGS,
        "too long" to BiteRules.LeftOut.TOO_LONG,
        "future" to BiteRules.LeftOut.FUTURE,
        "hidden" to BiteRules.LeftOut.HIDDEN,
    )

    @Test fun `the same clips qualify as on the website, for the same reasons`() {
        val clips = cases("clips")
        assertEquals(names.keys, clips.mapNotNull { it.text("why") }.toSet())
        for (case in clips) {
            val expected = case.text("why")?.let(names::getValue)
            assertEquals(case.text("name"), expected, BiteRules.whyNot(event(case["event"]), now, hidden))
        }
    }

    @Test fun `the same video plays, with the same length`() {
        // The website reads no video at all from a kind that can't be a clip.
        for (case in cases("clips").filter { it.text("why") != "kind" }) {
            val video = BiteVideo.of(event(case["event"]))
            val name = case.text("name")
            assertEquals(name, case.getValue("videos").jsonArray.map { it.jsonPrimitive.content }, video?.variants.orEmpty().map { it.url })
            assertEquals(name, case.getValue("seconds").jsonPrimitive.doubleOrNull, video?.seconds)
        }
    }

    @Test fun `the same copy of a clip is kept`() {
        for (case in cases("repeats")) {
            val events = case.getValue("events").jsonArray.map(::event)
            val kept = case.getValue("kept").jsonArray.map { it.jsonPrimitive.content }
            for (order in listOf(events, events.reversed())) {
                assertEquals(case.text("name"), kept, BiteRules.withoutRepeats(order).map { it.id })
            }
        }
    }

    @Test fun `the same deletions count`() {
        for (case in cases("deletions")) {
            assertEquals(
                case.text("name"),
                case.getValue("deleted").jsonPrimitive.boolean,
                BiteRules.isDeletedBy(event(case["deletion"]), event(case["event"])),
            )
        }
    }

    @Test fun `the title shows unless the caption starts with it`() {
        for (case in cases("titles")) {
            assertEquals("$case", case.text("shown"), BiteRules.titleToShow(case.text("title"), case.text("caption")!!))
        }
    }

    @Test fun `nothing is hidden by an empty list`() {
        val byList = cases("clips").filter { it.text("why") == "hidden" }
        assertEquals(3, byList.size)
        for (case in byList) assertNull(BiteRules.whyNot(event(case["event"]), now, HiddenBites.NONE))
    }

    @Test fun `a clip is cropped only when that hides 15 percent or less`() {
        fun fills(width: Int, height: Int) = BiteRules.fillsFrame(width, height, 402, 792)
        assertTrue(fills(1080, 1920))
        for ((w, h) in listOf(720 to 1080, 1080 to 1440, 720 to 720, 1920 to 1080)) assertFalse("$w x $h", fills(w, h))
        assertTrue(BiteRules.fillsFrame(85, 100, 100, 100))
        assertFalse(BiteRules.fillsFrame(84, 100, 100, 100))
        assertFalse("size not known", fills(0, 0))
        assertFalse("frame not known", BiteRules.fillsFrame(1080, 1920, 0, 0))
    }

    @Test fun `a length found only on loading is held to the same limit`() {
        assertTrue(BiteRules.tooLongMs(10 * 60_000))
        assertTrue(BiteRules.tooLongMs(60_500))
        assertFalse(BiteRules.tooLongMs(60_499))
        assertFalse("nothing loaded", BiteRules.tooLongMs(0))
        assertFalse("the player doesn't know", BiteRules.tooLongMs(androidx.media3.common.C.TIME_UNSET))
    }

    @Test fun `a clip names one recipe, and other links are left alone`() {
        val author = "a1".repeat(32)
        fun linked(vararg addresses: String) =
            BiteRules.linkedRecipe(NostrEvent("", author, now, 34236, addresses.map { listOf("a", it) }, "", ""))?.value
        assertEquals("30023:$author:soup", linked("30005:$author:series", "30023:$author:soup", "30023:$author:stew"))
        assertEquals("a name can hold a colon", "30023:$author:soup:2", linked("30023:$author:soup:2"))
        assertNull(linked("30005:$author:series"))
        assertNull(linked("30023:$author:"))
        assertNull(linked("30023:someone:soup"))
        assertNull(linked("30023:"))
        assertNull(linked())
    }

    @Test fun `the picture and size come with the video that plays`() {
        fun video(vararg slots: String) =
            BiteVideo.of(NostrEvent("", "", now, 22, listOf(listOf("imeta") + slots), "", ""))!!
        val clip = video("url https://v.example/a.mp4", "dim 1080x1920", "image https://v.example/a.jpg")
        assertEquals(listOf(1080, 1920), listOf(clip.width, clip.height))
        assertEquals("https://v.example/a.jpg", clip.poster)
        assertEquals("https://v.example/b.jpg", video("url https://v.example/a.mp4", "thumb https://v.example/b.jpg").poster)
        assertNull("an insecure picture", video("url https://v.example/a.mp4", "image http://v.example/a.jpg").poster)
        assertEquals(0, video("url https://v.example/a.mp4", "dim tall").width)
    }
}
