package cooking.zap.app.bites

import cooking.zap.app.nostr.Nip71
import cooking.zap.app.nostr.NostrEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** The draft on the phone, and the event it becomes. Same cases as the iPhone's `BiteDraftTests`. */
class BiteDraftTest {
    @get:Rule val temp = TemporaryFolder()
    private val folder get() = File(temp.root, "bite")
    private val start = 1_800_000_000L
    private val client = listOf("client", "Zap Cooking")
    private val me = "a".repeat(64)
    private val cook = "\uD83D\uDC69\u200D\uD83C\uDF73"

    private val draft = BiteDraft(
        caption = " Plum cake \nYum ",
        recipe = BiteDraft.Recipe("30023:$me:plum-cake", "Plum Cake"),
        video = BiteDraft.Video("https://v.example/a.mp4", "video/mp4", 900, 12.34, 720, 1280),
    )

    private fun event(made: BiteTemplate) =
        NostrEvent("x", me, made.createdAt, Nip71.KIND_ADDRESSABLE_SHORT_VIDEO, made.tags, made.content, "x")

    @Test fun `the event follows the contract`() {
        val made = BiteTemplate.of(draft, start, client)!!
        assertEquals(start, made.createdAt)
        assertEquals("Plum cake \nYum", made.content)
        assertEquals(
            listOf(
                listOf("d", draft.d), listOf("title", "Plum cake"), listOf("published_at", "$start"),
                listOf("alt", "Cooking video: Plum cake"), listOf("duration", "12.3"),
                listOf("imeta", "url https://v.example/a.mp4", "m video/mp4", "dim 720x1280", "size 900", "duration 12.3"),
                listOf("t", "zapcooking"), listOf("t", "foodstr"), listOf("a", "30023:$me:plum-cake", "wss://nos.lol"),
                client + BiteTemplate.HANDLER,
            ),
            made.tags,
        )
        assertEquals(32, draft.d.length)
        assertNotEquals(draft.d, BiteDraft().d)
        assertEquals("plum-cake", BiteRules.linkedRecipe(event(made))?.dTag)
        assertNull(BiteTemplate.of(BiteDraft(), start, client))
    }

    @Test fun `the cook's setting for naming the app counts`() {
        assertTrue(BiteTemplate.of(draft, 1, null)!!.tags.none { it[0] == "client" })
    }

    @Test fun `it's named after the caption, then the recipe, then nothing`() {
        fun named(caption: String, recipe: String?): List<String> {
            val named = draft.copy(caption = caption, recipe = recipe?.let { BiteDraft.Recipe("x", it) })
            return BiteTemplate.of(named, 1, null)!!.tags.filter { it[0] == "title" || it[0] == "alt" }.map { it[1] }
        }
        assertEquals(listOf("Best toast", "Cooking video: Best toast"), named("Best toast\r\nButter it", "Toast"))
        assertEquals(listOf("Plum Cake", "Cooking video: Plum Cake"), named("  ", " Plum Cake "))
        assertEquals(listOf("Cooking video"), named("", null))
    }

    @Test fun `a long title is cut at a word, and not shown twice`() {
        fun title(caption: String) = BiteTemplate.title(BiteDraft(caption = caption))
        val words = "word ".repeat(19)
        assertEquals(words + "12345", title(words + "12345"))
        assertEquals(words + "12345", title(words + "12345 more"))
        assertEquals(words.trim(), title(words + "123456"))
        for (caption in listOf("Plum cake\nYum", words + "and more", cook.repeat(120))) {
            assertEquals("", BiteRules.titleToShow(title(caption), caption))
        }
    }

    /** Android's own rules for characters are newer than the ones of the Java these tests run on. */
    @Test fun `a caption is never cut in the middle of an emoji's halves`() {
        val cut = "\uD83C\uDF5E".repeat(120).firstCharacters(100)
        assertEquals("\uD83C\uDF5E".repeat(100), cut)
        assertEquals("short", "short".firstCharacters(100))
    }

    @Test fun `a hashtag in the caption stays text`() {
        assertEquals(2, BiteTemplate.of(draft.copy(caption = "#nsfw #cake"), 1, null)!!.tags.count { it[0] == "t" })
    }

    @Test fun `it knows when the signed one is out of date`() {
        val signed = draft.copy(signed = event(BiteTemplate.of(draft, start, null)!!))
        fun isUpToDate(changed: BiteDraft, owner: String = me) = BiteTemplate.isUpToDate(changed, owner, null)
        assertTrue(isUpToDate(signed))
        assertTrue(isUpToDate(signed.copy(caption = "Plum cake \nYum  ")))
        assertFalse(isUpToDate(signed.copy(caption = "Tart")))
        assertFalse(isUpToDate(signed.copy(caption = "")))
        assertFalse(isUpToDate(signed.copy(recipe = null)))
        assertFalse(isUpToDate(signed.copy(video = signed.video!!.copy(url = "https://v.example/b.mp4"))))
        assertFalse(isUpToDate(signed.copy(signed = null)))
        assertFalse(isUpToDate(signed, owner = "someone"))
    }

    @Test fun `it's there next time, with its signed event`() {
        val saved = draft.copy(caption = "Quotes \" and\nlines, \uD83C\uDF5E").let { it.copy(signed = event(BiteTemplate.of(it, start, null)!!)) }
        assertThrows(IOException::class.java) { saved.save(folder) }
        assertFalse(folder.exists())

        folder.mkdirs()
        assertFalse(BiteShots.isWaiting(folder))
        assertNull(BiteDraft.load(folder))
        saved.save(folder)
        assertTrue(BiteShots.isWaiting(folder))
        val again = BiteDraft.load(folder)!!
        assertEquals(saved, again)
        assertTrue(BiteTemplate.isUpToDate(again, me, null))

        File(folder, BiteDraft.NAME).writeText("half")
        assertNull(BiteDraft.load(folder))
        BiteShots.empty(folder)
        assertFalse(BiteShots.isWaiting(folder))
    }
}
