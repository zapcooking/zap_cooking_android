package cooking.zap.app.viewmodel

import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.relay.QueuedEvent
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.PostProgress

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
 * [progress] hears about each step, so the text is kept until a relay has it. [queued] follows the
 * message [send] sends.
 *
 * Scheduled posts and private replies never come through here: the composer returns on each
 * of those before this call.
 */
internal suspend fun sendSignedNote(
    event: NostrEvent,
    eventRepo: EventRepository?,
    send: () -> Int,
    reconnect: suspend () -> Int,
    progress: PostProgress? = null,
    queued: QueuedEvent? = null,
    trackPublish: (eventId: String, sentCount: Int) -> Unit,
): Int {
    var sentCount = 0
    try {
        progress?.sending(event)
        sentCount = send()
        // If no relays were reachable, try reconnecting write relays and retry once
        if (sentCount == 0 && reconnect() > 0) sentCount = send()
        // The relays kept it for when they connect. It must not go out once the member heard that it
        // wasn't published. One relay may just have connected and got it: then it was sent after all.
        if (sentCount == 0 && queued?.withdraw() == false) sentCount = 1
    } catch (e: Throwable) {
        // Also when the member stops it here.
        if (queued?.withdraw() == false) progress?.sent() else progress?.notSent()
        throw e
    } finally {
        queued?.done()
    }
    if (sentCount == 0) {
        progress?.notSent()
        return 0
    }
    progress?.sent()
    trackPublish(event.id, sentCount)
    // Insert into feed so the note appears immediately without waiting for relay echo
    eventRepo?.addEvent(event)
    eventRepo?.announcePublished(event)
    return sentCount
}
