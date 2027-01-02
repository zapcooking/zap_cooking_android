package cooking.zap.app.relay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * What one relay was given and hasn't said yes or no to. A lost connection can take an event with
 * it, so the same signed event goes out again on the next one, to this relay and no other.
 *
 * Kept in memory only, for [KEEP_MS] and at most [MAX_SENDS] sends. An event that waits for a
 * connection is in here too, not sent yet: the relay's own queue sends that one.
 */
internal class UnansweredEvents(private val now: () -> Long = System::currentTimeMillis) {
    private class Entry(val event: SentEvent, val message: String, var since: Long) {
        var sends = 0
        var waitsForLogin = false
    }

    /** By event id, in the order they were sent. */
    private val entries = LinkedHashMap<String, Entry>()

    /** [message] waits for a connection. */
    @Synchronized fun waits(message: String) {
        entryOf(message)
    }

    /** [message] was written to the relay. */
    @Synchronized fun sent(message: String) {
        val entry = entryOf(message) ?: return
        if (entry.sends++ == 0) entry.since = now()
    }

    private fun entryOf(message: String): Entry? {
        val event = SentEvent.of(message)?.takeUnless { it.isShortLived } ?: return null
        entries[event.id]?.let { return it }
        if (entries.size >= MAX_EVENTS) entries.remove(entries.keys.first())
        return Entry(event, message, now()).also { entries[event.id] = it }
    }

    /**
     * The relay said yes or no. A no ends it too, except when one that was sent again came before the
     * login on the new connection: that one waits for [afterLogin].
     */
    @Synchronized fun answered(eventId: String, accepted: Boolean, wantsLogin: Boolean) {
        val entry = entries[eventId] ?: return
        if (!accepted && wantsLogin && entry.sends > 1) entry.waitsForLogin = true else entries.remove(eventId)
    }

    @Synchronized fun waitsForLogin(eventId: String) = entries[eventId]?.waitsForLogin == true

    /** What the relay was given on an earlier connection. */
    @Synchronized fun given(): List<String> {
        dropOld()
        return entries.values.filter { it.sends > 0 }.map { it.message }
    }

    /**
     * What to send first on a new connection, in the old order. A login there is about what was
     * refused there, so [except] doesn't go out with it.
     */
    @Synchronized fun again(except: List<String> = emptyList()): List<String> {
        entries.values.forEach { it.waitsForLogin = false }
        return takeAgain { it.sends > 0 && it.message !in except }
    }

    /** What to send once the relay accepted a login. */
    @Synchronized fun afterLogin(): List<String> = takeAgain { it.waitsForLogin }

    private fun takeAgain(which: (Entry) -> Boolean): List<String> {
        dropOld()
        return entries.values.filter(which).map {
            it.sends++
            it.waitsForLogin = false
            it.message
        }
    }

    /** Whether something would be sent on a new connection. */
    @Synchronized fun any(): Boolean {
        dropOld()
        return entries.isNotEmpty()
    }

    /** Not when an answer can still come for the last send: it's only no longer sent again. */
    private fun dropOld() {
        entries.values.removeAll { it.sends >= MAX_SENDS || now() - it.since !in 0..KEEP_MS }
    }

    /** Drops what [newer] deletes or replaces, and returns it. */
    @Synchronized fun dropReplacedBy(newer: SentEvent): List<String> {
        val old = entries.values.filter { newer.replaces(it.event) }
        old.forEach { entries.remove(it.event.id) }
        return old.map { it.message }
    }

    /** @param onlyWaiting leave it when the relay was given it already. */
    @Synchronized fun forget(message: String, onlyWaiting: Boolean) {
        entries.values.removeAll { it.message == message && (!onlyWaiting || it.sends == 0) }
    }

    @Synchronized fun clear() = entries.clear()

    companion object {
        const val KEEP_MS = 2 * 60_000L
        const val MAX_EVENTS = 50
        const val MAX_SENDS = 3
    }
}

/** What has to be known about an event to tell whether a later one takes its place. */
internal class SentEvent private constructor(json: JsonObject) {
    val id = json.getValue("id").jsonPrimitive.content
    private val kind = json.getValue("kind").jsonPrimitive.int
    private val createdAt = json.getValue("created_at").jsonPrimitive.long
    private val tags = json.getValue("tags").jsonArray.map { tag -> tag.jsonArray.map { it.jsonPrimitive.content } }

    /** Relays pass these on and keep nothing. */
    val isShortLived = kind in 20_000..29_999

    /** Kind, author and name, for a kind of which a relay keeps only the newest. */
    private val address: String? = "$kind:${json.getValue("pubkey").jsonPrimitive.content}:".let {
        when (kind) {
            0, 3, in 10_000..19_999 -> it
            in 30_000..39_999 -> it + first("d").orEmpty()
            else -> null
        }
    }

    private fun first(name: String) = tags.firstOrNull { it.size > 1 && it[0] == name }?.get(1)
    private fun has(name: String, value: String) = tags.any { it.size > 1 && it[0] == name && it[1] == value }

    fun replaces(older: SentEvent): Boolean = when {
        id == older.id -> false
        address != null && address == older.address -> createdAt >= older.createdAt
        kind == DELETE || kind == DELETE_IN_ROOM ->
            has("e", older.id) || older.address != null && has("a", older.address) && createdAt >= older.createdAt
        else -> false
    }

    companion object {
        private const val DELETE = 5
        private const val DELETE_IN_ROOM = 9005

        /** One message goes to many relays, one after the other. */
        @Volatile private var last: Pair<String, SentEvent?>? = null

        /** Null when [message] doesn't send an event. */
        fun of(message: String): SentEvent? {
            last?.let { (text, event) -> if (text === message) return event }
            val event = if (!isEvent(message)) null else runCatching {
                SentEvent(Json.parseToJsonElement(message).jsonArray[1].jsonObject)
            }.getOrNull()
            last = message to event
            return event
        }

        fun isEvent(message: String) = message.startsWith("[\"EVENT\"")
    }
}
