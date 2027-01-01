package cooking.zap.app.relay

import cooking.zap.app.nostr.ClientMessage
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip78
import cooking.zap.app.nostr.NostrEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The searches for wallet backups, through the real relay pool. The relays, accounts and wallets are made up. */
class WalletBackupSearchTest {
    private val relays = FakeRelays()
    private val me = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val words = List(11) { "abandon" }.joinToString(" ") + " about"
    private val sparkTag = Nip78.buildBackupDTag(Nip78.computeWalletId(words))

    @After
    fun down() = relays.close()

    private fun backup(dTag: String, text: String, at: Long) = runBlocking {
        me.signEvent(Nip78.KIND, me.nip44Encrypt(text, me.pubkeyHex), listOf(listOf("d", dTag)), at)
    }

    /** The same event, with a signature that isn't right. */
    private fun NostrEvent.broken() = copy(sig = sig.reversed())

    private val spark = backup(sparkTag, words, at = 100)
    private val nwc = backup(Nip78.NWC_D_TAG, "nostr+walletconnect://mine", at = 100)
    private val newerSpark = backup(sparkTag, "made up", at = 200).broken()
    private val newerNwc = backup(Nip78.NWC_D_TAG, "nostr+walletconnect://made-up", at = 200).broken()

    private fun connect(names: List<String> = listOf("one", "two", "three")) = runBlocking {
        relays.pool.updateRelays(names.map { RelayConfig("wss://$it.example", read = true, write = true) })
        withTimeout(10_000) { while (relays.pool.connectedCount.value < names.size) delay(20) }
    }

    private fun hold(vararg events: NostrEvent) = events.forEach { relays.events += "*" to it }

    /** Every relay sends these before what was asked for. */
    private fun sendFirst(vararg events: NostrEvent) {
        relays.sendsFirst = { subId ->
            events.map { """["EVENT","$subId",${Json.parseToJsonElement(ClientMessage.event(it)).jsonArray[1]}]""" }
        }
    }

    /** As both searches ask it. */
    private fun findSpark() = listOf("auto-check", "wallet-backup").map { name ->
        runBlocking { findSparkBackups(relays.pool, me.pubkeyHex, name) }
    }.distinct().single()

    private fun findNwc() = runBlocking { findNwcBackup(relays.pool, me.pubkeyHex) }

    private fun backedUpOn() = runBlocking { findBackupsOfWallet(relays.pool, me.pubkeyHex, words) }
        .copies.map { it.relayUrl }.toSet()

    private val allRelays = setOf("wss://one.example", "wss://two.example", "wss://three.example")

    @Test
    fun aNewerBrokenBackup_doesntHideTheRealOne() {
        hold(newerSpark, newerNwc, spark, nwc)
        connect()
        assertEquals(listOf(spark), findSpark())
        assertEquals(nwc, findNwc())
        assertEquals(allRelays, backedUpOn())
    }

    @Test
    fun aBrokenCopyWithTheSameId_doesntKeepOutTheRealOne() {
        sendFirst(spark.broken(), nwc.broken())
        hold(spark, nwc)
        connect()
        assertEquals(listOf(spark), findSpark())
        assertEquals(nwc, findNwc())
        assertEquals(allRelays, backedUpOn())
    }

    @Test
    fun onlyBrokenBackups_areNoBackup() {
        hold(newerSpark, newerNwc, spark.broken(), nwc.broken())
        connect()
        assertEquals(emptyList<NostrEvent>(), findSpark())
        assertNull(findNwc())
        assertEquals(emptySet<String>(), backedUpOn())
    }

    /** Six of nine relays are done at once, which is enough only when a backup was found. */
    @Test
    fun aBrokenBackup_doesntEndTheSearch() {
        val fast = List(6) { "fast$it" }
        fast.forEach { relays.events += "$it.example" to newerSpark }
        relays.events += "late.example" to spark
        relays.lateMs["late.example"] = 1_500
        listOf("silent1", "silent2").forEach { relays.modes["$it.example"] = FakeRelays.Mode.SILENT }
        connect(fast + listOf("late", "silent1", "silent2"))
        assertEquals(listOf(spark), findSpark())
    }

    @Test
    fun anotherWalletsBackup_isntThisWalletsBackup() {
        val another = backup("spark-wallet-backup:another", "made up", at = 200)
        sendFirst(another, nwc)
        connect()
        assertEquals(emptySet<String>(), backedUpOn())
        assertEquals("the search still finds it", listOf(another), findSpark())
    }

    @Test
    fun aDeletedBackup_isntABackup() {
        hold(runBlocking { Nip78.createDeleteEvent(me, words) })
        connect()
        assertEquals(emptySet<String>(), backedUpOn())
        assertEquals(emptyList<NostrEvent>(), findSpark())
    }
}
