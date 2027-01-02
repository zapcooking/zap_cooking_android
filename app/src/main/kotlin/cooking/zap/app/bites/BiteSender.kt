package cooking.zap.app.bites

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.PublishResult
import cooking.zap.app.relay.RelayPool
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Sends one signed event. */
fun interface BiteSender {
    /** Which of [confirm] took it. [also] are sent it too, but not waited for. */
    suspend fun send(event: NostrEvent, confirm: List<String>, also: List<String>): List<String>
}

class PoolBiteSender(
    private val pool: RelayPool,
    private val connectMs: Long = 6_000,
    private val answerMs: Long = 10_000,
) : BiteSender {
    override suspend fun send(event: NostrEvent, confirm: List<String>, also: List<String>): List<String> = coroutineScope {
        val message = ClientMessage.event(event)
        for (url in also) {
            pool.clearCooldown(url)
            pool.sendToRelayOrEphemeral(url, message, skipBadCheck = true, write = true)
        }
        confirm.map { url ->
            async { url.takeIf { withTimeoutOrNull(answerMs) { takes(url, event.id, message) } == true } }
        }.awaitAll().filterNotNull()
    }

    /**
     * What one relay says to it. After a lost connection the pool sends it again, but only for as long as
     * this waits. Later the cook may have been told that it failed, and nothing is posted without a tap.
     */
    suspend fun answer(event: NostrEvent, url: String): BitePost.Answer {
        val message = ClientMessage.event(event)
        val said = try {
            withTimeoutOrNull(answerMs) { ask(url, event.id, message) }
        } finally {
            pool.forget(url, message)
        }
        return when {
            said == null -> BitePost.Answer.Silent
            said.accepted -> BitePost.Answer.Took
            else -> BitePost.Answer.Refused(said.message)
        }
    }

    private suspend fun takes(url: String, id: String, message: String): Boolean = ask(url, id, message)?.accepted == true

    /** Null when it couldn't be sent. */
    private suspend fun ask(url: String, id: String, message: String): PublishResult? = coroutineScope {
        // Listening before it's sent, or a quick answer is missed.
        val answer = async(start = CoroutineStart.UNDISPATCHED) {
            // A no that only wants a login first isn't the answer yet: the pool sends it again.
            pool.publishResults.first { it.eventId == id && it.relayUrl == url && !it.sentAgain }
        }
        // The creator is waiting for this: try a relay that failed a moment ago as well.
        pool.clearCooldown(url)
        pool.pinEphemeral(url)
        try {
            val sent = pool.awaitRelayConnected(url, connectMs) &&
                pool.sendToRelayOrEphemeral(url, message, skipBadCheck = true, write = true)
            if (sent) answer.await() else null
        } finally {
            answer.cancel()
            pool.unpinEphemeral(url)
        }
    }
}
