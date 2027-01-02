package cooking.zap.app.relay

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip29
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/** What a relay said about a change to a room. */
sealed interface RoomAnswer {
    data object Accepted : RoomAnswer

    /** It said no, and [reason] is why. */
    data class Refused(val reason: String) : RoomAnswer

    /** It didn't answer in time. It may have made the change: see [RoomChanges.record]. */
    data object Unanswered : RoomAnswer

    /** It never got the change: no connection, or no login. */
    data object NotSent : RoomAnswer

    /** It never got the change: the member or their signing app didn't sign it. */
    data object NotSigned : RoomAnswer
}

/** The relay's own record of a room. No [event] means it told a logged-in member that it has none. */
class RoomRecord(val event: NostrEvent?)

/** Sends changes to a room, such as a new name or a removed member, and reads what the relay says. */
class RoomChanges(
    private val pool: RelayPool,
    private val connectMs: Long = 10_000,
    private val askMs: Long = 5_000,
    /** The member may have to allow the login first, here or in their signing app. */
    private val loginMs: Long = 30_000,
    private val answerMs: Long = 10_000,
    /** For a login the relay started by itself, see [send]. */
    private val startedLoginMs: Long = 5_000,
) {

    /**
     * Log in to the relay, send one change to [groupId], and wait for the answer.
     *
     * @param waitForLogin also give a login time that we didn't have to ask for. Some relays only say
     * that a room is closed when a request to join comes before it, even with a good invite code.
     * @param logins pass the same to [record] to find out how an unanswered change went.
     */
    suspend fun send(
        relayUrl: String,
        groupId: String,
        signer: NostrSigner,
        kind: Int,
        tags: List<List<String>> = emptyList(),
        waitForLogin: Boolean = false,
        logins: Logins = Logins(2),
    ): RoomAnswer {
        pool.ensureGroupRelay(relayUrl)
        var connection = logIn(relayUrl, groupId, signer.pubkeyHex, logins) ?: return RoomAnswer.NotSent
        if (waitForLogin) pool.awaitLoginAnswer(relayUrl, startedLoginMs)
        val event = try {
            signer.signEvent(kind = kind, content = "", tags = listOf(listOf("h", groupId)) + tags)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return RoomAnswer.NotSigned
        }
        var answer = publish(relayUrl, connection, event)
        // Signing can take as long as the member does, and the connection with the login can be gone by then.
        if (answer is RoomAnswer.NotSent) {
            connection = logIn(relayUrl, groupId, signer.pubkeyHex, logins) ?: return RoomAnswer.NotSent
            answer = publish(relayUrl, connection, event)
        }
        if (answer !is RoomAnswer.Refused || !wantsLogin(answer.reason)) return answer
        // It doesn't know the login this connection had, or never asked for one. Once more, no more than that.
        if (pool.isLoginAccepted(relayUrl)) pool.forgetLogin(relayUrl)
        connection = logIn(relayUrl, groupId, signer.pubkeyHex, logins, required = true) ?: return answer
        return publish(relayUrl, connection, event)
    }

    /**
     * The relay's record of [kind] for a room, asked by [me]. Null when the relay doesn't say. A relay
     * can keep a record from someone who isn't logged in, so "none" only counts with an accepted login.
     * The relay isn't asked when that could start a login more than [logins] allows.
     *
     * When the connection is replaced meanwhile, this asks again on the new one, a few times at most.
     */
    suspend fun record(
        relayUrl: String, groupId: String, kind: Int, me: String, logins: Logins = Logins(1),
    ): RoomRecord? {
        pool.ensureGroupRelay(relayUrl)
        repeat(RECORD_TRIES) {
            val before = connection(relayUrl) ?: return null
            if (logins.areUsed && !pool.isLoginAccepted(relayUrl)) return null
            val connection = logIn(relayUrl, groupId, me, logins) ?: before
            val loggedIn = pool.isLoginAccepted(relayUrl)
            // Otherwise it was replaced just now, and nothing was asked on it.
            if (pool.connectionTo(relayUrl) === connection) {
                // That may have been the last login, and nobody is logged in.
                if (logins.areUsed && !loggedIn) return null
                val said = ask(relayUrl, connection, listOf(Filter(kinds = listOf(kind), dTags = listOf(groupId))))
                if (said != null) return recordIn(said, relayUrl, groupId, kind, loggedIn)
                // No answer in time.
                if (pool.connectionTo(relayUrl) === connection) return null
                // Lost with the connection. This question may have started a login, and only logIn counts its own.
                if (!loggedIn) logins.use()
            }
            // Nobody is logged in on the next connection, and nobody may be asked to.
            if (logins.areUsed) return null
        }
        return null
    }

    private fun recordIn(said: Said, relayUrl: String, groupId: String, kind: Int, loggedIn: Boolean): RoomRecord? {
        if (said.refused != null) return null
        val newest = said.events
            .filter { it.kind == kind && listOf("d", groupId) == it.tags.firstOrNull { t -> t.firstOrNull() == "d" }?.take(2) }
            .filter { it.verifySignature() }
            .maxByOrNull { it.created_at }
        if (newest != null) return RoomRecord(newest)
        // Still logged in: otherwise another connection answered.
        return RoomRecord(null).takeIf { said.events.isEmpty() && loggedIn && pool.isLoginAccepted(relayUrl) }
    }

    /**
     * The connection on which the relay accepted a login or doesn't ask for one, null when there's none.
     *
     * Our relay only starts a login when it's asked for something private, so this asks. A public
     * room's messages aren't, one member's messages in every room are. Nothing is that old, so
     * the answer is empty.
     *
     * A login only counts for the connection that asked for it. When that one is replaced while the
     * member approves the login, this asks once more on the new one, if [logins] allows it.
     */
    private suspend fun logIn(
        relayUrl: String, groupId: String, me: String, logins: Logins, required: Boolean = false,
    ): Any? {
        while (true) {
            val connection = connection(relayUrl) ?: return null
            if (logInOnce(relayUrl, groupId, me, logins, connection, required)) return connection
            if (logins.areUsed || pool.connectionTo(relayUrl) === connection) return null
        }
    }

    /** The open connection, once there is one. */
    private suspend fun connection(relayUrl: String): Any? = withTimeoutOrNull(connectMs) {
        pool.awaitRelayConnected(relayUrl, connectMs)
        // Just after the last one was closed, the pool can still call that connected.
        var open = pool.connectionTo(relayUrl)
        while (open == null) {
            delay(20)
            open = pool.connectionTo(relayUrl)
        }
        open
    }

    /**
     * How many more times a login may be asked for. A change and finding out how it went get two
     * together, so the member is asked for at most one extra approval.
     */
    class Logins(left: Int = 2) {
        internal var left = left
            private set
        internal val areUsed get() = left <= 0

        /** One was asked for, or may have been. */
        internal fun use() {
            if (left > 0) left--
        }
    }

    private suspend fun logInOnce(
        relayUrl: String, groupId: String, me: String, logins: Logins, connection: Any, required: Boolean,
    ): Boolean {
        if (pool.isLoginAccepted(relayUrl)) return true
        // Asking can make the relay start a login, and the app answers that by itself.
        if (logins.areUsed) return false
        val old = Filter(kinds = listOf(Nip29.KIND_CHAT_MESSAGE), until = 1, limit = 1)
        val said = ask(relayUrl, connection, listOf(old.copy(hTags = listOf(groupId)), old.copy(authors = listOf(me))))
        if (pool.isLoginAccepted(relayUrl)) {
            // The relay asked for it as well, and that login was quicker than its answer to us.
            logins.use()
            return true
        }
        if (said == null && pool.connectionTo(relayUrl) !== connection) {
            // The answer was lost with the connection. The member may have been asked for a login already.
            logins.use()
            return false
        }
        // No answer in time, but a challenge: the relay can be waiting for the login before it answers.
        val waitsForLogin = said == null && pool.hasAskedForLogin(relayUrl)
        if (!required && !waitsForLogin && !wantsLogin(said?.refused.orEmpty())) return true
        logins.use()
        pool.askForLogin(relayUrl)
        return awaitLogin(relayUrl, connection)
    }

    /** Whether the login was accepted in time, on [connection]. Time in another app, such as the signing app, doesn't count. */
    private suspend fun awaitLogin(relayUrl: String, connection: Any): Boolean {
        var left = loginMs
        var away = MAX_AWAY_MS
        while (left > 0 && away > 0) {
            pool.awaitLoginAnswer(relayUrl, LOOK_MS)?.let { return it }
            if (pool.connectionTo(relayUrl) !== connection) return false
            if (pool.inBackground) away -= LOOK_MS else left -= LOOK_MS
        }
        return false
    }

    /** Send [event] on [connection], which has the login, and wait for the answer. [RoomAnswer.NotSent] when it's gone. */
    private suspend fun publish(relayUrl: String, connection: Any, event: NostrEvent): RoomAnswer = coroutineScope {
        val answer = CompletableDeferred<PublishResult>()
        // Listening before it's sent, or a quick answer is lost.
        val listening = launch(start = CoroutineStart.UNDISPATCHED) {
            answer.complete(pool.publishResults.first { it.eventId == event.id && it.relayUrl == relayUrl })
        }
        // Once. Sent again after a lost connection, it would come before the login, and a no to that
        // says nothing about the first time. The relay's record does.
        val sent = pool.sendOn(connection, relayUrl, ClientMessage.event(event))
        val result = if (sent) withTimeoutOrNull(answerMs) { answer.await() } else null
        listening.cancel()
        when {
            !sent -> RoomAnswer.NotSent
            result == null -> RoomAnswer.Unanswered
            result.accepted -> RoomAnswer.Accepted
            else -> RoomAnswer.Refused(result.message)
        }
    }

    private class Said(val events: List<NostrEvent>, val refused: String? = null)

    /**
     * Ask one thing on [connection] and wait until the relay finished or refused. Null when it does
     * neither in time, or as soon as the connection is gone.
     *
     * It's never asked again by itself: on the next connection it could start a login nobody counted.
     */
    private suspend fun ask(relayUrl: String, connection: Any, filters: List<Filter>): Said? {
        val id = "grp-ask-${asked.incrementAndGet()}"
        val answers = pool.watchSubscription(id)
        try {
            if (!pool.sendOn(connection, relayUrl, ClientMessage.req(id, filters))) return null
            return withTimeoutOrNull(askMs) {
                val events = ArrayList<NostrEvent>()
                var said: Said? = null
                while (said == null) {
                    // Looked up first: what it said before the connection was lost still counts.
                    val isOpen = pool.connectionTo(relayUrl) === connection
                    val answer = answers.tryReceive().getOrNull()
                    when {
                        answer == null -> if (isOpen) delay(ANSWER_LOOK_MS) else break
                        answer.relayUrl != relayUrl -> Unit
                        answer.refused -> said = Said(events, answer.reason)
                        answer.event != null -> events += answer.event
                        else -> said = Said(events)
                    }
                }
                said
            }
        } finally {
            pool.unwatchSubscription(id)
            if (pool.connectionTo(relayUrl) === connection) pool.closeOnRelay(relayUrl, id)
        }
    }

    companion object {
        private val asked = AtomicInteger()
        private const val LOOK_MS = 250L
        private const val ANSWER_LOOK_MS = 20L
        private const val RECORD_TRIES = 3
        /** The longest a login waits for a member who is in another app. */
        private const val MAX_AWAY_MS = 5 * 60_000L
    }
}
