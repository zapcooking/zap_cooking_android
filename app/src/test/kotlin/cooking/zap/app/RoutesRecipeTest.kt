package cooking.zap.app

import cooking.zap.app.nostr.NostrUriData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The recipe-detail route carries the recipe d-tag in its path, and real
 * d-tags contain characters that are illegal/ambiguous in a URL path —
 * notably `(` `)` and `/` (e.g. "mai-tai-barcadi-(german/-deutsch)"). If the
 * d-tag weren't URL-encoded, the NavController would mis-route or 404. These
 * pin the encode, and that Navigation's own decode gives the d-tag back.
 */
class RoutesRecipeTest {

    @Test
    fun recipe_encodesParensInDTag() {
        val route = Routes.recipe(
            author = "1852d83e2b9d12fa561071bfe159ff5ae510af1fc9b51b85539cb6a81486f207",
            dTag = "tuscan-peposo-(black-pepper-beef-stew)"
        )
        assertEquals(
            "recipe/1852d83e2b9d12fa561071bfe159ff5ae510af1fc9b51b85539cb6a81486f207/" +
                "tuscan-peposo-%28black-pepper-beef-stew%29",
            route
        )
        val encodedDTag = route.substringAfterLast('/')
        assertFalse("( must not survive un-encoded", encodedDTag.contains('('))
        assertFalse(") must not survive un-encoded", encodedDTag.contains(')'))
    }

    @Test
    fun recipe_encodesSlashSoItIsNotAPathSeparator() {
        val route = Routes.recipe(author = "abc", dTag = "mai-tai-barcadi-(german/-deutsch)")
        // The slash inside the d-tag is %2F, so the route still has exactly
        // two segments after "recipe/".
        assertEquals("recipe/abc/mai-tai-barcadi-%28german%2F-deutsch%29", route)
        assertEquals(3, route.split('/').size)
    }

    /** Real d-tags from relays, plus the characters that end a path. */
    private val awkwardDTags = listOf(
        "tuscan-peposo-(black-pepper-beef-stew)",
        "https://cooking.nytimes.com/recipes/797004373-guinness-gingerbread#recipe",
        "wait,-there's-no-egg?!",
        "swedish-meatballs-(köttbullar)-...but-100%-beef",
        "sweet-+-sour-meatballs",
        "chai-spiced-cacao-with-cayenne-🥵",
        "a b/c?d=e&f#g",
        "already%2Fencoded",
    )

    /** What Navigation does to a path argument: `Uri.decode`, which keeps `+`. */
    private fun navDecode(segment: String): String =
        java.net.URLDecoder.decode(segment.replace("+", "%2B"), "UTF-8")

    private fun assertOneSafeSegment(prefix: String, route: String?, dTag: String) {
        requireNotNull(route)
        assertEquals(prefix, route.substringBeforeLast('/') + "/")
        val segment = route.substringAfterLast('/')
        assertFalse("$segment ends the path early", segment.contains('?') || segment.contains('#'))
        assertEquals(dTag, navDecode(segment))
    }

    @Test
    fun recipeAndArticle_carryAnyDTagUnchanged() {
        for (dTag in awkwardDTags) {
            assertOneSafeSegment("recipe/a/", Routes.recipe("a", dTag), dTag)
            assertOneSafeSegment("article/30023/a/", Routes.article(30023, "a", dTag), dTag)
        }
    }

    /** #388: a link to an archive recipe crashed because its d-tag is a web address. */
    @Test
    fun articleLink_carriesAnyDTagUnchanged() {
        for (dTag in awkwardDTags) {
            val link = NostrUriData.AddressRef(dTag = dTag, relays = emptyList(), author = "a", kind = 30023)
            assertOneSafeSegment("article/30023/a/", link.toRoute(), dTag)
        }
    }

    /** #189: the relay a link names goes along, unless it isn't a public relay address. */
    @Test
    fun articleLink_carriesTheFirstUsableRelay() {
        fun route(vararg relays: String) =
            NostrUriData.AddressRef(dTag = "a+b", relays = relays.toList(), author = "a", kind = 30023).toRoute()
        assertEquals(
            "article/30023/a/a%2Bb?relayHint=wss%3A%2F%2Frelay.example.com",
            route("ws://192.168.0.1", "wss://relay.example.com"),
        )
        assertEquals("article/30023/a/a%2Bb", route("wss://localhost"))
        assertEquals("article/30023/a/a%2Bb", route())
    }
}
