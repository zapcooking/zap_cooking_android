package cooking.zap.app.viewmodel

import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.BiteDeletion
import cooking.zap.app.bites.BiteRelays
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** The delete dialog, with made-up relays and accounts. */
@OptIn(ExperimentalCoroutinesApi::class)
class BiteDeleteViewModelTest {
    private val ana = Keys.generate()
    private val me = LocalSigner(ana.privkey, ana.pubkey)
    private val clip = NostrEvent.create(
        ana.privkey, ana.pubkey, 34236, "",
        listOf(listOf("d", "x"), listOf("imeta", "url https://v.example/x.mp4", "m video/mp4")), 1_700_000_000,
    )

    @Volatile private var account: String? = me.pubkeyHex
    @Volatile private var signer: NostrSigner? = me
    /** What the relays answer to each request. */
    @Volatile private var takes: suspend (List<String>) -> List<String> = { it }
    private val sent = CopyOnWriteArrayList<NostrEvent>()
    private val deleted = CopyOnWriteArrayList<NostrEvent>()
    private val vm = BiteDeleteViewModel()
    private val sources = BiteDeleteViewModel.Sources(
        deletion = BiteDeletion(
            BiteRelays { _, _, _ -> BiteRelays.Answer(emptyList()) },
            { event, confirm, _ -> sent += event; takes(confirm) },
        ),
        account = { account },
        signer = { signer },
        onDeleted = { deleted += it },
    )

    @Before fun up() = Dispatchers.setMain(Dispatchers.Default.limitedParallelism(1))
    @After fun down() {
        runBlocking { vm.viewModelScope.coroutineContext.job.cancelAndJoin() }
        Dispatchers.resetMain()
    }

    private suspend fun onMain(what: () -> Unit) = withContext(Dispatchers.Main) { what() }
    private suspend fun until(what: (BiteDeleteUi?) -> Boolean) = withTimeout(10_000) { vm.ui.first(what) }
    private suspend fun open() {
        onMain { vm.open(clip, emptyList(), sources) }
        until { it?.others != null }
    }

    @Test fun `cancelling sends nothing`() = runBlocking {
        open()
        onMain { vm.close() }
        onMain { vm.confirm() }
        assertNull(vm.ui.value)
        assertEquals(emptyList<NostrEvent>(), sent)
    }

    @Test fun `a double tap sends one request, and the dialog stays until it's confirmed`() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        takes = { answer.await(); it }
        val done = async(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { withTimeout(10_000) { vm.deleted.first() } }
        open()
        onMain { vm.confirm(); vm.confirm(); vm.close() }
        assertTrue(until { it?.deleting == true }!!.deleting)
        assertEquals("the clip stays until a relay has it", emptyList<NostrEvent>(), deleted)
        answer.complete(Unit)
        until { it == null }
        done.await()
        assertEquals(1, sent.size)
        assertEquals(sent, deleted)
    }

    @Test fun `with some relays missing, it says so`() = runBlocking {
        takes = { it.take(1) }
        open()
        onMain { vm.confirm() }
        until { it?.partly == true }
        assertEquals(1, deleted.size)
        onMain { vm.confirm() }
        assertEquals(1, sent.size)
    }

    @Test fun `unconfirmed keeps the clip, and trying again sends the same request`() = runBlocking {
        takes = { emptyList() }
        open()
        onMain { vm.confirm() }
        until { it?.problem == BiteDeleteUi.Problem.UNCONFIRMED }
        assertEquals(emptyList<NostrEvent>(), deleted)
        takes = { it }
        onMain { vm.confirm() }
        until { it == null }
        assertEquals(1, sent.map { it.id }.toSet().size)
        assertEquals(2, sent.size)
        assertEquals(1, deleted.size)
    }

    @Test fun `only the creator can open it, with an account that signs`() = runBlocking {
        account = "someone"
        onMain { vm.open(clip, emptyList(), sources) }
        assertNull(vm.ui.value)
        account = me.pubkeyHex
        signer = null
        onMain { vm.open(clip, emptyList(), sources) }
        assertNull(vm.ui.value)
    }

    @Test fun `changing account closes it`() = runBlocking {
        open()
        account = "someone"
        onMain { vm.accountChanged() }
        assertNull(vm.ui.value)
    }
}
