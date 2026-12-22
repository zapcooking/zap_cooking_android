package cooking.zap.app.viewmodel

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip51
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.repo.KeyRepository
import cooking.zap.app.repo.RelayListRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** An older inbox list must not replace a newer one the phone has seen, also after a restart. */
class InboxListRouterTest {
    private val keys = Keys.generate()
    private val me = LocalSigner(keys.privkey, keys.pubkey)
    private val files = HashMap<String, SharedPreferences>()
    private fun file(name: String) = files.getOrPut(name) { FakeSharedPreferences() }
    private val relays = FakeRelays()

    /** The parts of the router that inbox lists use, as the app has them after a start. */
    private inner class Phone {
        val lists = RelayListRepository(object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int) = file(name)
        } as Context)
        val keyRepo = KeyRepository(file("keys")) { file(it) }
        val router: EventRouter = run {
            val type = Class.forName("sun.misc.Unsafe")
            val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
            type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, EventRouter::class.java) as EventRouter
        }.apply {
            set("relayPool", relays.pool)
            set("relayListRepo", lists)
            set("keyRepo", keyRepo)
            set("selfDataTimestamps", ConcurrentHashMap<String, Long>())
            set("getUserPubkey", { me.pubkeyHex })
        }

        private fun EventRouter.set(name: String, value: Any) =
            EventRouter::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    @After fun tearDown() = relays.close()

    private fun list(vararg urls: String, at: Long) = runBlocking {
        me.signEvent(Nip51.KIND_DM_RELAYS, "", urls.map { listOf("relay", it) }, at)
    }

    @Test fun `an older list doesn't replace a newer one, before or after a restart`() {
        val newer = listOf("wss://a.example.com", "wss://b.example.com")
        var phone = Phone()
        phone.router.useInboxList(list(*newer.toTypedArray(), at = 200))
        repeat(2) {
            phone.router.useInboxList(list("wss://a.example.com", at = 100))
            assertEquals(newer, phone.keyRepo.getDmRelays())
            assertEquals(newer, relays.pool.getDmRelayUrls())
            assertEquals(newer, phone.lists.getDmRelays(me.pubkeyHex))
            phone = Phone()
        }
        phone.router.useInboxList(list("wss://c.example.com", at = 300))
        assertEquals(listOf("wss://c.example.com"), phone.keyRepo.getDmRelays())
    }
}
