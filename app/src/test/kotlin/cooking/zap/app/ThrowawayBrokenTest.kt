package cooking.zap.app

import org.junit.Assert.assertEquals
import org.junit.Test

class ThrowawayBrokenTest {
    @Test
    fun deliberatelyBroken() = assertEquals(1, 2)
}
