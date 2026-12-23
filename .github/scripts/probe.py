import sys
v=sys.argv[1]; P='app/src/main/kotlin/cooking/zap/app/'; T='app/src/test/'
import glob
def sub(f,*subs):
    s=open(f).read()
    for a,b in subs:
        assert s.count(a)==1,(f,s.count(a),a); s=s.replace(a,b)
    open(f,'w').write(s)
def test(n): 
    x=glob.glob(T+'**/'+n,recursive=True); assert len(x)==1,x; return x[0]
open(P+'relay/ProbeTrace.kt','w').write('''package cooking.zap.app.relay
object ProbeTrace {
    val lines = java.util.concurrent.ConcurrentLinkedQueue<String>()
    fun add(s: String) { lines.add("${System.nanoTime() / 1000 % 100_000_000} $s") }
}
''')
sub(P+'relay/Relay.kt',
 ("            pendingMessages.add(message)\n","            pendingMessages.add(message)\n            ProbeTrace.add(\"QUEUED ${config.url} socketAtStart=${ws != null} connectedNow=$isConnected ${message.take(45)}\")\n"),
 ("                    drainPendingMessages(webSocket)\n","                    ProbeTrace.add(\"OPEN ${config.url}\")\n                    drainPendingMessages(webSocket)\n"),
 ("                ws.send(msg)\n                count++","                ProbeTrace.add(\"DRAINED ${config.url} ${msg.take(45)}\")\n                ws.send(msg)\n                count++"),
 ("                return ws.send(message)\n","                ProbeTrace.add(\"SENT ${config.url} ${message.take(45)}\")\n                return ws.send(message)\n"))
sub(P+'relay/RelayPool.kt',
 ("                    relayCooldowns[relay.config.url] = until\n","                    relayCooldowns[relay.config.url] = until\n                    ProbeTrace.add(\"COOLDOWN ${relay.config.url} ${failure.httpCode} ${failure.message}\")\n"),
 ("        relayCooldowns.remove(url)\n    }","        relayCooldowns.remove(url)\n        ProbeTrace.add(\"CLEARED $url\")\n    }"))
sub(P+'relay/PostReader.kt',
 ("            val event = answer.event\n","            val event = answer.event\n            ProbeTrace.add(\"ANSWER $subId ${answer.relayUrl} ${if (answer.refused) \"refused\" else event?.id?.take(8) ?: \"end\"}\")\n"),
 ("        val seen = HashSet<String>()\n\n        fun take","        val seen = HashSet<String>()\n        ProbeTrace.add(\"READ $subId\")\n\n        fun take"))
if v.startswith('names'):
    sub(test('PostReaderTest.kt'),
     ("    ): Got = runBlocking {\n","    ): Got = runBlocking {\n        val name = \"posts-read-${++readNo}\"\n"),
     ('.read("posts", both','.read(name, both'),('PostReader.subIds("posts", filters)','PostReader.subIds(name, filters)'),
     ("    private val relays = FakeRelays()\n","    private val relays = FakeRelays()\n    private var readNo = 0\n"))
open(T+'java/ProbeLoopTest.kt' if glob.glob(T+'java') else T+'kotlin/ProbeLoopTest.kt','w').write('''
import cooking.zap.app.relay.PostReaderTest
import cooking.zap.app.relay.ProbeTrace
import cooking.zap.app.viewmodel.PostRelaysFeedsTest
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import java.io.File
class ProbeLoopTest {
    private val out = File("/tmp/logs/loop.txt")
    private fun loop(type: Class<*>, name: String, times: Int) {
        var ran = 0; var bad = 0
        repeat(times) { i ->
            ProbeTrace.lines.clear()
            val r = JUnitCore().run(Request.method(type, name))
            ran += r.runCount; bad += r.failureCount
            for (f in r.failures) if (bad <= 4) out.appendText("FAIL #$i $name: ${f.message?.take(200)}\\n" + ProbeTrace.lines.toList().takeLast(90).joinToString("") { "   $it\\n" })
        }
        out.appendText("LOOP $name: $ran runs, $bad failed\\n")
    }
    @Test fun a() = loop(PostReaderTest::class.java, "forged posts are left out", 400)
    @Test fun b() = loop(PostRelaysFeedsTest::class.java, "a hashtag page loads with either relay down, and doesn't wait for a silent one", 400)
}
''')
