package cooking.zap.app.relay

import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class SubscriptionManager(private val relayPool: RelayPool) {

    /**
     * Await a specific EOSE signal by subscription ID. One-shot, no lingering collector.
     * Returns immediately if a reconnect has occurred since [generation] was captured.
     */
    suspend fun awaitEose(
        targetSubId: String,
        generation: Long = relayPool.reconnectGeneration
    ) {
        if (relayPool.reconnectGeneration != generation) return
        relayPool.eoseSignals.first {
            relayPool.reconnectGeneration != generation || it == targetSubId
        }
    }

    /**
     * Await EOSE with a timeout. Returns true if EOSE was received, false on timeout.
     * Returns false immediately if a reconnect has occurred since [generation] was captured.
     */
    suspend fun awaitEoseWithTimeout(
        targetSubId: String,
        timeoutMs: Long = 15_000,
        generation: Long = relayPool.reconnectGeneration
    ): Boolean {
        if (relayPool.reconnectGeneration != generation) return false
        return withTimeoutOrNull(timeoutMs) {
            relayPool.eoseSignals.first {
                relayPool.reconnectGeneration != generation || it == targetSubId
            }
            relayPool.reconnectGeneration == generation
        } ?: false
    }

    /**
     * Await count-based EOSE: wait until [expectedCount] EOSE signals arrive for [targetSubId],
     * or until [timeoutMs] elapses.
     * Returns the number of EOSE signals actually received.
     * Returns 0 immediately if a reconnect has occurred since [generation] was captured.
     */
    suspend fun awaitEoseCount(
        targetSubId: String,
        expectedCount: Int,
        timeoutMs: Long = 15_000,
        generation: Long = relayPool.reconnectGeneration
    ): Int {
        if (expectedCount <= 0) return 0
        if (relayPool.reconnectGeneration != generation) return 0
        var eoseCount = 0
        withTimeoutOrNull(timeoutMs) {
            relayPool.eoseSignals
                .filter { it == targetSubId }
                .takeWhile { relayPool.reconnectGeneration == generation }
                .take(expectedCount)
                .collect { eoseCount++ }
        }
        return eoseCount
    }

    /**
     * Wait until each relay in [relays] is done or has refused, until [settleMs] after the first
     * genuine event that [wanted] accepts, or until [timeoutMs] elapses, whichever comes first.
     * True if such an event came.
     *
     * [awaitEoseCount] can't tell relays apart, and a relay that was still connecting can get a
     * request twice and end it twice. Get [answers] from [RelayPool.watchSubscription] before
     * sending the request, and end it with [RelayPool.unwatchSubscription].
     *
     * @param isGenuine checks the signature of each event in [answers].
     * One that fails counts for nothing here. Never runs on the caller's thread.
     */
    suspend fun awaitEachDone(
        answers: ReceiveChannel<RelayPool.RelayAnswer>,
        relays: Set<String>,
        timeoutMs: Long,
        settleMs: Long,
        isGenuine: (NostrEvent) -> Boolean,
        wanted: (NostrEvent) -> Boolean,
    ): Boolean {
        val waiting = relays.toMutableSet()
        var foundAt: Long? = null
        withTimeoutOrNull(timeoutMs) {
            while (waiting.isNotEmpty()) {
                val since = foundAt
                val answer = if (since == null) {
                    answers.receive()
                } else {
                    val left = settleMs - (System.nanoTime() - since) / 1_000_000
                    withTimeoutOrNull(left) { answers.receive() } ?: break
                }
                val event = answer.event
                if (event == null) {
                    waiting -= answer.relayUrl
                } else if (foundAt == null && wanted(event) && withContext(Dispatchers.Default) { isGenuine(event) }) {
                    foundAt = System.nanoTime()
                }
            }
        }
        return foundAt != null
    }

    /**
     * Completes once any relay says it has sent everything for [subId]. Call it before
     * sending the request, and cancel it after. Not completed means no relay answered,
     * so finding nothing proves nothing.
     */
    fun watchAnswer(scope: CoroutineScope, subId: String): Deferred<Unit> =
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            relayPool.eoseSignals.first { it == subId }
            Unit
        }

    /**
     * Close a subscription on all relays (including ephemeral).
     */
    fun closeSubscription(subscriptionId: String) {
        relayPool.closeOnAllRelays(subscriptionId)
    }
}
