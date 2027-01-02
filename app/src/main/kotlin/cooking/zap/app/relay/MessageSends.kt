package cooking.zap.app.relay

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.repo.WaitingMessage
import cooking.zap.app.repo.WaitingMessages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** The signed copy of a message for one person. A chat room has one copy, for the room. */
@Serializable
class MessageCopy(val person: String, val event: NostrEvent, val relays: List<String>) {
    @Transient internal val message = ClientMessage.event(event)
}

/** What the chat says under a message. A message without one needs no words: it was sent a moment ago, or accepted. */
sealed interface MessageState {
    data object Sending : MessageState

    /**
     * @param missing who it didn't reach.
     * @param people how many it was for.
     * @param retryUntil in milliseconds. After that it can't be sent again.
     */
    data class NotSent(val missing: List<String>, val people: Int, val retryUntil: Long) : MessageState {
        fun canRetry(now: Long = System.currentTimeMillis()) = now < retryUntil
    }
}

/**
 * Follows messages until a relay has them. Giving one to a relay isn't enough: it may only wait for
 * a connection. Each person needs a yes from one of their relays.
 *
 * Without that after [giveUpMs], or once all of them refused, the message is taken back from the relays that
 * still wait for a connection. From then on it only goes out when the member asks for it, as
 * the same signed event, so nobody gets it twice. A yes that comes late still counts.
 *
 * Only for the account in use: [clear] it with the account. What is in [kept] is shown again with
 * [restore], as not sent.
 */
