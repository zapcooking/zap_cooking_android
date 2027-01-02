package cooking.zap.app.viewmodel

import android.util.Log
import cooking.zap.app.lazarus.getContentEncryption
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.CustomEmoji
import cooking.zap.app.nostr.Filter
import cooking.zap.app.relay.OutboxRouter
import kotlinx.coroutines.delay
import cooking.zap.app.nostr.Nip09
import cooking.zap.app.nostr.Nip30
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.BookmarkRepository
import cooking.zap.app.repo.BookmarkSetRepository
import cooking.zap.app.repo.CustomEmojiRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.InterestRepository
import cooking.zap.app.repo.ListRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import cooking.zap.app.repo.SignedList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/**
 * Handles CRUD for follow-set lists, bookmark sets, and custom emoji sets.
 * Extracted from FeedViewModel to reduce its size.
 */
class ListCrudManager(
    private val relayPool: RelayPool,
    private val subManager: SubscriptionManager,
    private val eventRepo: EventRepository,
    private val listRepo: ListRepository,
    private val interestRepo: InterestRepository,
    private val bookmarkSetRepo: BookmarkSetRepository,
    private val bookmarkRepo: BookmarkRepository,
    private val customEmojiRepo: CustomEmojiRepository,
    private val metadataFetcher: MetadataFetcher,
    private val outboxRouter: OutboxRouter?,
    private val ownLists: OwnLists,
    private val scope: CoroutineScope,
    private val processingContext: CoroutineContext,
    private val getSigner: () -> NostrSigner?,
    private val getUserPubkey: () -> String?
) {
    /** Change one of the member's lists. [build] runs once their newest version is known, see [OwnLists.edit]. */
    private fun edit(kind: Int, dTag: String = "", build: suspend (NostrSigner) -> Draft?) {
        val s = getSigner() ?: return
        scope.launch { ownLists.edit(s, kind, dTag) { build(s) } }
    }

    // -- Lists that can have private entries --

    /** Fails when a signer app answers with something else than encrypted text. */
    private suspend fun NostrSigner.encryptForSelf(text: String) =
        nip44Encrypt(text, pubkeyHex).also { check(getContentEncryption(it) != null) { "not encrypted" } }

    private suspend fun save(event: NostrEvent, privateText: String?) = when (event.kind) {
        Nip51.KIND_FOLLOW_SET -> listRepo.updateFromEvent(event, privateText, certain = true)
        Nip51.KIND_BOOKMARK_SET -> bookmarkSetRepo.updateFromEvent(event, privateText, certain = true)
        else -> bookmarkRepo.loadFromEvent(event, privateText, certain = true)
    }

    private suspend fun newList(s: NostrSigner, dTag: String, title: String, isPrivate: Boolean): Draft {
        val open = listOf(listOf("d", dTag))
        val name = listOf("title", title)
        if (!isPrivate) return SignedList(open + listOf(name), "", emptyList()).toDraft(::save)
        val private = listOf(name)
        return SignedList(open, s.encryptForSelf(Nip51.buildPrivateContent(private)), private).toDraft(::save)
    }

    /**
     * Add or remove one entry, and leave the rest as it is. In a list with any private entries a
     * new one is private too, and in a private one without entries. The bookmark list itself adds
     * publicly. A private reply is only added where that is private.
     */
    private fun changeEntry(kind: Int, dTag: String, type: String, value: String, add: Boolean) {
        val s = getSigner() ?: return
        scope.launch {
            ownLists.edit(s, kind, dTag) { signed ->
                val list = signed ?: if (kind == Nip51.KIND_BOOKMARK_LIST) SignedList.EMPTY else return@edit null
                val privately = when (kind) {
                    Nip51.KIND_BOOKMARK_LIST -> false
                    // One without anybody in it counts as private, as it's shown.
                    Nip51.KIND_FOLLOW_SET -> list.hasPrivatePart || list.tags.none { it.size >= 2 && it[0] == "p" }
                    // An emptied one can be private without a private part.
                    else -> list.hasPrivatePart || bookmarkSetRepo.getSet(s.pubkeyHex, dTag)?.isPrivate == true
                }
                if (add && !privately && type == "e" && eventRepo.isPrivate(value)) return@edit null
                val hint = if (type == "e") eventRepo.getRelayHintsForEvents(setOf(value))[value] else null
                val changed = if (add) list.adding(listOfNotNull(type, value, hint), privately) { s.encryptForSelf(it) }
                else list.removing(listOf(type, value)) { s.encryptForSelf(it) }
                changed?.toDraft(::save)
            }
        }
    }

    fun changeBookmark(eventId: String, add: Boolean) = changeEntry(Nip51.KIND_BOOKMARK_LIST, "", "e", eventId, add)

    private fun dTagFor(name: String) = name.trim().lowercase().replace(Regex("[^a-z0-9-_]"), "-")

    /** Delete one of the member's lists everywhere, then [remove] it here. */
    private fun delete(kind: Int, dTag: String, remove: (pubkey: String) -> Unit) {
        val s = getSigner() ?: return
        scope.launch {
            val event = try {
                s.signEvent(kind = 5, content = "", tags = Nip09.buildAddressableDeletionTags(kind, s.pubkeyHex, dTag))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Declined, or the signer app couldn't. The list stays.
                Log.w("ListCrud", "deletion of kind $kind wasn't signed: ${e.javaClass.simpleName}")
                return@launch
            }
            // First: a change that is being sent right now would come after the deletion otherwise.
            ownLists.deleted(event, kind, dTag)
            relayPool.sendToWriteRelays(ClientMessage.event(event))
            remove(s.pubkeyHex)
        }
    }

    // -- Follow Set (kind 30000) CRUD --

    /** When they already have a list with this name, it stays as it is. */
    fun createList(name: String, isPrivate: Boolean = false) {
        val dTag = dTagFor(name)
        edit(Nip51.KIND_FOLLOW_SET, dTag) { s ->
            if (listRepo.getList(s.pubkeyHex, dTag) != null) null
            else newList(s, dTag, name.trim(), isPrivate)
        }
    }

    fun addToList(dTag: String, pubkey: String) = changeEntry(Nip51.KIND_FOLLOW_SET, dTag, "p", pubkey, add = true)

    fun removeFromList(dTag: String, pubkey: String) = changeEntry(Nip51.KIND_FOLLOW_SET, dTag, "p", pubkey, add = false)

    fun deleteList(dTag: String) = delete(Nip51.KIND_FOLLOW_SET, dTag) { listRepo.removeList(it, dTag) }

    fun fetchUserLists(pubkey: String) {
        val subId = "user-lists-${pubkey.take(8)}"
        val filter = Filter(kinds = listOf(Nip51.KIND_FOLLOW_SET), authors = listOf(pubkey), limit = 50)
        relayPool.sendToAll(ClientMessage.req(subId, filter))
        scope.launch {
            subManager.awaitEoseWithTimeout(subId)
            subManager.closeSubscription(subId)
        }
    }

    // -- Bookmark Set (kind 30003) CRUD --

    /** When they already have a set with this name, it stays as it is. */
    fun createBookmarkSet(name: String, isPrivate: Boolean = false) {
        val dTag = dTagFor(name)
        edit(Nip51.KIND_BOOKMARK_SET, dTag) { s ->
            if (bookmarkSetRepo.getSet(s.pubkeyHex, dTag) != null) null
            else newList(s, dTag, name.trim(), isPrivate)
        }
    }

    fun addNoteToBookmarkSet(dTag: String, eventId: String) = changeEntry(Nip51.KIND_BOOKMARK_SET, dTag, "e", eventId, add = true)

    fun removeNoteFromBookmarkSet(dTag: String, eventId: String) = changeEntry(Nip51.KIND_BOOKMARK_SET, dTag, "e", eventId, add = false)

    fun deleteBookmarkSet(dTag: String) = delete(Nip51.KIND_BOOKMARK_SET, dTag) { bookmarkSetRepo.removeSet(it, dTag) }

    fun fetchBookmarkSetEvents(dTag: String) {
        val myPubkey = getUserPubkey() ?: return
        val set = bookmarkSetRepo.getSet(myPubkey, dTag) ?: return
        fetchMissing("fetch-bkset-${dTag.take(8)}", set.eventIds)
    }

    fun fetchBookmarkEvents() = fetchMissing("fetch-bookmarks", bookmarkRepo.getBookmarkedIds())

    /** Ask relays for the posts of a list that aren't on this phone. */
    private fun fetchMissing(subId: String, eventIds: Collection<String>) {
        // A private reply that was deleted here isn't on the phone either, and no public relay has it.
        val missing = eventRepo.withoutPrivate(eventIds.filter { eventRepo.getEvent(it) == null })
        if (missing.isEmpty()) return
        val filter = Filter(ids = missing)
        relayPool.sendToTopRelays(ClientMessage.req(subId, filter))
        scope.launch {
            subManager.awaitEoseWithTimeout(subId)
            subManager.closeSubscription(subId)
            eventRepo.bumpEventCacheVersion()
            withContext(processingContext) {
                metadataFetcher.sweepMissingProfiles()
            }
        }
    }

    // -- Interest Set (kind 30015) CRUD --

    fun followHashtag(hashtag: String, dTag: String) = followHashtags(setOf(hashtag), dTag)

    fun followHashtags(hashtags: Set<String>, dTag: String, setTitle: String? = null) {
        if (hashtags.isEmpty()) return
        edit(Nip51.KIND_INTEREST_SET, dTag) {
            val existing = interestRepo.getSet(dTag)
            val all = existing?.hashtags.orEmpty() + hashtags.map { it.lowercase() }
            Draft(Nip51.buildInterestSetTags(dTag, all, title = setTitle ?: existing?.name?.takeIf { it != dTag }))
        }
    }

    fun unfollowHashtag(hashtag: String, dTag: String) = edit(Nip51.KIND_INTEREST_SET, dTag) {
        val existing = interestRepo.getSet(dTag) ?: return@edit null
        Draft(Nip51.buildInterestSetTags(dTag, existing.hashtags - hashtag.lowercase(), title = existing.name.takeIf { it != dTag }))
    }

    /** When they already have a set with this name, it stays as it is. */
    fun createInterestSet(name: String) {
        val dTag = dTagFor(name)
        edit(Nip51.KIND_INTEREST_SET, dTag) {
            if (interestRepo.getSet(dTag) != null) null
            else Draft(Nip51.buildInterestSetTags(dTag, emptySet(), title = name.trim()))
        }
    }

    fun renameInterestSet(dTag: String, newName: String) = edit(Nip51.KIND_INTEREST_SET, dTag) {
        val existing = interestRepo.getSet(dTag) ?: return@edit null
        Draft(Nip51.buildInterestSetTags(dTag, existing.hashtags, title = newName.trim()))
    }

    fun deleteInterestSet(dTag: String) = delete(Nip51.KIND_INTEREST_SET, dTag) { pubkey ->
        // Kept on the phone, so that a copy a relay still has is ignored from now on. Only once the
        // deletion is signed: the mark also takes the saved set away at the next start.
        eventRepo.deletedEventsRepo?.markDeletedAddress(Nip51.KIND_INTEREST_SET, pubkey, dTag)
        interestRepo.removeSet(dTag)
    }

    // -- Custom Emoji (NIP-30) CRUD --

    fun createEmojiSet(name: String, emojis: List<CustomEmoji>) {
        val dTag = dTagFor(name)
        edit(Nip30.KIND_EMOJI_SET, dTag) {
            val existing = customEmojiRepo.getOwnSet(dTag)?.emojis.orEmpty()
            Draft(Nip30.buildEmojiSetTags(dTag, name.trim(), (existing + emojis).distinct()))
        }
    }

    fun updateEmojiSet(dTag: String, title: String, emojis: List<CustomEmoji>) {
        val shown = customEmojiRepo.getOwnSet(dTag)?.emojis.orEmpty()
        edit(Nip30.KIND_EMOJI_SET, dTag) {
            val now = customEmojiRepo.getOwnSet(dTag)?.emojis.orEmpty()
            Draft(Nip30.buildEmojiSetTags(dTag, title, changed(now, shown, emojis)))
        }
    }

    fun deleteEmojiSet(dTag: String) = delete(Nip30.KIND_EMOJI_SET, dTag) {}

    fun publishUserEmojiList(emojis: List<CustomEmoji>, setRefs: List<String>) {
        val shown = customEmojiRepo.userEmojiList.value
        editEmojiList { nowEmojis, nowRefs ->
            changed(nowEmojis, shown?.emojis.orEmpty(), emojis) to changed(nowRefs, shown?.setReferences.orEmpty(), setRefs)
        }
    }

    /**
     * [wanted] was made from [shown], but the newest list, [now], can be another one. So only
     * what the member added and removed is applied to it.
     */
    private fun <T> changed(now: List<T>, shown: List<T>, wanted: List<T>): List<T> =
        if (now == shown) wanted else (now - (shown - wanted.toSet()).toSet() + (wanted - shown.toSet())).distinct()

    private fun editEmojiList(change: (List<CustomEmoji>, List<String>) -> Pair<List<CustomEmoji>, List<String>>) =
        edit(Nip30.KIND_USER_EMOJI_LIST) {
            val now = customEmojiRepo.userEmojiList.value
            val (emojis, refs) = change(now?.emojis.orEmpty(), now?.setReferences.orEmpty())
            Draft(Nip30.buildUserEmojiListTags(emojis, refs))
        }

    fun addSetToEmojiList(pubkey: String, dTag: String) = editEmojiList { emojis, refs ->
        val ref = Nip30.buildSetReference(pubkey, dTag)
        emojis to if (ref in refs) refs else refs + ref
    }

    fun removeSetFromEmojiList(pubkey: String, dTag: String) = editEmojiList { emojis, refs ->
        emojis to refs - Nip30.buildSetReference(pubkey, dTag)
    }

    fun fetchEmojiSets() {
        val refs = customEmojiRepo.getSetReferences()
        if (refs.isEmpty()) return
        val parsed = refs.mapNotNull { ref ->
            Nip30.parseSetReference(ref)?.let { (_, pubkey, dTag) -> pubkey to dTag }
        }
        if (parsed.isEmpty()) return
        // Send per-author via outbox routing to hit each author's write relays,
        // with a fallback to read+top relays for authors without known relay lists.
        val subIds = mutableListOf<String>()
        for ((pubkey, dTag) in parsed) {
            val filter = Filter(kinds = listOf(Nip30.KIND_EMOJI_SET), authors = listOf(pubkey), dTags = listOf(dTag), limit = 1)
            val subId = "emoji-set-${pubkey.take(8)}"
            subIds.add(subId)
            val targeted = outboxRouter?.subscribeToUserWriteRelays(subId, pubkey, filter)
            if (targeted == null || targeted.isEmpty()) {
                val msg = ClientMessage.req(subId, filter)
                relayPool.sendToReadRelays(msg)
                relayPool.sendToTopRelays(msg, maxRelays = 5)
            }
        }
        // Wait for results then clean up — don't close on first EOSE since that
        // may be a relay with 0 results while slower relays have the data.
        scope.launch {
            delay(4_000)
            for (subId in subIds) subManager.closeSubscription(subId)
        }
    }
}
