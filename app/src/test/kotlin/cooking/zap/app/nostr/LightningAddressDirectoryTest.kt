package cooking.zap.app.nostr

import cooking.zap.app.nostr.LightningAddressDirectory.Companion.readAnswer
import cooking.zap.app.nostr.LightningAddressDirectory.Verdict
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LightningAddressDirectoryTest {

    @Test
    fun `a pay request is payable`() {
        val body = """{"tag":"payRequest","callback":"https://a.com/cb","minSendable":1000,"maxSendable":100000,"metadata":"[]"}"""
        assertEquals(Verdict.PAYABLE, readAnswer(200, body))
    }

    @Test
    fun `other answers are not payable`() {
        assertEquals(Verdict.NOT_PAYABLE, readAnswer(404, ""))
        assertEquals(Verdict.NOT_PAYABLE, readAnswer(200, "<html></html>"))
        assertEquals(Verdict.NOT_PAYABLE, readAnswer(200, """{"status":"ERROR","reason":"no such user"}"""))
        assertEquals(Verdict.NOT_PAYABLE, readAnswer(200, """{"tag":"payRequest"}"""))
        assertEquals(Verdict.NOT_PAYABLE, readAnswer(200, """{"tag":"withdrawRequest","callback":"https://a.com/cb"}"""))
    }

    @Test
    fun `server trouble says nothing about the address`() {
        for (status in listOf(408, 429, 500, 503)) assertEquals(Verdict.UNKNOWN, readAnswer(status, ""))
    }

    @Test
    fun `one request per address`() = runTest {
        val asked = mutableListOf<String>()
        val directory = LightningAddressDirectory(backgroundScope) { asked += it; delay(50); Verdict.PAYABLE }
        val answers = listOf("Chef@Zap.Cooking", "chef@zap.cooking").map { async { directory.verdict(it) } }.awaitAll()
        assertEquals(listOf(Verdict.PAYABLE, Verdict.PAYABLE), answers)
        assertEquals(Verdict.PAYABLE, directory.verdict("chef@zap.cooking"))
        assertEquals(listOf("chef@zap.cooking"), asked)
    }

    @Test
    fun `a failed lookup is tried again later`() = runTest {
        var clock = 1_000_000L
        val answers = mutableListOf(Verdict.UNKNOWN, Verdict.PAYABLE)
        val directory = LightningAddressDirectory(backgroundScope, { clock }) { answers.removeAt(0) }
        assertEquals(Verdict.UNKNOWN, directory.verdict("chef@zap.cooking"))
        assertEquals(Verdict.UNKNOWN, directory.verdict("chef@zap.cooking"))
        clock += Verdict.UNKNOWN.lifetimeMs + 1
        assertNull(directory.cached("chef@zap.cooking"))
        assertEquals(Verdict.PAYABLE, directory.verdict("chef@zap.cooking"))
    }
}
