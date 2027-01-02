package cooking.zap.app.relay

import android.content.SharedPreferences
import android.util.Log
import cooking.zap.app.fresh.FeedRelay
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.repo.DiagnosticLogger
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.nostr.Nip29
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.RelayMessage
import cooking.zap.app.nostr.RelayMessage.Auth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.CopyOnWriteArrayList

data class RelayEvent(val event: NostrEvent, val relayUrl: String, val subscriptionId: String)
/** @param sentAgain refused only because a lost connection's login is gone: it's sent again after the new one. */
data class PublishResult(
    val relayUrl: String, val eventId: String, val accepted: Boolean, val message: String, val sentAgain: Boolean = false,
)
data class BroadcastState(val accepted: Int, val sent: Int)

/** An event that may wait for relays to connect. */
interface QueuedEvent {
    /** Don't send it later any more. False when a relay it waited for has been given it. */
    fun withdraw(): Boolean
    /** Stop following it. */
    fun done()
}

class RelayPool {
    /** Incremented on every reconnectAll()/forceReconnectAll(). Allows SubscriptionManager
     *  to detect stale EOSE signals from pre-reconnect subscriptions. */
    @Volatile var reconnectGeneration: Long = 0
        private set

    private val _reconnects = MutableStateFlow(0L)
    /** Changes each time a reconnect has dropped the old requests, so one still wanted can be sent again. */
    val reconnects: StateFlow<Long> = _reconnects

    private var client: OkHttpClient = Relay.createClient()
    private val relays = CopyOnWriteArrayList<Relay>()
    private val dmRelays = CopyOnWriteArrayList<Relay>()
    /** Persistent connections for NIP-29 group chat relays — auto-reconnect enabled. */
    private val groupRelays = java.util.concurrent.ConcurrentHashMap<String, Relay>()
    /** Held to look for a room's relay and add it, and to close one, so two callers don't each open a connection. */
    private val groupRelaysLock = Any()
    private val ephemeralRelays = java.util.concurrent.ConcurrentHashMap<String, Relay>()
    private val ephemeralLastUsed = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val relayCooldowns = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var pinnedRelayUrls = emptySet<String>()
    private var blockedUrls = emptySet<String>()
    fun getBlockedUrls(): Set<String> = blockedUrls

    /** URLs tagged as recipient DM delivery relays (tier 2 for AUTH). */
    private val dmDeliveryTargets: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Mark a relay URL as a DM delivery target (tier 2 AUTH). */
    fun markDmDeliveryTarget(url: String) { dmDeliveryTargets.add(url) }

    /** URLs of NIP-29 chat relays the user has intentionally joined (tier 2 for AUTH).
     *  Populated by [ensureGroupRelay] — AUTH challenges from these relays trigger a
     *  one-time user approval prompt and are persisted in [loginAnswers]. */
    private val groupRelayAuthTargets: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The relays one [account] allowed a login to, kept in its own [prefs]. Without an account nothing is saved. */
    private class LoginAnswers(val account: String? = null, val prefs: SharedPreferences? = null) {
        val allowed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().also { set ->
            prefs?.getStringSet(PREF_APPROVED_AUTH_RELAYS, emptySet())?.let { set.addAll(it) }
        }

        fun allow(url: String) {
            allowed.add(url)
            prefs?.edit()?.putStringSet(PREF_APPROVED_AUTH_RELAYS, allowed.toSet())?.apply()
        }
    }

    /** The answers of the account that is signed in now. A question belongs to the ones it was asked with. */
    @Volatile private var loginAnswers = LoginAnswers()
    private val loginAnswersLock = Any()

    /** Relays the app itself logs in to, such as Pantry. Nobody was asked, so these aren't saved. */
    private val autoApprovedAuthRelays: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Forget the answers of the account that is leaving, here and not in its file, its open question and
     * its signer. [setAuthSigner] has to be called again before a relay is logged in to.
     */
    fun clearLoginAnswers() = synchronized(loginAnswersLock) {
        authSigner = null
        loginAnswers = LoginAnswers()
        autoApprovedAuthRelays.clear()
        dmDeliveryTargets.clear()
        groupRelayAuthTargets.clear()
        _pendingAuthRequest.value = null
    }

    /** Use the answers [account] gave before, from its own [prefs]. */
    fun loadLoginAnswers(account: String?, prefs: SharedPreferences?) {
        synchronized(loginAnswersLock) {
            // The same account again, as during sign-up: a question that is open stays open.
            if (account != null && account == loginAnswers.account) return
            loginAnswers = if (account == null) LoginAnswers() else LoginAnswers(account, prefs)
            _pendingAuthRequest.value = null
        }
        repeatOpenChallenges()
    }

    /** A relay asks for a login once on a connection. One that asked before we could answer is heard again. */
    private fun repeatOpenChallenges() =
        relayIndex.values.forEach { if (sentLogins.value[it.config.url] == null) it.repeatChallenge(alsoQuiet = false) }

    /** @param askedWith whose question this is, see [approveAuth]. */
    data class PendingAuthRequest(val relayUrl: String, val challenge: String, internal val askedWith: Any)

    private val _pendingAuthRequest = MutableStateFlow<PendingAuthRequest?>(null)
    /** Emitted when a tier-2 relay (DM delivery or joined chat relay) needs user approval to authenticate. */
    val pendingAuthRequest: StateFlow<PendingAuthRequest?> = _pendingAuthRequest

    /**
     * Approve a pending AUTH request — signs and sends AUTH, persists approval. Nothing happens when
     * the account changed since it was asked.
     */
    fun approveAuth(request: PendingAuthRequest) {
        if (!FeedRelay.loginAllowed(request.relayUrl)) {
            // Never approved, never persisted: see [FeedRelay.loginAllowed].
            _pendingAuthRequest.value = null
            return
        }
        // Both taken now: by the time the login is signed, another account can be signed in.
        val relay = relayIndex[request.relayUrl]
        val signer = synchronized(loginAnswersLock) {
            if (request.askedWith !== loginAnswers) return
            loginAnswers.allow(request.relayUrl)
            _pendingAuthRequest.value = null
            authSigner
        }
        if (signer != null && relay != null) scope.launch { logIn(relay, request.challenge, signer) }
    }

    /** Deny a pending AUTH request. */
    fun denyAuth(request: PendingAuthRequest) {
        _pendingAuthRequest.value = null
        Log.d("RelayPool", "AUTH denied for ${request.relayUrl}")
    }

    /** Whether a login was sent on this connection. The relay may not have answered it, see [isLoginAccepted]. */
    fun isAuthenticated(url: String): Boolean = url in authenticatedRelays

    /** Whether the relay accepted the login sent on this connection. */
    fun isLoginAccepted(url: String): Boolean = sentLogins.value[url]?.accepted == true

    /** What the relay said to the login sent on this connection. Null when there's no answer in time. */
    suspend fun awaitLoginAnswer(url: String, timeoutMs: Long): Boolean? = withTimeoutOrNull(timeoutMs) {
        sentLogins.mapNotNull { it[url]?.accepted }.first()
    }

    /**
     * Log in to [url] with the challenge it sent on this connection, unless a login is waiting for
     * its answer or was accepted. Nothing happens when it sent no challenge yet, or while somebody is
     * being asked already: they would be asked again right after declining.
     */
    fun askForLogin(url: String) {
        val sent = sentLogins.value[url]
        if (sent != null && sent.accepted != false) return
        if (sent == null && relayIndex[url]?.isLoginOpen == true) return
        // Not one that was sent just now.
        sentLogins.update { if (it[url] == sent) it - url else it }
        relayIndex[url]?.repeatChallenge()
    }

    /** Whether the relay sent a challenge on this connection. It may not need a login for everything. */
    fun hasAskedForLogin(url: String): Boolean = relayIndex[url]?.lastChallenge != null

    /** Whatever login was sent, it was for a connection that is gone, or the relay doesn't know it. */
    fun forgetLogin(url: String) {
        authenticatedRelays.remove(url)
        sentLogins.update { it - url }
    }

    /** Sign a login for [challenge] and send it, once for each challenge on a connection. */
    private suspend fun logIn(
        relay: Relay,
        challenge: String,
        signer: suspend (relayUrl: String, challenge: String) -> NostrEvent,
    ) {
        val url = relay.config.url
        if (!loginsBeingSigned.add("$url $challenge")) return
        try {
            // Looked up only now, or a login that finishes in between would be sent twice.
            val before = sentLogins.value[url]
            if (before?.challenge == challenge && before.accepted != false) return
            // One that waited its turn can be for a connection that is gone. Don't ask the member for that.
            if (relayIndex[url] !== relay || relay.lastChallenge != challenge) return
            val authEvent = signer(url, challenge)
            // Signing can take as long as the member does. The connection may be another one by now.
            if (relayIndex[url] !== relay || relay.lastChallenge != challenge) return
            sentLogins.update { it + (url to SentLogin(challenge, authEvent.id)) }
            relay.send(ClientMessage.auth(authEvent))
            authenticatedRelays.add(url)
            Log.d("RelayPool", "AUTH sent to $url")
            _authCompleted.tryEmit(url)
        } catch (e: Exception) {
            Log.e("RelayPool", "AUTH failed for $url: ${e.message}")
        } finally {
            loginsBeingSigned.remove("$url $challenge")
        }
    }

    /**
     * Pre-approve auth for a relay (e.g. the members relay) so that when it sends an AUTH
     * challenge it is auto-signed without prompting the user. Must be called before connecting.
     */
    fun autoApproveRelayAuth(url: String) {
        // The feed relay never enters the approved set: see [FeedRelay.loginAllowed].
        if (!FeedRelay.loginAllowed(url)) return
        dmDeliveryTargets.add(url)
        autoApprovedAuthRelays.add(url)
    }

    /** Ephemeral URLs protected from LRU eviction (e.g. pantry during an authed read). */
    private val protectedEphemeralUrls: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    fun pinEphemeral(url: String) { protectedEphemeralUrls.add(url) }
    fun unpinEphemeral(url: String) { protectedEphemeralUrls.remove(url) }

