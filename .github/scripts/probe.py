import sys
v=sys.argv[1]
V='app/src/main/kotlin/cooking/zap/app/viewmodel/FeedSubscriptionManager.kt'
S={
'one-name':('"$RELAY_LOAD_MORE-${++relayPage}"','"$RELAY_LOAD_MORE-1"'),
'no-close-on-leave':('        job.cancel()\n        relayPool.closeOnAllRelays(relayLoadMoreSubId)','        relayPool.closeOnAllRelays(relayLoadMoreSubId)'),
}
if v in S:
    s=open(V).read(); a,b=S[v]; assert s.count(a)==1; open(V,'w').write(s.replace(a,b))
n=40 if v.startswith('unchanged') else 3
open('app/src/test/kotlin/ProbeLoopTest.kt','w').write('''
import cooking.zap.app.viewmodel.OlderRelayPagesTest
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import java.io.File
class ProbeLoopTest {
    @Test fun loop() {
        val out = File("/tmp/logs/loop.txt")
        for (name in listOf("a late answer to one OnlyFood page doesn't end the next one", "a late answer to one page of a relay doesn't end the next one",
            "leaving the feed stops the page being read, and a new one can start")) {
            var ran = 0; var bad = 0
            repeat(%d) {
                val r = JUnitCore().run(Request.method(OlderRelayPagesTest::class.java, name))
                ran += r.runCount; bad += r.failureCount
                if (bad <= 2) for (f in r.failures) out.appendText("FAIL $name: ${f.trace.take(500)}\\n")
            }
            out.appendText("LOOP $name: $ran runs, $bad failed\\n")
        }
    }
}
''' % n)
