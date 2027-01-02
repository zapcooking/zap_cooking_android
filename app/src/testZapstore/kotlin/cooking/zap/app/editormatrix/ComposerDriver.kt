@file:OptIn(ExperimentalTestApi::class)

package cooking.zap.app.editormatrix

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.view.DragEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeysDown
import androidx.compose.ui.text.input.TextFieldValue
import androidx.core.view.children
import androidx.lifecycle.SavedStateHandle
import cooking.zap.app.R
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrSigner
import cooking.zap.app.relay.RelayPool
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.ui.screen.ComposeScreen
import cooking.zap.app.ui.theme.WispTheme
import cooking.zap.app.viewmodel.ComposeViewModel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.robolectric.shadows.DragEventBuilder

/**
 * Drives the note field of the app's own [ComposeScreen], on a fresh view model.
 *
 * Text goes through the field's real InputConnection, as a keyboard's does. Keys are
 * hardware key events. Nothing here sets the text directly.
 */
class ComposerDriver(
    private val rule: AndroidComposeTestRule<*, ComponentActivity>,
) {
    private val app = rule.activity.application as Application
    private val viewModel = ComposeViewModel(app, SavedStateHandle())
    private val relayPool = RelayPool()
    private val field get() = rule.onNode(hasSetTextAction())

    fun open() {
        // Post at once when asked, with no undo countdown.
        InterfacePreferences(app).setPostUndoTimerEnabled(false)
        rule.runOnUiThread {
            rule.activity.setContent {
                WispTheme {
                    ComposeScreen(viewModel = viewModel, relayPool = relayPool, replyTo = null, onBack = {})
                }
            }
        }
        rule.waitForIdle()
        field.performClick()
        rule.waitForIdle()
    }

    /** Performs one step and says how it was driven. */
    fun step(step: JsonArray): String {
        val driver = when (step.verb) {
            "type" -> type(step.word(1))
            "key" -> when (val k = step.word(1)) {
                "Enter" -> press(Key.Enter)
                "ShiftEnter" -> press(Key.Enter, listOf(Key.ShiftLeft))
                "Backspace" -> press(Key.Backspace)
                "Delete" -> press(Key.Delete)
                else -> error("unknown key $k")
            }
            "move" -> move(step.word(1))
            "select" -> move(step.word(1), extending = true)
            "selectAll" -> press(Key.A, listOf(Key.CtrlLeft))
            "delete" -> when (val d = step.word(1)) {
                "wordBack" -> press(Key.Backspace, listOf(Key.CtrlLeft))
                "wordForward" -> press(Key.Delete, listOf(Key.CtrlLeft))
                "lineBack" -> press(Key.Backspace, listOf(Key.AltLeft))
                else -> error("unknown delete $d")
            }
            "undo" -> press(Key.Z, listOf(Key.CtrlLeft))
            "redo" -> press(Key.Z, listOf(Key.CtrlLeft, Key.ShiftLeft))
            "copy" -> press(Key.C, listOf(Key.CtrlLeft))
            "cut" -> press(Key.X, listOf(Key.CtrlLeft))
            "paste" -> {
                step.clip()?.let { c ->
                    val clip = clipOf(c["text"]?.jsonPrimitive?.contentOrNull, c["html"]?.jsonPrimitive?.contentOrNull)
                    val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    rule.runOnUiThread { clipboard.setPrimaryClip(clip) }
                }
                press(Key.V, listOf(Key.CtrlLeft))
                "clipboard"
            }
            "drop" -> {
                val c = checkNotNull(step.clip())
                drop(clipOf(c["text"]?.jsonPrimitive?.contentOrNull, c["html"]?.jsonPrimitive?.contentOrNull))
            }
            "dropFile" -> dropImage(step.word(1))
            "ime" -> compose(step[1].jsonArray.map { it.jsonPrimitive.content }, step.word(2))
            else -> error("unknown step $step")
        }
        rule.waitForIdle()
        return driver
    }

    fun read(): Outcome {
        val text = editorText()
        val empty = rule.onAllNodesWithText(app.getString(R.string.compose_placeholder), useUnmergedTree = true)
            .fetchSemanticsNodes().isNotEmpty()
        val node = field.fetchSemanticsNode().config
        val focused = node.getOrNull(SemanticsProperties.Focused) == true
        val shown = node.getOrNull(SemanticsProperties.EditableText)
        val formatting = shown?.let { s ->
            s.spanStyles.map { "${it.item}" } + s.paragraphStyles.map { "${it.item}" }
        }.orEmpty()
        val published = published(text)
        type(CARET)
        return Outcome(text, editorText(), published, empty, focused, formatting)
    }

    /** The view model's text, which is what publish reads. The field must agree with it. */
    private fun editorText(): String {
        rule.waitForIdle()
        val held = viewModel.content.value.text
        val shown = field.fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text
        check(shown == held) { "the field shows ${EditorMatrix.show(shown.orEmpty())} but the view model holds ${EditorMatrix.show(held)}" }
        return held
    }

    /** What the app's own publish hands to the signer for [text]. Nothing is signed or sent. */
    private fun published(text: String): String? {
        val signer = CapturingSigner()
        val publisher = ComposeViewModel(app, SavedStateHandle())
        rule.runOnUiThread {
            publisher.updateContent(TextFieldValue(text))
            publisher.publish(relayPool = relayPool, signer = signer)
        }
        rule.waitUntil(5_000) { signer.content != null || publisher.error.value != null }
        return signer.content
    }

    /** One commit per character a person sees, settling after each. */
    private fun type(s: String): String {
        EditorMatrix.characters(s).forEach { c ->
            onConnection { it.commitText(c, 1) }
        }
        return "input-connection"
    }

    /** The next key comes one frame after the last, before the composer has settled. */
    fun typeFast(s: String) {
        val connection = connect()
        rule.mainClock.autoAdvance = false
        for (c in s) {
            rule.runOnUiThread { check(connection.commitText(c.toString(), 1)) }
            rule.mainClock.advanceTimeByFrame()
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
    }

    fun text(): String = editorText()

    private fun compose(stages: List<String>, final: String): String {
        val connection = connect()
        for (stage in stages) {
            rule.runOnUiThread { check(connection.setComposingText(stage, 1)) }
            rule.waitForIdle()
        }
        rule.runOnUiThread { check(connection.commitText(final, 1)) }
        return "ime-input-connection"
    }

    private fun onConnection(block: (InputConnection) -> Boolean) {
        val connection = connect()
        rule.runOnUiThread { check(block(connection)) { "the input connection refused" } }
        rule.waitForIdle()
    }

    private fun connect(): InputConnection = rule.runOnUiThread {
        val view = focusedView()
        checkNotNull(view.onCreateInputConnection(EditorInfo())) { "the field has no input connection" }
    }

    /** The view a keyboard would connect to. Under Robolectric, Activity.currentFocus misses it. */
    private fun focusedView(): View {
        fun find(v: View): View? =
            if (v.isFocused) v else (v as? ViewGroup)?.children?.firstNotNullOfOrNull(::find)
        return checkNotNull(find(rule.activity.window.decorView)) { "nothing has focus" }
    }

    private fun move(d: String, extending: Boolean = false): String {
        // Android has no Ctrl+Home here; Alt+Up and Alt+Down go to the ends of the text.
        val (key, held) = when (d) {
            "left" -> Key.DirectionLeft to null
            "right" -> Key.DirectionRight to null
            "up" -> Key.DirectionUp to null
            "down" -> Key.DirectionDown to null
            "wordLeft" -> Key.DirectionLeft to Key.CtrlLeft
            "wordRight" -> Key.DirectionRight to Key.CtrlLeft
            "lineStart" -> Key.MoveHome to null
            "lineEnd" -> Key.MoveEnd to null
            "docStart" -> Key.DirectionUp to Key.AltLeft
            "docEnd" -> Key.DirectionDown to Key.AltLeft
            else -> error("unknown move $d")
        }
        return press(key, listOfNotNull(held, Key.ShiftLeft.takeIf { extending }))
    }

    private fun press(key: Key, held: List<Key> = emptyList()): String {
        field.performKeyInput { withKeysDown(held) { pressKey(key) } }
        return "key-event"
    }

    private fun drop(clip: ClipData): String {
        val bounds = field.fetchSemanticsNode().boundsInRoot
        // Below the text, which lands at its end.
        val at = Offset(bounds.right - 4f, bounds.bottom - 4f)
        rule.runOnUiThread {
            val view = focusedView()
            fun send(action: Int) = view.dispatchDragEvent(dragEvent(action, at, clip))
            check(send(DragEvent.ACTION_DRAG_STARTED)) { "the composer refused the drag" }
            send(DragEvent.ACTION_DRAG_ENTERED)
            send(DragEvent.ACTION_DRAG_LOCATION)
            check(send(DragEvent.ACTION_DROP)) { "the composer refused the drop" }
            send(DragEvent.ACTION_DRAG_ENDED)
        }
        return "synthetic-drag"
    }

    /** The file has no readable bytes, so the upload it starts ends in an error, not on the network. */
    private fun dropImage(name: String): String {
        val uri = Uri.parse("content://editor-matrix.test/$name")
        val clip = ClipData(ClipDescription(name, arrayOf("image/png")), ClipData.Item(uri))
        return drop(clip).also {
            // Proves the picture reached the uploader rather than being ignored.
            rule.waitUntil(5_000) { viewModel.error.value != null }
        }
    }

    companion object {
        /** Throws when Android cannot make the clip, as it does for HTML with no plain text. */
        fun clipOf(text: String?, html: String?): ClipData =
            if (html == null) ClipData.newPlainText("", text) else ClipData.newHtmlText("", text, html)

        private fun dragEvent(action: Int, at: Offset, clip: ClipData): DragEvent =
            DragEventBuilder.newBuilder().setAction(action).setX(at.x).setY(at.y)
                .setClipDescription(clip.description).setClipData(clip).build()
    }
}

/** Keeps the content it is asked to sign, then refuses, so publish stops there. */
private class CapturingSigner : NostrSigner {
    @Volatile var content: String? = null
    override val pubkeyHex = "0".repeat(63) + "1"
    override suspend fun signEvent(kind: Int, content: String, tags: List<List<String>>, createdAt: Long): NostrEvent {
        this.content = content
        error("editor matrix: not signed")
    }
    override suspend fun nip44Encrypt(plaintext: String, peerPubkeyHex: String) = error("not used")
    override suspend fun nip44Decrypt(ciphertext: String, peerPubkeyHex: String) = error("not used")
}