class MessageSends internal constructor(
    private val pool: RelayPool,
    private val scope: CoroutineScope,
    internal var slowMs: Long = 2_000,
    internal var giveUpMs: Long = 30_000,
    internal var retryForMs: Long = 24 * 60 * 60_000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _states = MutableStateFlow<Map<String, MessageState>>(emptyMap())
    /** By the id given to [send]. */
    val states: StateFlow<Map<String, MessageState>> = _states

    /** Keeps messages on the phone until they arrive. The sender adds one here first, and it goes out once it's written. */
    @Volatile var kept: WaitingMessages? = null

    /** How many messages that the chat shows haven't reached everyone. */
    val unsent: Int get() = synchronized(lock) { messages.values.count { it.shown } }

    /** Until when a message that is sent now can be sent again. */
    fun retryUntil() = now() + retryForMs

    /** For sending something also when the member leaves the screen. */
    internal fun inBackground(block: suspend () -> Unit) = scope.launch(Dispatchers.Default) { block() }

    fun isFollowed(id: String) = synchronized(lock) { id in messages }

    private class Message(
        val id: String,
        var copies: List<MessageCopy>,
        val shown: Boolean,
        val retryUntil: Long,
        val relaysNow: (suspend (String) -> List<String>)?,
        val onAccepted: (url: String, first: Boolean) -> Unit,
        val onReached: (person: String) -> Unit = {},
        val onOver: () -> Unit = {},
    ) {
        val accepted = HashSet<String>()
        val missing get() = copies.filter { it.person !in accepted }
        var slow = false
        var ended = false
        var job: Job? = null
        /** Event id and relay, for this try. */
        val refused = HashSet<Pair<String, String>>()
        val wantsLogin = HashSet<Pair<String, String>>()
        val sentAfterLogin = HashSet<Pair<String, String>>()
    }

    // Everything below is used with this lock held.
    private val lock = Any()
    private val messages = HashMap<String, Message>()
    private val byEvent = HashMap<String, Message>()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { pool.publishResults.collect(::heard) }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { pool.authCompleted.collect(::loggedIn) }
    }

    /**
     * Sends [copies] and says under [id] how it goes.
     *
     * @param retryUntil see [retryUntil].
     * @param relaysNow looks up a person's relays once more before another try.
     * @param onAccepted for each yes, with [first] for the first one of all. It mustn't wait for anything.
     */
    fun send(
        id: String,
        copies: List<MessageCopy>,
        retryUntil: Long = retryUntil(),
        relaysNow: (suspend (String) -> List<String>)? = null,
        onAccepted: (url: String, first: Boolean) -> Unit = { _, _ -> },
    ) = synchronized(lock) {
        val message = follow(id, copies, shown = true, retryUntil, relaysNow, onAccepted)
        attempt(message, again = false)
    }

    /** One that waited in [kept] when the app was closed. It's only sent when the member asks for it. */
    fun restore(
        waiting: WaitingMessage,
        relaysNow: (suspend (String) -> List<String>)? = null,
        onAccepted: (url: String, first: Boolean) -> Unit,
    ) = synchronized(lock) {
        val message = follow(waiting.id, waiting.copies, shown = true, waiting.retryUntil, relaysNow, onAccepted)
        message.accepted += waiting.reached
        message.ended = true
        show(message)
    }

    /** Like [send] for something that its caller sends, and says something about, by itself. */
    fun follow(id: String, copy: MessageCopy, onAccepted: (url: String, first: Boolean) -> Unit) = synchronized(lock) {
        val message = follow(id, listOf(copy), shown = false, retryUntil(), null, onAccepted)
        message.job = scope.launch { endAfterWait(message) }
    }

    /**
     * Sends [copies] like [send], for a caller that says something about it by itself. To try again,
     * call this again with the copies that are missing.
     *
     * @param onReached for each person who has it, also late. It mustn't wait for anything.
     * @param onOver once everyone has it, or it isn't tried any more. The same goes for this.
     */
    fun deliver(id: String, copies: List<MessageCopy>, onReached: (person: String) -> Unit, onOver: () -> Unit) = synchronized(lock) {
        attempt(follow(Message(id, copies, shown = false, retryUntil(), null, { _, _ -> }, onReached, onOver)), again = false)
    }

    private fun follow(
        id: String, copies: List<MessageCopy>, shown: Boolean, retryUntil: Long,
        relaysNow: (suspend (String) -> List<String>)?, onAccepted: (String, Boolean) -> Unit,
    ) = follow(Message(id, copies, shown, retryUntil, relaysNow, onAccepted))

    private fun follow(message: Message) = message.also {
        messages[message.id] = message
        message.copies.forEach { byEvent[it.event.id] = message }
    }

    /** The member wants it to be sent again, to who doesn't have it. */
    fun retry(id: String) = synchronized(lock) {
        val message = messages[id]?.takeIf { it.ended && now() < it.retryUntil } ?: return@synchronized
        attempt(message, again = true)
    }

    /** The member deletes it, or it wasn't sent after all. */
    fun forget(id: String) = synchronized(lock) {
        val message = messages[id] ?: return@synchronized
        takeBack(message)
        drop(message)
        kept?.remove(id)
        Unit
    }

    /** A relay sent us this event, so it has it. */
    fun cameBack(eventId: String, url: String) = synchronized(lock) {
        byEvent[eventId]?.let { accepted(it, eventId, url) }
        Unit
    }

    /** Another account comes in, or nobody. */
    fun clear() = synchronized(lock) {
        messages.values.forEach { takeBack(it) }
        messages.clear()
        byEvent.clear()
        _states.value = emptyMap()
    }

    private fun attempt(message: Message, again: Boolean) {
        message.ended = false
        message.slow = false
        message.refused.clear()
        message.wantsLogin.clear()
        message.sentAfterLogin.clear()
        message.job?.cancel()
        message.job = scope.launch {
            launch {
                delay(slowMs)
                synchronized(lock) { if (!message.ended) { message.slow = true; show(message) } }
            }
            if (!again) kept?.written(message.id)
            val relaysNow = message.relaysNow
            if (again && relaysNow != null) {
                // Side by side: one lookup takes some seconds, and a group can be large.
                val found = synchronized(lock) { message.missing }
                    .map { async { it.person to relaysNow(it.person) } }.awaitAll().toMap()
                synchronized(lock) {
                    message.copies = message.copies.map { copy ->
                        val relays = found[copy.person].orEmpty()
                        if (relays.isEmpty()) copy else MessageCopy(copy.person, copy.event, relays)
                    }
                }
            }
            synchronized(lock) {
                // Accepted, deleted or another account in the meantime.
                if (messages[message.id] !== message || message.ended) return@launch
                for (copy in message.missing) for (url in copy.relays.distinct()) {
                    // The member asks for it now, so an earlier failure of this relay doesn't matter.
                    pool.clearCooldown(url)
                    pool.sendToRelayOrEphemeral(url, copy.message, skipBadCheck = true)
                }
                endIfHopeless(message)
            }
            endAfterWait(message)
        }
        show(message)
    }

    private suspend fun endAfterWait(message: Message) {
        delay(giveUpMs)
        val job = currentCoroutineContext()[Job]
        synchronized(lock) { if (message.job === job) end(message) }
    }

    private fun heard(result: PublishResult) = synchronized(lock) {
        val message = byEvent[result.eventId] ?: return@synchronized
        val (id, url) = result.eventId to result.relayUrl
        when {
            result.accepted -> accepted(message, id, url)
            result.sentAgain || message.ended -> Unit
            // It may take it once the member is logged in, and that can still be on its way.
            wantsLogin(result.message) && id to url !in message.sentAfterLogin -> {
                message.wantsLogin += id to url
                if (pool.isAuthenticated(url)) sendAfterLogin(message, url)
            }
            else -> {
                message.refused += id to url
                endIfHopeless(message)
            }
        }
    }

    private fun loggedIn(url: String) = synchronized(lock) {
        messages.values.forEach { if (!it.ended) sendAfterLogin(it, url) }
    }

    private fun sendAfterLogin(message: Message, url: String) {
        for (copy in message.missing) {
            val place = copy.event.id to url
            if (place in message.wantsLogin && message.sentAfterLogin.add(place)) {
                pool.sendToRelayOrEphemeral(url, copy.message, skipBadCheck = true)
            }
        }
    }

    private fun accepted(message: Message, eventId: String, url: String) {
        val copy = message.copies.first { it.event.id == eventId }
        val first = message.accepted.isEmpty()
        message.accepted += copy.person
        // Before it can be over.
        message.onReached(copy.person)
        if (message.missing.isEmpty()) drop(message)
        else if (!message.ended) endIfHopeless(message)
        show(message)
        message.onAccepted(url, first)
        if (message.missing.isEmpty()) message.onOver()
        if (message.missing.isEmpty()) kept?.remove(message.id) else kept?.reached(message.id, copy.person)
    }

    private fun endIfHopeless(message: Message) {
        val blocked = pool.getBlockedUrls()
        val hopeless = message.missing.all { copy ->
            copy.relays.all { url -> copy.event.id to url in message.refused || url in blocked || !RelayConfig.isValidUrl(url) }
        }
        if (hopeless) end(message)
    }

    private fun end(message: Message) {
        takeBack(message)
        message.ended = true
        show(message)
        message.onOver()
    }

    private fun takeBack(message: Message) {
        message.job?.cancel()
        message.missing.forEach { pool.takeBack(it.message) }
    }

    /** Nothing more to follow. Later answers from a person's other relays say nothing new. */
    private fun drop(message: Message) {
        message.job?.cancel()
        messages.remove(message.id)
        message.copies.forEach { byEvent.remove(it.event.id) }
        show(message)
    }

    private fun show(message: Message) {
        if (!message.shown) return
        val state = when {
            messages[message.id] !== message -> null
            message.ended -> MessageState.NotSent(message.missing.map { it.person }, message.copies.size, message.retryUntil)
            message.slow -> MessageState.Sending
            else -> null
        }
        _states.update { if (state == null) it - message.id else it + (message.id to state) }
    }
}
