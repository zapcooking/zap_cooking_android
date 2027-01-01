package cooking.zap.app.db

import cooking.zap.app.nostr.Nip17
import cooking.zap.app.nostr.NostrEvent

/**
 * Whether [event] may be in the phone's database: it's what its author signed. Private replies
 * and reactions ([Nip17.PRIVATE_POST_KINDS]) come inside a sealed message and have no signature of their own.
 * No relay can send them again, so they are always kept.
 */
internal fun isSound(event: NostrEvent): Boolean =
    if (event.sig.isEmpty()) event.kind in Nip17.PRIVATE_POST_KINDS else event.verifySignature()

/**
 * Whether [held] has no signature and is something else than [event], the genuine event with the
 * same id. An id belongs to one content, so [held] can't be a private reply or reaction then: those
 * have the content their id stands for.
 */
internal fun isReplacedBy(held: NostrEvent, event: NostrEvent): Boolean =
    held.sig.isEmpty() && held.id == event.id && held.copy(sig = event.sig) != event && event.verifySignature()

/** Whether [event] has the content its id stands for. Says nothing about who wrote it. */
internal fun hasOwnId(event: NostrEvent): Boolean =
    event.id == NostrEvent.computeId(event.pubkey, event.created_at, event.kind, event.tags, event.content)
