import sys
v=sys.argv[1]
V='app/src/main/kotlin/cooking/zap/app/relay/Relay.kt'
S={
'no-send-lock':('        val sent = synchronized(sendLock) {\n','        val sent = run {\n'),
'no-open-wait':('                    val isCurrent = synchronized(connectLock) {\n                        (this@Relay.webSocket === webSocket).also {','                    val isCurrent = run {\n                        true.also {'),
'no-closing':('                    connectionLost(webSocket, ConsoleLogType.CONN_CLOSED, "Code $code: $reason")\n',''),
'no-doubling':('        tries++\n',''),
'no-old-socket-check':('            if (webSocket !== ws) return\n',''),
'no-wanted-check':('if (!wanted || isConnected ||','if (isConnected ||'),
}
if v in S:
    s=open(V).read(); a,b=S[v]; assert s.count(a)==1; open(V,'w').write(s.replace(a,b))
n=40 if v.startswith('unchanged') else 3
open('app/src/test/kotlin/ProbeLoopTest.kt','w').write('''
import cooking.zap.app.relay.*
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import java.io.File
class ProbeLoopTest {
    @Test fun loop() {
        val out = File("/tmp/logs/loop.txt")
        for (c in listOf(RelaySendWhileConnectingTest::class.java, RelayReconnectTest::class.java, ReconnectWaitTest::class.java)) {
            for (name in c.declaredMethods.filter { it.isAnnotationPresent(Test::class.java) }.map { it.name }.sorted()) {
                var bad = 0; var ran = 0
                repeat(%d) {
                    val r = JUnitCore().run(Request.method(c, name))
                    ran += r.runCount; bad += r.failureCount
                    if (bad <= 2) for (f in r.failures) out.appendText("FAIL $name: ${f.message?.take(300)}\\n")
                }
                out.appendText("LOOP $name: $ran runs, $bad failed\\n")
            }
        }
    }
}
''' % n)
