package cooking.zap.app.repo

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.SignerCancelledException
import cooking.zap.app.nostr.SignerRejectedException
import cooking.zap.app.relay.AuthedRelayReader
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.OwnRecordReader
import cooking.zap.app.relay.OwnRecordRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the signed-in cook's private message inbox (kind 10050) on a relay that exists.
 *
 * auth.nostr1.com, which this app gave to every new account, shut down in December 2026.
 * Someone with no list gets our relay. Someone whose only inbox was the closed one is moved
 * to ours. They're asked first when they have other inboxes, or a signer that may ask them
 * to approve it. Same rules as web's `inboxMove.ts`.
 *
 * Other people's apps send messages wherever this list says, so a wrong edit loses messages
 * without anyone noticing. Nothing is replaced unless enough of the cook's relays answered to
 * be sure it's the newest list, and our relay has just taken a message and given it back. A
 * saved list that wasn't checked decides nothing and is never signed.
 */
class InboxMover(
    private val relayPool: RelayPool,
    outboxRouter: OutboxRouter,
    userReadRelaysProvider: () -> List<String>,
    private val getUserPubkey: () -> String?,
    /** The inbox relays this app is using now. They may never have been published. */
    private val localRelays: () -> List<String>,
    /**
     * The newest published list this phone has seen from someone, also while another account was
     * in use. Only one from a checked event.
     */
    private val listSeen: (String) -> SeenList?,
    /** Start using a list that public relays have. */
    private val onSaved: (NostrEvent) -> Unit,
    /** Use these inboxes in this app only: the cook declined to publish them. */
    private val onDeclined: (List<String>) -> Unit,
    readTimeouts: OwnRecordReader.Timeouts = OwnRecordReader.Timeouts(),
    private val confirmMs: Long = 8_000,
    private val retryMs: List<Long> = listOf(30_000, 120_000, 600_000),
    /** [localRelays] came from a checked event, or relays confirmed there is none. */
    private val isChecked: () -> Boolean = { true },
    /**
     * [localRelays] came from a checked event. An earlier version could save a list the cook
     * never signed, and relays having none doesn't make it theirs. Only this kind is offered
     * or signed.
     */
    private val isFromEvent: () -> Boolean = isChecked,
    /** The cook emptied the list, or an earlier version saved it empty. */
    private val wasEmptied: () -> Boolean = { false },
) {
    data class SeenList(val relays: List<String>, val createdAt: Long)

    enum class Problem { LIST_UNKNOWN, RELAY_FAILED, NOT_SIGNED, NOT_SAVED }

    /** The notice on Messages. */
    sealed interface Notice {
        data object Hidden : Notice
        /** [others]: they also have inboxes that stay. */
        data class Offer(val others: Boolean, val problem: Problem? = null) : Notice
        data object Moving : Notice
        data object Moved : Notice
    }

    /** What a list needs. */
    enum class Need { NOTHING, NEW_LIST, MOVE, MOVE_BUT_ASK }

    private val reader = OwnRecordReader(relayPool, readTimeouts)
    private val inboxReader = AuthedRelayReader(relayPool)
    private val ownRelays =
        OwnRecordRelays(relayPool, outboxRouter, readTimeouts, setOf(RelayConfig.MEMBERS_RELAY), userReadRelaysProvider)
    private val mutex = Mutex()

    private val _notice = MutableStateFlow<Notice>(Notice.Hidden)
    val notice: StateFlow<Notice> = _notice.asStateFlow()

    /** "Not now" lasts until the app starts again. */
    private var dismissed = false

    fun dismiss() {
        dismissed = true
        _notice.value = Notice.Hidden
    }

    /** For another account. */
    fun reset() {
        dismissed = false
        _notice.value = Notice.Hidden
    }

    /**
     * Give the cook an inbox, move it, or offer to. Tries again a few times, since on a cold
     * start too few relays may have answered to know what they have.
     */
    suspend fun check(signer: NostrSigner?) {
        // A read-only account can't save a list.
        if (signer == null || signer.pubkeyHex != getUserPubkey()) return
        for (wait in listOf(0L) + retryMs) {
            delay(wait)
            if (checkOnce(signer)) return
        }
    }

    /** False when it's worth trying again. */
    private suspend fun checkOnce(signer: NostrSigner): Boolean {
        val local = localRelays()
        // The usual case. Newer lists reach the app through the startup requests.
        if (local.isNotEmpty() && local.none(::isClosing) && isChecked()) return true
        val author = signer.pubkeyHex
        val read = readList(author) ?: return false
        return when (needOf(read.tags, published = read.event != null)) {
            Need.NOTHING -> {
                read.event?.let { if (isCurrent(author)) onSaved(it) }
                true
            }
            Need.NEW_LIST -> newList(signer, read)
            Need.MOVE_BUT_ASK -> {
                offer(author, others = true)
                true
            }
            Need.MOVE -> if (signer is LocalSigner) {
                move(signer, asked = false)
            } else {
                offer(author, others = false)
                true
            }
        }
    }

    /** True when there's nothing left to do on this start. */
    private suspend fun newList(signer: NostrSigner, read: Read): Boolean {
        // Not with a signer app: the test needs a login, one more request to approve.
        if (signer is LocalSigner && !givesMessagesBack(RelayConfig.INBOX_RELAY, signer.pubkeyHex)) return false
        val problem = save(signer, read, Nip51.buildRelaySetTags(RelayConfig.DEFAULT_DM_RELAYS)) {
            // Kept on the phone, so the next start doesn't ask again.
            onDeclined(RelayConfig.DEFAULT_DM_RELAYS)
        }
        return problem == null || problem == Problem.NOT_SIGNED
    }

    private fun offer(author: String, others: Boolean) {
        if (!dismissed && isCurrent(author)) _notice.compareAndSet(Notice.Hidden, Notice.Offer(others))
    }

    /** The cook pressed the button. */
    suspend fun moveNow(signer: NostrSigner?) {
        if (signer != null && isCurrent(signer.pubkeyHex)) move(signer, asked = true)
    }

    /** True when there's nothing left to do. */
    private suspend fun move(signer: NostrSigner, asked: Boolean): Boolean = mutex.withLock {
        val author = signer.pubkeyHex
        var others = (_notice.value as? Notice.Offer)?.others ?: false
        fun show(notice: Notice) {
            if (asked && isCurrent(author)) _notice.value = notice
        }
        fun failed(problem: Problem): Boolean {
            Log.d(TAG, "inbox not moved: $problem")
            show(Notice.Offer(others, problem))
            return false
        }
        show(Notice.Moving)
        // They may have declined the login the last time.
        if (asked) relayPool.askForLoginAgain(RelayConfig.INBOX_RELAY)
        if (!givesMessagesBack(RelayConfig.INBOX_RELAY, author)) return failed(Problem.RELAY_FAILED)
        // Read just before replacing it: another app may have changed it since the check.
        val read = readList(author) ?: return failed(Problem.LIST_UNKNOWN)
        val tags = read.tags
        val need = needOf(tags, published = read.event != null)
        if (need == Need.NOTHING || need == Need.NEW_LIST) {
            // It has no closed relay any more, so it isn't ours to change.
            read.event?.let { if (isCurrent(author)) onSaved(it) }
            show(if (tags.any { isRelay(it) && isOurs(it[1]) }) Notice.Moved else Notice.Hidden)
            return true
        }
        others = need == Need.MOVE_BUT_ASK
        if (others && !asked) {
            offer(author, others = true)
            return true
        }
        save(signer, read, movedTags(tags))?.let { return failed(it) }
        show(Notice.Moved)
        true
    }

    /** [tags]: what's in [event], or when there is none, the inboxes this phone knows. */
    private class Read(val event: NostrEvent?, val tags: List<List<String>>, val relays: List<String>)

    /**
     * Their newest list, or none. Null when that isn't certain: too few relays answered, or
     * the phone has seen a newer list than they have.
     */
    private suspend fun readList(author: String): Read? {
        val (own, known) = ownRelays.own("inbox-", author)
        if (!known) return null
        // Also where this app publishes, which may not be on the cook's relay list yet.
        val publishTo = own + relayPool.getWriteRelayUrls().filterNot {
            RelayConfig.normalizeForCompare(it) == RelayConfig.normalizeForCompare(RelayConfig.MEMBERS_RELAY)
        }
        val result = reader.read(
            subIdPrefix = "inbox-list-",
            author = author,
            filter = Filter(kinds = listOf(Nip51.KIND_DM_RELAYS), authors = listOf(author), limit = 5),
            counted = counted(own),
            also = ownRelays.others() + WHERE_LISTED,
        )
        if (!result.complete) return null
        val found = result.events.firstOrNull()
        val seen = listSeen(author)
        if (found != null) return if (found.created_at >= (seen?.createdAt ?: 0L)) Read(found, found.tags, publishTo) else null
        val local = localRelays()
        // They emptied the list later, which [listSeen] doesn't keep.
        if (local.isEmpty() && (seen != null || wasEmptied())) return null
        if (!isFromEvent() && seen == null) {
            // Nobody published these, and the cook may never have entered them. Other inboxes stay
            // in use here, but aren't signed or offered. If only the closed one is there, or
            // nothing, the cook gets our inbox, with nothing taken from the saved list.
            return if (local.all(::isClosing)) Read(null, emptyList(), publishTo) else null
        }
        // Both, or an inbox could be dropped: another account can have brought in a newer list,
        // and one added in settings is only here until it's published.
        val inboxes = (seen?.relays.orEmpty() + local.takeIf { isFromEvent() }.orEmpty()).distinctBy(RelayConfig::normalizeForCompare)
        return Read(null, Nip51.buildRelaySetTags(inboxes), publishTo)
    }

    /**
     * Sign and publish [tags] in place of [read]. Null when it's saved, which takes a relay
     * where other people's apps look. If only the inbox itself had it, senders would keep
     * using the old list, and the next check here would find the new one and see nothing to do.
     */
    private suspend fun save(
        signer: NostrSigner,
        read: Read,
        tags: List<List<String>>,
        declined: () -> Unit = {},
    ): Problem? {
        val replacedAt = maxOf(read.event?.created_at ?: 0L, listSeen(signer.pubkeyHex)?.createdAt ?: 0L)
        val now = System.currentTimeMillis() / 1000
        // No wrong clock explains such a date, and a list dated after it would stay the newest for good.
        if (replacedAt > now + MAX_AHEAD_SECONDS) return Problem.LIST_UNKNOWN
        val event = try {
            signer.signEvent(
                kind = Nip51.KIND_DM_RELAYS,
                content = read.event?.content.orEmpty(),
                tags = tags,
                // Newer than the one it replaces, even if that one is dated ahead.
                createdAt = maxOf(now, replacedAt + 1),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "the inbox list wasn't signed: ${e.message}")
            if ((e is SignerRejectedException || e is SignerCancelledException) && isCurrent(signer.pubkeyHex)) declined()
            return Problem.NOT_SIGNED
        }
        if (event.pubkey != signer.pubkeyHex || !isCurrent(event.pubkey)) return Problem.NOT_SIGNED
        val public = (read.relays + RelayConfig.DEFAULTS.map { it.url } + LOOKUP_RELAYS)
            .filterNot { isClosing(it) || isOurs(it) }
            .distinctBy(RelayConfig::normalizeForCompare)
        if (!publish(event, public)) return Problem.NOT_SAVED
        if (!isCurrent(event.pubkey)) return Problem.NOT_SAVED
        onSaved(event)
        relayPool.sendToRelayOrEphemeral(RelayConfig.INBOX_RELAY, ClientMessage.event(event), skipBadCheck = true, write = true)
        return null
    }

    /** True once one of [urls] says it took [event]. */
    private suspend fun publish(event: NostrEvent, urls: List<String>): Boolean = coroutineScope {
        val names = urls.mapTo(HashSet(), RelayConfig::normalizeForCompare)
        // Listening before it's sent, or a quick answer is missed.
        val taken = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(confirmMs) {
                relayPool.publishResults.first {
                    it.eventId == event.id && it.accepted && RelayConfig.normalizeForCompare(it.relayUrl) in names
                }
            } != null
        }
        for (url in urls) relayPool.sendToRelayOrEphemeral(url, ClientMessage.event(event), skipBadCheck = true, write = true)
        taken.await()
    }

    /** Send the cook a message through [url], and read it back logged in as them. */
    private suspend fun givesMessagesBack(url: String, author: String): Boolean {
        val sender = Keys.generate()
        val now = System.currentTimeMillis() / 1000
        val test = NostrEvent.create(
            privkey = sender.privkey,
            pubkey = sender.pubkey,
            kind = GIFT_WRAP,
            // Not a real message, so apps skip it. The relay deletes it after 10 minutes.
            content = "test",
            tags = listOf(listOf("p", author), listOf("expiration", "${now + 600}")),
            createdAt = now,
        )
        sender.wipe()
        // One failed connection would otherwise rule the relay out for 10 minutes, and "Try again" with it.
        relayPool.clearCooldown(url)
        if (!publish(test, listOf(url))) return false
        val filter = Filter(ids = listOf(test.id), kinds = listOf(GIFT_WRAP), pTags = listOf(author))
        return inboxReader.read(url, filter).any { it.id == test.id && it.sig == test.sig }
    }

    private fun isCurrent(author: String) = getUserPubkey() == author

    companion object {
        private const val TAG = "InboxMover"
        private const val GIFT_WRAP = 1059

        /** Where other people's apps look the list up. The website saves it on purplepag.es too. */
        private val LOOKUP_RELAYS = RelayConfig.DEFAULT_INDEXER_RELAYS + "wss://purplepag.es"

        /** Where the list may be, besides the cook's own relays. Our apps publish it to the inbox itself too. */
        val WHERE_LISTED = LOOKUP_RELAYS + RelayConfig.INBOX_RELAY

        /** The relays whose "there is none" counts: an inbox relay may not keep the list. */
        fun counted(own: List<String>) = own.filterNot { isClosing(it) || isOurs(it) }

        private fun isRelay(tag: List<String>) = tag.size >= 2 && (tag[0] == "relay" || tag[0] == "r")

        private fun host(url: String) =
            RelayConfig.normalizeForCompare(url).substringAfter("://").substringBefore('/').removeSuffix(":443")

        fun isClosing(url: String) = host(url) == host(RelayConfig.CLOSED_INBOX_RELAY)
        private fun isOurs(url: String) = host(url) == host(RelayConfig.INBOX_RELAY)

        /** What to do about the list with these [tags]. A [published] list without relays is the cook's choice. */
        fun needOf(tags: List<List<String>>, published: Boolean): Need {
            val relays = tags.filter(::isRelay).map { it[1] }
            return when {
                relays.isEmpty() -> if (published) Need.NOTHING else Need.NEW_LIST
                relays.none(::isClosing) -> Need.NOTHING
                relays.all(::isClosing) -> Need.MOVE
                else -> Need.MOVE_BUT_ASK
            }
        }

        /** Our relay in the closed one's place. Everything else stays. */
        fun movedTags(tags: List<List<String>>): List<List<String>> {
            var listed = tags.any { isRelay(it) && isOurs(it[1]) }
            return tags.mapNotNull { tag ->
                when {
                    !isRelay(tag) || !isClosing(tag[1]) -> tag
                    listed -> null
                    else -> {
                        listed = true
                        listOf(tag[0], RelayConfig.INBOX_RELAY)
                    }
                }
            }
        }
    }
}
