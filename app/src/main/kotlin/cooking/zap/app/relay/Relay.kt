package cooking.zap.app.relay

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.RelayMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Whether a relay refused something only because nobody is logged in. */
internal fun wantsLogin(reason: String) =
    reason.startsWith("auth-required", ignoreCase = true) || reason.contains("requires authentication", ignoreCase = true)

data class RelayFailure(val relayUrl: String, val httpCode: Int?, val message: String)

class Relay(
    val config: RelayConfig,
    private val client: OkHttpClient,
    private val scope: CoroutineScope? = null,
    private val reconnectWait: ReconnectWait = ReconnectWait(),
    private val openWithinMs: Long = OPEN_WITHIN_MS,
) {
    @Volatile private var webSocket: WebSocket? = null
    private val connectLock = Any()
    /** Whether [connect] was the last thing asked for, and not [disconnect]. */
    @Volatile private var wanted = false
    @Volatile var isConnected = false
        private set
    /** Set by [close], and then for good. */
    @Volatile private var closed = false
    var autoReconnect = true
    /** Set to false when app is backgrounded to suppress reconnect attempts. */
    @Volatile var reconnectEnabled = true
    @Volatile var cooldownUntil: Long = 0L

    companion object {
        /** How long a connection gets to open. The client itself never stops waiting for a relay's first answer. */
        private const val OPEN_WITHIN_MS = 15_000L

        /** Names a question of [replaceUnlessAnswering]. */
        private const val STILL_THERE = "still-there-"
        private val questions = AtomicLong()
        /** How long a login a relay wants may be about our question: while it's open, and just after its answer. */
        private const val QUESTION_OPEN_MS = 10_000L
        private const val QUESTION_ANSWERED_MS = 1_000L

        /** Shared scheduler for non-blocking reconnect delays (avoids blocking OkHttp dispatcher threads). */
        private val reconnectScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "relay-reconnect").apply { isDaemon = true }
        }

        /** OkHttpClient.newWebSocket() can block on the shared TaskRunner lock for several
         *  seconds under contention — running it on the main thread causes ANRs. Dispatch
         *  connect() through this pool so callers (UI handlers, RelayPool.sendToRelayOrEphemeral)
         *  never wait on it. Sized to allow a few parallel connects without unbounded thread growth. */
        private val connectExecutor = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "relay-connect").apply { isDaemon = true }
        }

        fun createClient(): OkHttpClient = HttpClientFactory.createRelayClient()
    }

    /**
     * Held to choose between sending and queueing, and to change what that choice depends on.
     * Without it a message could join the queue just after the queue was sent, and wait there
     * until the next connection. Taken after [connectLock] when both are needed.
     */
    private val sendLock = Any()
    private val pendingMessages = ConcurrentLinkedQueue<String>()
    private val maxPendingMessages = 50

    private val _messages = MutableSharedFlow<RelayMessage>(extraBufferCapacity = 4096)
    val messages: SharedFlow<RelayMessage> = _messages

    private val _connectionState = MutableSharedFlow<Boolean>(replay = 1, extraBufferCapacity = 4)
    val connectionState: SharedFlow<Boolean> = _connectionState

    private val _connectionErrors = MutableSharedFlow<ConsoleLogEntry>(extraBufferCapacity = 16)
    val connectionErrors: SharedFlow<ConsoleLogEntry> = _connectionErrors

    private val _failures = MutableSharedFlow<RelayFailure>(extraBufferCapacity = 16)
    val failures: SharedFlow<RelayFailure> = _failures

    private val _authChallenges = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val authChallenges: SharedFlow<String> = _authChallenges
    @Volatile var lastChallenge: String? = null
        private set

    /** Held to decide whether a challenge is passed on. */
    private val challengeLock = Any()
    /** Our questions, and until when a new challenge may be about them. */
    private val openQuestions = HashMap<String, Long>()
    /** [lastChallenge] came with our own question, so nobody was asked to log in for it. */
    private var challengeIsQuiet = false
    /** Something the app wants was refused for lack of a login, on this connection. */
    private var loginIsNeeded = false
    /** How often [lastChallenge] was passed on without a [loginDone] yet. */
    private var openLogins = 0

    /** Counts what the relay sent on the connection it has now. */
    private val heard = MutableStateFlow(0L)

    /** The connection that is open, to tell whether it's still the same one later. */
    val connection: Any? get() = webSocket.takeIf { isConnected }

    /** The last connection failed, was given up or was lost, and nothing new was sent or asked for since. */
    @Volatile private var givenUp = false

    /** Events to send again if this connection is lost before the relay answers. Null for connections that shouldn't. */
    internal var unanswered: UnansweredEvents? = null

    /** Whether an event waits for a connection, or for an answer that a lost connection can't bring any more. */
    val holdsEvents: Boolean get() = unanswered?.any() == true

    /** Not connected, not connecting, and no message waits for a connection that wasn't tried yet. */
    val isIdle: Boolean get() = webSocket == null && !holdsEvents && (givenUp || pendingMessages.isEmpty())

    /** Optional hooks for byte-level tracking (set by RelayPool). */
    var onBytesReceived: ((url: String, size: Int) -> Unit)? = null
    var onBytesSent: ((url: String, size: Int) -> Unit)? = null
    /** A message waits for a connection, and one that waited went out. */
    var onQueued: ((message: String) -> Unit)? = null
    var onQueuedSent: ((message: String) -> Unit)? = null
    /**
     * Whether an event that waited for this connection mustn't go out yet. It stays queued, until
     * someone sends the same one again or calls [sendHeld]. Called with a lock held, so it has to be quick.
     */
    var holdBack: ((message: String) -> Boolean)? = null
    /** An event is about to be sent or queued. */
    var onEvent: ((message: String) -> Unit)? = null
    /** A connection opened. Called with a lock held, so it has to be quick. */
    var onOpened: (() -> Unit)? = null
    /** An open connection is about to end. Called with a lock held, so it has to be quick. */
    var onLost: (() -> Unit)? = null

    /** Call with [sendLock] held. */
    private fun endConnection() {
        if (isConnected) onLost?.invoke()
        isConnected = false
    }

    fun connect() {
        // No lock here: connectLock is held while a socket is made, and callers can be on the main thread.
        wanted = true
        givenUp = false
        connectExecutor.execute { connectBlocking() }
    }

    private fun connectBlocking() {
        synchronized(connectLock) {
            if (!wanted || isConnected || webSocket != null) return

            // Check if we're in a cooldown period
            val now = System.currentTimeMillis()
            if (now < cooldownUntil) {
                Log.d("Relay", "Skipping connect to ${config.url} — cooled down for ${(cooldownUntil - now) / 1000}s more")
                return
            }

            val request = try {
                Request.Builder()
                    .url(config.url)
                    .header("User-Agent", "ZapCooking/1.0 (Android; Nostr)")
                    .build()
            } catch (e: IllegalArgumentException) {
                Log.w("Relay", "Invalid relay URL: ${config.url}")
                return
            }
            if (closed) return
            val socketId = System.nanoTime()
            Log.d("RLC", "[Relay] connect() creating ws#$socketId for ${config.url}")
            val ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    // This can run before newWebSocket() has returned. The lock waits for that.
                    val isCurrent = synchronized(connectLock) {
                        (this@Relay.webSocket === webSocket).also {
                            if (it) {
                                reconnectWait.opened()
                                synchronized(sendLock) {
                                    isConnected = true
                                    onOpened?.invoke()
                                    val held = unanswered?.given().orEmpty().filter { holdBack?.invoke(it) == true }
                                    pendingMessages.addAll(held - pendingMessages.toSet())
                                    unanswered?.again(except = held)?.forEach { webSocket.send(it) }
                                    drainPendingMessages(webSocket)
                                }
                            }
                        }
                    }
                    Log.d("RLC", "[Relay] ws#$socketId onOpen ${config.url} | isCurrent=$isCurrent")
                    if (isCurrent) _connectionState.tryEmit(true)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    onBytesReceived?.invoke(config.url, text.length)
                    if (this@Relay.webSocket === webSocket) heard.update { it + 1 }
                    val msg = RelayMessage.parse(text) ?: return
                    if (msg is RelayMessage.Auth) {
                        if (this@Relay.webSocket === webSocket && hearChallenge(msg.challenge)) passOn(msg.challenge)
                        return
                    }
                    if (isAboutQuestion(webSocket, msg)) return
                    if (msg is RelayMessage.Ok) unanswered?.answered(msg.eventId, msg.accepted, wantsLogin(msg.message))
                    if (saysLoginNeeded(msg)) needLogin()?.let(::passOn)
                    _messages.tryEmit(msg)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.e("RLC", "[Relay] ws#$socketId onFailure ${config.url}: ${t.javaClass.simpleName}: ${t.message} | httpCode=${response?.code}")
                    val message = t.message ?: t.javaClass.simpleName
                    connectionLost(webSocket, ConsoleLogType.CONN_FAILURE, message, response?.code)
                }

                /**
                 * The relay is closing the connection and sends nothing more. OkHttp calls
                 * [onClosed] only after we close our side too.
                 */
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    Log.d("RLC", "[Relay] ws#$socketId onClosing ${config.url} code=$code reason=$reason")
                    connectionLost(webSocket, ConsoleLogType.CONN_CLOSED, "Code $code: $reason")
                    synchronized(sendLock) { webSocket.close(1000, null) }
                }
            })
            webSocket = ws
            givenUp = false
            // Not on the scheduler's own thread: this can wait for a lock, and every relay shares that thread.
            reconnectScheduler.schedule(
                { connectExecutor.execute { giveUpUnlessOpen(ws) } }, openWithinMs, TimeUnit.MILLISECONDS,
            )
        }
    }

    /** Without this, a relay that takes the connection and then says nothing is never tried again. */
    private fun giveUpUnlessOpen(ws: WebSocket) {
        synchronized(connectLock) {
            if (webSocket !== ws || isConnected) return
            Log.d("RLC", "[Relay] ${config.url} didn't open within ${openWithinMs}ms")
            connectionLost(ws, ConsoleLogType.CONN_FAILURE, "No answer after ${openWithinMs / 1000}s")
            synchronized(sendLock) { ws.cancel() }
        }
    }

    /** [ws] failed or was closed by the relay. Does nothing if it was replaced or torn down already. */
    private fun connectionLost(ws: WebSocket, type: ConsoleLogType, message: String, httpCode: Int? = null) {
        synchronized(connectLock) {
            if (webSocket !== ws) return
            synchronized(sendLock) {
                givenUp = true
                endConnection()
                webSocket = null
            }
            forgetChallenge()
        }
        _connectionState.tryEmit(false)
        // Suppress error emissions during force reconnect, which would flood the console.
        if (reconnectEnabled) {
            _connectionErrors.tryEmit(ConsoleLogEntry(relayUrl = config.url, type = type, message = message))
            _failures.tryEmit(RelayFailure(config.url, httpCode, message))
        }
        reconnect()
    }

    /**
     * Sends [message] now, or queues it for when this relay connects and returns false.
     * A queued event also ends the wait before the next try: someone may have just posted it.
     *
     * @param mayUse whether it may go out on the open [connection]. Otherwise it's queued, and an
     * event stays there like one that was held back. Called with a lock held, so it has to be quick.
     * @param isWanted false when it's neither sent nor queued any more. Also called with the lock held.
     */
    fun send(message: String, isWanted: () -> Boolean = { true }, mayUse: (connection: Any) -> Boolean = { true }): Boolean {
        if (isEvent(message)) onEvent?.invoke(message)
        // All writes go through one lock: OkHttp's WebSocket writer is not thread-safe, and
        // cancel() must not run in the middle of one.
        val sent = synchronized(sendLock) {
            if (!isWanted()) return false
            val ws = webSocket
            if (ws == null || !isConnected || !mayUse(ws)) {
                queue(message)
                null
            } else {
                // One that was held back goes out now.
                if (isEvent(message)) pendingMessages.remove(message)
                ws.send(message).also { if (it) unanswered?.sent(message) }
            }
        }
        if (sent == null) {
            if (isEvent(message) && !isConnected) connectSooner()
            return false
        }
        onBytesSent?.invoke(config.url, message.length)
        return sent
    }

    /**
     * Sends [message] if this relay is connected. It never waits for a connection and isn't sent again
     * after a lost one: whoever sends it finds out in another way what came of it.
     *
     * @param on send it on this [connection] or not at all. Null is whichever is open.
     */
    fun sendOnce(message: String, on: Any? = null): Boolean {
        if (isEvent(message)) onEvent?.invoke(message)
        val sent = synchronized(sendLock) { webSocket?.takeIf { isConnected && (on == null || it === on) }?.send(message) == true }
        if (sent) onBytesSent?.invoke(config.url, message.length)
        return sent
    }

    /** Call with [sendLock] held. When the queue is full, an event takes the place of the oldest request or close. */
    private fun queue(message: String) {
        val isThere = isEvent(message) && message in pendingMessages
        if (!isThere && pendingMessages.size >= maxPendingMessages) {
            val oldest = if (isEvent(message)) pendingMessages.firstOrNull { !isEvent(it) } else null
            if (oldest == null) return
            pendingMessages.remove(oldest)
        }
        if (!isThere) pendingMessages.add(message)
        givenUp = false
        unanswered?.waits(message)
        onQueued?.invoke(message)
    }

    /** [message] may go out now, if it was held back here. Without a connection it keeps waiting for one. */
    fun sendHeld(message: String) {
        synchronized(sendLock) {
            val ws = webSocket.takeIf { isConnected } ?: return
            if (pendingMessages.remove(message) && ws.send(message)) {
                unanswered?.sent(message)
                onQueuedSent?.invoke(message)
            }
        }
    }

    private fun isEvent(message: String) = SentEvent.isEvent(message)

    /** Try now instead of after the wait. Leaves a relay alone that was let go or is cooling down. */
    private fun connectSooner() {
        if (!wanted || !(autoReconnect || holdsEvents) || !reconnectEnabled) return
        reconnectWait.reset()
        connectExecutor.execute { connectBlocking() }
    }

    /** Don't send [message] any more if it still waits. After this it can't be going out right now either. */
    fun withdraw(message: String) {
        synchronized(sendLock) {
            while (pendingMessages.remove(message)) Unit
            unanswered?.forget(message, onlyWaiting = true)
        }
    }

    /** Like [withdraw], and don't send [message] again either if this relay was given it already. */
    fun forget(message: String) {
        withdraw(message)
        unanswered?.forget(message, onlyWaiting = false)
    }

    /** The member deleted or replaced something with [newer]: don't send the older one any more. */
    internal fun forgetOlder(newer: SentEvent) {
        synchronized(sendLock) {
            unanswered?.dropReplacedBy(newer)
            // One can wait here longer than it's kept there.
            pendingMessages.removeAll { waiting -> SentEvent.of(waiting)?.let(newer::replaces) == true }
        }
    }

    /** The relay may not be given events any more. */
    fun forgetEvents() {
        synchronized(sendLock) {
            pendingMessages.removeAll { isEvent(it) }
            unanswered?.clear()
        }
    }

    /** The relay accepted a login. What it refused for lack of one, after a lost connection, goes out again. */
    fun sendAfterLogin() {
        synchronized(sendLock) {
            val ws = webSocket.takeIf { isConnected } ?: return
            unanswered?.afterLogin()?.forEach { ws.send(it) }
        }
    }

    fun clearPendingMessages() {
        pendingMessages.clear()
    }

    suspend fun awaitConnected(timeoutMs: Long = 10_000): Boolean {
        if (isConnected) return true
        return withTimeoutOrNull(timeoutMs) {
            connectionState.first { it }
            true
        } ?: false
    }

    /**
     * Ask for a login again on this connection. A relay repeats one challenge for as long as
     * it's connected, and a repeated one is ignored, so a declined login would stay declined.
     *
     * @param alsoQuiet also when the relay only asked because of our own question.
     */
    fun repeatChallenge(alsoQuiet: Boolean = true) {
        if (!isConnected) return
        val challenge = synchronized(challengeLock) {
            if (challengeIsQuiet && !alsoQuiet) return
            challengeIsQuiet = false
            lastChallenge
        }
        challenge?.let(::passOn)
    }

    private fun passOn(challenge: String) = synchronized(challengeLock) {
        if (_authChallenges.subscriptionCount.value > 0 && _authChallenges.tryEmit(challenge) && challenge == lastChallenge) openLogins++
    }

    /** Whoever was asked to log in for [challenge] did, or didn't want to. */
    fun loginDone(challenge: String) = synchronized(challengeLock) {
        if (challenge == lastChallenge && openLogins > 0) openLogins--
    }

    /** Somebody is being asked for a login on this connection right now. */
    val isLoginOpen: Boolean get() = synchronized(challengeLock) { openLogins > 0 }

    /** A challenge is for one connection. A login for it is no use on the next one. */
    private fun forgetChallenge() = synchronized(challengeLock) {
        lastChallenge = null
        openLogins = 0
        challengeIsQuiet = false
        loginIsNeeded = false
        openQuestions.clear()
    }

    /** Whether somebody should log in for [challenge]. Not when it's a repeated one, or about our own question. */
    private fun hearChallenge(challenge: String): Boolean = synchronized(challengeLock) {
        if (challenge == lastChallenge && !challengeIsQuiet) return false
        if (challenge != lastChallenge) openLogins = 0
        lastChallenge = challenge
        val now = System.nanoTime() / 1_000_000
        openQuestions.values.removeAll { it < now }
        challengeIsQuiet = openQuestions.isNotEmpty() && !loginIsNeeded
        !challengeIsQuiet
    }

    /** The app does need a login. Returns the challenge nobody was asked about yet. */
    private fun needLogin(): String? = synchronized(challengeLock) {
        loginIsNeeded = true
        if (!challengeIsQuiet) return null
        challengeIsQuiet = false
        lastChallenge
    }

    private fun saysLoginNeeded(msg: RelayMessage) = when (msg) {
        is RelayMessage.Closed -> msg.message.startsWith("auth-required", ignoreCase = true)
        is RelayMessage.Ok -> !msg.accepted && msg.message.startsWith("auth-required", ignoreCase = true)
        else -> false
    }

    /** Answers to our own question stay here: they say nothing to the rest of the app. */
    private fun isAboutQuestion(ws: WebSocket, msg: RelayMessage): Boolean {
        val id = when (msg) {
            is RelayMessage.EventMsg -> msg.subscriptionId
            is RelayMessage.Eose -> msg.subscriptionId
            is RelayMessage.Closed -> msg.subscriptionId
            else -> return false
        }
        if (!id.startsWith(STILL_THERE)) return false
        if (msg !is RelayMessage.EventMsg) synchronized(challengeLock) {
            openQuestions.computeIfPresent(id) { _, _ -> System.nanoTime() / 1_000_000 + QUESTION_ANSWERED_MS }
        }
        if (msg is RelayMessage.Eose) sendOn(ws, ClientMessage.close(id))
        return true
    }

    /** Sends [message] on [ws] or not at all: it's never queued for another connection. */
    private fun sendOn(ws: WebSocket, message: String): Boolean =
        synchronized(sendLock) { webSocket === ws && isConnected && ws.send(message) }

    /**
     * Keep this connection if the relay still answers on it, and connect again if it stays silent
     * for [timeoutMs]. Anything it sends counts, also that it wants a login. A connection can be
     * long gone while [isConnected] still says true.
     *
     * [question] never leads to a login. It should be one with an empty answer.
     *
     * @param onReplaced called when the old connection is closed, before the new one is asked for.
     */
    suspend fun replaceUnlessAnswering(question: Filter, timeoutMs: Long, onReplaced: () -> Unit) {
        val ws = webSocket.takeIf { isConnected } ?: return
        val before = heard.value
        val id = STILL_THERE + questions.incrementAndGet()
        synchronized(challengeLock) { openQuestions[id] = System.nanoTime() / 1_000_000 + QUESTION_OPEN_MS }
        sendOn(ws, ClientMessage.req(id, question))
        if (withTimeoutOrNull(timeoutMs) { heard.first { it != before } } != null) return
        synchronized(connectLock) {
            // Lost or replaced meanwhile, or the app is in the background: the next return asks again.
            if (webSocket !== ws || heard.value != before || !reconnectEnabled) return
            Log.d("RLC", "[Relay] ${config.url} said nothing for ${timeoutMs}ms, connecting again")
            disconnect()
            onReplaced()
            connect()
        }
    }

    /** Call with [sendLock] held. */
    private fun drainPendingMessages(ws: WebSocket) {
        var count = 0
        val held = ArrayList<String>()
        var msg = pendingMessages.poll()
        while (msg != null) {
            if (isEvent(msg) && holdBack?.invoke(msg) == true) {
                held += msg
            } else if (ws.send(msg)) {
                unanswered?.sent(msg)
                onQueuedSent?.invoke(msg)
            }
            count++
            msg = pendingMessages.poll()
        }
        pendingMessages.addAll(held)
        if (count > 0) {
            Log.d("RLC", "[Relay] drainPendingMessages(${config.url}): $count msgs drained")
        }
    }

    fun disconnect() {
        synchronized(connectLock) {
            val ws = webSocket
            val wasConnected = isConnected
            Log.d("RLC", "[Relay] disconnect() ${config.url} | wasConnected=$wasConnected hasSocket=${ws != null}")
            wanted = false
            synchronized(sendLock) {
                endConnection()
                webSocket = null
            }
            forgetChallenge()
            pendingReconnect?.cancel(false)
            pendingReconnect = null
            pendingReconnectJob?.cancel()
            pendingReconnectJob = null
            // Acquire sendLock before cancel() to ensure no in-flight send() or
            // drainPendingMessages() is using the WebSocket when we tear it down.
            // Without this, cancel() can null OkHttp's internal writer mid-send → NPE.
            if (ws != null) {
                synchronized(sendLock) { ws.cancel() }
            }
        }
    }

    /**
     * [forceDisconnect] for good. [connect] only queues, so one that was asked for just before would
     * otherwise still open a connection, and nobody would hold it any more.
     */
    fun close() {
        closed = true
        forceDisconnect()
        forgetEvents()
    }

    /** Immediate TCP teardown — no graceful close handshake. Use when replacing the
     *  OkHttpClient (e.g. Tor switch) to avoid duplicate connections from the server's
     *  perspective while the graceful close waits for server ACK. */
    fun forceDisconnect() {
        synchronized(connectLock) {
            val ws = webSocket
            wanted = false
            synchronized(sendLock) {
                endConnection()
                webSocket = null
            }
            forgetChallenge()
            pendingReconnect?.cancel(false)
            pendingReconnect = null
            pendingReconnectJob?.cancel()
            pendingReconnectJob = null
            if (ws != null) {
                synchronized(sendLock) { ws.cancel() }
            }
        }
    }

    /** Go back to the shortest wait. Call when the app returns, the network changes or the user reconnects. */
    fun resetBackoff() {
        cooldownUntil = 0L
        reconnectWait.reset()
    }

    @Volatile private var pendingReconnect: ScheduledFuture<*>? = null
    @Volatile private var pendingReconnectJob: Job? = null

    private fun reconnect() {
        synchronized(connectLock) { planReconnect() }
    }

    /** Call with [connectLock] held. */
    private fun planReconnect() {
        val holdsEvents = holdsEvents
        if (!(autoReconnect || holdsEvents) || !reconnectEnabled) return
        val waitMs = reconnectWait.next(eventQueued = holdsEvents || pendingMessages.any(::isEvent))
        val delayMs = maxOf(waitMs, cooldownUntil - System.currentTimeMillis())
        val tryAgain = Runnable { connectExecutor.execute { connectBlocking() } }
        if (scope != null) {
            pendingReconnectJob?.cancel()
            pendingReconnectJob = scope.launch {
                delay(delayMs)
                tryAgain.run()
            }
        } else {
            // Fallback for relays created without a scope — use scheduler instead of
            // blocking a thread from the shared OkHttp dispatcher pool
            pendingReconnect?.cancel(false)
            pendingReconnect = reconnectScheduler.schedule(tryAgain, delayMs, TimeUnit.MILLISECONDS)
        }
    }

}

/**
 * How long a relay waits before it connects again: [firstMs], then twice as long each time, up
 * to [maxMs]. Back to [firstMs] once a connection has stayed open for [steadyMs]. Never more
 * than [maxWithEventMs] while an event is queued, so it doesn't sit long once the relay is back.
 */
class ReconnectWait(
    private val firstMs: Long = 3_000L,
    private val maxMs: Long = 5 * 60_000L,
    private val steadyMs: Long = 60_000L,
    private val maxWithEventMs: Long = 30_000L,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var tries = 0
    private var openedAt: Long? = null

    @Synchronized
    fun opened() {
        openedAt = now()
    }

    @Synchronized
    fun reset() {
        tries = 0
    }

    /** The wait after a failed attempt or a lost connection. */
    @Synchronized
    fun next(eventQueued: Boolean = false): Long {
        if (openedAt?.let { now() - it >= steadyMs } == true) tries = 0
        openedAt = null
        val wait = (firstMs shl tries.coerceAtMost(20)).coerceAtMost(maxMs)
        tries++
        return if (eventQueued) wait.coerceAtMost(maxWithEventMs) else wait
    }
}
