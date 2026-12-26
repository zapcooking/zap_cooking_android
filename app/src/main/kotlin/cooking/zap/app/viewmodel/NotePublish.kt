package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.PublishResult
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.EventRepository
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Send a signed public note and, only if a relay took it, record it: the last step of the
 * composer's immediate publish and of a PoW-mined note ([PowManager]). Returns the number of relays sent to; 0 means nothing was
 * sent and nothing was recorded.
 *
 * [send] is tried once; if no relay was reachable, [reconnect] is asked to bring the write
 * relays back and [send] is tried once more. On success the note goes into the feed (so it
 * appears without waiting for the relay echo) and is announced on
 * [EventRepository.publishedEvents].
 *
 * Scheduled posts and private replies never come through here: the composer returns on each
 * of those before this call.
 */
internal suspend fun sendSignedNote(
    event: NostrEvent,
    eventRepo: EventRepository?,
    send: () -> Int,
    reconnect: suspend () -> Int,
    trackPublish: (eventId: String, sentCount: Int) -> Unit,
): Int {
    var sentCount = send()
    // If no relays were reachable, try reconnecting write relays and retry once
    if (sentCount == 0 && reconnect() > 0) sentCount = send()
    if (sentCount == 0) return 0
    trackPublish(event.id, sentCount)
    // Insert into feed so the note appears immediately without waiting for relay echo
    eventRepo?.addEvent(event)
    eventRepo?.announcePublished(event)
    return sentCount
}

/**
 * Sends [event] to [urls] and to no other relay, and returns how many took it. They may have to
 * connect first, and the Pantry wants a login, so this waits for their answers.
 */
internal suspend fun sendOnlyTo(
    relayPool: RelayPool,
    urls: List<String>,
    event: NostrEvent,
    timeoutMs: Long = 15_000,
): Int = coroutineScope {
    // A relay's answer, or null once it has a login.
    val answers = Channel<Pair<String, PublishResult?>>(Channel.UNLIMITED)
    // Undispatched, so both are listening before anything is sent.
    val listeners = listOf(
        launch(start = CoroutineStart.UNDISPATCHED) {
            relayPool.publishResults.collect { if (it.eventId == event.id) answers.trySend(it.relayUrl to it) }
        },
        launch(start = CoroutineStart.UNDISPATCHED) {
            relayPool.authCompleted.collect { answers.trySend(it to null) }
        },
    )
    val message = ClientMessage.event(event)
    val waiting = urls.associateBy(RelayConfig::normalizeForCompare).toMutableMap()
    var accepted = 0
    if (RelayConfig.normalizeForCompare(RelayConfig.MEMBERS_RELAY) in waiting) {
        relayPool.autoApproveRelayAuth(RelayConfig.MEMBERS_RELAY)
        relayPool.ensureGroupRelay(RelayConfig.MEMBERS_RELAY)
    }
    waiting.values.removeAll { !relayPool.sendToRelayOrEphemeral(it, message, skipBadCheck = true) }
    withTimeoutOrNull(timeoutMs) {
        while (waiting.isNotEmpty()) {
            val (from, answer) = answers.receive()
            val key = RelayConfig.normalizeForCompare(from)
            val url = waiting[key] ?: continue
            when {
                answer == null -> relayPool.sendToRelayOrEphemeral(url, message, skipBadCheck = true)
                answer.accepted -> {
                    accepted++
                    waiting.remove(key)
                }
                // It is sent again after the login.
                !answer.message.startsWith("auth-required") -> waiting.remove(key)
            }
        }
    }
    listeners.forEach { it.cancel() }
    accepted
}
