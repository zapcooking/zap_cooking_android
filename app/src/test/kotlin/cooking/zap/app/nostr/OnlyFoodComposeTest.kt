package cooking.zap.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The composer's food tags (ported from iOS `OnlyFoodComposeTests`): the pill
 * row's ordering contract, the body-edit pair that keeps the note text the
 * single source of truth, and the tag limit, counted as Fresh counts it.
 */
class OnlyFoodComposeTest {

    @Test
    fun `every suggested pill is a food tag, in the fixed cross-platform order`() {
        assertEquals(
            listOf("foodstr", "coffee", "cooking", "breakfast", "dinner", "lunch", "cookstr", "food"),
            OnlyFoodCompose.SUGGESTED_TAGS
        )
        OnlyFoodCompose.SUGGESTED_TAGS.forEach {
            assertTrue("expected $it in the food set", FoodHashtags.ALL_SET.contains(it))
        }
    }

    @Test
    fun `row order pins body tags first, then unselected suggestions`() {
        val body = listOf("pizza", "coffee", "gm")
        assertEquals(
            listOf("pizza", "coffee", "foodstr", "cooking", "breakfast", "dinner", "lunch", "cookstr", "food"),
            OnlyFoodCompose.rowOrder(body)
        )
    }

    /** Double spaces, spaces at the start of lines, blank lines anywhere. */
    private val untidy = "\n  Soup  day \n\n\n  - leeks,   cream\n\t- salt\n\nServes  4"

    @Test
    fun `adding puts the tag and a space at the end and changes nothing else`() {
        assertEquals("#coffee ", OnlyFoodCompose.appending("coffee", ""))
        assertEquals("Dinner! #coffee ", OnlyFoodCompose.appending("coffee", "Dinner!"))
        assertEquals("Dinner!  #coffee ", OnlyFoodCompose.appending("coffee", "Dinner! "))
        assertEquals("Dinner!\n\n#coffee ", OnlyFoodCompose.appending("coffee", "Dinner!\n\n"))
        assertEquals("Dinner!\n\n#gm #coffee ", OnlyFoodCompose.appending("coffee", "Dinner!\n\n#gm"))
        assertEquals("Nice! #gm, #coffee ", OnlyFoodCompose.appending("coffee", "Nice! #gm,"))
        assertEquals("$untidy #coffee ", OnlyFoodCompose.appending("coffee", untidy))
    }

    @Test
    fun `two tags in a row have one space between them`() {
        assertEquals("#coffee #lunch ", OnlyFoodCompose.appending("lunch", OnlyFoodCompose.appending("coffee", "")))
        assertEquals("Hi #gm #coffee ", OnlyFoodCompose.appending("coffee", "Hi #gm "))
        // A link that ends like a tag isn't one.
        assertEquals("x.example/#top  #coffee ", OnlyFoodCompose.appending("coffee", "x.example/#top "))
    }

    @Test
    fun `taking out the last of two tags leaves the space the first one needs`() {
        assertEquals("Hi #coffee ", OnlyFoodCompose.removing("lunch", "Hi #coffee #lunch "))
        assertEquals("Hi #lunch ", OnlyFoodCompose.removing("coffee", "Hi #coffee #lunch "))
        assertEquals("Hi", OnlyFoodCompose.removing("coffee", "Hi #coffee #Coffee "))
    }

    @Test
    fun `removing takes the tag and at most one space`() {
        assertEquals("gm", OnlyFoodCompose.removing("coffee", "#coffee gm"))
        assertEquals("gm", OnlyFoodCompose.removing("coffee", "gm #COFFEE"))
        assertEquals("a b", OnlyFoodCompose.removing("coffee", "a #coffee b"))
        assertEquals("a     b", OnlyFoodCompose.removing("coffee", "a   #coffee   b"))
        assertEquals("a\nb", OnlyFoodCompose.removing("coffee", "a #coffee\nb"))
        assertEquals("a\nb", OnlyFoodCompose.removing("coffee", "a\n#coffee b"))
        // Blank lines the member typed stay
        assertEquals("Dinner!\n\n", OnlyFoodCompose.removing("coffee", "Dinner!\n\n#coffee"))
        // Every one of them, also side by side
        assertEquals("gm", OnlyFoodCompose.removing("coffee", "#coffee #Coffee gm #coffee"))
        // Only whole tags
        assertEquals("#coffeetable gm", OnlyFoodCompose.removing("coffee", "#coffeetable gm"))
        // Punctuation after it stays
        assertEquals("a , b", OnlyFoodCompose.removing("coffee", "a #coffee, b"))
    }

