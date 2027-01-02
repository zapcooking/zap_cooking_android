package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.CustomEmoji
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip02
import cooking.zap.app.nostr.Nip13
import cooking.zap.app.nostr.Nip25
import cooking.zap.app.nostr.Nip89
import cooking.zap.app.nostr.Nip30
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.nostr.Nip18
import cooking.zap.app.nostr.Nip09
import cooking.zap.app.nostr.Nip57
import cooking.zap.app.nostr.Nip88
import cooking.zap.app.relay.OutboxRouter
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.ContactRepository
import cooking.zap.app.repo.DmRepository
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.NotificationRepository
import cooking.zap.app.repo.OwnLists
import cooking.zap.app.repo.OwnLists.Draft
import cooking.zap.app.repo.PrivateReactionPublisher
import cooking.zap.app.repo.RelayListRepository
import cooking.zap.app.repo.WalletProvider
import cooking.zap.app.repo.PinRepository
import cooking.zap.app.repo.CustomEmojiRepository
import cooking.zap.app.repo.DeletedEventsRepository
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.PowPreferences
import cooking.zap.app.repo.ZapRefusedException
import cooking.zap.app.R
import androidx.annotation.StringRes
import cooking.zap.app.repo.PaymentProblem
import cooking.zap.app.repo.ZapNotStartedException
import cooking.zap.app.repo.ZapPaymentException
import cooking.zap.app.repo.ZapSender
import cooking.zap.app.repo.ZapUnansweredException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A zap that failed. [id] is what was zapped, as in `zapSuccess`: a post, or an account for a zap
 * to a profile or in a message. A class without `equals`, so that two failures alike are two.
 */
class ZapFailure(val id: String, val message: String, val kind: Kind) {
    /** The message's [title] and [text]. Without a [text], the failure's own message says why. */
    enum class Kind(@StringRes val title: Int, @StringRes val text: Int?) {
        /** Stopped before the wallet was asked. */
        REFUSED(R.string.zap_failed, null),
        /** The member's signer app said no, or was closed. */
        NOT_APPROVED(R.string.zap_failed, R.string.zap_not_approved),
        /** Something else broke before the wallet was asked. */
        NOT_STARTED(R.string.zap_failed, R.string.zap_not_started),
        NOT_ENOUGH(R.string.zap_failed, R.string.zap_not_enough),
        OVER_LIMIT(R.string.zap_failed, R.string.payment_over_limit),
        NOT_ALLOWED(R.string.zap_failed, R.string.payment_not_allowed),
        NOT_SENT(R.string.zap_failed, R.string.zap_not_sent),
        /** The wallet didn't say clearly that it wasn't paid. */
        MAY_HAVE_BEEN_PAID(R.string.zap_unconfirmed_title, R.string.zap_unconfirmed),
        /** Not sent, because an earlier one still is on its way. That one may be fine. */
        ON_ITS_WAY(R.string.zap_on_its_way_title, R.string.zap_on_its_way);

        companion object {
            fun of(error: Throwable): Kind = when ((error as? ZapPaymentException)?.problem) {
                null -> when ((error as? ZapNotStartedException)?.text) {
                    null -> REFUSED
                    R.string.zap_not_approved -> NOT_APPROVED
                    else -> NOT_STARTED
                }
                PaymentProblem.NOT_ENOUGH -> NOT_ENOUGH
                PaymentProblem.OVER_LIMIT -> OVER_LIMIT
                PaymentProblem.NOT_ALLOWED -> NOT_ALLOWED
                PaymentProblem.NOT_SENT -> NOT_SENT
                PaymentProblem.UNCONFIRMED -> MAY_HAVE_BEEN_PAID
            }
        }
    }
}

/**
 * Handles user-initiated social actions: follow/block, reactions, reposts, zaps, pins, mutes.
 * Extracted from FeedViewModel to reduce its size.
 */
