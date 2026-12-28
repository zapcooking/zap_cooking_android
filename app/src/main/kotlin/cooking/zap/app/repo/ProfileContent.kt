package cooking.zap.app.repo

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.ProfileData
import cooking.zap.app.repo.OwnLists.Draft
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** New versions of the member's profile (kind 0), which keep the fields the app doesn't know. */
object ProfileContent {
    /** Other names the Lightning offer is read from. */
    private val OFFER_ALIASES = setOf("noffer", "offer")

    /**
     * @param signed the profile as they last signed it, or null when they never did.
     * @param shown what the app shows for it. Only used without [signed].
     * @param changes the fields to change. A blank one is removed.
     */
    fun edited(signed: NostrEvent?, shown: ProfileData?, changes: Map<String, String?>): Draft {
        val fields = LinkedHashMap<String, JsonElement>()
        val before = signed?.let { runCatching { Json.parseToJsonElement(it.content) as? JsonObject }.getOrNull() }
        if (before != null) fields.putAll(before)
        else for ((name, value) in listOf(
            "name" to shown?.name, "display_name" to shown?.displayName, "about" to shown?.about, "picture" to shown?.picture,
            "banner" to shown?.banner, "nip05" to shown?.nip05, "lud16" to shown?.lud16, "clink_offer" to shown?.clinkOffer,
        )) if (!value.isNullOrBlank()) fields[name] = JsonPrimitive(value)
        for ((name, value) in changes) {
            if (name == "clink_offer") fields -= OFFER_ALIASES
            // The older form of the same address. Some apps would still pay it.
            if (name == "lud16" && value.orEmpty() != (fields[name] as? JsonPrimitive)?.content.orEmpty()) fields -= "lud06"
            if (value.isNullOrBlank()) fields -= name else fields[name] = JsonPrimitive(value)
        }
        return Draft(tags = signed?.tags.orEmpty(), content = JsonObject(fields).toString())
    }
}
