package cooking.zap.app.nostr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [RemoteSigner] only takes a signed event when it's the one it asked for, with the right signature. */
class RemoteSignerSignTest {
    private val keys = Keys.generate()
    private val me = keys.pubkey.toHex()
    private val at = 1_700_000_000L
    private val tags = listOf(listOf("t", "soup"))

    private fun signed(content: String = "soup", kind: Int = 1, by: Keys.Keypair = keys) =
        NostrEvent.create(by.privkey, by.pubkey, kind, content, tags, at)

    private val right = signed()
    private val otherEvents = listOf(
        signed("bread"),
        signed(kind = 30023),
        signed(by = Keys.generate()),
        right.copy(content = "bread"), // the right id and signature, another text
        right.copy(sig = signed("bread").sig),
        right.copy(sig = ""),
    )

    private fun test(what: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000, what) }

    private fun CoroutineScope.sign(app: FakeSignerApp) = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { RemoteSigner(me, app).signEvent(1, "soup", tags, at) }
    }

    private suspend fun answerPage(answer: SignResult) =
        SignerIntentBridge.pendingRequest.first { it != null }!!.answer(answer)

    private fun assertRefused(result: Result<NostrEvent>) =
        assertTrue("$result", result.exceptionOrNull() is SignerRejectedException)

    @Test fun `silent answer with the event`() = test {
        assertEquals(right, sign(FakeSignerApp("event", right.toJson())).await().getOrThrow())
        for (event in otherEvents) assertRefused(sign(FakeSignerApp("event", event.toJson())).await())
    }

    @Test fun `silent answer with only the signature`() = test {
        for (column in listOf("signature", "result")) {
            assertEquals(right, sign(FakeSignerApp(column, right.sig)).await().getOrThrow())
            for (sig in listOf(signed("bread").sig, "soup", "")) assertRefused(sign(FakeSignerApp(column, sig)).await())
        }
    }

    @Test fun `answer from the signer app's page`() = test {
        for (answer in listOf(SignResult.Success(right.sig), SignResult.Success("", right.toJson()))) {
            val result = sign(FakeSignerApp("event"))
            answerPage(answer)
            assertEquals(right, result.await().getOrThrow())
        }
        for (answer in otherEvents.map { SignResult.Success(it.sig, it.toJson()) } + SignResult.Success("soup")) {
            val result = sign(FakeSignerApp("event"))
            answerPage(answer)
            assertRefused(result.await())
        }
    }

    @Test fun `silent only`() = test {
        for (event in otherEvents + right) {
            val signer = RemoteSigner(me, FakeSignerApp("event", event.toJson()))
            assertEquals(right.takeIf { it == event }, signer.signEventSilently(1, "soup", tags, at))
        }
        assertNull(SignerIntentBridge.pendingRequest.value)
    }
}
