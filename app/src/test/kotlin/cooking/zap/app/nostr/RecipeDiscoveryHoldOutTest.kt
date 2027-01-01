package cooking.zap.app.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipeDiscoveryHoldOutTest {
    @Test
    fun matchesByPublicKeyOnly() {
        assertEquals(setOf("e27610e47414e81cdfc112e19eadb4e6304fc0cb0dfb6b4bee0061ced16969f5"), RecipeDiscoveryHoldOut.PUBKEYS)
        for (key in RecipeDiscoveryHoldOut.PUBKEYS) {
            assertTrue(key.matches(Regex("[0-9a-f]{64}")))
            assertTrue(RecipeDiscoveryHoldOut.contains(key))
            assertTrue(RecipeDiscoveryHoldOut.contains(key.uppercase()))
            assertFalse(RecipeDiscoveryHoldOut.contains(key.dropLast(1) + "0"))
        }
        assertFalse(RecipeDiscoveryHoldOut.contains(""))
    }
}