    @Volatile var appIsActive = false
        set(value) {
            field = value
            // Suppress/enable auto-reconnect on all relays based on app state.
            // When backgrounded, relays that drop shouldn't waste resources retrying —
            // onAppResume handles reconnection.
            setReconnectEnabled(value)
        }
    private val _inBackground = MutableStateFlow(false)
    /** The member is in another app, such as their signing app. */
    var inBackground: Boolean
        get() = _inBackground.value
        set(value) { _inBackground.value = value }
    /** Follows [inBackground]. */
    val inBackgroundChanges: StateFlow<Boolean> = _inBackground

    /** The same [messages] for the member, but each one waits until they are back in the app. */
    fun <T> whenInFront(messages: Flow<T>): Flow<T> = messages.onEach { _inBackground.first { !it } }
    /** True while reconnectAll/forceReconnectAll is in progress — guards health tracker
     *  from recording disconnect churn as real failures. */
    @Volatile var isReconnecting = false
    var healthTracker: RelayHealthTracker? = null

    /** Told about every good copy of an event and the relay it came from, before anyone else is. */
    @Volatile var onCopy: ((NostrEvent, String) -> Unit)? = null

    companion object {
        const val MAX_PERSISTENT = 30
        const val MAX_DM_RELAYS = 10
        const val MAX_EPHEMERAL = 50
        const val COOLDOWN_DOWN_MS = 10 * 60 * 1000L    // 10 min — 5xx, connection failures (ephemeral only)
        const val COOLDOWN_REJECTED_MS = 1 * 60 * 1000L // 1 min — 4xx like 401/403/429
        const val COOLDOWN_NETWORK_MS = 5_000L           // 5s — DNS/network failures on persistent relays
        private const val UNSUPPORTED_THRESHOLD = 3      // Disconnect after N "unsupported" notices
        const val PREF_APPROVED_AUTH_RELAYS = "approved_auth_relays"
        private const val ASK_ONCE = "own-blocked"

        /**
         * Subscription-id prefixes that bypass global event-id dedup.
         * See field comment on [dedupBypassPrefixes] — `authread-` / `nourish-pub-`
         * / `nourish-recipes-` are required for Nourish Explore after prior loads.
         */
        val DEFAULT_DEDUP_BYPASS_PREFIXES: List<String> = listOf(
            "thread-", "user", "quote-", "editprofile", "notif", "dms", "search-", "hashtag-", "drafts", "compose_latest_draft",
            "wallet-backup-", "auto-check-", "relay-backup-status-", "nwc-restore-", "delete-backup-",
            "authread-", "nourish-pub-", "nourish-recipes-",
            // Where to send something private: a list the app saw before still counts.
            "dm_relay_", "rl_",
        )
    }

    /** Tracks consecutive "unsupported message" NOTICEs per relay URL. */
    private val unsupportedCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Chat messages, until a relay has them. */
    val messageSends by lazy { MessageSends(this, scope) }
    val subscriptionTracker = SubscriptionTracker()
    private val copies = EventCopies()
    @Volatile private var feedEventCounter = 0
    @Volatile private var feedEventDedupCounter = 0
    private val subEventCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    private val subStartTimes  = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Relay URL → Relay index for O(1) lookup across all pools. */
    private val relayIndex = java.util.concurrent.ConcurrentHashMap<String, Relay>()

    /** Relay URL → parent Job for all collector coroutines on that relay. */
    private val relayJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** Last REQ message per subscription ID per relay URL, for re-sync on reconnect. */
    private val activeSubscriptions = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, String>>()

    /** Subscription prefixes that bypass event deduplication. */
    private val dedupBypassPrefixes = java.util.concurrent.CopyOnWriteArrayList(
        // "drafts" and "compose_latest_draft" bypass dedup so draft events aren't suppressed:
        // otherwise the first relay's copy is marked seen (and can be lost to the subscribe race),
        // and every other relay's copy is deduped away, leaving the drafts list empty.
        //
        // The wallet-backup-related prefixes need the same treatment: they query the
        // same addressable NIP-78 event (kind 30078) on every retry — e.g. restoring
        // an NWC/Spark wallet a second time after disconnecting. Without a bypass,
        // global dedup silently drops that event on every subscription after the
        // first, making the search look like "no backup found" until the app
        // restarts and the in-memory dedup cache clears.
        //
        // "authread-" is AuthedRelayReader (pantry Nourish score + Explore). Explore
        // first loads unfiltered 30078s (marking every analysis id seen), then a
        // `#l`-filtered REQ returns a SUBSET of those same ids — global dedup
        // dropped them all, so the collector saw EOSE + 0 events while nak showed
        // the relay was fine. Bypass so each authread subscription receives its
        // own hits.
        //
        // "nourish-pub-" is Explore's public-relay fallback for the same 30078
        // corpus — same overlapping-id problem after a pantry hit or prior load.
        //
        // "nourish-recipes-" is Explore's kind-30023 batch resolve against
        // ARTICLES_RELAYS. Those recipe ids are often already in seenEvents from
        // the Recipes feed / detail / cache paint — without a bypass the
        // collector gets EOSE + 0 and the grid stays sparse or spuriously
        // degrades to unfiltered.
        DEFAULT_DEDUP_BYPASS_PREFIXES,
    )

    /** Signing lambda for NIP-42 AUTH — set via [setAuthSigner]. */
    @Volatile private var authSigner: (suspend (relayUrl: String, challenge: String) -> NostrEvent)? = null
    private val authenticatedRelays = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The login sent on a connection. [accepted] is null until the relay answers it. */
    private data class SentLogin(val challenge: String, val eventId: String, val accepted: Boolean? = null)

    /** By relay URL, for the connection that is open now. */
    private val sentLogins = MutableStateFlow<Map<String, SentLogin>>(emptyMap())
    private val loginsBeingSigned = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Register a signer for NIP-42 AUTH challenges.
     * The lambda receives the relay URL and challenge string and must return a signed kind-22242 event.
     *
     * Every AUTH this pool signs goes through the lambda stored here, so the
     * feed-relay refusal ([FeedRelay.loginAllowed]) is enforced at this one
     * point: a call site added later cannot sign for that relay by accident.
     * The call sites also return early, so the refusal is not an error path.
     */
    fun setAuthSigner(signer: suspend (relayUrl: String, challenge: String) -> NostrEvent) {
        val first = synchronized(loginAnswersLock) {
            (authSigner == null).also {
                authSigner = { relayUrl, challenge ->
                    check(FeedRelay.loginAllowed(relayUrl)) { "AUTH refused: login to the feed relay is off" }
                    signer(relayUrl, challenge)
                }
            }
        }
        // Not when it's set again: a question the member declined would come back.
        if (first) repeatOpenChallenges()
    }

    /** No login is signed until [setAuthSigner]. */
    fun clearAuthSigner() = synchronized(loginAnswersLock) { authSigner = null }

    fun registerDedupBypass(prefix: String) {
        if (prefix !in dedupBypassPrefixes) dedupBypassPrefixes.add(prefix)
    }