class SocialActionManager(
    private val relayPool: RelayPool,
    private val outboxRouter: OutboxRouter,
    private val eventRepo: EventRepository,
    private val contactRepo: ContactRepository,
    private val muteRepo: MuteRepository,
    private val notifRepo: NotificationRepository,
    private val dmRepo: DmRepository,
    private val pinRepo: PinRepository,
    private val deletedEventsRepo: DeletedEventsRepository,
    private val getWalletProvider: () -> WalletProvider,
    private val customEmojiRepo: CustomEmojiRepository,
    private val zapSender: ZapSender,
    private val powPrefs: PowPreferences,
    private val interfacePrefs: InterfacePreferences,
    private val relayListRepo: RelayListRepository,
    private val ownLists: OwnLists,
    private val metadataFetcher: MetadataFetcher,
    private val scope: CoroutineScope,
    private val getSigner: () -> NostrSigner?,
    private val getUserPubkey: () -> String?
) {
    private val _zapInProgress = MutableStateFlow<Set<String>>(emptySet())
    val zapInProgress: StateFlow<Set<String>> = _zapInProgress

    /**
     * Marks a zap to [id] as under way, before the address is looked for, which can take a few
     * seconds. False when one already is: a second one would be paid too.
     */
    private fun beginZap(id: String): Boolean {
        while (true) {
            val before = _zapInProgress.value
            if (id in before) return false
            if (_zapInProgress.compareAndSet(before, before + id)) return true
        }
    }

    /** [beginZap], or false after telling the member why this one isn't sent. */
    private fun beginZapOrTell(id: String): Boolean = beginZap(id).also { if (!it) zapFailed(id, ZAP_ON_ITS_WAY, ZapFailure.Kind.ON_ITS_WAY) }

    /**
     * A check for a zap that starts now: null as long as the same account is in use. Getting a zap
     * ready can take seconds, and it belongs to the account that tapped.
     */
    private fun refusalOnceSwitched(): () -> Exception? {
        val account = getUserPubkey()
        return { if (getUserPubkey() == account) null else Exception(ACCOUNT_SWITCHED) }
    }

    /** Runs a zap that [beginZap] allowed. */
    private suspend fun <T> zapping(id: String, zap: suspend () -> T): T = try {
        zap()
    } finally {
        _zapInProgress.update { it - id }
    }

    private val _zapSuccess = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val zapSuccess: SharedFlow<String> = _zapSuccess

    /**
     * Zaps that failed and that the member hasn't been told about yet, oldest first. `ZapFailureDialog`
     * shows them, over whatever screen is open. No screen shows them itself, or they'd be told twice.
     */
    private val _zapFailures = MutableStateFlow<List<ZapFailure>>(emptyList())
    val zapFailures: StateFlow<List<ZapFailure>> = _zapFailures

    /** The member closed the message about [failure]. */
    fun zapFailureSeen(failure: ZapFailure) = _zapFailures.update { all -> all.filter { it !== failure } }

    private fun zapFailed(id: String, message: String, kind: ZapFailure.Kind) =
        _zapFailures.update { it + ZapFailure(id, message, kind) }

    private fun zapFailed(id: String, error: Throwable) =
        zapFailed(id, error.message?.takeIf { it.isNotBlank() } ?: "Zap failed", ZapFailure.Kind.of(error))

    private fun mayHaveBeenPaid(error: Throwable) = ZapFailure.Kind.of(error) == ZapFailure.Kind.MAY_HAVE_BEEN_PAID

    /**
     * Relays that accepted a re-broadcast, emitted per [broadcastEvent] call.
     * 0 means nothing was reachable — the user needs to know that as much as
     * they need to know it worked.
     */
    private val _broadcastResult = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val broadcastResult: SharedFlow<Int> = _broadcastResult

    /** A private reply was deleted, which only this phone knows. */
    private val _deletedOnPhone = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val deletedOnPhone: SharedFlow<Unit> = _deletedOnPhone

    /** A reaction to a private reply that didn't go out. It isn't shown on the reply. */
    private val _privateReactionNotSent = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val privateReactionNotSent: SharedFlow<Unit> = _privateReactionNotSent

    /** A repost or broadcast of a post that is only in the Pantry was refused. */
    private val _stayedInPantry = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val stayedInPantry: SharedFlow<Unit> = _stayedInPantry

    private val _reactionSent = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val reactionSent: SharedFlow<Unit> = _reactionSent

    // Non-null while the first-follow confirmation dialog is visible (holds the target pubkey).
    private val _pendingFirstFollow = MutableStateFlow<String?>(null)
    val pendingFirstFollow: StateFlow<String?> = _pendingFirstFollow

    // False while we are still checking relays; true once the check confirms no existing list.
    private val _firstFollowCheckDone = MutableStateFlow(false)
    val firstFollowCheckDone: StateFlow<Boolean> = _firstFollowCheckDone

    private var followCheckJob: Job? = null

    fun toggleFollow(pubkey: String) {
        val s = getSigner() ?: return
        val follow = !contactRepo.isFollowing(pubkey)

        if (follow && contactRepo.getFollowList().isEmpty()) {
            // Show the dialog immediately so the follow is blocked, then check relays in background.
            _pendingFirstFollow.value = pubkey
            _firstFollowCheckDone.value = false

            followCheckJob?.cancel()
            followCheckJob = scope.launch {
                val known = ownLists.learn(s.pubkeyHex, FOLLOWS)
                if (_pendingFirstFollow.value == null) return@launch // user already dismissed
                if (known && contactRepo.getFollowList().isEmpty()) {
                    // Confirmed no existing list — let user decide.
                    _firstFollowCheckDone.value = true
                    return@launch
                }
                _pendingFirstFollow.value = null
                _firstFollowCheckDone.value = false
                // Relays have an existing follow list — add and publish silently.
                if (known) changeFollows(s) { Nip02.addFollow(it, pubkey) }
            }
            return
        }

        scope.launch {
            changeFollows(s) { if (follow) Nip02.addFollow(it, pubkey) else Nip02.removeFollow(it, pubkey) }
        }
    }

    private suspend fun changeFollows(s: NostrSigner, change: (List<Nip02.FollowEntry>) -> List<Nip02.FollowEntry>) {
        ownLists.edit(s, FOLLOWS) {
            val now = contactRepo.getFollowList()
            val changed = change(now)
            if (changed == now) null else Draft(Nip02.buildFollowTags(changed))
        }
    }

    fun confirmFirstFollow() {
        val pubkey = _pendingFirstFollow.value ?: return
        dismissFirstFollow()
        val s = getSigner() ?: return
        scope.launch { changeFollows(s) { Nip02.addFollow(it, pubkey) } }
    }

    fun dismissFirstFollow() {
        _pendingFirstFollow.value = null
        _firstFollowCheckDone.value = false
        followCheckJob?.cancel()
        followCheckJob = null
    }

    fun followAll(pubkeys: Set<String>) {
        val s = getSigner() ?: return
        scope.launch {
            changeFollows(s) { now ->
                val followed = now.mapTo(HashSet()) { it.pubkey }
                pubkeys.filter { it !in followed }.fold(now) { list, pk -> Nip02.addFollow(list, pk) }
            }
        }
    }

    fun blockUser(pubkey: String) {
        muteRepo.blockUser(pubkey)
        eventRepo.purgeUser(pubkey)
        notifRepo.purgeUser(pubkey)
        dmRepo.purgeUser(pubkey)
        publishMuteList()
    }

    fun unblockUser(pubkey: String) {
        muteRepo.unblockUser(pubkey)
        publishMuteList()
    }

    fun muteThread(rootEventId: String) {
        muteRepo.muteThread(rootEventId)
        notifRepo.purgeThread(rootEventId)
        eventRepo.purgeThread(rootEventId)
    }

    fun updateMutedWords() {
        publishMuteList()
    }

    /** The change already works on this phone. It's published once the published list is known. */
    private fun publishMuteList() {
        val s = getSigner() ?: return
        scope.launch { publishMuteList(s, automatic = false) }
    }

    /** Blocks and unblocks made while the published list wasn't known. */
    suspend fun publishWaitingMutes() {
        val s = getSigner() ?: return
        if (muteRepo.hasUnpublished) publishMuteList(s, automatic = true)
    }

    private suspend fun publishMuteList(s: NostrSigner, automatic: Boolean) {
        // Also when it waited here, the blocks in it are the member's.
        ownLists.edit(s, Nip51.KIND_MUTE_LIST, automatic = automatic, byMember = true) {
            val list = muteRepo.toPublish() ?: return@edit null
            Draft(list.tags, list.privateText()?.let { s.nip44Encrypt(it, s.pubkeyHex) }.orEmpty()) { muteRepo.published(it, list) }
        }
    }

    fun sendRepost(event: NostrEvent) {
        // TODO: reposts of non-kind-1 events should be kind 16, not kind 6. NIP-18
        // scopes kind 6 to kind-1 text notes and defines kind 16 (generic repost)
        // for everything else, carrying the original's kind in a `k` tag. We already
        // emit that `k` tag (Nip18.buildRepostTags) but always sign as kind 6, so a
        // repost of a kind-1111 comment (or a 30023 article, a kind-20 picture) is
        // technically malformed. Switching kinds changes which clients surface the
        // repost — a behavioral change that wants a survey of other clients first,
        // not a drive-by correctness edit.
        // A repost carries the whole text. Checked here too, whatever the screen offered.
        if (eventRepo.isPrivate(event) || refusedForPantry(event)) return
        val s = getSigner() ?: return
        scope.launch {
            try {
                val hint = outboxRouter.getRelayHint(event.pubkey, event.id)
                val tags = Nip18.buildRepostTags(event, hint).toMutableList()
                if (interfacePrefs.isClientTagEnabled()) {
                    tags.add(Nip89.clientTag())
                }
                val repostEvent = s.signEvent(kind = 6, content = event.toJson(), tags = tags)
                val msg = ClientMessage.event(repostEvent)
                outboxRouter.publishToInbox(msg, event.pubkey)
                eventRepo.markUserRepost(event.id)
                eventRepo.addEvent(repostEvent)
            } catch (_: Exception) {}
        }
    }

    private fun refusedForPantry(event: NostrEvent): Boolean =
        eventRepo.staysInPantry(event).also { if (it) _stayedInPantry.tryEmit(Unit) }

    /** Re-publish an already-signed event to relays so it propagates more widely. */
    fun broadcastEvent(event: NostrEvent) {
        if (eventRepo.isPrivate(event) || refusedForPantry(event)) return
        scope.launch {
            try {
                val msg = ClientMessage.event(event)
                // sendToAllRelays covers read + write in a single pass, so send
                // once to avoid delivering the same EVENT to write relays twice.
                // Only if nothing was connected do we reconnect write relays and retry.
                var sent = relayPool.sendToAllRelays(msg)
                if (sent == 0 && relayPool.ensureWriteRelaysConnected() > 0) {
                    sent = relayPool.sendToAllRelays(msg)
                }
                _broadcastResult.tryEmit(sent)
            } catch (_: Exception) {
                _broadcastResult.tryEmit(0)
            }
        }
    }

    fun sendReaction(event: NostrEvent, content: String = "+") {
        toggleReaction(event, content)
    }

    fun toggleReaction(event: NostrEvent, emoji: String) {
        val s = getSigner() ?: return
        val myPubkey = s.pubkeyHex

        // NIP-17 private replies are reacted to with a gift-wrapped kind-7 rumor so
        // the target rumor id never lands on a public relay. v1 is add-only: if the
        // user has already reacted with this emoji we no-op rather than publishing a
        // gift-wrapped NIP-09 deletion (gift-wrapped deletion is a future enhancement).
        if (eventRepo.isPrivate(event)) {
            val existingEmoji = eventRepo.getUserReactionEmoji(event.id, myPubkey)
            if (existingEmoji != null) return
            val shortcodeMatch = Nip30.shortcodeRegex.matchEntire(emoji)
            val emojiUrl = if (shortcodeMatch != null) {
                val shortcode = shortcodeMatch.groupValues[1]
                customEmojiRepo.resolvedEmojis.value[shortcode]
            } else null
            scope.launch {
                val sent = try {
                    PrivateReactionPublisher.send(
                        signer = s,
                        relayPool = relayPool,
                        dmRepo = dmRepo,
                        relayListRepo = relayListRepo,
                        eventRepo = eventRepo,
                        targetEvent = event,
                        emoji = emoji,
                        emojiUrl = emojiUrl
                    ).sentCount > 0
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (sent) {
                    _reactionSent.tryEmit(Unit)
                    customEmojiRepo.recordEmojiUsage(emoji)
                } else {
                    _privateReactionNotSent.tryEmit(Unit)
                }
            }
            return
        }

        val existingEventId = eventRepo.getUserReactionEventId(event.id, myPubkey, emoji)

        scope.launch {
            try {
                if (existingEventId != null) {
                    val tags = Nip09.buildDeletionTags(existingEventId, 7)
                    val deletionEvent = s.signEvent(kind = 5, content = "", tags = tags)
                    relayPool.sendToWriteRelays(ClientMessage.event(deletionEvent))
                    eventRepo.removeReaction(event.id, myPubkey, emoji)
                } else {
                    val hint = outboxRouter.getRelayHint(event.pubkey, event.id)
                    val shortcodeMatch = Nip30.shortcodeRegex.matchEntire(emoji)
                    var tags: List<List<String>> = if (shortcodeMatch != null) {
                        val shortcode = shortcodeMatch.groupValues[1]
                        val url = customEmojiRepo.resolvedEmojis.value[shortcode]
                        if (url != null) {
                            Nip25.buildReactionTagsWithEmoji(
                                event, CustomEmoji(shortcode, url), hint
                            )
                        } else {
                            Nip25.buildReactionTags(event, hint)
                        }
                    } else {
                        Nip25.buildReactionTags(event, hint)
                    }

                    if (interfacePrefs.isClientTagEnabled()) {
                        tags = tags + listOf(Nip89.clientTag())
                    }

                    val createdAt: Long
                    if (powPrefs.isReactionPowEnabled()) {
                        val pinned = System.currentTimeMillis() / 1000
                        val result = withContext(Dispatchers.Default) {
                            Nip13.mine(
                                pubkeyHex = myPubkey,
                                kind = 7,
                                content = emoji,
                                tags = tags,
                                targetDifficulty = powPrefs.getReactionDifficulty(),
                                createdAt = pinned
                            )
                        }
                        tags = result.tags
                        createdAt = result.createdAt
                    } else {
                        createdAt = System.currentTimeMillis() / 1000
                    }

                    val reactionEvent = s.signEvent(kind = 7, content = emoji, tags = tags, createdAt = createdAt)
                    val msg = ClientMessage.event(reactionEvent)
                    outboxRouter.publishToInbox(msg, event.pubkey)
                    eventRepo.addEvent(reactionEvent)
                    _reactionSent.tryEmit(Unit)
                    customEmojiRepo.recordEmojiUsage(emoji)
                }
            } catch (_: Exception) {}
        }
    }

    fun togglePin(eventId: String) {
        val s = getSigner() ?: return
        val pin = !pinRepo.isPinned(eventId)
        // The pin list is public. One pinned earlier can still be taken off it.
        if (pin && eventRepo.isPrivate(eventId)) return
        scope.launch {
            ownLists.edit(s, Nip51.KIND_PIN_LIST) {
                val now = pinRepo.getPinnedIds()
                val ids = if (pin) now + eventId else now - eventId
                if (ids == now) return@edit null
                Draft(Nip51.buildPinListTags(ids, relayHints = eventRepo.getRelayHintsForEvents(ids)))
            }
        }
    }

    /**
     * Where to pay [pubkey]. Only from a profile whose signature was checked, so one that isn't
     * here is asked for first: anyone could have written the address in an unchecked one.
     */
    private suspend fun lightningAddress(pubkey: String): Result<String> {
        if (eventRepo.getProfileData(pubkey) == null) {
            metadataFetcher.forceProfileFetch(pubkey)
            withTimeoutOrNull(PROFILE_WAIT_MS) {
                while (eventRepo.getProfileData(pubkey) == null) delay(50)
            }
        }
        val profile = eventRepo.getProfileData(pubkey) ?: return Result.failure(Exception(NO_PROFILE_FOR_ZAP))
        val address = profile.lud16?.takeIf { it.isNotBlank() }
            ?: return Result.failure(ZapRefusedException("This user has no lightning address"))
        return Result.success(address)
    }

    /** [lightningAddress], or null after telling the member why the zap to [id] isn't sent. */
    private suspend fun lightningAddressOrTell(pubkey: String, id: String): String? =
        lightningAddress(pubkey).onFailure { zapFailed(id, it) }.getOrNull()

    fun deleteEvent(eventId: String, kind: Int) {
        if (eventRepo.isPrivate(eventId)) {
            eventRepo.deleteFromPhone(eventId)
            _deletedOnPhone.tryEmit(Unit)
            return
        }
        val s = getSigner() ?: return
        scope.launch {
            try {
                val tags = Nip09.buildDeletionTags(eventId, kind)
                val deletionEvent = s.signEvent(kind = 5, content = "", tags = tags)
                relayPool.sendToWriteRelays(ClientMessage.event(deletionEvent))
                deletedEventsRepo.markDeleted(listOf(eventId), s.pubkeyHex)
                eventRepo.removeEvent(eventId)
            } catch (_: Exception) {}
        }
    }

    /**
     * Opens a subscription for zap receipts (kind 9735) targeting [eventId].
     * Kept open for 30s to catch the receipt whenever the LNURL provider publishes it.
     * Returns the subscription ID so the caller can close it early on failure.
     */
    fun subscribeZapReceipt(eventId: String): String {
        val subId = "zap-rcpt-${eventId.take(12)}"
        val filter = Filter(kinds = listOf(9735), eTags = listOf(eventId))
        relayPool.sendToReadRelays(ClientMessage.req(subId, filter))
        scope.launch {
            kotlinx.coroutines.delay(30_000)
            relayPool.closeOnAllRelays(subId)
        }
        return subId
    }

    /**
     * @param eventATag For parameterized replaceable events (e.g. kind 30311 live activities),
     *   pass the "a" tag value ("30311:pubkey:dTag"). Per NIP-57 the zap request must use an
     *   "a" tag instead of "e" so the receipt is associated with the addressable event.
     */
    fun sendZap(event: NostrEvent, amountMsats: Long, message: String = "", isAnonymous: Boolean = false, isPrivate: Boolean = false, extraRelayHints: List<String> = emptyList(), recipientOverride: String? = null, eventATag: String? = null) {
        // NIP-17 private reply targets must use DIP-03. The synthetic event's id is the
        // rumor id and its created_at is the rumor timestamp — both feed the existing
        // ephemeral derivation cleanly. Force the flag even if the caller forgot it so a
        // public-zap fallback can never leak the rumor id on public relays.
        @Suppress("NAME_SHADOWING")
        val isPrivate = isPrivate || eventRepo.isPrivate(event)
        val recipientPubkey = recipientOverride ?: event.pubkey
        val refusal = refusalOnceSwitched()
        // Reconnect wallet if credentials exist but not connected
        val wallet = getWalletProvider()
        if (wallet.hasConnection() && !wallet.isConnected.value) {
            wallet.connect()
        }
        if (!beginZapOrTell(event.id)) return
        scope.launch {
            zapping(event.id) {
                val lud16 = lightningAddressOrTell(recipientPubkey, event.id) ?: return@zapping null
                refusal()?.let { return@zapping Result.failure(it) }
                runZap(event, amountMsats, message, isAnonymous, isPrivate, extraRelayHints, recipientPubkey, lud16, eventATag, refusal = refusal)
            }?.fold(
                onSuccess = { recordZapSent(event, amountMsats, message, isAnonymous, isPrivate) },
                onFailure = { e -> zapFailed(event.id, e) }
            )
        }
    }

    /**
     * [sendZap] for a caller that owns the zap's result — the invoice card's
     * "Zap instead". Same path, but the outcome is returned here instead of
     * added to [zapFailures], so the card can show it inline. A zap that went
     * out is recorded like any other. One without the wallet's answer is recorded
     * too, and returned as [ZapUnansweredException].
     */
    suspend fun sendZapAndReport(event: NostrEvent, amountMsats: Long): Result<Unit> {
        if (!beginZap(event.id)) return Result.failure(Exception(ZAP_ON_ITS_WAY))
        val refusal = refusalOnceSwitched()
        // [zapping] ends what [beginZap] started. In two parts, since only the payment outlives the card.
        val lud16 = zapping(event.id) { lightningAddress(event.pubkey) }.getOrElse { return Result.failure(it) }
        refusal()?.let { return Result.failure(it) }
        val wallet = getWalletProvider()
        // A race backstop: the card only offers this once a wallet is configured.
        if (!wallet.hasConnection()) {
            return Result.failure(Exception("Wallet not connected"))
        }
        if (!wallet.isConnected.value) {
            wallet.connect()
        }
        // NIP-17 private reply targets stay private — see [sendZap].
        val isPrivate = eventRepo.isPrivate(event)
        if (!beginZap(event.id)) return Result.failure(Exception(ZAP_ON_ITS_WAY))
        // On this scope, not the caller's: a zap in flight must outlive the card that asked for it.
        return scope.async {
            zapping(event.id) {
                runZap(event, amountMsats, message = "", isAnonymous = false, isPrivate = isPrivate, extraRelayHints = emptyList(), recipientPubkey = event.pubkey, lud16 = lud16, eventATag = null, refusal = refusal)
            }.fold(
                onSuccess = { answered ->
                    recordZapSent(event, amountMsats, message = "", isAnonymous = false, isPrivate = isPrivate)
                    if (answered) Result.success(Unit) else Result.failure<Unit>(ZapUnansweredException())
                },
                onFailure = { Result.failure(it) }
            )
        }.await()
    }

    /** A zap that went out: counted on the note at once, and announced like any other. */
    private fun recordZapSent(event: NostrEvent, amountMsats: Long, message: String, isAnonymous: Boolean, isPrivate: Boolean) {
        val myPubkey = if (isAnonymous) "" else (getUserPubkey() ?: "")
        eventRepo.addOptimisticZap(event.id, myPubkey, amountMsats / 1000, message, isPrivate)
        _zapSuccess.tryEmit(event.id)
    }

    /**
     * One zap, receipt subscription through wallet payment, inside [zapping]. The subscriptions it
     * opens are closed when the zap certainly failed; a payment that was sent but whose
     * answer was lost reports success so no caller asks for it twice. The value says whether the
     * wallet answered.
     */
    private suspend fun runZap(
        event: NostrEvent,
        amountMsats: Long,
        message: String,
        isAnonymous: Boolean,
        isPrivate: Boolean,
        extraRelayHints: List<String>,
        recipientPubkey: String,
        lud16: String,
        eventATag: String?,
        /** The receipt only goes to DM relays. Others needn't hear of this id. */
        onlyDmRelays: Boolean = eventRepo.isPrivate(event),
        refusal: () -> Exception? = { null }
    ): Result<Boolean> {
        val dmReceiptSubId = privateSubId()
        // Open receipt subscription BEFORE paying so we catch the 9735
        // even if the LNURL provider publishes it before NWC confirms
        val receiptSubId = if (eventATag != null) {
            // Addressable event — receipt will have an "a" tag, not "e"
            val subId = "zap-rcpt-${event.id.take(12)}"
            val filter = Filter(kinds = listOf(9735), aTags = listOf(eventATag))
            relayPool.sendToReadRelays(ClientMessage.req(subId, filter))
            scope.launch {
                kotlinx.coroutines.delay(30_000)
                relayPool.closeOnAllRelays(subId)
            }
            subId
        } else if (onlyDmRelays) {
            dmReceiptSubId // asked below
        } else {
            subscribeZapReceipt(event.id)
        }
        // For private zaps, also subscribe on our DM relays — that's where
        // the LNURL will publish the receipt (per ZapSender's `relays` tag).
        // Subscriptions over DM relays go through NIP-42 AUTH automatically
        // via the relay's existing auth handshake.
        if (isPrivate && relayPool.hasDmRelays()) {
            val dmFilter = if (eventATag != null) {
                Filter(kinds = listOf(9735), aTags = listOf(eventATag))
            } else {
                Filter(kinds = listOf(9735), eTags = listOf(event.id))
            }
            relayPool.sendToDmRelays(ClientMessage.req(dmReceiptSubId, dmFilter))
            scope.launch {
                kotlinx.coroutines.delay(30_000)
                relayPool.closeOnAllRelays(dmReceiptSubId)
            }
        }
        // Also subscribe for receipt on extra relay hints (e.g. live stream chat relays)
        if (extraRelayHints.isNotEmpty()) {
            val hintFilter = if (eventATag != null) {
                Filter(kinds = listOf(9735), aTags = listOf(eventATag))
            } else {
                Filter(kinds = listOf(9735), eTags = listOf(event.id))
            }
            val hintSubId = "zap-rcpt-hint-${event.id.take(12)}"
            for (url in extraRelayHints) {
                relayPool.sendToRelayOrEphemeral(url, ClientMessage.req(hintSubId, hintFilter))
            }
            scope.launch {
                kotlinx.coroutines.delay(30_000)
                relayPool.closeOnAllRelays(hintSubId)
            }
        }
        // For addressable events (e.g. live streams), use "a" tag instead of "e" tag
        // per NIP-57 so the receipt is properly associated with the event.
        val zapExtraTags = if (eventATag != null) listOf(listOf("a", eventATag)) else emptyList()
        val result = zapSender.sendZap(
            recipientLud16 = lud16,
            recipientPubkey = recipientPubkey,
            eventId = if (eventATag != null) null else event.id,
            amountMsats = amountMsats,
            message = message,
            isAnonymous = isAnonymous,
            isPrivate = isPrivate,
            extraTags = zapExtraTags,
            extraRelayHints = extraRelayHints,
            eventCreatedAt = event.created_at,
            refusal = refusal
        )
        return result.fold(
            onSuccess = { Result.success(true) },
            onFailure = { e ->
                if (isPaymentInFlight(e)) {
                    // Payment was sent but we lost the connection before confirmation.
                    // Treat as success to avoid prompting the user to pay again.
                    Result.success(false)
                } else {
                    // Close receipt subscription on failure, unless the receipt may still come
                    if (!mayHaveBeenPaid(e)) {
                        relayPool.closeOnAllRelays(receiptSubId)
                        if (isPrivate) relayPool.closeOnAllRelays(dmReceiptSubId)
                    }
                    Result.failure(e)
                }
            }
        )
    }

    /** A public zap to a person. It names no post: for a private message see [sendDmZap]. */
    fun sendZapToPubkey(
        pubkey: String,
        amountMsats: Long,
        message: String = "",
        isAnonymous: Boolean = false
    ) = zapPerson(pubkey) { lud16, refusal ->
        zapPublicly(pubkey, lud16, amountMsats, message, isAnonymous, refusal)
    }

    /**
     * A zap for a private message (NIP-17). It is what the dialog showed: a private one, which is
     * never sent as a public one instead, or a public one, which doesn't name the message.
     * In progress and done under the pubkey, like [sendZapToPubkey].
     *
     * @param rumorId the message, theirs or the one of ours they reacted to.
     */
    fun sendDmZap(
        pubkey: String,
        rumorId: String,
        amountMsats: Long,
        message: String,
        isAnonymous: Boolean,
        isPrivate: Boolean
    ) = zapPerson(pubkey) { lud16, refusal ->
        if (!isPrivate) return@zapPerson zapPublicly(pubkey, lud16, amountMsats, message, isAnonymous, refusal)
        val target = dmRepo.zapTarget(rumorId)
        val can = canZapPrivately(pubkey, rumorId)
        // First: after a switch the other two are about the new account. Asking for the receipt would be too.
        val refused = refusal()
        when {
            refused != null -> Result.failure(refused)
            target == null || !can -> Result.failure(Exception(NOT_PRIVATE_NOW))
            else -> runZap(
                target, amountMsats, message, isAnonymous = false, isPrivate = true, extraRelayHints = emptyList(),
                recipientPubkey = pubkey, lud16 = lud16, eventATag = null, onlyDmRelays = true, refusal = refusal
            ).map { }
        }
    }

    /**
     * Whether a zap to [pubkey] for the private message [rumorId] can be a private one. Looks for
     * their inbox list if it isn't here.
     */
    suspend fun canZapPrivately(pubkey: String, rumorId: String): Boolean = dmRepo.zapTarget(rumorId) != null &&
        zapSender.hasLocalKey() && relayPool.hasDmRelays() && fetchDmRelaysIfMissing(pubkey)

    /** [canZapPrivately] as far as the phone knows now. */
    fun knowsPrivateZapsWork(pubkey: String, rumorId: String): Boolean = dmRepo.zapTarget(rumorId) != null &&
        zapSender.hasLocalKey() && relayPool.hasDmRelays() && relayListRepo.getDmRelays(pubkey) != null

    /** Looks for the inbox list (kind 10050) of [pubkey] if it isn't here. True if there is one. */
    suspend fun fetchDmRelaysIfMissing(pubkey: String): Boolean {
        if (relayListRepo.hasDmRelays(pubkey)) return true

        val subId = "zap_dm_relay_${pubkey.take(8)}"
        val filter = Filter(
            kinds = listOf(Nip51.KIND_DM_RELAYS),
            authors = listOf(pubkey),
            limit = 1
        )
        val reqMsg = ClientMessage.req(subId, filter)
        val result = coroutineScope {
            // Listens before it asks: the first answer is the only copy that gets passed on.
            val answer = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(4000L) { relayPool.relayEvents.first { it.subscriptionId == subId } }
            }
            for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
                relayPool.sendToRelayOrEphemeral(url, reqMsg, skipBadCheck = true)
            }
            relayPool.sendToAll(reqMsg)
            answer.await()
        }

        val closeMsg = ClientMessage.close(subId)
        for (url in RelayConfig.DEFAULT_INDEXER_RELAYS) {
            relayPool.sendToRelay(url, closeMsg)
        }
        relayPool.sendToAll(closeMsg)

        if (result != null) {
            relayListRepo.updateDmRelaysFromEvent(result.event)
        }

        return relayListRepo.hasDmRelays(pubkey)
    }

    private suspend fun zapPublicly(
        pubkey: String,
        lud16: String,
        amountMsats: Long,
        message: String,
        isAnonymous: Boolean,
        refusal: () -> Exception?
    ) =
        zapSender.sendZap(
            recipientLud16 = lud16,
            recipientPubkey = pubkey,
            eventId = null,
            amountMsats = amountMsats,
            message = message,
            isAnonymous = isAnonymous,
            isPrivate = false,
            refusal = refusal
        )

    /**
     * Runs [zap] with the Lightning address of [pubkey], and reports it under that pubkey. [zap]
     * also gets the check from [refusalOnceSwitched].
     */
    private fun zapPerson(pubkey: String, zap: suspend (lud16: String, refusal: () -> Exception?) -> Result<Unit>) {
        val refusal = refusalOnceSwitched()
        val wallet = getWalletProvider()
        if (wallet.hasConnection() && !wallet.isConnected.value) wallet.connect()
        if (!beginZapOrTell(pubkey)) return
        scope.launch {
            zapping(pubkey) {
                val lud16 = lightningAddressOrTell(pubkey, pubkey) ?: return@zapping null
                zap(lud16, refusal)
            }?.fold(
                onSuccess = { _zapSuccess.tryEmit(pubkey) },
                onFailure = { e ->
                    if (isPaymentInFlight(e)) {
                        _zapSuccess.tryEmit(pubkey)
                    } else {
                        zapFailed(pubkey, e)
                    }
                }
            )
        }
    }

    /**
     * Returns true if the exception indicates the payment request was sent
     * but we lost the wallet response (e.g. connection drop, cancellation).
     * In this case the payment is likely in-flight and we should NOT show
     * an error to avoid prompting the user to pay again.
     */
    private fun isPaymentInFlight(e: Throwable): Boolean {
        // CancellationException means the coroutine/connection was cancelled
        // after the pay request was already dispatched to the wallet.
        if (e is kotlinx.coroutines.CancellationException) return true
        // Everything else is told: a clear no from the wallet as a failure, an answer that
        // doesn't say as "may have been paid" (see [cooking.zap.app.repo.paymentProblem]).
        return false
    }

    fun publishPollVote(pollEventId: String, optionIds: List<String>) {
        val s = getSigner() ?: return
        scope.launch {
            try {
                val tags = Nip88.buildResponseTags(pollEventId, optionIds).toMutableList()
                if (interfacePrefs.isClientTagEnabled()) {
                    tags.add(Nip89.clientTag())
                }
                val event = s.signEvent(kind = Nip88.KIND_POLL_RESPONSE, content = "", tags = tags)
                val msg = ClientMessage.event(event)
                // Send to our write relays
                relayPool.sendToWriteRelays(msg)
                // Also send to the poll's specified relays per NIP-88
                val pollEvent = eventRepo.getEvent(pollEventId)
                if (pollEvent != null) {
                    for (url in Nip88.cappedPollRelays(pollEvent)) {
                        relayPool.sendToRelayOrEphemeral(url, msg)
                    }
                }
                // Optimistically add to eventRepo so UI updates immediately
                eventRepo.addEvent(event)
            } catch (_: Exception) {}
        }
    }

    fun sendZapPollVote(
        pollEvent: NostrEvent,
        optionIndex: Int,
        amountMsats: Long,
        message: String = "",
        isAnonymous: Boolean = false
    ) {
        val wallet = getWalletProvider()
        if (wallet.hasConnection() && !wallet.isConnected.value) {
            wallet.connect()
        }
        val refusal = refusalOnceSwitched()
        if (!beginZapOrTell(pollEvent.id)) return
        scope.launch {
            var receiptSubId = ""
            zapping(pollEvent.id) {
                val lud16 = lightningAddressOrTell(pollEvent.pubkey, pollEvent.id) ?: return@zapping null
                refusal()?.let { return@zapping Result.failure<Unit>(it) }
                receiptSubId = subscribeZapReceipt(pollEvent.id)
                val pollOptionTag = listOf("poll_option", optionIndex.toString())
                zapSender.sendZap(
                    recipientLud16 = lud16,
                    recipientPubkey = pollEvent.pubkey,
                    eventId = pollEvent.id,
                    amountMsats = amountMsats,
                    message = message,
                    isAnonymous = isAnonymous,
                    extraTags = listOf(pollOptionTag),
                    refusal = refusal
                )
            }?.fold(
                onSuccess = {
                    _zapSuccess.tryEmit(pollEvent.id)
                },
                onFailure = { e ->
                    if (isPaymentInFlight(e)) {
                        _zapSuccess.tryEmit(pollEvent.id)
                    } else {
                        zapFailed(pollEvent.id, e)
                        // Refused before the receipt was asked for: there's nothing to close.
                        if (receiptSubId.isNotEmpty() && !mayHaveBeenPaid(e)) relayPool.closeOnAllRelays(receiptSubId)
                    }
                }
            )
        }
    }

    private companion object {
        const val FOLLOWS = 3
        const val PROFILE_WAIT_MS = 5_000L
        const val ZAP_ON_ITS_WAY = "This zap is already on its way"
        const val NOT_PRIVATE_NOW = "This zap can't be sent privately right now. Nothing was paid."
        const val ACCOUNT_SWITCHED = "You switched accounts before this zap was sent. Nothing was paid."
        const val NO_PROFILE_FOR_ZAP =
            "We couldn't load this person's Lightning address, so you can't zap them right now. Check your connection and try again."
    }
}
