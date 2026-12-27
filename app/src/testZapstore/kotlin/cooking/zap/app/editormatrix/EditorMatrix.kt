package cooking.zap.app.editormatrix

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.security.MessageDigest
import java.text.BreakIterator

/** Where the caret must be. The runner types it and compares. */
const val CARET = "‸"

@Serializable
data class MatrixCase(
    val id: String,
    val group: String,
    val steps: List<JsonArray>,
    val text: String,
    val empty: Boolean? = null,
    val clean: Boolean = false,
    val needs: List<String> = emptyList(),
    val why: String? = null,
) {
    // Names the test, as in EditorMatrixTest.matrix[enter-mid].
    override fun toString() = id
}

@Serializable
data class CasesLock(val source: String, val commit: String, val sha256: String, val count: Int)

/** A case Android does not pass, with what it gives instead. */
@Serializable
data class Difference(
    /** platform: the toolkit's own behavior. app-bug: ours to fix. cannot-build: no such input on Android. */
    val kind: String,
    val reason: String,
    /** What Android holds, caret included. Absent only for cannot-build. */
    val actual: String? = null,
)

/** What the editor held after a case's steps. */
@Serializable
data class Outcome(
    /** Before the publish trim, as the web and Sidecar runners read it. */
    val text: String,
    /** The same with the caret typed in. */
    val caret: String,
    /** The note content handed to the signer; null when the app refuses to post it. */
    val published: String?,
    val empty: Boolean,
    val focused: Boolean,
    val formatting: List<String>,
)

@Serializable
data class CaseResult(
    val id: String,
    val group: String,
    /** pass, fail, difference or unavailable. */
    val status: String,
    val drivers: List<String>,
    val outcome: Outcome? = null,
    val note: String? = null,
)

@Serializable
data class MatrixReport(
    val platform: String,
    val os: String,
    val jdk: String,
    val surface: String,
    val matrixCommit: String,
    val counts: Map<String, Int>,
    /** Cases where the published text is not the editor text, because publish trims it. */
    val trimmedOnPublish: List<String>,
    /** Cases that end in spaces or newlines only, which the app refuses to post. */
    val blankNotPublished: List<String>,
    val results: List<CaseResult>,
)

object EditorMatrix {
    private val json = Json { prettyPrint = true; encodeDefaults = false }

    fun resource(name: String): ByteArray =
        checkNotNull(javaClass.classLoader?.getResourceAsStream("editor-matrix/$name")) { "missing $name" }
            .use { it.readBytes() }

    val lock: CasesLock by lazy { json.decodeFromString(resource("cases.lock.json").decodeToString()) }
    val cases: List<MatrixCase> by lazy { json.decodeFromString(resource("cases.json").decodeToString()) }
    val differences: Map<String, Difference> by lazy {
        json.decodeFromString(resource("platform-differences.json").decodeToString())
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** What is wrong with [outcome] by the shared list; empty when the case passes. */
    fun problems(case: MatrixCase, outcome: Outcome): List<String> = buildList {
        val got = if (CARET in case.text) outcome.caret else outcome.text
        if (got != case.text) add("expected ${show(case.text)}, got ${show(got)}")
        if (case.empty != null && case.empty != outcome.empty) add("empty should be ${case.empty}")
        if (case.clean && outcome.formatting.isNotEmpty()) add("formatting came in: ${outcome.formatting}")
        if (!outcome.focused) add("the editor lost focus")
    }

    /**
     * The verdict on a case. A listed difference must still give exactly what the list
     * says: one that starts passing, or fails another way, fails the run.
     */
    fun judge(case: MatrixCase, outcome: Outcome, listed: Difference?): Pair<String, String?> {
        val problems = problems(case, outcome)
        return when {
            listed == null && problems.isEmpty() -> "pass" to null
            listed == null -> "fail" to problems.joinToString("; ")
            problems.isEmpty() -> "fail" to "passes now: remove it from platform-differences.json"
            outcome.caret != listed.actual ->
                "fail" to "listed as giving ${show(listed.actual.orEmpty())}, but gave ${show(outcome.caret)}"
            else -> "difference" to "${listed.kind}: ${listed.reason}"
        }
    }

    const val OLD_JDK = "Needs JDK 20 or newer: this JVM's BreakIterator splits joined emoji, which Android's does not."

    /** Compose asks java.text.BreakIterator for characters; before JDK 20 it cuts a family emoji apart. */
    fun jdkSplitsCharacters(case: MatrixCase): Boolean =
        case.steps.filter { it.verb == "type" }.flatMap { characters(it.word(1)) }.any { c ->
            val breaks = BreakIterator.getCharacterInstance().apply { setText(c) }
            breaks.following(0) != c.length
        }

    /** [s] in characters as a person sees them. */
    fun characters(s: String): List<String> = Regex("\\X").findAll(s).map { it.value }.toList()

    fun show(s: String): String = json.encodeToString(s)

    private val results = LinkedHashMap<String, CaseResult>()

    /** Rewrites the report after every case, so a crash still leaves the results so far. */
    fun record(result: CaseResult) {
        results[result.id] = result
        val path = System.getProperty("editormatrix.report") ?: return
        val all = results.values.toList()
        val report = MatrixReport(
            platform = "android",
            os = "Robolectric SDK ${android.os.Build.VERSION.SDK_INT}",
            jdk = System.getProperty("java.version").orEmpty(),
            surface = "note",
            matrixCommit = lock.commit,
            counts = all.groupingBy { it.status }.eachCount(),
            trimmedOnPublish = all.filter { r ->
                r.outcome?.published != null && r.outcome.published != r.outcome.text
            }.map { it.id },
            blankNotPublished = all.filter { r ->
                r.outcome != null && r.outcome.published == null && r.outcome.text.isNotEmpty()
            }.map { it.id },
            results = all,
        )
        File(path).apply { parentFile?.mkdirs() }.writeText(json.encodeToString(report))
    }
}

/** The step's word: type, key, move, paste, ... */
val JsonArray.verb: String get() = this[0].jsonPrimitive.content
fun JsonArray.word(i: Int): String = this[i].jsonPrimitive.content
fun JsonArray.clip(): JsonObject? = getOrNull(1) as? JsonObject
