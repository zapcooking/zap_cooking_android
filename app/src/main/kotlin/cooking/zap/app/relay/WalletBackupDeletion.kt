package cooking.zap.app.relay

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Nip78
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** [backups]: how many were found. [sent]: how many copies of their replacements went out. */
internal data class WalletBackupDeletion(val backups: Int, val sent: Int)

/**
 * Replaces each wallet backup on the account's relays with an empty record marked deleted.
 *
 * Grocery lists, meal plans and other apps' data are the same kind (30078), and relays can't
 * search by the start of a d tag. So the search finds all of them, and [Nip78.isWalletBackup]
 * picks the only ones this may touch.
 */
internal suspend fun deleteWalletBackups(relayPool: RelayPool, signer: NostrSigner): WalletBackupDeletion =
    coroutineScope {
        val t0 = System.currentTimeMillis()
        val subId = "delete-backup-$t0"
        val events = mutableMapOf<String, NostrEvent>()
        var eoseCount = 0
        val relayCount = relayPool.getReadRelayUrls().size
        val minEose = (relayCount * 2 + 2) / 3 // 2/3 majority
        val collectJob = launch {
            relayPool.relayEvents.collect { if (it.subscriptionId == subId) events.putIfAbsent(it.event.id, it.event) }
        }
        val eoseJob = launch {
            relayPool.eoseSignals.collect { if (it == subId) eoseCount++ }
        }
        try {
            yield() // ensure both collectors are subscribed before sending REQ
            relayPool.sendToReadRelays(ClientMessage.req(subId, Nip78.backupFilter(signer.pubkeyHex)))
            withTimeoutOrNull(8_000) {
                while (eoseCount < relayCount) {
                    delay(200)
                    if (eoseCount >= minEose) break
                }
            }
        } finally {
            collectJob.cancel()
            eoseJob.cancel()
            relayPool.closeOnAllRelays(subId)
        }

        val dTags = events.values
            .filter { Nip78.isWalletBackup(it) && !Nip78.isDeletedBackup(it) }
            .mapNotNull { Nip78.extractDTag(it) }
            .distinct()
        var sent = 0
        for (dTag in dTags) {
            val tombstone = withContext(Dispatchers.Default) { Nip78.createDeleteEventForDTag(signer, dTag) }
            sent += relayPool.sendToAllRelays(ClientMessage.event(tombstone))
        }
        Log.d("WalletBackup", "delete: EOSE=$eoseCount/$relayCount backups=${dTags.size} sent=$sent (total ${System.currentTimeMillis() - t0}ms)")
        WalletBackupDeletion(dTags.size, sent)
    }
