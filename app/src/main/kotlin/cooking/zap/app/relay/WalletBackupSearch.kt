package cooking.zap.app.relay

import android.util.Log
import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Filter
import cooking.zap.app.nostr.Nip78
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** [copies]: the genuine ones, each with its relay. [done] of the [asked] relays had nothing more to send. */
internal class WalletBackupAnswers(val copies: List<RelayEvent>, val done: Int, val asked: Int) {
    val events: List<NostrEvent> get() = copies.map { it.event }.distinct()
}

/** The newest backup of each of the account's wallets, newest first. [name] starts the subscription's. */
internal suspend fun findSparkBackups(relayPool: RelayPool, pubkeyHex: String, name: String): List<NostrEvent> {
    val answers = askForWalletBackups(
        relayPool, name, Nip78.backupFilter(pubkeyHex), timeoutMs = 10_000,
        // Most are done, and one was found or nearly all are.
        isEnough = { found, done, asked -> done >= mostOf(asked) && (found || done >= asked - 2) },
    ) { Nip78.isWalletBackup(it, pubkeyHex) }
    return Nip78.newestWalletBackups(answers.events, pubkeyHex)
}

/** The account's newest backup of a connected wallet, or null. */
internal suspend fun findNwcBackup(relayPool: RelayPool, pubkeyHex: String): NostrEvent? {
    val filter = Filter(kinds = listOf(Nip78.KIND), authors = listOf(pubkeyHex), dTags = listOf(Nip78.NWC_D_TAG))
    val answers = askForWalletBackups(relayPool, "nwc-restore", filter) { Nip78.isNwcBackup(it, pubkeyHex) }
    return Nip78.newestNwcBackup(answers.events, pubkeyHex)
}

/** The relays that have a backup of the wallet with this [mnemonic]. Another wallet's doesn't count. */
internal suspend fun findBackupsOfWallet(relayPool: RelayPool, pubkeyHex: String, mnemonic: String): WalletBackupAnswers {
    val dTag = Nip78.buildBackupDTag(Nip78.computeWalletId(mnemonic))
    // "relay-backup" is in SubscriptionTracker's priority list, so a repeated check is never dropped.
    return askForWalletBackups(relayPool, "relay-backup-status", Nip78.backupFilterForDTag(pubkeyHex, mnemonic)) {
        Nip78.isWalletBackup(it, pubkeyHex) && Nip78.extractDTag(it) == dTag && !Nip78.isDeletedBackup(it)
    }
}

/** Two thirds. */
private fun mostOf(asked: Int) = (asked * 2 + 2) / 3

/**
 * Asks relays for wallet backups, and returns the genuine ones that are [isWanted].
 *
 * Every copy is kept until it's checked here: a bad one never counts, never ends the search
 * ([isEnough]), and never keeps out a good one with the same id. Only wanted events are checked, and
 * not on the caller's thread.
 */
internal suspend fun askForWalletBackups(
    relayPool: RelayPool,
    name: String,
    filter: Filter,
    readRelaysOnly: Boolean = false,
    timeoutMs: Long = 8_000,
    isEnough: (found: Boolean, done: Int, asked: Int) -> Boolean = { _, done, asked -> done >= mostOf(asked) },
    isWanted: (NostrEvent) -> Boolean,
): WalletBackupAnswers = coroutineScope {
    val t0 = System.currentTimeMillis()
    val subId = "$name-$t0"
    val asked = if (readRelaysOnly) relayPool.getReadRelayUrls().size else relayPool.getRelayUrls().size
    val copies = mutableListOf<RelayEvent>()
    var done = 0
    val isGenuine = HashMap<NostrEvent, Boolean>()
    suspend fun genuine(): List<RelayEvent> {
        val arrived = copies.toList()
        for (event in arrived.map { it.event }.distinct()) {
            if (event !in isGenuine) isGenuine[event] = withContext(Dispatchers.Default) { event.verifySignature() }
        }
        return arrived.filter { isGenuine[it.event] == true }
    }

    val collectJob = launch {
        relayPool.relayEvents.collect { if (it.subscriptionId == subId && isWanted(it.event)) copies += it }
    }
    val eoseJob = launch {
        relayPool.eoseSignals.collect { if (it == subId) done++ }
    }
    try {
        yield() // both collectors listen before the request goes out
        val request = ClientMessage.req(subId, filter)
        if (readRelaysOnly) relayPool.sendToReadRelays(request) else relayPool.sendToAll(request)
        withTimeoutOrNull(timeoutMs) {
            while (done < asked) {
                delay(200)
                if (isEnough(genuine().isNotEmpty(), done, asked)) break
            }
        }
    } finally {
        // Also when a newer search replaces this one.
        collectJob.cancel()
        eoseJob.cancel()
        relayPool.closeOnAllRelays(subId)
    }
    val found = genuine()
    Log.d("WalletBackup", "$name: EOSE=$done/$asked copies=${copies.size} genuine=${found.size} (${System.currentTimeMillis() - t0}ms)")
    WalletBackupAnswers(found, done, asked)
}
