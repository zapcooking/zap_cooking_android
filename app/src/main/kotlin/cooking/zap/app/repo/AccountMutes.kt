package cooking.zap.app.repo

import android.content.Context
import android.content.SharedPreferences
import cooking.zap.app.lazarus.LazarusEncryption
import cooking.zap.app.lazarus.getContentEncryption
import cooking.zap.app.nostr.MuteList
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Something on a mute list: an account (`p`), a `word`, a thread (`e`) or a hashtag (`t`). Letter case doesn't matter. */
internal data class MuteItem private constructor(val type: String, val value: String) {
    companion object {
        const val ACCOUNT = "p"
        const val WORD = "word"
        const val THREAD = "e"
        const val HASHTAG = "t"
        private val TYPES = setOf(ACCOUNT, WORD, THREAD, HASHTAG)

        /** Null when it isn't something this app can mute. */
        fun of(type: String?, value: String?): MuteItem? =
            if (type in TYPES && !value.isNullOrBlank()) MuteItem(type!!, value.lowercase()) else null

        fun of(tag: List<String>): MuteItem? = of(tag.getOrNull(0), tag.getOrNull(1))
    }
}

internal fun Set<MuteItem>.toMuteList(): MuteList {
    fun all(type: String) = filter { it.type == type }.mapTo(LinkedHashSet()) { it.value }
    return MuteList(all(MuteItem.ACCOUNT), all(MuteItem.WORD), all(MuteItem.THREAD), all(MuteItem.HASHTAG))
}

/**
 * Everything on one version of a mute list, as it was written. Entries this app doesn't
 * know stay as they are, and public ones stay public.
 */
internal class MuteListContents(val publicTags: List<List<String>>, val privateItems: List<JsonElement>) {
    val items: Set<MuteItem> = (publicTags.mapNotNull { MuteItem.of(it) } + privateItems.mapNotNull { itemOf(it) }).toSet()

    /** With [changes] made: true to add, false to remove. Null when they make no difference. */
    fun with(changes: Map<MuteItem, Boolean>): MuteListContents? {
        val added = changes.filterValues { it }.keys - items
        val removed = changes.filterValues { !it }.keys intersect items
        if (added.isEmpty() && removed.isEmpty()) return null
        return MuteListContents(
            publicTags.filterNot { MuteItem.of(it) in removed },
            privateItems.filterNot { itemOf(it) in removed } +
                added.map { JsonArray(listOf(JsonPrimitive(it.type), JsonPrimitive(it.value))) },
        )
    }

    /** What to encrypt, or null when nothing is private. */
    fun privateJson(): String? = if (privateItems.isEmpty()) null else JsonArray(privateItems).toString()

    companion object {
        val EMPTY = MuteListContents(emptyList(), emptyList())

        private fun itemOf(element: JsonElement): MuteItem? {
            val tag = element as? JsonArray ?: return null
            fun text(i: Int) = (tag.getOrNull(i) as? JsonPrimitive)?.takeIf { it.isString }?.content
            return MuteItem.of(text(0), text(1))
        }

        /**
         * Reads [event] with [signer]. Null, or an exception from the signer, means it can't be
         * read. That is never the same as an empty list.
         */
        suspend fun read(event: NostrEvent, signer: NostrSigner): MuteListContents? {
            val content = event.content.trim()
            if (content.isEmpty()) return MuteListContents(event.tags, emptyList())
            val plain = when (getContentEncryption(content)) {
                LazarusEncryption.NIP44 -> signer.nip44Decrypt(content, signer.pubkeyHex)
                LazarusEncryption.NIP04 -> signer.nip04Decrypt(content, signer.pubkeyHex)
                null -> return null
            }
            val items = runCatching { Json.parseToJsonElement(plain) }.getOrNull() as? JsonArray ?: return null
            return MuteListContents(event.tags, items)
        }
    }
}

/** Replaceable events: the later one wins, and with equal dates the lowest id. */
internal fun NostrEvent.replaces(other: NostrEvent?) =
    other == null || created_at > other.created_at || (created_at == other.created_at && id < other.id)

/**
 * One account's mutes on this phone, shared by every open copy of the app ([of]).
 *
 * It keeps the newest version of the account's list, and separately each change made here
 * that isn't published yet. A change shows at once. [MuteListPublisher] makes it on the
 * newest list and publishes that, also after a restart.
 *
 * @param prefs null while nobody is signed in: nothing is kept.
 */
internal class AccountMutes(val pubkey: String?, private val prefs: SharedPreferences?) {
    private data class State(
        /** What's on the newest list read. */
        val listed: Set<MuteItem> = emptySet(),
        val date: Long = 0,
        /** That list as published. Null when there is none, or an older app version saved it. */
        val event: NostrEvent? = null,
        /** A newer list that couldn't be read. Its public entries count already. */
        val unread: NostrEvent? = null,
        /** Changes to publish: true to add, false to remove. */
        val waiting: Map<MuteItem, Boolean> = emptyMap(),
    ) {
        fun shown(): MuteList {
            val all = LinkedHashSet(listed)
            unread?.tags?.mapNotNullTo(all) { MuteItem.of(it) }
            for ((item, add) in waiting) if (add) all += item else all -= item
            return all.toMuteList()
        }

        fun isNew(other: NostrEvent) = when {
            other.created_at != date -> other.created_at > date
            event == null -> true
            else -> other.id < event.id
        }
    }

