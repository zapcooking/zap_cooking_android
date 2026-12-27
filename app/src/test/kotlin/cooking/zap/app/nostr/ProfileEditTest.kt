package cooking.zap.app.nostr

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfileEditTest {
    private fun check(expected: String, content: String, vararg changes: Pair<String, String>) =
        assertEquals(
            Json.parseToJsonElement(expected),
            ProfileEdit.apply(content, mapOf(*changes))?.let(Json::parseToJsonElement),
        )

    @Test fun `fields the app doesn't know are kept`() = check(
        """{"about":"new","website":"https://x.y","bot":true,"extra":{"a":[1]}}""",
        """{"about":"old","website":"https://x.y","bot":true,"extra":{"a":[1]}}""",
        "about" to "new",
    )

    @Test fun `a separate username survives a rename`() = check(
        """{"name":"ZapCookingReminder","display_name":"New"}""",
        """{"name":"ZapCookingReminder","display_name":"Old"}""",
        ProfileEdit.NAME to " New ",
    )

    @Test fun `a username that was the shown name follows it`() {
        check("""{"name":"New","display_name":"New"}""", """{"name":"Old","display_name":"Old"}""", ProfileEdit.NAME to "New")
        check("""{"name":"New","display_name":"New"}""", """{"name":"Old"}""", ProfileEdit.NAME to "New")
        check("""{"name":"New","display_name":"New"}""", "", ProfileEdit.NAME to "New")
    }

    @Test fun `the deprecated name follows and is never added`() {
        check(
            """{"name":"me","display_name":"New","displayName":"New"}""",
            """{"name":"me","display_name":"Old","displayName":"Older"}""",
            ProfileEdit.NAME to "New",
        )
        check("""{"name":"me"}""", """{"name":"me","display_name":"Old","displayName":"Old"}""", ProfileEdit.NAME to "")
    }

    @Test fun `any save repairs a mismatched deprecated name`() = check(
        """{"display_name":"Reminder","displayName":"Reminder","lud16":"a@b.c"}""",
        """{"display_name":"Reminder","displayName":"Renewal"}""",
        "lud16" to "a@b.c",
    )

    @Test fun `a deprecated name on its own is kept`() = check(
        """{"displayName":"Only","about":"x"}""", """{"displayName":"Only"}""", "about" to "x",
    )

    @Test fun `clearing an offer clears its other names but not an unrelated offer`() {
        check("""{"offer":"20% off"}""", """{"noffer":"noffer1abc","offer":"20% off"}""", ProfileEdit.CLINK_OFFER to "")
        check("{}", """{"offer":"nostr:noffer1abc"}""", ProfileEdit.CLINK_OFFER to "")
    }

    @Test fun `a profile that isn't JSON is refused`() {
        assertNull(ProfileEdit.apply("not json", mapOf("about" to "x")))
        assertNull(ProfileEdit.apply("[]", mapOf("about" to "x")))
    }

    private fun event(at: Long, tags: List<List<String>> = emptyList()) =
        NostrEvent("id$at", "pk", at, 0, tags, "{}", "sig")

    @Test fun `tags are kept except the client`() = assertEquals(
        listOf(listOf("emoji", "pan", "https://x.y/p.png")),
        ProfileEdit.tags(event(1, listOf(listOf("client", "Other"), listOf("emoji", "pan", "https://x.y/p.png")))),
    )

    @Test fun `an edit starts from the newest profile`() {
        val base = ProfileEdit.base(listOf(event(5), event(9)), complete = false, knownAt = 9)
        assertEquals(ProfileEdit.Base.Found(event(9)), base)
        assertEquals(ProfileEdit.Base.Found(event(5)), ProfileEdit.base(listOf(event(5)), complete = true, knownAt = null))
    }

    @Test fun `an edit is refused when the current profile isn't certain`() {
        // Nothing came back, but there is a profile.
        assertEquals(ProfileEdit.Base.Unknown, ProfileEdit.base(emptyList(), complete = true, knownAt = 9))
        // Too few relays answered to say there is none.
        assertEquals(ProfileEdit.Base.Unknown, ProfileEdit.base(emptyList(), complete = false, knownAt = null))
        // Only an older copy was found.
        assertEquals(ProfileEdit.Base.Unknown, ProfileEdit.base(listOf(event(5)), complete = true, knownAt = 9))
        assertEquals(ProfileEdit.Base.Unknown, ProfileEdit.base(listOf(event(5)), complete = false, knownAt = null))
    }

    @Test fun `a first profile starts empty`() =
        assertEquals(ProfileEdit.Base.Found(null), ProfileEdit.base(emptyList(), complete = true, knownAt = null))
}
