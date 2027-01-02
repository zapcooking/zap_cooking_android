package cooking.zap.app.lazarus

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/**
 * Lazarus: recovery of user data from relay history.
 *
 * The kind registry is the single source of truth for how each recoverable
 * kind is counted, ranked, and warned about; the algorithm (scan / rank /
 * delta / recover) never hardcodes kind semantics, so new kinds are added
 * here and nowhere else.
 *
 * Kotlin port of the spec's reference registry. When the spec reaches 1.0,
 * re-port rather than hand-patch, so conformance vectors and kind semantics
 * stay in step.
 */

/** The spec version this port follows, shown on the recovery screen. */
const val LAZARUS_SPEC_VERSION = "0.6.2-draft"
const val LAZARUS_SPEC_URL = "https://github.com/dmnyc/lazarus/blob/main/SPEC.md"

enum class LazarusRanking { COUNT, RECENCY, INTENT }

enum class LazarusWarning { REMUTE, STALE_RELAYS, AFFECTS_OTHERS }

/** Inclusive estimate range for a count that can only be bracketed. */
data class LazarusCountRange(val min: Int, val max: Int)

data class LazarusItemCount(
    /** Number of publicly visible items, each counted once. */
    val count: Int,
    /**
     * True when the event carries encrypted private items that were not
     * decrypted for this count, so the public count may understate the real
     * size of the list.
     */
    val partial: Boolean,
    /**
     * Private items, once the encrypted content has been decrypted. An item
     * also listed publicly is counted there, not here.
     */
    val privateCount: Int? = null,
    /**
     * Private items estimated from the encrypted payload size, while they
     * haven't been decrypted. Enough to tell an emptied private list from a
     * full one, which the public count alone reads as the same zero.
     */
    val privateEstimate: LazarusCountRange? = null
)

data class LazarusKindProfile(
    val kind: Int,
    val name: String,
    val tier: Int,
    val ranking: LazarusRanking,
    /**
     * True when an empty item set is a defined state with its own meaning
     * (e.g. kind 10044 announces "no longer using NIP-4e") rather than the
     * fingerprint of a clobbering client. Empty candidates on these kinds
     * are valid options, never labeled as damage, and ranking is disabled:
     * the user must choose with intent.
     */
    val meaningfulEmpty: Boolean,
    val requiredWarnings: List<LazarusWarning>,
    /** The tag types that are items of this kind, or null when its items aren't tags (kind 0). */
    val itemTypes: List<String>?,
    /** Tag types counted among decrypted private items (NIP-51), for kinds whose content can carry them. */
    val privateItemTypes: List<String>? = null,
    /** True when the items are relay URLs, which compare normalized. */
    val relayItems: Boolean = false
) {
    /** What the version holds, each item once, without decrypting anything. */
    fun itemCount(tags: List<List<String>>, content: String): LazarusItemCount {
        if (itemTypes == null) {
            return LazarusItemCount(count = getLazarusProfileFields(content).size, partial = false)
        }
        val count = getLazarusItems(this, tags).size
        // Only encrypted content holds private items; kind 3 content is often
        // legacy relay JSON, which isn't a hidden part of the list
        if (privateItemTypes == null || getContentEncryption(content) == null) {
            return LazarusItemCount(count = count, partial = false)
        }
        return LazarusItemCount(
            count = count,
            partial = true,
            privateEstimate = estimatePrivateItems(content)?.let { LazarusCountRange(it.min, it.max) }
        )
    }
}

private val MUTE_TAG_TYPES = listOf("p", "word", "t", "e")

/**
 * A relay URL as items compare it: scheme and host lowercased, a default
 * port, repeated slashes and a trailing slash dropped, so a client that
 * rewrote wss://Relay.Example/ as wss://relay.example changed nothing. The
 * path and query keep their case and encoding (an encoded `?` stays distinct
 * from a literal one). Anything that isn't a URL compares as written.
 */
fun normalizeLazarusRelayItem(url: String): String {
    val value = url.trim()
    val match = RELAY_URL.matchEntire(value) ?: return value
    val (rawScheme, rawHost, port, path, query) = match.destructured
    val scheme = rawScheme.lowercase()
    val defaultPort = when (scheme) {
        "ws", "http" -> 80
        "wss", "https" -> 443
        else -> null
    }
    val portNumber = port.toIntOrNull()
    val keptPort = if (portNumber == null || portNumber == defaultPort) "" else ":$portNumber"
    val keptPath = path.replace(Regex("/+"), "/").removeSuffix("/")
    val keptQuery = if (query == "?") "" else query
    return "$scheme://${rawHost.lowercase()}$keptPort$keptPath$keptQuery"
}

/** scheme, host (a name or a bracketed IPv6 address), port, path, query; a fragment is ignored. */
private val RELAY_URL =
    Regex("""([A-Za-z][A-Za-z0-9+.-]*)://(\[[0-9A-Fa-f:.]+]|[^\s/?#:@\[\]]+)(?::(\d*))?(/[^\s?#]*)?(\?[^\s#]*)?(?:#\S*)?""")

