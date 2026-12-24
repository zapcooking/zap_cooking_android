import sys
v=sys.argv[1]
V='app/src/main/kotlin/cooking/zap/app/viewmodel/NoteReviewViewModel.kt'
S={
'no-refusal-check':('            ensureActive()\n            applyPublishOutcome(outcome)','            applyPublishOutcome(outcome)'),
}
if v in S:
    s=open(V).read(); a,b=S[v]; assert s.count(a)==1; open(V,'w').write(s.replace(a,b))
n=120 if v.startswith('unchanged') else 3
open('app/src/test/kotlin/ProbeLoopTest.kt','w').write('''
import cooking.zap.app.viewmodel.NoteReviewViewModelTest
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.Request
import java.io.File
class ProbeLoopTest {
    @Test fun loop() {
        val out = File("/tmp/logs/loop.txt")
        for (name in listOf("aRefusalThatArrivesAfterTheClose_leavesTheNextSheetAlone")) {
            var ran = 0; var bad = 0
            repeat(%d) {
                val r = JUnitCore().run(Request.method(NoteReviewViewModelTest::class.java, name))
                ran += r.runCount; bad += r.failureCount
                if (bad <= 2) for (f in r.failures) out.appendText("FAIL $name: ${f.message?.take(300)}\\n")
            }
            out.appendText("LOOP $name: $ran runs, $bad failed\\n")
        }
    }
}
''' % n)
