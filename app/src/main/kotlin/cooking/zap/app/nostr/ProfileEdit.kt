package cooking.zap.app.nostr

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Changes the user's own profile (kind 0) without losing the rest of it. The app models
 * only some profile fields. The others (a website, another app's settings) and the tags
 * (custom emoji) have to come from the profile being replaced.
 */
object ProfileEdit {
    /** The one Name field on the edit screen. It covers `display_name` and `name`. */
    const val NAME = "display_name"
    const val CLINK_OFFER = "clink_offer"

    /** Kept in step with web's `PROFILE_FIELD_ALIASES`, for the display name. */
    private const val DEPRECATED_NAME = "displayName"
    private const val USERNAME = "name"
    private val OFFER_ALIASES = listOf("noffer", "offer")

    /**
     * Applies [changes] (a blank value removes the field) to the profile JSON in [content].
     * Everything not named in [changes] stays as it was. Null when [content] isn't a profile.
     */
    fun apply(content: String, changes: Map<String, String>): String? {
        val current = if (content.isBlank()) JsonObject(emptyMap()) else
            runCatching { Json.parseToJsonElement(content) }.getOrNull() as? JsonObject ?: return null
        val next = LinkedHashMap<String, JsonElement>(current)
        fun set(key: String, value: String) {
            if (value.isBlank()) next.remove(key) else next[key] = JsonPrimitive(value.trim())
        }

        for ((key, value) in changes) {
            set(key, value)
            when (key) {
                NAME -> {
                    // A username of its own stays. One that was just the shown name follows it.
                    val shown = current.text(NAME)
                    val username = current.text(USERNAME)
                    if (shown == null || username == null || username == shown) set(USERNAME, value)
                    if (DEPRECATED_NAME in current) set(DEPRECATED_NAME, value)
                }
                // Other apps' keys for the offer. `offer` can mean something else, so check.
                CLINK_OFFER -> for (alias in OFFER_ALIASES) {
                    val offer = current.text(alias)?.let(Noffer::stripNostrPrefix)
                    if (offer?.startsWith("noffer1", ignoreCase = true) == true) set(alias, value)
                }
            }
        }
        // Some apps read the deprecated key first: don't let it show an old name.
        val name = next.text(NAME)
        if (name != null && DEPRECATED_NAME in next) next[DEPRECATED_NAME] = JsonPrimitive(name)
        return JsonObject(next).toString()
    }

    /** The replaced profile's tags, except which app wrote it. */
    fun tags(current: NostrEvent?): List<List<String>> =
        current?.tags.orEmpty().filter { it.firstOrNull() != "client" }

    /** What to change, or why nothing can be. */
    sealed class Base {
        /** [event] is null when there is no profile yet. */
        data class Found(val event: NostrEvent?) : Base()
        /** The current profile couldn't be confirmed. Saving could erase part of it. */
        object Unknown : Base()
    }

    /**
     * Picks the profile an edit starts from.
     *
     * @param found copies from the relays and this phone.
     * @param complete whether enough relays answered to trust that is all of them.
     * @param knownAt date of the profile this phone last showed, if any.
     */
    fun base(found: List<NostrEvent>, complete: Boolean, knownAt: Long?): Base {
        val newest = found.maxByOrNull { it.created_at }
            ?: return if (complete && knownAt == null) Base.Found(null) else Base.Unknown
        val current = knownAt != null && newest.created_at >= knownAt
        return if (current || (knownAt == null && complete)) Base.Found(newest) else Base.Unknown
    }

    private fun Map<String, JsonElement>.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.ifBlank { null }
}