    @Volatile private var state = load()
    private val _shown = MutableStateFlow(state.shown())

    /** What's muted, with the changes that aren't published yet. */
    val shown: StateFlow<MuteList> = _shown.asStateFlow()

    /** Held while the list is published, so two copies of the app don't replace each other's. */
    val publishing = Mutex()

    val date: Long get() = state.date
    val listed: Set<MuteItem> get() = state.listed
    val waiting: Map<MuteItem, Boolean> get() = state.waiting

    /** Whether there's anything to publish, or a list still to read. */
    val hasWork: Boolean get() = state.let { it.waiting.isNotEmpty() || it.unread != null }

    fun change(item: MuteItem?, add: Boolean) {
        if (item != null) update { it.copy(waiting = it.waiting + (item to add)) }
    }

    /** These changes turned out to be on the list already. */
    fun done(changes: Map<MuteItem, Boolean>) = update { it.copy(waiting = it.waiting.without(changes)) }

    /** Whether [event] is this account's, and newer than the list here. */
    fun isNew(event: NostrEvent) = (pubkey == null || event.pubkey == pubkey) && state.isNew(event)

    /** The newest of [found] and the ones here, or null when there's no list at all. */
    fun newest(found: List<NostrEvent>): NostrEvent? = state.let { s ->
        (found + listOfNotNull(s.event, s.unread)).fold(null as NostrEvent?) { best, e -> if (e.replaces(best)) e else best }
    }

    /**
     * [event] is the newest list, and says [contents].
     *
     * @param published changes made on it. Those made again since stay.
     * @param evenIfOlder when the list here was saved without its event, which leaves nothing
     *   to publish from.
     */
    fun accept(
        event: NostrEvent,
        contents: MuteListContents,
        published: Map<MuteItem, Boolean> = emptyMap(),
        evenIfOlder: Boolean = false,
    ) = update { s ->
        if (!s.isNew(event) && !(evenIfOlder && s.event == null)) return@update s
        // Older app versions saved changes here straight into the list. When it isn't clearly
        // out of date, what [event] doesn't have was added on this phone.
        val onlyHere = if (s.event == null && (s.date == 0L || event.created_at <= s.date)) s.listed - contents.items else emptySet()
        State(
            listed = contents.items,
            date = event.created_at,
            event = event,
            unread = s.unread?.takeIf { it.id != event.id && it.replaces(event) },
            waiting = (onlyHere.associateWith { true } + s.waiting).without(published),
        )
    }

    /** [event] is newer than the list here, but can't be read. Nothing here is replaced. */
    fun keepUnread(event: NostrEvent) = update { s ->
        if (s.isNew(event) && event.replaces(s.unread)) s.copy(unread = event) else s
    }

    /** The account left this phone. */
    @Synchronized
    fun forget() {
        state = State()
        _shown.value = state.shown()
        prefs?.edit()?.clear()?.apply()
    }

    @Synchronized
    private fun update(change: (State) -> State) {
        val next = change(state)
        if (next == state) return
        state = next
        _shown.value = next.shown()
        save(next)
    }

    /** Without the entries of [changes] that have changed since. */
    private fun Map<MuteItem, Boolean>.without(changes: Map<MuteItem, Boolean>) =
        filterNot { (item, add) -> changes[item] == add }

    private fun save(s: State) {
        val list = s.listed.toMuteList()
        prefs?.edit()
            ?.putStringSet("blocked_pubkeys", list.pubkeys)
            ?.putStringSet("muted_words", list.words)
            ?.putStringSet("muted_threads", list.threads)
            ?.putStringSet("muted_hashtags", list.hashtags)
            ?.putLong("mute_updated", s.date)
            ?.putString("mute_event", s.event?.toJson())
            ?.putString("mute_unread", s.unread?.toJson())
            ?.putStringSet("mute_waiting", s.waiting.mapTo(HashSet()) { (item, add) -> "${if (add) '+' else '-'}${item.type}:${item.value}" })
            ?.apply()
    }

    private fun load(): State {
        if (prefs == null) return State()
        fun items(key: String, type: String) =
            prefs.getStringSet(key, null).orEmpty().mapNotNull { MuteItem.of(type, it) }
        fun event(key: String) =
            prefs.getString(key, null)?.let { runCatching { NostrEvent.fromJson(it) }.getOrNull() }
        return State(
            listed = (
                items("blocked_pubkeys", MuteItem.ACCOUNT) + items("muted_words", MuteItem.WORD) +
                    items("muted_threads", MuteItem.THREAD) + items("muted_hashtags", MuteItem.HASHTAG)
                ).toSet(),
            date = prefs.getLong("mute_updated", 0),
            event = event("mute_event"),
            unread = event("mute_unread"),
            waiting = prefs.getStringSet("mute_waiting", null).orEmpty().mapNotNull { saved ->
                MuteItem.of(saved.drop(1).substringBefore(':'), saved.substringAfter(':'))?.let { it to saved.startsWith('+') }
            }.toMap(),
        )
    }

    companion object {
        private val accounts = HashMap<SharedPreferences, AccountMutes>()

        /** The one copy for [pubkey]. Android gives everyone in the app the same preferences object. */
        fun of(context: Context, pubkey: String?): AccountMutes {
            val name = if (pubkey != null) "wisp_mutes_$pubkey" else "wisp_mutes"
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            return synchronized(accounts) { accounts.getOrPut(prefs) { AccountMutes(pubkey, prefs) } }
        }
    }
}