/**
 * What makes a tag an item, and two tags the same item: its type and value.
 * A relay hint or petname a client rewrote doesn't change who is followed or
 * muted. Relay URLs compare normalized, and on relay lists the read/write
 * marker counts too, since it changes what the relay is for. Null when the
 * tag isn't an item: it has no type or no value, or its type isn't one of
 * [types]. Without [types] every tag type counts.
 */
fun getLazarusItemKey(
    tag: List<String>,
    kind: Int,
    types: Collection<String>?,
    relayItems: Boolean
): List<String>? {
    val type = tag.getOrNull(0)?.takeIf { it.isNotEmpty() } ?: return null
    val value = tag.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null
    if (types != null && type !in types) return null
    val key = if (relayItems) normalizeLazarusRelayItem(value) else value
    return if (kind == 10002) listOf(type, key, tag.getOrNull(2).orEmpty()) else listOf(type, key)
}

/** The items among [tags], keyed as they compare, each item once and in order. */
fun getLazarusItems(
    profile: LazarusKindProfile,
    tags: List<List<String>>,
    types: Collection<String>? = profile.itemTypes
): Map<List<String>, List<String>> = keyedItems(tags, profile.kind, types, profile.relayItems)

internal fun keyedItems(
    tags: List<List<String>>,
    kind: Int,
    types: Collection<String>?,
    relayItems: Boolean
): Map<List<String>, List<String>> {
    val items = LinkedHashMap<List<String>, List<String>>()
    for (tag in tags) {
        val key = getLazarusItemKey(tag, kind, types, relayItems) ?: continue
        if (key !in items) items[key] = tag
    }
    return items
}

/**
 * A profile's items: the fields of its content that have a value. Content
 * that isn't a JSON object has none, so a profile wiped to {} is empty.
 */
fun getLazarusProfileFields(content: String): Map<String, JsonElement> = try {
    (Json.parseToJsonElement(content) as? JsonObject)?.filterValues { it !is JsonNull }.orEmpty()
} catch (_: Exception) {
    emptyMap()
}

val LAZARUS_REGISTRY: Map<Int, LazarusKindProfile> = mapOf(
    3 to LazarusKindProfile(
        kind = 3,
        name = "Follow list",
        tier = 1,
        ranking = LazarusRanking.COUNT,
        meaningfulEmpty = false,
        requiredWarnings = emptyList(),
        itemTypes = listOf("p"),
        privateItemTypes = listOf("p")
    ),
    10000 to LazarusKindProfile(
        kind = 10000,
        name = "Mute list",
        tier = 1,
        ranking = LazarusRanking.COUNT,
        meaningfulEmpty = false,
        requiredWarnings = listOf(LazarusWarning.REMUTE, LazarusWarning.AFFECTS_OTHERS),
        itemTypes = MUTE_TAG_TYPES,
        privateItemTypes = MUTE_TAG_TYPES
    ),
    0 to LazarusKindProfile(
        kind = 0,
        name = "Profile metadata",
        tier = 2,
        ranking = LazarusRanking.RECENCY,
        meaningfulEmpty = false,
        requiredWarnings = emptyList(),
        itemTypes = null
    ),
    10003 to LazarusKindProfile(
        kind = 10003,
        name = "Bookmarks",
        tier = 2,
        ranking = LazarusRanking.COUNT,
        meaningfulEmpty = false,
        requiredWarnings = emptyList(),
        itemTypes = listOf("e", "a"),
        privateItemTypes = listOf("e", "a")
    ),
    10044 to LazarusKindProfile(
        kind = 10044,
        name = "Encryption key list (NIP-4e)",
        tier = 2,
        ranking = LazarusRanking.INTENT,
        meaningfulEmpty = true,
        requiredWarnings = listOf(LazarusWarning.AFFECTS_OTHERS),
        // NIP-4e lists encryption pubkeys in `n` tags
        itemTypes = listOf("n")
    ),
    10002 to LazarusKindProfile(
        kind = 10002,
        name = "Relay list",
        tier = 3,
        ranking = LazarusRanking.RECENCY,
        meaningfulEmpty = false,
        requiredWarnings = listOf(LazarusWarning.STALE_RELAYS),
        itemTypes = listOf("r"),
        relayItems = true
    ),
    10050 to LazarusKindProfile(
        kind = 10050,
        name = "DM relay inbox",
        tier = 3,
        ranking = LazarusRanking.RECENCY,
        meaningfulEmpty = false,
        requiredWarnings = listOf(LazarusWarning.STALE_RELAYS),
        itemTypes = listOf("relay"),
        relayItems = true
    ),
    10006 to LazarusKindProfile(
        kind = 10006,
        name = "Blocked relays",
        tier = 3,
        ranking = LazarusRanking.COUNT,
        meaningfulEmpty = false,
        requiredWarnings = emptyList(),
        itemTypes = listOf("relay"),
        relayItems = true
    )
)

/** Registry order: tier ascending, then kind ascending. */
fun getLazarusKindProfiles(): List<LazarusKindProfile> =
    LAZARUS_REGISTRY.values.sortedWith(compareBy({ it.tier }, { it.kind }))

fun getLazarusKindProfile(kind: Int): LazarusKindProfile? = LAZARUS_REGISTRY[kind]
