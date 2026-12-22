package cooking.zap.app.relay

import org.junit.Assert.assertEquals
import org.junit.Test

/** Throwaway: how often the count settles on a wrong number once every relay is connected. */
class ThrowawayConnectedCountTest {
    private fun measure(relayCount: Int, rounds: Int): Int {
        var wrong = 0
        var connectedRounds = 0
        repeat(rounds) {
            FakeRelays().use { relays ->
                val urls = List(relayCount) { "wss://relay$it.example" }
                relays.pool.updateRelays(urls.map { RelayConfig(it, read = true, write = true) })
                val until = System.currentTimeMillis() + 10_000
                while (!urls.all(relays.pool::isRelayConnected) && System.currentTimeMillis() < until) Thread.sleep(2)
                if (urls.all(relays.pool::isRelayConnected)) {
                    connectedRounds++
                    Thread.sleep(150)
                    val count = relays.pool.connectedCount.value
                    if (count != relayCount) { wrong++; println("PROBE wrong: says $count of $relayCount") }
                }
            }
        }
        println("PROBE $relayCount relays: wrong $wrong of $connectedRounds rounds, $rounds tried")
        return wrong
    }

    @Test fun threeRelays() = assertEquals(0, measure(3, 600))
    @Test fun thirtyRelays() = assertEquals(0, measure(30, 200))
}
