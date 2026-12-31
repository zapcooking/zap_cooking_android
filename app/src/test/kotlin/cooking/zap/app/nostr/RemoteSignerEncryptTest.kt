package cooking.zap.app.nostr

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** [RemoteSigner] only takes an encrypt answer in the NIP-44 format. */
class RemoteSignerEncryptTest {
    private val me = "79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798"
    private val payload = Nip44.encrypt("carrots", ByteArray(32) { 7 })

    private val otherAnswers = listOf(
        "",
        "carrots",
        """[["p","$me"]]""",
        "carrots and peas ".repeat(20),
        "carrots".repeat(40), // only base64 characters
        "a".repeat(128), // a signature
        "$payload?iv=AAAAAAAAAAAAAAAAAAAAAA==", // NIP-04
        payload.take(100),
        Base64.getEncoder().encodeToString(ByteArray(99) { 1 }), // another version
        "$payload $payload",
    )

    private fun test(what: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000, what) }

    private fun CoroutineScope.encrypt(app: FakeSignerApp) = async(start = CoroutineStart.UNDISPATCHED) {
        runCatching { RemoteSigner(me, app).nip44Encrypt("carrots", me) }
    }

    private suspend fun answerPage(answer: String) =
        SignerIntentBridge.pendingRequest.first { it != null }!!.answer(SignResult.Success(answer))

    private fun assertRefused(answer: String, result: Result<String>) {
        val error = result.exceptionOrNull()
        assertTrue("$answer: $result", error is SignerRejectedException)
        if (answer.isNotEmpty()) assertFalse(error!!.message!!.contains(answer))
    }

    @Test fun `silent answer`() = test {
        assertEquals(payload, encrypt(FakeSignerApp("result", payload)).await().getOrThrow())
        for (answer in otherAnswers) assertRefused(answer, encrypt(FakeSignerApp("result", answer)).await())
    }

    @Test fun `silent answer on the second try`() = test {
        assertEquals(payload, encrypt(FakeSignerApp("result", null, payload)).await().getOrThrow())
        for (answer in otherAnswers) assertRefused(answer, encrypt(FakeSignerApp("result", null, answer)).await())
    }

    @Test fun `answer from the signer app's page`() = test {
        for (answer in otherAnswers + payload) {
            val result = encrypt(FakeSignerApp("result"))
            answerPage(answer)
            if (answer == payload) assertEquals(payload, result.await().getOrThrow())
            else assertRefused(answer, result.await())
            assertNull(SignerIntentBridge.pendingRequest.value)
        }
    }

    @Test fun `decrypted text is still taken as it is`() = test {
        assertEquals("carrots", RemoteSigner(me, FakeSignerApp("result", "carrots")).nip44Decrypt(payload, me))
        val result = async(start = CoroutineStart.UNDISPATCHED) { RemoteSigner(me, FakeSignerApp("result")).nip44Decrypt(payload, me) }
        answerPage("carrots")
        assertEquals("carrots", result.await())
    }

    @Test fun `everything the app encrypts itself has the format`() {
        for (size in listOf(1, 32, 33, 1_000, 65_535)) assertTrue("$size", Nip44.isPayload(Nip44.encrypt("a".repeat(size), ByteArray(32) { 7 })))
        assertTrue(Nip44.isPayload("$payload\n"))
    }
}
