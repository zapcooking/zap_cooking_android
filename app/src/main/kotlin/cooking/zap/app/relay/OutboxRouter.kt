package cooking.zap.app.relay

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip22
import cooking.zap.app.nostr.RelayHints
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.RelayListRepository

class OutboxRouter(
    private val relayPool: RelayPool,
    private val relayListRepo: RelayListRepository,
    private val relayHintStore: cooking.zap.app.repo.RelayHintStore? = null,
    private val relayScoreBoard: RelayScoreBoard? = null,
    private val eventRepo: EventRepository? = null
) {
    companion object {
        /**
         * Maximum number of authors per filter in a single REQ.
         * Big relays (damus.io, nos.social) reject requests where total filter items exceed
         * their limit. Keeping author lists ≤200 per REQ avoids "total filter items too large".
         */
        private const val MAX_AUTHORS_PER_FILTER = 200

        /**
         * Maximum number of e-tags per filter. Relays reject REQs when total filter items
         * exceed their limit. Chunking e-tags into multi-filter REQs avoids silent rejections.
         */
        const val MAX_ETAGS_PER_FILTER = 150

        /**
         * Pure relay-hint selector used by [getRelayHint].
         *
         * All candidate tiers are sanitized with [RelayHints.sanitizeOrNull] so
         * non-`wss://`, local/IP, curated feed (`feed.zap.cooking`), and private
         * (`pantry.zap.cooking`) relays are never emitted as hints.
         *
         * Tier order:
         * 1. Overlap between the referenced author's NIP-65 write (outbox) relays
         *    and seen-on relays for the event.
         * 2. Overlap between the referenced author's NIP-65 write relays and our
         *    outbox relays.
         * 3. The referenced author's first valid NIP-65 write relay.
         * 4. First valid seen-on relay for the referenced event.
         * 5. First valid accumulated hint for the author (`RelayHintStore`).
         * 6. First valid relay from our own outbox.
         * 7. Empty string when no valid public `wss://` relay exists.
         */
        fun selectRelayHint(
            authorWriteRelays: Collection<String>,
            seenOnRelays: Collection<String> = emptyList(),
            hintStoreRelays: Collection<String> = emptyList(),
            ourOutboxRelays: Collection<String> = emptyList(),
        ): String {
            val validWrite = authorWriteRelays.mapNotNull { RelayHints.sanitizeOrNull(it) }.distinct()
            val validSeenOn = seenOnRelays.mapNotNull { RelayHints.sanitizeOrNull(it) }.distinct()
            val validHints = hintStoreRelays.mapNotNull { RelayHints.sanitizeOrNull(it) }.distinct()
            val validOurOutbox = ourOutboxRelays.mapNotNull { RelayHints.sanitizeOrNull(it) }.distinct()

            if (validWrite.isNotEmpty()) {
                val seenSet = validSeenOn.toSet()
                validWrite.firstOrNull { it in seenSet }?.let { return it }
                val ourSet = validOurOutbox.toSet()
                validWrite.firstOrNull { it in ourSet }?.let { return it }
                return validWrite.first()
            }

            if (validSeenOn.isNotEmpty()) return validSeenOn.first()
            if (validHints.isNotEmpty()) return validHints.first()
            if (validOurOutbox.isNotEmpty()) return validOurOutbox.first()
            return ""
        }
    }

    /**
     * Build a single REQ with multiple filters, each containing ≤[MAX_AUTHORS_PER_FILTER] authors.
     * Uses one subscription ID — no chunk subIds needed. Each template filter is expanded into
     * N copies (one per author chunk), all packed into a single REQ message.
     *
     * Example: 500 authors + 1 template → ["REQ","feed",{authors:[1..200]},{authors:[201..400]},{authors:[401..500]}]
     *
     * @param limitPerAuthor When true, each chunk's filter gets `limit = chunk.size`
     *                       (useful for kind-0 profile requests where you expect 1 event/author).
     */
    private fun sendChunkedToAll(
        subId: String,
        authors: List<String>,
        templateFilters: List<Filter>,
        limitPerAuthor: Boolean = false
    ) {
        val chunks = authors.chunked(MAX_AUTHORS_PER_FILTER)
        val allFilters = mutableListOf<Filter>()
        for (chunk in chunks) {
            for (f in templateFilters) {
                val withAuthors = f.copy(authors = chunk)
                allFilters.add(if (limitPerAuthor) withAuthors.copy(limit = chunk.size) else withAuthors)
            }
        }
        val msg = if (allFilters.size == 1) ClientMessage.req(subId, allFilters[0])
        else ClientMessage.req(subId, allFilters)
        relayPool.sendToAll(msg)
    }

    /**
     * Like [sendChunkedToAll] but sends only to top connected relays to avoid broadcast storms.
     * Used for profile metadata fetches where full-pool broadcast is wasteful.
     */
    private fun sendChunkedToTopRelays(
        subId: String,
        authors: List<String>,
        templateFilters: List<Filter>,
        limitPerAuthor: Boolean = false,
        maxRelays: Int = 10
    ) {
        val chunks = authors.chunked(MAX_AUTHORS_PER_FILTER)
        val allFilters = mutableListOf<Filter>()
        for (chunk in chunks) {
            for (f in templateFilters) {
                val withAuthors = f.copy(authors = chunk)
                allFilters.add(if (limitPerAuthor) withAuthors.copy(limit = chunk.size) else withAuthors)
            }
        }
        val msg = if (allFilters.size == 1) ClientMessage.req(subId, allFilters[0])
        else ClientMessage.req(subId, allFilters)
        relayPool.sendToTopRelays(msg, maxRelays)
    }

    /**
     * Subscribe to content from [authors] by routing to each author's write relays.
     * Accepts multiple template filters — each gets `.copy(authors=subset)` per relay group.
     *
     * Uses a unified per-relay author map: each relay gets exactly ONE REQ containing all
     * authors relevant to it (outbox-routed + fallback merged). This avoids sub ID collisions
     * where a second sendToAll would overwrite a targeted REQ on the same relay.
     *
     * Authors without known relay lists are merged into each persistent relay's author set
     * (not broadcast separately), so each relay only receives authors relevant to it.
     *
     * [indexerRelays] receive the FULL author list as a safety net — when an author's write
     * relay is down, the indexer catches their notes. Event dedup handles overlaps.
     *
     * [blockedUrls] filters write relays before placement so authors always land on reachable
     * relays within their MIN_REDUNDANCY budget.
     *
     * Returns the set of relay URLs that received subscriptions.
     */
    fun subscribeByAuthors(
        subId: String,
        authors: List<String>,
        vararg templateFilters: Filter,
        indexerRelays: List<String> = emptyList(),
        blockedUrls: Set<String> = emptySet()
    ): Set<String> {
        val targetedRelays = mutableSetOf<String>()
        val templateList = templateFilters.toList()

        // Build unified relay → authors map, only using relays already in the pool.
        // Creating ephemeral connections per write-relay URL is too expensive — thousands
        // of unique URLs from kind 10002 lists across a large follow graph.
        val poolUrls = relayPool.getRelayUrls().toSet()
        Log.d("RLC", "[OutboxRouter] poolUrls=${poolUrls.size}, connectedCount=${relayPool.connectedCount.value}")
        val relayToAuthors = mutableMapOf<String, MutableSet<String>>()
        val fallbackAuthors = mutableListOf<String>()
        val trulyUnknown = mutableListOf<String>()

        for (author in authors) {
            val writeRelays = relayListRepo.getWriteRelays(author)
            if (writeRelays != null) {
                val eligible = writeRelays.filter { it !in blockedUrls && it in poolUrls }
                if (eligible.isNotEmpty()) {
                    for (url in eligible) {
                        relayToAuthors.getOrPut(url) { mutableSetOf() }.add(author)
                    }
                } else {
                    fallbackAuthors.add(author)
                }
            } else {
                fallbackAuthors.add(author)
            }
        }

        // Route fallback authors via scoreboard data (known author→relay mappings from
        // kind 10002) before dumping to pinned relays. This avoids sending 80+ author queries
        // to personal relays when the pool shrinks and write relays leave the pool.
        if (fallbackAuthors.isNotEmpty()) {
            val scoreboardRouted = relayScoreBoard?.getRelaysForAuthors(fallbackAuthors)

            if (scoreboardRouted != null && scoreboardRouted.isNotEmpty()) {
                for ((relayUrl, authors) in scoreboardRouted) {
                    if (relayUrl.isEmpty()) {
                        trulyUnknown.addAll(authors)
                    } else if (relayUrl !in blockedUrls) {
                        relayToAuthors.getOrPut(relayUrl) { mutableSetOf() }.addAll(authors)
                    }
                }
            } else {
                trulyUnknown.addAll(fallbackAuthors)
            }

            // Truly unknown authors → high-coverage pinned relays only (not personal relays)
            if (trulyUnknown.isNotEmpty()) {
                val coverageCounts = relayScoreBoard?.getCoverageCounts() ?: emptyMap()
                val pinnedUrls = relayPool.getPinnedRelayUrls()
                val fallbackTargets = if (pinnedUrls.isNotEmpty()) {
                    poolUrls.filter { it in pinnedUrls && (coverageCounts[it] ?: 0) >= 10 }
                        .ifEmpty { poolUrls.filter { it in pinnedUrls }.take(2) }
                } else {
                    poolUrls.take(5)
                }
                for (url in fallbackTargets) {
                    relayToAuthors.getOrPut(url) { mutableSetOf() }.addAll(trulyUnknown)
                }
            }
        }

        // Send one REQ per relay with its complete author set (chunked)
        for ((relayUrl, relayAuthors) in relayToAuthors) {
            val authorList = relayAuthors.toList()
            val chunks = authorList.chunked(MAX_AUTHORS_PER_FILTER)
            val allFilters = mutableListOf<Filter>()
            for (chunk in chunks) {
                for (f in templateList) {
                    allFilters.add(f.copy(authors = chunk))
                }
            }
            val msg = if (allFilters.size == 1) ClientMessage.req(subId, allFilters[0])
            else ClientMessage.req(subId, allFilters)
            relayPool.sendToRelay(relayUrl, msg)
            targetedRelays.add(relayUrl)
        }

        // Indexer relay safety net: send FULL author list to each indexer relay
        if (indexerRelays.isNotEmpty() && authors.isNotEmpty()) {
            val chunks = authors.chunked(MAX_AUTHORS_PER_FILTER)
            val allFilters = mutableListOf<Filter>()
            for (chunk in chunks) {
                for (f in templateList) {
                    allFilters.add(f.copy(authors = chunk))
                }
            }
            val msg = if (allFilters.size == 1) ClientMessage.req(subId, allFilters[0])
            else ClientMessage.req(subId, allFilters)
            for (indexerUrl in indexerRelays) {
                if (indexerUrl in blockedUrls) continue
                relayPool.sendToRelay(indexerUrl, msg)
                targetedRelays.add(indexerUrl)
            }
        }

        val scoreboardRouted = fallbackAuthors.size - trulyUnknown.size
        Log.d("RLC", "[OutboxRouter] subscribeByAuthors($subId): ${authors.size} authors → " +
                "${relayToAuthors.size} pool relays targeted, ${fallbackAuthors.size} fallback authors " +
                "($scoreboardRouted scoreboard-routed, ${trulyUnknown.size} truly-unknown), " +
                "${indexerRelays.size} indexers")

        return targetedRelays
    }

    /**
     * Request profiles for [pubkeys] from their known write relays + general relays.
     * Large author lists are chunked to stay within relay filter limits.
     */
    fun requestProfiles(subId: String, pubkeys: List<String>) {
        // Group by write relay and send targeted requests
        val knownPubkeys = pubkeys.filter { relayListRepo.hasRelayList(it) }
        val unknownPubkeys = pubkeys.filter { !relayListRepo.hasRelayList(it) }

        val profileKinds = listOf(0, 30315)

        if (knownPubkeys.isNotEmpty()) {
            val relayToAuthors = groupAuthorsByWriteRelay(knownPubkeys)
            for ((relayUrl, relayAuthors) in relayToAuthors) {
                if (relayUrl.isEmpty()) {
                    sendChunkedToAll(subId, relayAuthors, listOf(
                        Filter(kinds = profileKinds)
                    ), limitPerAuthor = true)
                } else {
                    val f = Filter(kinds = profileKinds, authors = relayAuthors, limit = relayAuthors.size * 2)
                    relayPool.sendToRelayOrEphemeral(relayUrl, ClientMessage.req(subId, f))
                }
            }
        }

        // Fallback: send unknown pubkeys to top relays + profile indexers
        if (unknownPubkeys.isNotEmpty()) {
            sendChunkedToTopRelays(subId, unknownPubkeys, listOf(
                Filter(kinds = profileKinds)
            ), limitPerAuthor = true)
            // Also query profile-specialized relays via ephemeral connections
            val chunks = unknownPubkeys.chunked(MAX_AUTHORS_PER_FILTER)
            for (chunk in chunks) {
                val f = Filter(kinds = profileKinds, authors = chunk, limit = chunk.size * 2)
                val msg = ClientMessage.req(subId, f)
                for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                    relayPool.sendToRelayOrEphemeral(url, msg)
                }
            }
        }
    }


    /**
     * Subscribe to a specific user's content via their write relays.
     * Falls back to general relays when no write relays are known.
     */
    /**
     * [exclude] skips relays (compared via [RelayConfig.normalizeForCompare]) in
     * both the targeted and fallback paths — e.g. grocery/planner reads must not
     * REQ the members relay: those kinds are never written there and pantry
     * answers with a NIP-42 CLOSED instead of an EOSE, stalling EOSE-counted waits.
     */
    fun subscribeToUserWriteRelays(
        subId: String,
        pubkey: String,
        filter: Filter,
        exclude: Set<String> = emptySet(),
    ): Set<String> {
        val excludeNormalized = exclude.mapTo(HashSet()) { RelayConfig.normalizeForCompare(it) }
        fun excluded(url: String) = RelayConfig.normalizeForCompare(url) in excludeNormalized
        val targetedRelays = mutableSetOf<String>()
        val writeRelays = relayListRepo.getWriteRelays(pubkey)

        if (writeRelays != null) {
            val msg = ClientMessage.req(subId, filter)
            for (url in writeRelays) {
                if (excluded(url)) continue
                if (relayPool.sendToRelayOrEphemeral(url, msg)) {
                    targetedRelays.add(url)
                }
            }
        }

        // Fallback: if still no targeted relays found, send to all general relays
        if (targetedRelays.isEmpty()) {
            val msg = ClientMessage.req(subId, filter)
            if (excludeNormalized.isEmpty()) {
                relayPool.sendToAll(msg)
                targetedRelays.addAll(relayPool.getRelayUrls())
            } else {
                for (url in relayPool.getRelayUrls()) {
                    if (excluded(url)) continue
                    if (relayPool.sendToRelayOrEphemeral(url, msg)) targetedRelays.add(url)
                }
            }
        }

        return targetedRelays
    }

    /**
     * Subscribe to replies on a user's read relays (where commenters should publish).
     * Falls back to general relays when no read relays are known.
     */
    fun subscribeToUserReadRelays(subId: String, pubkey: String, filter: Filter): Set<String> =
        subscribeToUserReadRelays(subId, pubkey, listOf(filter))

    /**
     * Multi-filter variant: all filters ride in ONE REQ frame (relay-side OR
     * between sibling filter objects). Used by the thread screen, whose NIP-22
     * comment filter (#E) must never be folded into the reply filter (#e) —
     * within a single filter the conditions are ANDed.
     */
    fun subscribeToUserReadRelays(subId: String, pubkey: String, filters: List<Filter>): Set<String> {
        val targetedRelays = mutableSetOf<String>()
        val readRelays = relayListRepo.getReadRelays(pubkey)

        if (readRelays != null) {
            val msg = ClientMessage.req(subId, filters)
            for (url in readRelays) {
                if (relayPool.sendToRelayOrEphemeral(url, msg)) {
                    targetedRelays.add(url)
                }
            }
        }

        // Fallback: if no targeted relays found, send to all general relays
        if (targetedRelays.isEmpty()) {
            val msg = ClientMessage.req(subId, filters)
            relayPool.sendToAll(msg)
            targetedRelays.addAll(relayPool.getRelayUrls())
        }

        return targetedRelays
    }

    /**
     * Publish an event to own write relays AND the target user's read (inbox) relays.
     * Used for replies, reactions, and reposts so they reach the intended recipient.
     */
    fun publishToInbox(eventMsg: String, targetPubkey: String): Int =
        publishToInbox(eventMsg, listOf(targetPubkey))

    /**
     * Publish an event to own write relays AND the union of all target users' read (inbox)
     * relays. Inbox URLs are deduplicated across targets and against our own write relays,
     * so when multiple mentioned pubkeys share an inbox the note is only sent there once.
     */
    fun publishToInbox(eventMsg: String, targetPubkeys: Collection<String>): Int {
        var sentCount = relayPool.sendToWriteRelays(eventMsg)
        if (targetPubkeys.isEmpty()) return sentCount
        val ourWrite = relayPool.getWriteRelayUrls().toSet()
        val inboxUrls = mutableSetOf<String>()
        for (pk in targetPubkeys.toSet()) {
            val readRelays = relayListRepo.getReadRelays(pk) ?: continue
            inboxUrls.addAll(readRelays)
        }
        for (url in inboxUrls) {
            if (url in ourWrite) continue
            if (relayPool.sendToRelayOrEphemeral(url, eventMsg)) sentCount++
        }
        return sentCount
    }

    /**
     * Pick the best validated public `wss://` relay hint URL for an event
     * authored by [pubkey] (optionally identified by [eventId]).
     *
     * Prefers the referenced author's NIP-65 write (outbox) relays where the
     * event was published, falls back to seen-on relays for [eventId], then
     * accumulated author hints, then our sanitized outbox, and never emits
     * private/non-public relays (`wss://pantry.zap.cooking`, `wss://feed.zap.cooking`).
     */
    fun getRelayHint(pubkey: String, eventId: String? = null): String {
        val theirOutbox = if (pubkey.isNotBlank()) {
            relayListRepo.getWriteRelays(pubkey).orEmpty()
        } else {
            emptyList()
        }
        val seenOn = eventId?.takeIf { it.isNotBlank() }?.let { id ->
            runCatching { eventRepo?.getEventRelays(id) }.getOrNull()
        }.orEmpty()
        val hints = if (pubkey.isNotBlank()) {
            relayHintStore?.getHints(pubkey).orEmpty()
        } else {
            emptySet()
        }
        val ourOutbox = relayPool.getWriteRelayUrls()
        return selectRelayHint(
            authorWriteRelays = theirOutbox,
            seenOnRelays = seenOn,
            hintStoreRelays = hints,
            ourOutboxRelays = ourOutbox,
        )
    }

    /**
     * Where [pubkey]'s own relay list says they publish, or null when we don't have their list
     * or it was saved without checking its signature.
     */
    fun knownWriteRelays(pubkey: String): List<String>? =
        if (relayListRepo.isChecked(pubkey)) relayListRepo.getWriteRelays(pubkey) else null

    /** Keep the relay list [event], which is checked and surely the newest. */
    fun useRelayList(event: cooking.zap.app.nostr.NostrEvent) = relayListRepo.updateFromEvent(event, certain = true)

    /**
     * Request kind 10002 relay lists for pubkeys we don't have cached yet.
     * Returns the subscription ID if a request was sent, null otherwise.
     */
    fun requestMissingRelayLists(pubkeys: List<String>, subId: String = "relay-lists"): String? {
        val missing = relayListRepo.getMissingPubkeys(pubkeys)
        Log.d("OutboxRouter", "requestMissingRelayLists: ${pubkeys.size} total, ${pubkeys.size - missing.size} cached, ${missing.size} missing")
        if (missing.isEmpty()) return null

        sendChunkedToAll(subId, missing, listOf(Filter(kinds = listOf(10002))))
        return subId
    }

    /**
     * Bootstrap request: fetch both relay lists (kind 10002) and profiles (kind 0)
     * for all [pubkeys] in a single REQ. Profiles are fetched for all pubkeys regardless
     * of whether we already have their relay list — profile data may be missing or stale.
     *
     * Returns the subscription ID if a request was sent, null otherwise.
     */
    fun requestRelayListsAndProfiles(
        pubkeys: List<String>,
        profileRepo: cooking.zap.app.repo.ProfileRepository,
        subId: String = "relay-lists"
    ): String? {
        val missingRelayLists = relayListRepo.getMissingPubkeys(pubkeys)
        val missingProfiles = pubkeys.filter { !profileRepo.has(it) }

        // If relay lists are fully cached and recently synced, skip kind 10002 entirely —
        // only fetch missing profiles. This avoids downloading 30k+ relay-list events on
        // every startup just because profile data isn't persisted.
        if (missingRelayLists.isEmpty() && relayListRepo.isSyncFresh()) {
            Log.d("OutboxRouter", "requestRelayListsAndProfiles: relay lists fresh, " +
                    "skipping kind 10002 — fetching ${missingProfiles.size} missing profiles only")
            if (missingProfiles.isEmpty()) return null
            sendChunkedToAll(subId, missingProfiles, listOf(Filter(kinds = listOf(0))))
            return subId
        }

        val allMissing = (missingRelayLists + missingProfiles).distinct()
        Log.d("OutboxRouter", "requestRelayListsAndProfiles: ${pubkeys.size} total, " +
                "${missingRelayLists.size} missing relay lists, ${missingProfiles.size} missing profiles, " +
                "${allMissing.size} unique to fetch")
        if (allMissing.isEmpty()) return null

        sendChunkedToAll(subId, allMissing, listOf(Filter(kinds = listOf(0, 10002))))
        return subId
    }

    /**
     * Force-fetch kind 10002 relay lists for ALL [pubkeys], ignoring the local cache.
     * Used by the background refresh loop to pick up relay list changes since last sync.
     */
    fun requestAllRelayLists(pubkeys: List<String>, subId: String = "relay-lists"): String? {
        if (pubkeys.isEmpty()) return null
        Log.d("OutboxRouter", "requestAllRelayLists: force-refreshing ${pubkeys.size} relay lists")
        sendChunkedToAll(subId, pubkeys, listOf(Filter(kinds = listOf(10002))))
        return subId
    }

    /**
     * Subscribe for engagement data (reactions, zaps, replies) on events, routed to each
     * author's read (inbox) relays per NIP-65. Reactors publish to the author's inbox,
     * so we must query there instead of our own read relays.
     *
     * @param prefix Subscription ID prefix (e.g. "engage", "user-engage")
     * @param eventsByAuthor Map of authorPubkey -> list of eventIds authored by them
     * @param activeSubIds Mutable list to track created subscription IDs for later cleanup
     */
    /**
     * Returns the number of unique relays the subscription was sent to,
     * so callers can compute a meaningful EOSE count target.
     */
    fun subscribeEngagementByAuthors(
        prefix: String,
        eventsByAuthor: Map<String, List<String>>,
        activeSubIds: MutableList<String>,
        safetyNetRelays: List<String> = emptyList(),
        since: Long? = null
    ): Int {
        val targetedRelays = mutableSetOf<String>()

        // Group authors by their read (inbox) relays
        val relayToEventIds = mutableMapOf<String, MutableList<String>>()
        val fallbackEventIds = mutableListOf<String>()

        for ((authorPubkey, eventIds) in eventsByAuthor) {
            val readRelays = relayListRepo.getReadRelays(authorPubkey)
            if (readRelays != null && readRelays.isNotEmpty()) {
                for (url in readRelays) {
                    relayToEventIds.getOrPut(url) { mutableListOf() }.addAll(eventIds)
                }
            } else {
                fallbackEventIds.addAll(eventIds)
            }
        }

        // Single sub ID sent to each relevant inbox relay — each relay independently
        // tracks its own subscription, and closeOnAllRelays(prefix) cleans up all of them.
        activeSubIds.add(prefix)

        for ((relayUrl, eventIds) in relayToEventIds) {
            val uniqueIds = eventIds.distinct()
            val filters = uniqueIds.chunked(MAX_ETAGS_PER_FILTER).map { chunk ->
                Filter(kinds = listOf(1, Nip22.KIND_COMMENT, 5, 6, 7, 1018, 9735), eTags = chunk, limit = 500, since = since)
            }
            val msg = if (filters.size == 1) ClientMessage.req(prefix, filters[0])
            else ClientMessage.req(prefix, filters)
            if (relayPool.sendToRelayOrEphemeral(relayUrl, msg)) {
                targetedRelays.add(relayUrl)
            }
        }

        // Fallback: authors without known relay lists → send to our read relays
        if (fallbackEventIds.isNotEmpty()) {
            val uniqueIds = fallbackEventIds.distinct()
            val filters = uniqueIds.chunked(MAX_ETAGS_PER_FILTER).map { chunk ->
                Filter(kinds = listOf(1, Nip22.KIND_COMMENT, 5, 6, 7, 1018, 9735), eTags = chunk, limit = 500, since = since)
            }
            val msg = if (filters.size == 1) ClientMessage.req(prefix, filters[0])
            else ClientMessage.req(prefix, filters)
            relayPool.sendToReadRelays(msg)
        }

        // Safety net: send engagement queries for ALL event IDs to high-coverage relays.
        // Catches engagement from authors whose inbox relays we don't know.
        if (safetyNetRelays.isNotEmpty()) {
            val allEventIds = eventsByAuthor.values.flatten().distinct()
            if (allEventIds.isNotEmpty()) {
                val filters = allEventIds.chunked(MAX_ETAGS_PER_FILTER).map { chunk ->
                    Filter(kinds = listOf(1, Nip22.KIND_COMMENT, 5, 6, 7, 1018, 9735), eTags = chunk, limit = 500, since = since)
                }
                val msg = if (filters.size == 1) ClientMessage.req(prefix, filters[0])
                else ClientMessage.req(prefix, filters)
                for (url in safetyNetRelays) {
                    if (relayPool.sendToRelayOrEphemeral(url, msg)) {
                        targetedRelays.add(url)
                    }
                }
            }
        }

        return targetedRelays.size
    }

    private fun groupAuthorsByWriteRelay(authors: List<String>): Map<String, List<String>> {
        val result = mutableMapOf<String, MutableList<String>>()
        for (pubkey in authors) {
            val writeRelays = relayListRepo.getWriteRelays(pubkey)
            if (writeRelays != null) {
                var placed = false
                for (url in writeRelays) {
                    val list = result.getOrPut(url) { mutableListOf() }
                    if (list.size < MAX_AUTHORS_PER_FILTER) {
                        list.add(pubkey)
                        placed = true
                    }
                }
                if (!placed) {
                    // All write relays at capacity — fall back to broadcast
                    result.getOrPut("") { mutableListOf() }.add(pubkey)
                }
            } else {
                result.getOrPut("") { mutableListOf() }.add(pubkey)
            }
        }
        return result
    }
}