    @Test
    fun `removing leaves a link and other text with the tag inside`() {
        val link = "https://site.example/drinks/#coffee"
        for (text in listOf(link, "$link?a=1", "see  $link\n\nmore", "a (#coffee) b", "a -#coffee b")) {
            assertEquals(text, OnlyFoodCompose.removing("coffee", text))
            assertEquals(text, OnlyFoodCompose.removing("coffee", OnlyFoodCompose.appending("coffee", text)))
            assertEquals(text, OnlyFoodCompose.removing("coffee", "#coffee $text"))
        }
    }

    @Test
    fun `removing leaves an untidy note as typed`() {
        assertEquals(untidy, OnlyFoodCompose.removing("coffee", untidy.replace("day", "day #coffee")))
        assertEquals(untidy, OnlyFoodCompose.removing("coffee", untidy.replace("- leeks", "#coffee - leeks")))
        assertEquals("$untidy \n\n", OnlyFoodCompose.removing("coffee", "$untidy \n\n#coffee"))
    }

    @Test
    fun `adding then removing gives back the original`() {
        val notes = listOf(
            "", " ", "\n", "\n\n  ", "Dinner!", "Dinner! ", "Dinner!  ", "Dinner!\t", "Dinner!\n", "Dinner!  \n\n",
            "Dinner!\n\n#gm ", "Dinner!\n\n#gm #soup ", "#gm,", "#", untidy, "$untidy  ", "$untidy\n\n\n"
        )
        for (note in notes) {
            assertEquals(note, OnlyFoodCompose.removing("coffee", OnlyFoodCompose.appending("coffee", note)))
        }
        // After a tag a space stays, or the next word would join it.
        assertEquals("Dinner!\n\n#gm ", OnlyFoodCompose.removing("coffee", OnlyFoodCompose.appending("coffee", "Dinner!\n\n#gm")))
    }

    @Test
    fun `text typed between adding and removing stays`() {
        for (note in listOf("Dinner!", untidy, "Dinner!\n\n#gm ")) {
            val added = OnlyFoodCompose.appending("coffee", note)
            assertEquals("${note.trimEnd()} at  home\n\n", OnlyFoodCompose.removing("coffee", "${added}at  home\n\n"))
            assertEquals("First,\n\n $note", OnlyFoodCompose.removing("coffee", "First,\n\n $added"))
            val two = OnlyFoodCompose.appending("lunch", added)
            assertEquals(note, OnlyFoodCompose.removing("lunch", OnlyFoodCompose.removing("coffee", two)))
            assertEquals(note, OnlyFoodCompose.removing("coffee", OnlyFoodCompose.removing("lunch", two)))
        }
        // At the start of a line the one space it takes is the one after it
        assertEquals("Dinner!\n\n at  home", OnlyFoodCompose.removing("coffee", "Dinner!\n\n#coffee  at  home"))
    }

    @Test
    fun `the limit is Fresh's five, and gates the pills`() {
        assertEquals(5, OnlyFoodCompose.MAX_TAGS)
        val many = (1..5).joinToString(" ") { "#t$it" }
        assertFalse(OnlyFoodCompose.atCap("#t1 #t2 #t3 #t4", emptyList()))
        assertTrue(OnlyFoodCompose.atCap(many, emptyList()))
        assertFalse(OnlyFoodCompose.overCap(many, emptyList()))
        assertTrue(OnlyFoodCompose.overCap("$many #extra", emptyList()))
        assertTrue("the post's tag list counts too", OnlyFoodCompose.overCap("", (1..6).map { "t$it" }))
    }

    /** feed-relay `HashtagCount`. */
    @Test
    fun `tags are counted as Fresh does`() {
        assertEquals("repeats count", 3, OnlyFoodCompose.tagCount("#tag #TAG\n#tag", listOf("tag")))
        assertEquals("only at the start of a word", 1, OnlyFoodCompose.tagCount("#soup a#b https://x.example/#top", emptyList()))
        assertEquals("one word is one tag", 1, OnlyFoodCompose.tagCount("#soup#stew", emptyList()))
        assertEquals("punctuation is part of it", 2, OnlyFoodCompose.tagCount("#soup, #-", emptyList()))
        assertEquals("a no-break space ends a word", 2, OnlyFoodCompose.tagCount("#soup\u00a0#stew", emptyList()))
        assertEquals(0, OnlyFoodCompose.tagCount("# soup", emptyList()))
    }
}