    private val _events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 4096)
    val events: SharedFlow<NostrEvent> = _events

    private val _relayEvents = MutableSharedFlow<RelayEvent>(extraBufferCapacity = 4096)
    val relayEvents: SharedFlow<RelayEvent> = _relayEvents

    private val _eoseSignals = MutableSharedFlow<String>(extraBufferCapacity = 4096)
    val eoseSignals: SharedFlow<String> = _eoseSignals

    /** One thing a relay said about a watched subscription. No [event] means it finished, or [refused]. */
    data class RelayAnswer(
        val relayUrl: String, val event: NostrEvent?, val refused: Boolean = false, val reason: String = "",
    )

    private val watched =
        java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.channels.Channel<RelayAnswer>>()

    /**
     * Everything each relay says about [subscriptionId], in the order it said it. Unlike
     * [relayEvents] and [eoseSignals] this names the relay that finished, and it includes
     * events already seen elsewhere, which are otherwise dropped without a trace. Events come
     * as the relay sent them: check them before use. End with [unwatchSubscription].
     */
    fun watchSubscription(subscriptionId: String): kotlinx.coroutines.channels.ReceiveChannel<RelayAnswer> =
        kotlinx.coroutines.channels.Channel<RelayAnswer>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            .also { watched[subscriptionId] = it }

    fun unwatchSubscription(subscriptionId: String) {
        watched.remove(subscriptionId)
    }

    private val _closedSignals = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 64)
    /** Emits (subscriptionId, message) for each relay CLOSED frame. Used by
     *  [AuthedRelayReader] to detect "auth-required" and re-auth + re-send. */
    val closedSignals: SharedFlow<Pair<String, String>> = _closedSignals

    /** Copies with a bad signature. Remove them, not a genuine copy with the same id. */
    private val _invalidEvents = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 4096)
    val invalidEvents: SharedFlow<NostrEvent> = _invalidEvents

    /** Emitted when a relay sends CLOSED for a group subscription (subId starts with "grp-"). */
    val groupRelayErrors = MutableSharedFlow<Triple<String, String, String>>(
        extraBufferCapacity = 16,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
    )

    private val connectedCountLock = Any()
    private val _connectedCount = MutableStateFlow(0)
    val connectedCount: StateFlow<Int> = _connectedCount

    private val _authCompleted = MutableSharedFlow<String>(extraBufferCapacity = 16)
    /** Emits the relay URL after successful NIP-42 AUTH. */
    val authCompleted: SharedFlow<String> = _authCompleted

    // A message to a large group gets this many at once, and one that's lost makes it look unsent.
    private val _publishResults = MutableSharedFlow<PublishResult>(extraBufferCapacity = 4096)
    val publishResults: SharedFlow<PublishResult> = _publishResults

    private val _broadcastState = MutableStateFlow<BroadcastState?>(null)
    val broadcastState: StateFlow<BroadcastState?> = _broadcastState

    private val _consoleLog = MutableStateFlow<List<ConsoleLogEntry>>(emptyList())
    val consoleLog: StateFlow<List<ConsoleLogEntry>> = _consoleLog

    fun clearConsoleLog() {
        _consoleLog.value = emptyList()
    }

    private fun addConsoleEntry(entry: ConsoleLogEntry) {
        _consoleLog.update { entries ->
            (entries + entry).let { if (it.size > 200) it.drop(it.size - 200) else it }
        }
    }

    fun updateBlockedUrls(urls: List<String>) {
        blockedUrls = urls.toSet()
        relayIndex.forEach { (url, relay) -> if (url in blockedUrls) relay.forgetEvents() }
        // Disconnect any currently-connected relays that are now blocked
        relays.filter { it.config.url in blockedUrls }.forEach {
            it.disconnect(); relays.remove(it); relayIndex.remove(it.config.url)
            subscriptionTracker.untrackRelay(it.config.url); cancelRelayJobs(it.config.url)
        }
        dmRelays.filter { it.config.url in blockedUrls }.forEach {
            it.disconnect(); dmRelays.remove(it); relayIndex.remove(it.config.url)
            subscriptionTracker.untrackRelay(it.config.url); cancelRelayJobs(it.config.url)
        }
        ephemeralRelays.keys.filter { it in blockedUrls }.forEach { url ->
            ephemeralRelays.remove(url)?.disconnect()
            ephemeralLastUsed.remove(url)
            relayIndex.remove(url)
            subscriptionTracker.untrackRelay(url)
            cancelRelayJobs(url)
        }
    }

    fun updateRelays(configs: List<RelayConfig>) {
        val badRelays = healthTracker?.getBadRelays() ?: emptySet()
        val filtered = configs.filter {
            it.url !in blockedUrls && it.url !in badRelays && RelayConfig.isValidUrl(it.url)
        }.take(MAX_PERSISTENT)

        // One that's now only for reading isn't given anything any more.
        for (relay in relays) {
            val now = filtered.filter { it.url == relay.config.url }
            if (relay.config.write && now.isNotEmpty() && now.none { it.write }) relay.forgetEvents()
        }

        // Disconnect removed relays
        val currentUrls = filtered.map { it.url }.toSet()
        val toRemove = relays.filter { it.config.url !in currentUrls }
        toRemove.forEach {
            it.disconnect()
            relays.remove(it)
            relayIndex.remove(it.config.url)
            subscriptionTracker.untrackRelay(it.config.url)
            cancelRelayJobs(it.config.url)
        }

        // Add new relays
        val existingUrls = relays.map { it.config.url }.toSet()
        for (config in filtered) {
            if (config.url !in existingUrls) {
                // A temporary connection to it, made before these relays were set, would keep
                // getting the requests, and nobody listens to its answers any more.
                ephemeralRelays.remove(config.url)?.disconnect()
                ephemeralLastUsed.remove(config.url)
                val relay = Relay(config, client, scope)
                wireByteTracking(relay)
                relays.add(relay)
                relayIndex[config.url] = relay
                collectMessages(relay)
                relay.connect()
            }
        }
    }

    fun updateDmRelays(urls: List<String>) {
        val filtered = urls.filter { it !in blockedUrls && RelayConfig.isValidUrl(it) }.take(MAX_DM_RELAYS)
        val currentUrls = filtered.toSet()
        dmRelays.filter { it.config.url !in currentUrls }.forEach {
            it.disconnect()
            dmRelays.remove(it)
            relayIndex.remove(it.config.url)
            subscriptionTracker.untrackRelay(it.config.url)
            cancelRelayJobs(it.config.url)
        }

        val existingUrls = dmRelays.map { it.config.url }.toSet()
        // Bootstrap subscriptions for new relays from an existing DM relay so that
        // resyncSubscriptions() sends the "dms" subscription when the relay connects.
        val templateSubs = dmRelays.firstOrNull()?.config?.url?.let { activeSubscriptions[it] }
        for (url in filtered) {
            if (url !in existingUrls) {
                if (!templateSubs.isNullOrEmpty()) {
                    activeSubscriptions.getOrPut(url) { java.util.concurrent.ConcurrentHashMap() }
                        .putAll(templateSubs)
                }
                // A temporary connection to it would take the messages meant for this one,
                // and its cleanup would drop this one from the index.
                ephemeralRelays.remove(url)?.disconnect()
                ephemeralLastUsed.remove(url)
                val relay = Relay(RelayConfig(url, read = true, write = true), client, scope)
                wireByteTracking(relay)
                dmRelays.add(relay)
                relayIndex[url] = relay
                collectMessages(relay)
                relay.connect()
            }
        }
    }

    /**
     * Ensure a persistent (auto-reconnect) connection to a group chat relay exists.
     * Must be called before sending subscriptions so the relay survives disconnection.
     */
    fun ensureGroupRelay(url: String) {
        if (url in blockedUrls || !RelayConfig.isValidUrl(url)) return
        // Chat relay AUTH challenges route through the tier-2 prompt flow so the user
        // can decide to reveal their pubkey for private/hidden group access.
        groupRelayAuthTargets.add(url)
        synchronized(groupRelaysLock) {
            if (groupRelays.containsKey(url)) return
            // Remove any stale ephemeral relay for this URL — otherwise sendToRelayOrEphemeral
            // will skip the group relay fast-path and send REQs on the disconnected ephemeral.
            ephemeralRelays.remove(url)?.close()
            ephemeralLastUsed.remove(url)
            val relay = Relay(RelayConfig(url, read = true, write = true), client, scope)
            // autoReconnect defaults to true — subscriptions will be re-sent on reconnect
            wireByteTracking(relay)
            groupRelays[url] = relay
            relayIndex[url] = relay
            collectMessages(relay)
            relay.connect()
            updateConnectedCount()
        }
    }

    fun removeGroupRelay(url: String) = synchronized(groupRelaysLock) {
        groupRelays.remove(url)?.close()
        relayIndex.remove(url)
        cancelRelayJobs(url)
        activeSubscriptions.remove(url)
        subscriptionTracker.untrackRelay(url)
        updateConnectedCount()
    }

    fun sendToDmRelays(message: String) {
        val subId = extractSubId(message)
        for (relay in dmRelays) {
            if (subId != null) trackSubscription(relay.config.url, subId, message)
            relay.tell(message)
        }
    }

    fun hasDmRelays(): Boolean = dmRelays.isNotEmpty()

    private fun wireByteTracking(relay: Relay) {
        relay.onQueued = { queuedEvents[it]?.relays?.add(relay) }
        relay.onQueuedSent = { queuedEvents[it]?.out = true }
        relay.unanswered = UnansweredEvents()
        relay.onEvent = ::dropReplacedBy
        relay.onOpened = { opened(relay) }
        relay.onLost = {
            lostAt[relay.config.url] = losses.incrementAndGet()
            lost(relay)
        }
        relay.holdBack = { message -> holdBack?.let { hold -> SentEvent.of(message)?.id?.let(hold) } == true }
        relay.onBytesReceived = { url, size ->
            if (appIsActive) healthTracker?.onBytesReceived(url, size)
        }
        relay.onBytesSent = { url, size ->
            if (appIsActive) healthTracker?.onBytesSent(url, size)
        }
    }

    /** Relays with an open connection. Held to change it and the two below together. */
    private val openRelays = HashSet<Relay>()

    /** How often the last open connection was lost. */
    @Volatile var timesOffline = 0L
        private set

    private val _onlineSince = MutableStateFlow<Long?>(null)
    /**
     * [timesOffline] while a relay is connected, otherwise null. Someone who is busy can miss that
     * [connectedCount] was 0 for a moment. This one is different afterwards, so that is noticed.
     */
    val onlineSince: StateFlow<Long?> = _onlineSince

    private fun opened(relay: Relay) = synchronized(openRelays) {
        openRelays += relay
        _onlineSince.value = timesOffline
    }

    private fun lost(relay: Relay) = synchronized(openRelays) {
        if (openRelays.remove(relay) && openRelays.isEmpty()) {
            timesOffline++
            _onlineSince.value = null
        }
    }

    private val losses = java.util.concurrent.atomic.AtomicLong()
    /** When each relay last lost a connection, as the number of that loss. */
    private val lostAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** How many connections were lost so far, for [connectionsSince]. */
    val lossesSoFar: Long get() = losses.get()

    /** The open connections of relays that lost none since [losses], from [lossesSoFar]. */
    fun connectionsSince(losses: Long): Set<Any> =
        (relays + dmRelays + groupRelays.values.toList() + ephemeralRelays.values.toList()).mapNotNullTo(HashSet()) { relay ->
            // In this order: a connection after a lost one comes after that loss was counted.
            relay.connection?.takeIf { (lostAt[relay.config.url] ?: 0L) <= losses }
        }

    @Volatile private var lastEvent: String? = null

    /** An event the member deleted or replaced isn't sent again, whichever relay it was for. */
    private fun dropReplacedBy(message: String) {
        // The same one goes to many relays, one after the other.
        if (message === lastEvent) return
        lastEvent = message
        val newer = SentEvent.of(message) ?: return
        relayIndex.values.forEach { it.forgetOlder(newer) }
    }

    private fun setReconnectEnabled(enabled: Boolean) {
        for (relay in relays) relay.reconnectEnabled = enabled
        for (relay in dmRelays) relay.reconnectEnabled = enabled
        for (relay in groupRelays.values) relay.reconnectEnabled = enabled
        for (relay in ephemeralRelays.values.toList()) relay.reconnectEnabled = enabled
        if (!enabled) Log.d("RLC", "[Pool] auto-reconnect suppressed (app backgrounded)")
    }

    /** Stop listening to a connection that ends here. Nothing says so afterwards, so its login goes with it. */
    private fun cancelRelayJobs(url: String) {
        relayJobs.remove(url)?.cancel()
        forgetLogin(url)
    }

    private fun collectMessages(relay: Relay) {
        val parentJob = SupervisorJob()
        cancelRelayJobs(relay.config.url)
        relayJobs[relay.config.url] = parentJob

        // Listening before the caller connects: whatever a relay sends first is lost otherwise.
        scope.launch(parentJob, start = CoroutineStart.UNDISPATCHED) {
            relay.messages.collect { msg ->
                when (msg) {
                    is RelayMessage.EventMsg -> {
                        // Some subscriptions bypass dedup since events may already
                        // have been seen during feed loading
                        val bypassDedup = dedupBypassPrefixes.any {
                            if (it.endsWith("-")) msg.subscriptionId.startsWith(it)
                            else msg.subscriptionId == it || msg.subscriptionId.startsWith(it)
                        }
                        // Accounts the app blocks for everyone never reach a screen, so
                        // screens that don't check mutes (profiles, comments) need no check.
                        val copy = if (MuteRepository.isAppBlocked(msg.event)) {
                            EventCopies.Copy.REPEAT
                        } else {
                            copies.take(msg.event, relay.config.url, again = bypassDedup)
                        }
                        if (copy == EventCopies.Copy.BAD) {
                            Log.w("RelayPool", "Bad event dropped: id=${msg.event.id.take(12)} kind=${msg.event.kind} relay=${relay.config.url}")
                        } else {
                            onCopy?.invoke(msg.event, relay.config.url)
                        }
                        watched[msg.subscriptionId]?.trySend(RelayAnswer(relay.config.url, msg.event))
                        if (copy.passOn) {
                            // Verify signature off the hot path — retract if invalid
                            if (copy == EventCopies.Copy.UNCHECKED) scope.launch(Dispatchers.Default) {
                                val genuine = msg.event.verifySignature()
                                if (genuine) copies.checked(msg.event) else {
                                    Log.w("RelayPool", "Invalid signature: id=${msg.event.id.take(12)} kind=${msg.event.kind} relay=${relay.config.url}")
                                    _invalidEvents.tryEmit(msg.event)
                                }
                            }
                            if (msg.event.kind == 1018) {
                                Log.d("POLL", "[Pool] emit kind 1018 id=${msg.event.id.take(12)} sub=${msg.subscriptionId} relay=${relay.config.url}")
                            }
                            _events.tryEmit(msg.event)
                            _relayEvents.tryEmit(RelayEvent(msg.event, relay.config.url, msg.subscriptionId))
                            subEventCounts.getOrPut(msg.subscriptionId) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
                            if (msg.subscriptionId.startsWith("feed")) {
                                val count = ++feedEventCounter
                                if (count == 1 || count % 50 == 0) {
                                    Log.d("RLC", "[Pool] feed event #$count: kind=${msg.event.kind} from=${msg.event.pubkey.take(8)} relay=${relay.config.url}")
                                }
                            }
                        } else if (msg.subscriptionId.startsWith("feed")) {
                            val count = ++feedEventDedupCounter
                            if (count == 1 || count % 50 == 0) {
                                Log.d("RLC", "[Pool] feed event DEDUPED #$count: kind=${msg.event.kind} from=${msg.event.pubkey.take(8)}")
                            }
                        }
                        if (appIsActive) healthTracker?.onEventReceived(relay.config.url, 0)
                        unsupportedCounts.remove(relay.config.url) // Relay works, clear counter
                    }
                    is RelayMessage.Eose -> {
                        watched[msg.subscriptionId]?.trySend(RelayAnswer(relay.config.url, null))
                        val count   = subEventCounts[msg.subscriptionId]?.get() ?: 0
                        val elapsed = subStartTimes[msg.subscriptionId]?.let { System.currentTimeMillis() - it } ?: -1L
                        Log.d("SUBLOG", "EOSE sub=${msg.subscriptionId} relay=${relay.config.url}: $count events in ${elapsed}ms")
                        _eoseSignals.tryEmit(msg.subscriptionId)
                        unsupportedCounts.remove(relay.config.url) // Relay works, clear counter
                    }
                    is RelayMessage.Ok -> {
                        sentLogins.update { logins ->
                            val login = logins[relay.config.url]
                            if (login?.eventId != msg.eventId) logins
                            else logins + (relay.config.url to login.copy(accepted = msg.accepted))
                        }
                        if (msg.accepted && sentLogins.value[relay.config.url]?.eventId == msg.eventId) relay.sendAfterLogin()
                        _publishResults.tryEmit(PublishResult(
                            relayUrl = relay.config.url,
                            eventId = msg.eventId,
                            accepted = msg.accepted,
                            message = msg.message,
                            sentAgain = !msg.accepted && relay.unanswered?.waitsForLogin(msg.eventId) == true
                        ))
                        if (!msg.accepted) {
                            addConsoleEntry(ConsoleLogEntry(
                                relayUrl = relay.config.url,
                                type = ConsoleLogType.OK_REJECTED,
                                message = msg.message
                            ))
                        }
                    }
                    is RelayMessage.Notice -> {
                        addConsoleEntry(ConsoleLogEntry(
                            relayUrl = relay.config.url,
                            type = ConsoleLogType.NOTICE,
                            message = msg.message
                        ))
                        if (appIsActive && isRateLimitMessage(msg.message)) {
                            healthTracker?.onRateLimitHit(relay.config.url)
                        }
                        // Detect relays that don't support standard Nostr protocol
                        // (e.g., push notification relays like notify.damus.io)
                        if (isUnsupportedMessage(msg.message)) {
                            val count = unsupportedCounts.merge(relay.config.url, 1) { a, b -> a + b } ?: 1
                            if (count >= UNSUPPORTED_THRESHOLD) {
                                Log.w("RelayPool", "Relay ${relay.config.url} doesn't support standard protocol ($count unsupported notices), disconnecting")
                                addConsoleEntry(ConsoleLogEntry(
                                    relayUrl = relay.config.url,
                                    type = ConsoleLogType.NOTICE,
                                    message = "Disconnected: relay does not support standard Nostr protocol"
                                ))
                                disconnectRelay(relay.config.url)
                                blockedUrls = blockedUrls + relay.config.url
                            }
                        }
                    }
                    is RelayMessage.Closed -> {
                        watched[msg.subscriptionId]?.trySend(RelayAnswer(relay.config.url, null, refused = true, reason = msg.message))
                        addConsoleEntry(ConsoleLogEntry(
                            relayUrl = relay.config.url,
                            type = ConsoleLogType.NOTICE,
                            message = "CLOSED [${msg.subscriptionId}]: ${msg.message}"
                        ))
                        _closedSignals.tryEmit(msg.subscriptionId to msg.message)
                        // Permanent: pantry/auth-relay CLOSED frames to logcat — the
                        // decisive signal for any future pantry-auth debugging.
                        if (relay.config.url == RelayConfig.MEMBERS_RELAY || msg.message.contains("auth", ignoreCase = true)) {
                            Log.d("RLC", "[Pool] CLOSED sub=${msg.subscriptionId} relay=${relay.config.url} msg=${msg.message}")
                        }
                        if (DiagnosticLogger.isEnabled &&
                            (msg.subscriptionId.startsWith("notif") || msg.subscriptionId == "dms")) {
                            DiagnosticLogger.log("CLOSED", "sub=${msg.subscriptionId} relay=${relay.config.url} " +
                                "msg=${msg.message}")
                        }
                        if (appIsActive && isRateLimitMessage(msg.message)) {
                            healthTracker?.onRateLimitHit(relay.config.url)
                        }
                        if (msg.subscriptionId.startsWith("grp-")) {
                            scope.launch {
                                groupRelayErrors.emit(Triple(relay.config.url, msg.subscriptionId, msg.message))
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
        scope.launch(parentJob) {
            relay.connectionErrors.collect { if (appIsActive) addConsoleEntry(it) }
        }
        scope.launch(parentJob) {
            relay.connectionState.collect { connected ->
                Log.d("RLC", "[Pool] connectionState=$connected for ${relay.config.url} | relay.isConnected=${relay.isConnected} appIsActive=$appIsActive isReconnecting=$isReconnecting")
                updateConnectedCount()
                if (connected) {
                    // Always resync regardless of appIsActive — relays that connect
                    // during the awaitAnyConnected window (before appIsActive=true)
                    // would otherwise miss their subscriptions entirely.
                    resyncSubscriptions(relay)
                    if (appIsActive && !isReconnecting) healthTracker?.onRelayConnected(relay.config.url)
                } else {
                    if (appIsActive && !isReconnecting) healthTracker?.closeSession(relay.config.url)
                    subscriptionTracker.untrackRelay(relay.config.url)
                    // NIP-42 auth is per-connection: a dropped socket's auth is
                    // genuinely invalid. Clearing it here makes isAuthenticated()
                    // reflect the LIVE socket — without this it stays stale-true
                    // across reconnects and a query fires onto an unauthed socket
                    // (the Nourish/pantry read bug). Also fixes the same latent
                    // stale-auth for DM/group relays.
                    forgetLogin(relay.config.url)
                }
            }
        }
        collectRelayFailures(relay, parentJob)
        collectAuthChallenges(relay, parentJob)
    }

    private fun collectAuthChallenges(relay: Relay, parentJob: Job) {
        // Listening before the caller connects, as above. A relay repeats one question on a connection,
        // and a repeated one is ignored, so a missed one isn't made up for.
        scope.launch(parentJob, start = CoroutineStart.UNDISPATCHED) {
            relay.authChallenges.collect { challenge ->
                answerChallenge(relay, challenge)
                relay.loginDone(challenge)
            }
        }
    }

    private suspend fun answerChallenge(relay: Relay, challenge: String) {
        val url = relay.config.url
        val (answers, signer) = synchronized(loginAnswersLock) { loginAnswers to authSigner }
        if (signer == null) return
        // The feed relay is never logged in to, whichever tier its URL
        // landed in (a user can add it to their own relay list).
        if (!FeedRelay.loginAllowed(url)) {
            Log.d("RelayPool", "AUTH challenge discarded — feed relay login is off")
            return
        }
        val dmRelayUrls = dmRelays.map { it.config.url }.toSet()

        // Tier 1: User's own relays — auto-sign silently (if auth enabled on config)
        if (url in pinnedRelayUrls || url in dmRelayUrls) {
            if (!relay.config.auth) {
                Log.d("RelayPool", "AUTH challenge discarded — auth disabled for relay $url")
                return
            }
            logIn(relay, challenge, signer)
            return
        }

        // Tier 2: DM delivery relays and joined NIP-29 chat relays — prompt user
        // (or auto-sign if they've already granted approval for this URL).
        if (url in dmDeliveryTargets || url in groupRelayAuthTargets) {
            if (url in answers.allowed || url in autoApprovedAuthRelays) {
                logIn(relay, challenge, signer)
            } else {
                Log.d("RelayPool", "AUTH challenge from $url — prompting user")
                synchronized(loginAnswersLock) {
                    if (answers === loginAnswers) _pendingAuthRequest.value = PendingAuthRequest(url, challenge, answers)
                }
            }
            return
        }

        // Tier 3: Everything else — silently discard
        Log.d("RelayPool", "AUTH challenge discarded from untrusted relay $url")
    }

    /**
     * Relays connect on different threads. One counts and writes at a time, or an older count
     * could be written over a newer one, and stay until the next relay connects or drops.
     */
    private fun updateConnectedCount() {
        synchronized(connectedCountLock) {
            val permanent = relays.count { it.isConnected }
            val dm = dmRelays.count { it.isConnected }
            val group = groupRelays.values.count { it.isConnected }
            val ephemeral = ephemeralRelays.values.count { it.isConnected }
            val total = permanent + dm + group + ephemeral
            val prev = _connectedCount.value
            _connectedCount.value = total
            if (total != prev) {
                Log.d("RLC", "[Pool] connectedCount $prev → $total (persistent=$permanent/${relays.size} dm=$dm/${dmRelays.size} group=$group/${groupRelays.size} ephemeral=$ephemeral/${ephemeralRelays.size}) appIsActive=$appIsActive")
            }
        }
    }

    fun getAllConnectedUrls(): List<String> {
        val urls = mutableListOf<String>()
        for (relay in relays) {
            if (relay.isConnected) urls.add(relay.config.url)
        }
        for ((url, relay) in ephemeralRelays) {
            if (relay.isConnected) urls.add(url)
        }
        return urls
    }

    fun sendToWriteRelays(message: String): Int = sendToWriteRelaysExcluding(message, emptySet())

    /**
     * Like [sendToWriteRelays] but skips any relay whose URL is in [exclude].
     * Used for personal encrypted kinds (grocery/planner 30078) that must never
     * be published to the members relay ([RelayConfig.MEMBERS_RELAY]) — it gates
     * 30078 behind NIP-42 membership and personal data doesn't belong on the
     * shared recipe relay. Returns the number of relays the message was sent to
     * (0 = nothing delivered, a visible failure for the caller to surface).
     * URLs are compared via [RelayConfig.normalizeForCompare] so a casing or
     * trailing-slash variant of an excluded relay can't slip through the filter.
     *
     * [connectedOnly] leaves out relays that aren't connected. Otherwise they get it
     * whenever they connect again, however much later.
     */
    fun sendToWriteRelaysExcluding(message: String, exclude: Set<String>, connectedOnly: Boolean = false): Int {
        val excludeNormalized = exclude.mapTo(HashSet()) { RelayConfig.normalizeForCompare(it) }
        val isEvent = message.startsWith("[\"EVENT\"")
        var sentCount = 0
        for (relay in relays) {
            if (connectedOnly && !relay.isConnected) continue
            if (relay.config.write && RelayConfig.normalizeForCompare(relay.config.url) !in excludeNormalized) {
                if (relay.tell(message)) sentCount++
                if (isEvent && appIsActive) healthTracker?.onEventSent(relay.config.url, message.length)
            }
        }
        return sentCount
    }

    enum class Given {
        /** At least one relay was given it. */
        SENT,
        /** A relay is connected again, or only now, after the relays were asked. Others may have been given it. */
        ASK_AGAIN,
        /** No relay is connected. */
        WAITS,
    }

    /**
     * Send an event to the write relays and [also], but only on the connections in [asked]. A relay with
     * another connection, or none, keeps it like one that was held back, see [holdBack].
     *
     * @param isWanted asked again for each relay: the member can delete the list meanwhile, and then
     * it mustn't come after that deletion.
     */
    fun sendToAsked(message: String, also: List<String>, asked: Set<Any>, isWanted: () -> Boolean = { true }): Given {
        var isSent = false
        var isMissing = false
        val mayUse = { connection: Any -> (connection in asked).also { if (it) isSent = true else isMissing = true } }
        for (relay in relays) {
            if (!relay.config.write) continue
            if (!isWanted()) break
            relay.send(message, isWanted, mayUse)
            if (appIsActive) healthTracker?.onEventSent(relay.config.url, message.length)
        }
        for (url in also) {
            if (!isWanted()) break
            sendToRelayOrEphemeral(url, message, isWanted = isWanted, mayUse = mayUse)
        }
        return if (isMissing) Given.ASK_AGAIN else if (isSent) Given.SENT else Given.WAITS
    }

    /** Send an EVENT message to all relays (read + write) so every relay gets it. */
    fun sendToAllRelays(message: String): Int {
        var sentCount = 0
        for (relay in relays) {
            if (relay.tell(message)) sentCount++
        }
        return sentCount
    }

    private val queuedEvents = java.util.concurrent.ConcurrentHashMap<String, Queued>()

    private inner class Queued(private val message: String) : QueuedEvent {
        val relays: MutableSet<Relay> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        @Volatile var out = false

        override fun withdraw(): Boolean {
            relays.forEach { it.withdraw(message) }
            if (out) return false
            relayIndex.values.forEach { it.forget(message) }
            return true
        }

        override fun done() {
            queuedEvents.remove(message, this)
        }
    }

    /**
     * Asked for an event that waited for a relay to connect, or has to go to it again after a lost
     * connection. True when it mustn't go out yet: it's kept until it's sent again, or [sendHeld].
     */
    @Volatile var holdBack: ((eventId: String) -> Boolean)? = null

    /** Relays that held [message] back can have it now. */
    fun sendHeld(message: String) = relayIndex.values.forEach { it.sendHeld(message) }

    /** Don't send [message] any more, from any relay's queue or after a lost connection. */
    fun takeBack(message: String) = relayIndex.values.forEach { it.forget(message) }

    /** Send [message] to [url] now or not at all, and never again. False when it wasn't sent. */
    fun sendOnce(url: String, message: String): Boolean =
        url !in blockedUrls && relayIndex[url]?.sendOnce(message) == true

    /** Follow [message], which is about to be sent: a relay without a connection keeps it for later. */
    fun followQueued(message: String): QueuedEvent = Queued(message).also { queuedEvents[message] = it }

    /**
     * Triggers connect() on any disconnected write relays and waits briefly
     * for at least one to become connected. Returns the number of connected
     * write relays after the wait.
     */
    suspend fun ensureWriteRelaysConnected(timeoutMs: Long = 5000): Int {
        val writeRelays = relays.filter { it.config.write }
        val alreadyConnected = writeRelays.count { it.isConnected }
        if (alreadyConnected > 0) return alreadyConnected

        Log.d("RLC", "[Pool] ensureWriteRelaysConnected — 0/${writeRelays.size} connected, triggering reconnect")
        for (relay in writeRelays) {
            if (!relay.isConnected) {
                relay.resetBackoff()
                relay.connect()
            }
        }

        // Poll briefly for a write relay to connect
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val connected = writeRelays.count { it.isConnected }
            if (connected > 0) {
                Log.d("RLC", "[Pool] ensureWriteRelaysConnected — $connected write relay(s) now connected")
                return connected
            }
            delay(200)
        }
        val final = writeRelays.count { it.isConnected }
        Log.d("RLC", "[Pool] ensureWriteRelaysConnected — timed out, $final write relay(s) connected")
        return final
    }

    /** Someone tapped Try again: connect the saved relays that are down now, not after their wait. Doesn't wait for them. */
    fun connectNow() {
        for (relay in relays) {
            if (relay.isConnected) continue
            relay.resetBackoff()
            relay.connect()
        }
    }

    /** Ensure all persistent relays are connected, reconnecting any that are down. */
    suspend fun ensureAllRelaysConnected(timeoutMs: Long = 5000): Int {
        val disconnected = relays.filter { !it.isConnected }
        if (disconnected.isEmpty()) return relays.size

        Log.d("RLC", "[Pool] ensureAllRelaysConnected — ${relays.size - disconnected.size}/${relays.size} connected, reconnecting ${disconnected.size}")
        for (relay in disconnected) {
            relay.resetBackoff()
            relay.connect()
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val connected = relays.count { it.isConnected }
            if (connected >= relays.size) {
                Log.d("RLC", "[Pool] ensureAllRelaysConnected — all $connected relay(s) connected")
                return connected
            }
            delay(200)
        }
        val final = relays.count { it.isConnected }
        Log.d("RLC", "[Pool] ensureAllRelaysConnected — timed out, $final/${relays.size} connected")
        return final
    }

    /**
     * Start tracking OK responses for a published event.
     * Updates [broadcastState] as relays respond, then auto-clears after all respond or timeout.
     */
    fun trackPublish(eventId: String, sentCount: Int) {
        _broadcastState.value = BroadcastState(accepted = 0, sent = sentCount)
        scope.launch {
            var accepted = 0
            var received = 0
            withTimeoutOrNull(5000L) {
                _publishResults
                    .filter { it.eventId == eventId }
                    .collect {
                        if (it.accepted) accepted++
                        received++
                        _broadcastState.value = BroadcastState(accepted = accepted, sent = sentCount)
                        if (received >= sentCount) return@collect
                    }
            }
            delay(1500)
            _broadcastState.value = null
        }
    }

    fun sendToReadRelays(message: String) {
        val subId = extractSubId(message)
        var sentCount = 0
        for (relay in relays) {
            if (relay.config.read) {
                if (subId != null) {
                    if (!subscriptionTracker.hasCapacity(relay.config.url, subId)) continue
                    subscriptionTracker.track(relay.config.url, subId)
                    trackSubscription(relay.config.url, subId, message)
                }
                relay.tell(message)
                sentCount++
            }
        }
        if (subId != null) {
            logSubStart(subId, message)
            Log.d("RLC", "[Pool] sendToReadRelays sub=$subId → $sentCount relays")
        }
    }

    fun sendToAll(message: String) {
        val subId = extractSubId(message)
        var sentCount = 0
        for (relay in relays) {
            if (subId != null) {
                if (!subscriptionTracker.hasCapacity(relay.config.url, subId)) continue
                subscriptionTracker.track(relay.config.url, subId)
                trackSubscription(relay.config.url, subId, message)
            }
            relay.tell(message)
            sentCount++
        }
        if (subId != null) {
            logSubStart(subId, message)
            Log.d("RLC", "[Pool] sendToAll sub=$subId → $sentCount relays")
        }
    }

    /** Mark which relay URLs are the user's own pinned relays (from NIP-65). */
    fun setPinnedRelays(urls: Set<String>) {
        pinnedRelayUrls = urls
    }

    fun getPinnedRelayUrls(): Set<String> = pinnedRelayUrls

    /**
     * Send to only the first [maxRelays] connected relays (prioritizing pinned relays).
     * Used for metadata fetches where full broadcast is wasteful.
     */
    fun sendToTopRelays(message: String, maxRelays: Int = 10): Int {
        val subId = extractSubId(message)
        var sentCount = 0
        // Send to pinned relays first
        for (relay in relays) {
            if (sentCount >= maxRelays) break
            if (relay.config.url in pinnedRelayUrls && relay.isConnected) {
                if (subId != null) {
                    if (!subscriptionTracker.hasCapacity(relay.config.url, subId)) continue
                    subscriptionTracker.track(relay.config.url, subId)
                    trackSubscription(relay.config.url, subId, message)
                }
                relay.tell(message)
                sentCount++
            }
        }
        // Fill remaining slots with other connected relays
        for (relay in relays) {
            if (sentCount >= maxRelays) break
            if (relay.config.url !in pinnedRelayUrls && relay.isConnected) {
                if (subId != null) {
                    if (!subscriptionTracker.hasCapacity(relay.config.url, subId)) continue
                    subscriptionTracker.track(relay.config.url, subId)
                    trackSubscription(relay.config.url, subId, message)
                }
                relay.tell(message)
                sentCount++
            }
        }
        if (subId != null) {
            logSubStart(subId, message)
            Log.d("RLC", "[Pool] sendToTopRelays sub=$subId → $sentCount/$maxRelays relays")
        }
        return sentCount
    }

    fun sendToRelay(url: String, message: String) {
        val subId = extractSubId(message)
        if (subId != null) {
            if (!subscriptionTracker.hasCapacity(url, subId)) {
                Log.d("RLC", "[Pool] sendToRelay($url) SKIPPED sub=$subId — no capacity")
                return
            }
            subscriptionTracker.track(url, subId)
            trackSubscription(url, subId, message)
        }
        freePlace(url, message)
        val relay = relayIndex[url]
        if (relay == null) {
            Log.d("RLC", "[Pool] sendToRelay($url) SKIPPED — not in relayIndex")
        } else {
            val sent = relay.send(message)
            if (subId != null) {
                logSubStart(subId, message)
                Log.d("RLC", "[Pool] sendToRelay($url) sub=$subId sent=$sent connected=${relay.isConnected}")
            }
        }
    }

    /** Extracts subscription ID from a REQ message: ["REQ","subId",...] */
    private fun extractSubId(message: String): String? = idAfter("[\"REQ\",\"", message)

    private fun idAfter(type: String, message: String): String? {
        if (!message.startsWith(type)) return null
        val start = type.length
        val end = message.indexOf('"', start)
        return if (end > start) message.substring(start, end) else null
    }

    private fun logSubStart(subId: String, message: String) {
        if (subStartTimes.putIfAbsent(subId, System.currentTimeMillis()) != null) return // already logged
        // message format: ["REQ","subId",{filter...}]
        val filterStart = 8 + subId.length + 2  // skip past ["REQ","<subId>",
        val filterSummary = if (filterStart < message.length) message.substring(filterStart).take(300) else "(none)"
        Log.d("SUBLOG", "NEW sub=$subId | $filterSummary")
    }

    /** Track a REQ message for a relay so it can be re-sent on reconnect. */
    private fun trackSubscription(relayUrl: String, subId: String, message: String) {
        activeSubscriptions.getOrPut(relayUrl) {
            java.util.concurrent.ConcurrentHashMap()
        }[subId] = message
    }

    /**
     * When [message] closes a request, [url] has a place for another one, and isn't asked again when
     * it reconnects. Call this for each relay a message goes to: others may still use the same name.
     * @return whether it was a close.
     */
    private fun freePlace(url: String, message: String): Boolean {
        val subId = idAfter("[\"CLOSE\",\"", message) ?: return false
        activeSubscriptions[url]?.remove(subId)
        subscriptionTracker.untrack(url, subId)
        return true
    }

    /** Sends [message], see [freePlace]. */
    private fun Relay.tell(message: String): Boolean {
        freePlace(config.url, message)
        return send(message)
    }

    /** End one request on one relay, so that it isn't asked again when the relay reconnects. */
    fun closeOnRelay(relayUrl: String, subId: String) {
        activeSubscriptions[relayUrl]?.remove(subId)
        subscriptionTracker.untrack(relayUrl, subId)
        relayIndex[relayUrl]?.takeIf { it.isConnected }?.send(ClientMessage.close(subId))
    }

    /**
     * Open a connection to a relay without sending any messages — useful to trigger the AUTH
     * handshake before sending an event that requires authentication.
     */
    fun connectEphemeralRelay(url: String) {
        if (url in blockedUrls) return
        if (!RelayConfig.isValidUrl(url)) return
        if (ephemeralRelays.containsKey(url) || relayIndex.containsKey(url)) return
        if (ephemeralRelays.size >= MAX_EPHEMERAL) return
        ephemeralRelays.computeIfAbsent(url) {
            val relay = Relay(RelayConfig(url, read = true, write = false), client, scope)
            relay.autoReconnect = false
            wireByteTracking(relay)
            relayIndex[url] = relay
            collectMessages(relay)
            relay.connect()
            relay
        }
        ephemeralLastUsed[url] = System.currentTimeMillis()
    }

    fun sendToRelayOrEphemeral(
        url: String,
        message: String,
        skipBadCheck: Boolean = false,
        write: Boolean = false,
        autoReconnect: Boolean = false,
        isWanted: () -> Boolean = { true },
        mayUse: (connection: Any) -> Boolean = { true },
    ): Boolean {
        // Nothing to close on a relay the app has no connection to, so it doesn't make one.
        if (freePlace(url, message)) return relayIndex[url]?.send(message) == true
        if (url in blockedUrls) return false
        if (!skipBadCheck && healthTracker?.isBad(url) == true) return false
        if (!RelayConfig.isValidUrl(url)) return false

        // Check cooldown for failed relays. It's there to not connect again, so not for one that is connected.
        val cooldownUntil = relayCooldowns[url]
        if (cooldownUntil != null && System.currentTimeMillis() < cooldownUntil && relayIndex[url]?.isConnected != true) return false

        // O(1) lookup in persistent/DM relay index
        relayIndex[url]?.let { existing ->
            // Don't use this path for ephemeral relays (they're in relayIndex too)
            if (!ephemeralRelays.containsKey(url)) {
                val subId = extractSubId(message)
                if (subId != null) {
                    if (!subscriptionTracker.hasCapacity(url, subId)) {
                        Log.d("RLC", "[Pool] sendToRelayOrEphemeral($url) SKIPPED sub=$subId — no capacity")
                        return false
                    }
                    subscriptionTracker.track(url, subId)
                    trackSubscription(url, subId, message)
                    // Group/persistent path previously skipped SUBLOG — pantry
                    // Nourish REQs were invisible next to public-fallback frames.
                    logSubStart(subId, message)
                }
                val sent = existing.send(message, isWanted, mayUse)
                if (subId != null) {
                    Log.d("SUBLOG", "SEND sub=$subId relay=$url connected=${existing.isConnected} sent=$sent frame=${message.take(400)}")
                }
                return true
            }
        }

        // Cap ephemeral relays to prevent connection explosion.
        // Evict the least-recently-used ephemeral relay to make room — user-initiated
        // connections (relay feed, thread views) shouldn't fail because stale outbox
        // routing connections filled the pool.
        if (!ephemeralRelays.containsKey(url) && ephemeralRelays.size >= MAX_EPHEMERAL) {
            // Don't evict a pinned URL (e.g. pantry mid-authed-read) — recycling
            // it would drop the auth and restart the read.
            // One that holds an event goes last.
            val lruEntry = ephemeralLastUsed.entries
                .filter { it.key !in protectedEphemeralUrls }
                .minWithOrNull(compareBy({ ephemeralRelays[it.key]?.holdsEvents == true }, { it.value }))
            if (lruEntry != null) {
                val evictUrl = lruEntry.key
                Log.d("RLC", "[Pool] ephemeral cap reached — evicting LRU ephemeral $evictUrl")
                ephemeralRelays.remove(evictUrl)?.disconnect()
                ephemeralLastUsed.remove(evictUrl)
                relayIndex.remove(evictUrl)
                cancelRelayJobs(evictUrl)
                activeSubscriptions.remove(evictUrl)
                subscriptionTracker.untrackRelay(evictUrl)
                updateConnectedCount()
            } else {
                Log.d("RLC", "[Pool] sendToRelayOrEphemeral($url) SKIPPED — ephemeral cap ($MAX_EPHEMERAL) reached")
                return false
            }
        }

        // Create ephemeral relay if needed — computeIfAbsent is atomic on ConcurrentHashMap
        var isNew = false
        val ephemeral = ephemeralRelays.computeIfAbsent(url) {
            isNew = true
            val relay = Relay(RelayConfig(url, read = true, write = write), client, scope)
            relay.autoReconnect = autoReconnect
            wireByteTracking(relay)
            relayIndex[url] = relay
            collectMessages(relay)
            relay
        }
        // Upgrade existing ephemeral to writable/reconnectable if requested
        if (!isNew && autoReconnect && !ephemeral.autoReconnect) {
            ephemeral.autoReconnect = true
        }
        val subId = extractSubId(message)
        if (subId != null) {
            if (!subscriptionTracker.hasCapacity(url, subId)) {
                if (isNew) ephemeral.connect()
                return false
            }
            subscriptionTracker.track(url, subId)
            trackSubscription(url, subId, message)
            logSubStart(subId, message)
        }
        ephemeralLastUsed[url] = System.currentTimeMillis()
        val sent = ephemeral.send(message, isWanted, mayUse)
        // Only now that it holds the message. Offline it can fail at once, and one that holds no event is let go.
        if (isNew) ephemeral.connect()
        if (subId != null) {
            Log.d("SUBLOG", "SEND sub=$subId relay=$url connected=${ephemeral.isConnected} sent=$sent frame=${message.take(400)}")
        }
        return sent || isNew
    }

    /**
     * Sends a request, and says whether [url] will get it: now, or once it connects.
     * [sendToRelayOrEphemeral] answers false for a relay another search is still connecting
     * to, though the request is queued, so counting with it can miss every relay.
     */
    fun askRelay(url: String, subId: String, filters: List<Filter>, skipBadCheck: Boolean = false): Boolean =
        sendToRelayOrEphemeral(url, ClientMessage.req(subId, filters), skipBadCheck = skipBadCheck) ||
            activeSubscriptions[url]?.containsKey(subId) == true

    private fun cooldownForFailure(httpCode: Int?): Long {
        return if (httpCode != null && httpCode in 400..499) COOLDOWN_REJECTED_MS else COOLDOWN_DOWN_MS
    }

    private fun collectRelayFailures(relay: Relay, parentJob: Job) {
        scope.launch(parentJob) {
            relay.failures.collect { failure ->
                val isEphemeral = ephemeralRelays.containsKey(relay.config.url)
                // Never mark ephemeral relays bad in the health tracker — they're user-initiated
                // (search, outbox routing) and already have an in-memory cooldown. Persisting them
                // as bad would silently block search and outbox queries across sessions.
                if (appIsActive && !isEphemeral) {
                    when {
                        failure.httpCode == 429 -> healthTracker?.onRateLimitHit(relay.config.url)
                        failure.httpCode != null && failure.httpCode in 500..599 ->
                            healthTracker?.onServerError(relay.config.url, failure.httpCode)
                    }
                }
                // Only apply cooldowns to ephemeral relays.
                // Persistent/DM relays just use the wait in Relay.reconnect(), from 3s up,
                // with no additional cooldown — avoids cascading delays on app resume.
                val refused = failure.httpCode != null && failure.httpCode in 400..499
                if (isEphemeral && !refused && relay.holdsEvents) {
                    // It tries again by itself, for as long as the event may be sent.
                    Log.d("RelayPool", "Failure on ephemeral ${relay.config.url} (http=${failure.httpCode}), will retry for an event")
                } else if (isEphemeral) {
                    val cooldownMs = cooldownForFailure(failure.httpCode)
                    val until = System.currentTimeMillis() + cooldownMs
                    relay.cooldownUntil = until
                    relayCooldowns[relay.config.url] = until
                    ephemeralRelays.remove(relay.config.url)
                    ephemeralLastUsed.remove(relay.config.url)
                    relayIndex.remove(relay.config.url)
                    forgetLogin(relay.config.url)
                    // It may have planned another try for an event, and nobody holds it any more.
                    relay.close()
                    Log.d("RelayPool", "Cooldown ${cooldownMs / 1000}s for ephemeral ${relay.config.url} (http=${failure.httpCode})")
                } else {
                    Log.d("RelayPool", "Failure on persistent relay ${relay.config.url} (http=${failure.httpCode}), will retry")
                }
            }
        }
    }

    /**
     * Re-send all tracked subscriptions for a relay after it reconnects.
     * This ensures data flows immediately instead of the relay sitting idle.
     */
    private fun resyncSubscriptions(relay: Relay) {
        val subs = activeSubscriptions[relay.config.url] ?: run {
            Log.d("RLC", "[Pool] resync ${relay.config.url}: no tracked subscriptions")
            return
        }
        // Snapshot to avoid ConcurrentModificationException — reconnectAll can clear
        // activeSubscriptions on a different thread while we iterate here.
        val snapshot = try { subs.entries.toList() } catch (e: Exception) {
            Log.w("RLC", "[Pool] resync ${relay.config.url}: snapshot failed (concurrent modification)")
            return
        }
        if (snapshot.isEmpty()) {
            Log.d("RLC", "[Pool] resync ${relay.config.url}: 0 subscriptions (empty map)")
            return
        }
        Log.d("RLC", "[Pool] resync ${relay.config.url}: sending ${snapshot.size} subs: ${snapshot.map { it.key }}")
        if (DiagnosticLogger.isEnabled) {
            DiagnosticLogger.log("RESYNC", "relay=${relay.config.url} subs=${snapshot.map { it.key }}")
        }
        for ((_, message) in snapshot) {
            relay.send(message)
        }
    }

    private fun isRateLimitMessage(message: String): Boolean {
        return message.contains("rate", ignoreCase = true) ||
            message.contains("throttle", ignoreCase = true) ||
            message.contains("slow down", ignoreCase = true) ||
            message.contains("too many", ignoreCase = true)
    }

    private fun isUnsupportedMessage(message: String): Boolean {
        return message.contains("unsupported", ignoreCase = true) ||
            message.contains("not supported", ignoreCase = true) ||
            message.contains("unknown message", ignoreCase = true)
    }

    /**
     * After a short pause, as when the member approved something in a signing app. Connections stay
     * open, with their logins and requests, and with what was sent on them just now. Each relay is
     * asked a small question, and only one that says nothing for [answerMs] is connected to again.
     * One that isn't connected is tried now. Call with [appIsActive] set to true.
     *
     * A temporary connection stays too while it's open, connecting, or has a message that wasn't
     * tried yet. One that was given up is let go unless it still holds an event, and signing out
     * ends all of them.
     */
    fun keepWorkingConnections(answerMs: Long = 5_000) {
        // Failures in the background shouldn't stop a relay from being tried.
        relayCooldowns.clear()
        for ((url, relay) in ephemeralRelays) {
            if (!relay.isIdle) continue
            ephemeralRelays.remove(url)
            relay.disconnect()
            relayIndex.remove(url)
            ephemeralLastUsed.remove(url)
            cancelRelayJobs(url)
            activeSubscriptions.remove(url)
            subscriptionTracker.untrackRelay(url)
        }
        for (relay in relays + dmRelays + groupRelays.values + ephemeralRelays.values) {
            val url = relay.config.url
            relay.resetBackoff()
            if (!relay.isConnected) {
                relay.connect()
                continue
            }
            healthTracker?.onRelayConnected(url)
            // Nothing is that old, so the answer is empty. Anyone may read what a room is.
            val kind = if (groupRelays.containsKey(url)) Nip29.KIND_GROUP_METADATA else 1
            scope.launch {
                relay.replaceUnlessAnswering(Filter(kinds = listOf(kind), until = 1, limit = 1), answerMs) {
                    forgetLogin(url)
                    subscriptionTracker.untrackRelay(url)
                }
                updateConnectedCount()
            }
        }
        updateConnectedCount()
    }

    /**
     * Temporary relays are let go, and made again when somebody needs them. Even one that says it's
     * connected may not be. One that still holds an event is connected to again for that.
     */
    private fun replaceTemporary() {
        for ((url, relay) in ephemeralRelays) {
            relay.reconnectEnabled = false  // Suppress onFailure errors from disconnect()
            relay.disconnect()
            activeSubscriptions.remove(url)
            subscriptionTracker.untrackRelay(url)
            if (relay.holdsEvents) {
                forgetLogin(url)
                relay.resetBackoff()
                relay.connect()
                relay.reconnectEnabled = true
            } else {
                ephemeralRelays.remove(url)
                ephemeralLastUsed.remove(url)
                relayIndex.remove(url)
                cancelRelayJobs(url)
            }
        }
    }

    fun reconnectAll(): Int {
        Log.d("RLC", "[Pool] reconnectAll() START — persistent=${relays.size} dm=${dmRelays.size} ephemeral=${ephemeralRelays.size} activeSubs=${activeSubscriptions.size}")
        reconnectGeneration++
        isReconnecting = true
        // Clear all cooldowns — background failures shouldn't block reconnection
        relayCooldowns.clear()
        // Only keep long-lived subscriptions that won't be re-established by onReconnected.
        // Feed, engagement, loadmore, etc. are transient and will be resent fresh.
        val keepPrefixes = listOf("dms", "notif", "grp-")
        for (relayMap in activeSubscriptions.values) {
            relayMap.keys.retainAll { subId -> keepPrefixes.any { subId.startsWith(it) } }
        }
        // Always tear down and reconnect — we cannot trust isConnected after
        // an OS sleep; the socket may be dead even though the flag says true.
        for (relay in relays) {
            relay.resetBackoff()
            relay.disconnect()
            forgetLogin(relay.config.url)
            subscriptionTracker.untrackRelay(relay.config.url)
            relay.connect()
            relay.reconnectEnabled = true
        }
        for (relay in dmRelays) {
            relay.resetBackoff()
            relay.disconnect()
            forgetLogin(relay.config.url)
            subscriptionTracker.untrackRelay(relay.config.url)
            relay.connect()
            relay.reconnectEnabled = true
        }
        for (relay in groupRelays.values) {
            relay.resetBackoff()
            relay.disconnect()
            forgetLogin(relay.config.url)
            subscriptionTracker.untrackRelay(relay.config.url)
            relay.connect()
            relay.reconnectEnabled = true
        }
        replaceTemporary()
        isReconnecting = false
        val total = relays.size + dmRelays.size
        Log.d("RLC", "[Pool] reconnectAll() END — reconnected $total relays, activeSubs remaining=${activeSubscriptions.size}")
        if (DiagnosticLogger.isEnabled) {
            val retainedSubs = activeSubscriptions.values.flatMap { it.keys }.distinct()
            DiagnosticLogger.log("RECONNECT", "reconnectAll completed — $total relays, retainedSubs=$retainedSubs")
        }
        updateConnectedCount()
        _reconnects.value = reconnectGeneration
        return total
    }

    /**
     * Force-reconnects ALL relays by tearing down every WebSocket (even "connected" ones)
     * and rebuilding from scratch. Use this after a long background pause where server-side
     * subscriptions have been silently dropped.
     */
    fun forceReconnectAll() {
        Log.d("RLC", "[Pool] forceReconnectAll() START — persistent=${relays.size} dm=${dmRelays.size} ephemeral=${ephemeralRelays.size}")
        reconnectGeneration++
        isReconnecting = true
        // Server-side subscriptions are dead — clear tracker so fresh REQs are sent
        subscriptionTracker.clear()
        activeSubscriptions.clear()
        // Clear all cooldowns — background failures shouldn't block reconnection
        relayCooldowns.clear()
        // Tear down and reconnect persistent relays
        for (relay in relays) {
            relay.resetBackoff()
            relay.reconnectEnabled = false  // Suppress onFailure errors from disconnect()
            relay.disconnect()
            forgetLogin(relay.config.url)
            relay.connect()
            relay.reconnectEnabled = true
        }
        // Tear down and reconnect DM relays
        for (relay in dmRelays) {
            relay.resetBackoff()
            relay.reconnectEnabled = false  // Suppress onFailure errors from disconnect()
            relay.disconnect()
            forgetLogin(relay.config.url)
            relay.connect()
            relay.reconnectEnabled = true
        }
        // Tear down and reconnect group chat relays
        for (relay in groupRelays.values) {
            relay.resetBackoff()
            relay.reconnectEnabled = false  // Suppress onFailure errors from disconnect()
            relay.disconnect()
            forgetLogin(relay.config.url)
            relay.connect()
            relay.reconnectEnabled = true
        }
        replaceTemporary()
        isReconnecting = false
        Log.d("RLC", "[Pool] forceReconnectAll() END — all subs/trackers cleared")
        if (DiagnosticLogger.isEnabled) {
            DiagnosticLogger.log("RECONNECT", "forceReconnectAll completed — all subs cleared")
        }
        updateConnectedCount()
        _reconnects.value = reconnectGeneration
    }

    /**
     * Suspends until at least [minCount] relays are connected, or [timeoutMs] elapses.
     * Returns the connected count at the time of resolution.
     */
    suspend fun awaitAnyConnected(minCount: Int = 1, timeoutMs: Long = 10_000): Int {
        val current = _connectedCount.value
        if (current >= minCount) {
            Log.d("RLC", "[Pool] awaitAnyConnected($minCount) — already at $current, returning immediately")
            return current
        }
        Log.d("RLC", "[Pool] awaitAnyConnected($minCount) — currently $current, waiting up to ${timeoutMs}ms...")
        withTimeoutOrNull(timeoutMs) {
            _connectedCount.first { it >= minCount }
        }
        val result = _connectedCount.value
        Log.d("RLC", "[Pool] awaitAnyConnected($minCount) — resolved with $result")
        return result
    }

    fun closeOnAllRelays(subscriptionId: String) {
        Log.d("RLC", "[Pool] closeOnAllRelays($subscriptionId)")
        if (subscriptionId.startsWith("feed")) {
            Log.d("RLC", "[Pool] closing feed sub — total events=$feedEventCounter deduped=$feedEventDedupCounter")
            feedEventCounter = 0
            feedEventDedupCounter = 0
        }
        subscriptionTracker.untrackAll(subscriptionId)
        for (relayMap in activeSubscriptions.values) {
            relayMap.remove(subscriptionId)
        }
        val msg = ClientMessage.close(subscriptionId)
        for (relay in relays) relay.send(msg)
        for (relay in dmRelays) relay.send(msg)
        for (relay in groupRelays.values) relay.send(msg)
        for (relay in ephemeralRelays.values) relay.send(msg)
    }

    /** Like [closeOnAllRelays], but the relays in [keep] can still answer. */
    fun closeExceptOn(subscriptionId: String, keep: Set<String>) {
        val msg = ClientMessage.close(subscriptionId)
        for ((url, subs) in activeSubscriptions) {
            if (url in keep || subs.remove(subscriptionId) == null) continue
            subscriptionTracker.untrack(url, subscriptionId)
            relayIndex[url]?.send(msg)
        }
    }

    fun cleanupEphemeralRelays() {
        val now = System.currentTimeMillis()
        val stale = ephemeralLastUsed.filter { now - it.value > 5 * 60 * 1000 }.keys
        for (url in stale) {
            ephemeralRelays.remove(url)?.disconnect()
            ephemeralLastUsed.remove(url)
            relayIndex.remove(url)
            cancelRelayJobs(url)
            activeSubscriptions.remove(url)
            subscriptionTracker.untrackRelay(url)
        }
        // Clear expired cooldowns
        val expiredCooldowns = relayCooldowns.filter { now >= it.value }.keys
        for (url in expiredCooldowns) {
            relayCooldowns.remove(url)
        }
    }

    /**
     * Pre-connect an ephemeral relay without sending a message. Use this to start
     * the WebSocket connection early so it's ready when the first REQ arrives.
     */
    fun preConnectEphemeral(url: String) {
        if (url in blockedUrls) return
        if (!RelayConfig.isValidUrl(url)) return
        if (ephemeralRelays.containsKey(url)) return
        if (ephemeralRelays.size >= MAX_EPHEMERAL) return
        val relay = Relay(RelayConfig(url, read = true, write = false), client, scope)
        relay.autoReconnect = false
        wireByteTracking(relay)
        relayIndex[url] = relay
        collectMessages(relay)
        ephemeralRelays[url] = relay
        ephemeralLastUsed[url] = System.currentTimeMillis()
        relay.connect()
        Log.d("RLC", "[Pool] preConnectEphemeral($url)")
    }

    fun disconnectRelay(url: String) {
        relayIndex.remove(url)?.disconnect()
        relays.removeAll { it.config.url == url }
        dmRelays.removeAll { it.config.url == url }
        ephemeralRelays.remove(url)
        ephemeralLastUsed.remove(url)
        subscriptionTracker.untrackRelay(url)
        cancelRelayJobs(url)
        updateConnectedCount()
    }

    fun getRelayUrls(): List<String> = relays.map { it.config.url }

    fun getDmRelayUrls(): List<String> = dmRelays.map { it.config.url }

    fun getReadRelayUrls(): List<String> = relays.filter { it.config.read }.map { it.config.url }

    fun getWriteRelayUrls(): List<String> = relays.filter { it.config.write }.map { it.config.url }

    fun getEphemeralCount(): Int = ephemeralRelays.size

    fun getEphemeralRelayUrls(): List<String> = ephemeralRelays.keys.toList()

    fun getAllRelayUrls(): List<String> {
        val urls = mutableListOf<String>()
        urls.addAll(relays.map { it.config.url })
        urls.addAll(dmRelays.map { it.config.url })
        urls.addAll(ephemeralRelays.keys)
        return urls
    }

    fun isRelayConnected(url: String): Boolean = relayIndex[url]?.isConnected == true

    /** The open connection to [url], to tell whether it's still the same one later. */
    fun connectionTo(url: String): Any? = relayIndex[url]?.connection

    /** Like [sendOnce], but only on [connection], from [connectionTo], and never on the one after it. */
    fun sendOn(connection: Any, url: String, message: String): Boolean =
        url !in blockedUrls && relayIndex[url]?.sendOnce(message, on = connection) == true

    /**
     * Ensure the ephemeral read relay at [url] exists and its socket is open,
     * suspending up to [timeoutMs] for the handshake. Returns true once
     * connected, false on timeout (or if the relay couldn't be created — cap
     * reached, blocked, invalid url). Used to gate a one-shot REQ on a live
     * socket instead of racing a fixed EOSE timeout against a cold connect.
     */
    suspend fun awaitRelayConnected(url: String, timeoutMs: Long): Boolean {
        val existing = relayIndex[url]
        if (existing != null) {
            if (existing.isConnected) return true
            // A previously-used ephemeral that dropped (e.g. across a background)
            // has autoReconnect=false, so nothing re-establishes it on its own.
            // Kick a fresh connect; connect() no-ops if a handshake is already in
            // flight and respects the cooldown this pool set on the Relay.
            existing.connect()
            return existing.awaitConnected(timeoutMs)
        }
        connectEphemeralRelay(url)
        return relayIndex[url]?.awaitConnected(timeoutMs) ?: false
    }

    /** Ask the signer for a login to [url] again, unless it's logged in already. */
    fun askForLoginAgain(url: String) {
        if (!isAuthenticated(url)) relayIndex[url]?.repeatChallenge()
    }

    /** Clear cooldown for a specific relay so it can be retried immediately. */
    fun clearCooldown(url: String) {
        relayCooldowns.remove(url)
    }

    /** Returns remaining cooldown in seconds, or 0 if not on cooldown. */
    fun getRelayCooldownRemaining(url: String): Int {
        val until = relayCooldowns[url] ?: return 0
        val remaining = until - System.currentTimeMillis()
        return if (remaining > 0) (remaining / 1000).toInt() + 1 else 0
    }

    /**
     * Ask one relay one question over a connection of its own, also when the member blocked it.
     * Nothing else is sent: no login, and nothing the app asks elsewhere. Null when it didn't
     * finish answering. Events come as the relay sent them: check them before use.
     */
    suspend fun askOnce(url: String, filter: Filter, timeoutMs: Long): List<NostrEvent>? {
        if (!RelayConfig.isValidUrl(url)) return null
        val relay = Relay(RelayConfig(url, read = true, write = false, auth = false), client, scope)
        relay.autoReconnect = false
        val found = ArrayList<NostrEvent>()
        try {
            return withTimeoutOrNull(timeoutMs) {
                val finished = kotlinx.coroutines.CompletableDeferred<Boolean>()
                val listener = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    relay.messages.collect {
                        when (it) {
                            is RelayMessage.EventMsg -> if (it.subscriptionId == ASK_ONCE) found += it.event
                            is RelayMessage.Eose -> if (it.subscriptionId == ASK_ONCE) finished.complete(true)
                            is RelayMessage.Closed -> if (it.subscriptionId == ASK_ONCE) finished.complete(false)
                            else -> Unit
                        }
                    }
                }
                relay.connect()
                val answered = relay.awaitConnected(timeoutMs) &&
                    relay.send(ClientMessage.req(ASK_ONCE, filter)) && finished.await()
                listener.cancel()
                found.takeIf { answered }
            }
        } finally {
            relay.forceDisconnect()
        }
    }

    /** Disable auto-reconnect on ephemeral relays so they can be evicted naturally. */
    fun releaseEphemeralRelays(urls: List<String>) {
        for (url in urls) {
            ephemeralRelays[url]?.autoReconnect = false
        }
    }

    fun clearSeenEvents() {
        copies.clear()
    }

    fun disconnectAll() = synchronized(groupRelaysLock) {
        relays.forEach { it.close() }
        relays.clear()
        dmRelays.forEach { it.close() }
        dmRelays.clear()
        groupRelays.values.forEach { it.close() }
        groupRelays.clear()
        ephemeralRelays.values.forEach { it.close() }
        ephemeralRelays.clear()
        ephemeralLastUsed.clear()
        relayCooldowns.clear()
        relayIndex.clear()
        relayJobs.values.forEach { it.cancel() }
        relayJobs.clear()
        authenticatedRelays.clear()
        sentLogins.value = emptyMap()
        subscriptionTracker.clear()
        activeSubscriptions.clear()
        unsupportedCounts.clear()
        synchronized(connectedCountLock) { _connectedCount.value = 0 }
    }
}
