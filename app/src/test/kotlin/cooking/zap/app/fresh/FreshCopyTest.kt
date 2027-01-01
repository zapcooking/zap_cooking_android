package cooking.zap.app.fresh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The Fresh screen's words. They are the iOS app's, verbatim
 * (`wisp/FreshFeedComponents.swift`, `NewPostsPill.swift` and the Fresh
 * section of `MainView.swift`), and, as there (`FreshCopyTests`), none of
 * them mentions membership, logging in, paying or older posts: Fresh is
 * free tier only (build spec §1 "Fresh feed relay").
 */
class FreshCopyTest {

    private val appDir: File = sequenceOf(".", "app").map(::File).first { File(it, "src/main/res/values/strings.xml").isFile }
    private val stringsXml = File(appDir, "src/main/res/values/strings.xml").readText()
    private val mainDir = File(appDir, "src/main/kotlin/cooking/zap/app")

    private fun unescape(raw: String) = raw.replace("\\'", "'").replace("\\\"", "\"")

    private fun string(name: String): String {
        val match = Regex("""<string name="$name">(.*?)</string>""").find(stringsXml)
        assertTrue("string $name not found", match != null)
        return unescape(match!!.groupValues[1])
    }

    private fun plural(name: String): Map<String, String> {
        val block = Regex("""<plurals name="$name">(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL).find(stringsXml)
        assertTrue("plurals $name not found", block != null)
        return Regex("""<item quantity="(\w+)">(.*?)</item>""").findAll(block!!.groupValues[1])
            .associate { it.groupValues[1] to unescape(it.groupValues[2]) }
    }

    /** Every `fresh_` string and plural item in the default strings file. */
    private fun freshResources(): List<String> {
        val strings = Regex("""<string name="fresh_\w+">(.*?)</string>""").findAll(stringsXml).map { unescape(it.groupValues[1]) }
        val plurals = Regex("""<plurals name="fresh_\w+">(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL).findAll(stringsXml)
            .flatMap { Regex("""<item quantity="\w+">(.*?)</item>""").findAll(it.groupValues[1]) }
            .map { unescape(it.groupValues[1]) }
        return (strings + plurals).toList()
    }

    /** String literals on non-comment lines (the iOS test's scan). */
    private fun literals(source: String): List<String> {
        val out = mutableListOf<String>()
        for (line in source.lines()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) continue
            val code = line.substringBefore(" //")
            var inString = false
            var escaped = false
            val current = StringBuilder()
            for (ch in code) {
                if (inString) {
                    when {
                        escaped -> { current.append(ch); escaped = false }
                        ch == '\\' -> escaped = true
                        ch == '"' -> { out += current.toString(); current.clear(); inString = false }
                        else -> current.append(ch)
                    }
                } else if (ch == '"') {
                    inString = true
                }
            }
        }
        return out
    }

    @Test
    fun `the divider is the iOS words, singular and plural`() {
        val divider = plural("fresh_new_since_last_visit")
        assertEquals("1 new since your last visit", divider.getValue("one").format(1))
        assertEquals("7 new since your last visit", divider.getValue("other").format(7))
    }

    @Test
    fun `the pill is the iOS words, singular and plural`() {
        val pill = plural("fresh_new_posts")
        assertEquals("1 new post", pill.getValue("one").format(1))
        assertEquals("12 new posts", pill.getValue("other").format(12))
    }

    @Test
    fun `the caught-up card, the recipe heading and the messages are the iOS words`() {
        assertEquals("You're all caught up", string("fresh_caught_up_title"))
        assertEquals("That's everything fresh for now.", string("fresh_caught_up_subtitle"))
        assertEquals("Recipes", string("fresh_recipes_heading"))
        assertEquals("Nothing fresh yet", string("fresh_empty_title"))
        assertEquals("Pull down to refresh.", string("fresh_empty_detail"))
        assertEquals("Couldn't reach Fresh", string("fresh_failure_title"))
        assertEquals("Pull down to retry.", string("fresh_failure_detail"))
        assertEquals("Loading Fresh", string("fresh_loading"))
        assertEquals("Fresh", string("tab_fresh"))
    }

    @Test
    fun `the lines for a feed that is gone, the first approved word for word by Seth`() {
        assertEquals("OnlyFood is now Fresh. Food posts from cooks our community knows.", string("feed_onlyfood_moved"))
        assertEquals("Trending is no longer in the app, so we opened Fresh for you.", string("feed_trending_moved"))
        // No tag text promises that a post will show in Fresh.
        assertEquals("Add a food tag to help people find your post.", string("tag_row_hint"))
        assertEquals("No food tag matches “%1\$s”. You can still type it in your post.", string("tag_picker_empty"))
        assertEquals("Fresh leaves out posts with more than 5 tags.", string("tag_over_limit").replace("%1\$d", "5"))
    }

