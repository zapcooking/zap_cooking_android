package cooking.zap.app.editormatrix

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.IdlingPolicies
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertThrows
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Every editor-matrix case against the composer's note field. See
 * src/testZapstore/resources/editor-matrix/README.md.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
// SDK 36 needs JDK 21, so 35. A plain Application skips WispApp's database and services.
@Config(
    sdk = [35],
    application = Application::class,
    qualifiers = "w411dp-h891dp-xhdpi",
    shadows = [ShortcutKeyCharacterMap::class, BlankMagnifier::class],
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditorMatrixTest(private val case: MatrixCase) {

    private val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(NoNetwork()).around(HostActivity()).around(rule)

    @Test
    fun matrix() {
        // A stuck case fails in 10 seconds, not the default 60.
        IdlingPolicies.setMasterPolicyTimeout(10, TimeUnit.SECONDS)
        val listed = EditorMatrix.differences[case.id]
        if (listed?.kind == "cannot-build") {
            assertCannotBuild()
            return unavailable(listed.reason)
        }
        if (EditorMatrix.jdkSplitsCharacters(case)) return unavailable(EditorMatrix.OLD_JDK)

        val driver = ComposerDriver(rule)
        val drivers = LinkedHashSet<String>()
        val outcome = try {
            driver.open()
            case.steps.forEach { drivers += driver.step(it) }
            driver.read()
        } catch (e: Throwable) {
            EditorMatrix.record(CaseResult(case.id, case.group, "fail", drivers.toList(), note = e.toString()))
            throw e
        }

        val (status, note) = EditorMatrix.judge(case, outcome, listed)
        EditorMatrix.record(CaseResult(case.id, case.group, status, drivers.toList(), outcome, note))
        if (status == "fail") fail("${case.id}: $note")
    }

    /** Android must again refuse to make the clip, or the case can run after all. */
    private fun assertCannotBuild() {
        val clip = checkNotNull(case.steps.firstNotNullOf { it.clip() })
        assertThrows(IllegalArgumentException::class.java) {
            ComposerDriver.clipOf(clip["text"]?.jsonPrimitive?.contentOrNull, clip["html"]?.jsonPrimitive?.contentOrNull)
        }
    }

    private fun unavailable(reason: String) {
        EditorMatrix.record(CaseResult(case.id, case.group, "unavailable", emptyList(), note = reason))
        println("editor-matrix ${case.id}: not run: $reason")
        assumeTrue(reason, false)
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases(): List<Array<Any>> = EditorMatrix.cases.map { arrayOf(it) }
    }
}

/** Registers the empty activity here, so the debug app does not have to ship one. */
internal class HostActivity : ExternalResource() {
    override fun before() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app.packageManager)
            .addActivityIfNotPresent(ComponentName(app.packageName, ComponentActivity::class.java.name))
    }
}

/** Sends every HTTP call to a closed local port: a pasted link must not be fetched. */
internal class NoNetwork : ExternalResource() {
    private var saved: ProxySelector? = null
    override fun before() {
        saved = ProxySelector.getDefault()
        ProxySelector.setDefault(object : ProxySelector() {
            override fun select(uri: URI) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", 1)))
            override fun connectFailed(uri: URI, sa: SocketAddress, e: java.io.IOException) = Unit
        })
    }
    override fun after() = ProxySelector.setDefault(saved)
}
