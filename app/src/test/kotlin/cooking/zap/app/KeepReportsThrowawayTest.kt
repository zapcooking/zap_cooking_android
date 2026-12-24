package cooking.zap.app

import org.junit.Assert.fail
import org.junit.Test

class KeepReportsThrowawayTest {
    @Test fun failsOnPurpose() = fail("made-up failure, to see that the report is kept")
}