    @Test
    fun `the two strings iOS has no words for are the app's existing ones`() {
        // The pill's Close button and the failure's Retry button.
        assertEquals("Close", string("cd_close"))
        assertEquals("Retry", string("btn_retry"))
        val screen = File(mainDir, "ui/screen/FreshFeed.kt").readText()
        assertTrue(screen.contains("stringResource(R.string.cd_close)"))
        assertTrue(screen.contains("stringResource(R.string.btn_retry)"))
    }

    @Test
    fun `the screen shows no words of its own`() {
        // Every visible string comes from the resources pinned above: the only
        // literals in the screen file are the egg and animation labels.
        val screen = File(mainDir, "ui/screen/FreshFeed.kt").readText()
        val own = literals(screen).filter { it.any(Char::isLetter) }
        assertEquals(listOf("freshPillAlpha"), own)
        val used = Regex("""R\.(?:string|plurals)\.(\w+)""").findAll(screen).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf(
                "fresh_new_since_last_visit", "fresh_new_posts", "fresh_caught_up_title", "fresh_caught_up_subtitle",
                "fresh_recipes_heading", "fresh_empty_title", "fresh_empty_detail", "fresh_failure_title",
                "fresh_failure_detail", "fresh_loading", "cd_close", "btn_retry",
                "feed_onlyfood_moved", "feed_trending_moved",
            ),
            used,
        )
    }

    @Test
    fun `no Fresh string mentions membership, logging in, paying or older posts`() {
        val forbidden = listOf(
            "member", "cook+", "log in", "login", "sign in", "subscribe", "subscription",
            "upgrade", "unlock", "premium", "paid", "pricing", "older posts", "membership",
        )
        val resources = freshResources()
        assertTrue("the scan finds the Fresh strings", resources.contains("You're all caught up") && resources.size >= 12)
        val sources = File(mainDir, "fresh").listFiles { f -> f.name.startsWith("Fresh") && f.extension == "kt" }!!.toList() +
            File(mainDir, "ui/screen/FreshFeed.kt")
        assertTrue(sources.map { it.name }.containsAll(listOf("FreshFeedController.kt", "FreshRelayClient.kt", "FreshFeedLayout.kt", "FreshFeed.kt")))
        val texts = resources.map { "strings.xml" to it } + sources.flatMap { file -> literals(file.readText()).map { file.name to it } }
        for ((where, text) in texts) {
            for (word in forbidden) {
                assertFalse("$where: \"$text\" contains \"$word\"", text.lowercase().contains(word))
            }
        }
    }

    /** Each locale the app ships, with the plural quantities its language uses for whole numbers. */
    private val quantities = mapOf(
        "de" to setOf("one", "other"), "es" to setOf("one", "other"), "fr" to setOf("one", "other"),
        "it" to setOf("one", "other"), "nl" to setOf("one", "other"), "pt" to setOf("one", "other"),
        "ru" to setOf("one", "few", "many", "other"),
        "ja" to setOf("other"), "ko" to setOf("other"), "zh" to setOf("other"),
    )

    private fun localeXml(locale: String) = File(appDir, "src/main/res/values-$locale/strings.xml").readText()

    @Test
    fun `every locale has every Fresh string, with its own plural forms`() {
        val shipped = File(appDir, "src/main/res").listFiles { f -> File(f, "strings.xml").isFile }!!
            .map { it.name }.filter { it != "values" }.map { it.removePrefix("values-") }.toSet()
        assertEquals("a new locale needs its plural forms listed here", shipped, quantities.keys)

        val name = Regex("""<(?:string|plurals) name="(fresh_\w+|tab_fresh)">""")
        val expected = name.findAll(stringsXml).map { it.groupValues[1] }.toList().sorted()
        assertEquals(11, expected.size)
        for ((locale, forms) in quantities) {
            val xml = localeXml(locale)
            assertEquals(locale, expected, name.findAll(xml).map { it.groupValues[1] }.toList().sorted())
            for (plurals in Regex("""<plurals name="fresh_\w+">(.*?)</plurals>""", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
                val items = Regex("""<item quantity="(\w+)">(.*?)</item>""").findAll(plurals.groupValues[1])
                    .associate { it.groupValues[1] to it.groupValues[2] }
                assertEquals(locale, forms, items.keys)
                // "one" is also 0 in French and 21 in Russian, so the number is never written out.
                for (text in items.values) assertEquals("$locale: $text", 1, Regex("%d").findAll(text).count())
            }
        }
    }

    @Test
    fun `the feed keeps its name in every locale`() {
        for (locale in quantities.keys) {
            val xml = localeXml(locale)
            assertTrue(locale, xml.contains("""<string name="tab_fresh">Fresh</string>"""))
            for (key in listOf("fresh_failure_title", "fresh_loading")) {
                val text = Regex("""<string name="$key">(.*?)</string>""").find(xml)!!.groupValues[1]
                assertTrue("$locale $key: $text", text.contains("Fresh"))
            }
        }
    }
}
