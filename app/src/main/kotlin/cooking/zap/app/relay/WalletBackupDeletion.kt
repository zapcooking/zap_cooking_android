package cooking.zap.app.relay

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Nip78
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** [backups]: how many were found. [sent]: how many copies of their replacements went out. */
internal data class WalletBackupDeletion(val backups: Int, val sent: Int)

/**
 * Replaces each wallet backup on the account's relays with an empty record marked deleted.
 *
 * Grocery lists, meal plans and other apps' data are the same kind (30078), and relays can't
 * search by the start of a d tag. So the search finds all of them, and [Nip78.isWalletBackup]
 * picks the only ones this may touch.
 */
internal suspend fun deleteWalletBackups(relayPool: RelayPool, signer: NostrSigner): WalletBackupDeletion {
    val answers = askForWalletBackups(relayPool, "delete-backup", Nip78.backupFilter(signer.pubkeyHex), readRelaysOnly = true) {
        Nip78.isWalletBackup(it, signer.pubkeyHex) && !Nip78.isDeletedBackup(it)
    }
    val dTags = answers.events.mapNotNull { Nip78.extractDTag(it) }.distinct()
    var sent = 0
    for (dTag in dTags) {
        val tombstone = withContext(Dispatchers.Default) { Nip78.createDeleteEventForDTag(signer, dTag) }
        sent += relayPool.sendToAllRelays(ClientMessage.event(tombstone))
    }
    Log.d("WalletBackup", "delete: backups=${dTags.size} sent=$sent")
    return WalletBackupDeletion(dTags.size, sent)
}
