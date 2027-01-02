# Editor matrix

Runs the shared [editor-matrix](https://github.com/dmnyc/editor-matrix) cases against the
app's real composer (`ComposeScreen`), on the JVM with Robolectric (SDK 35).

    ./gradlew testZapstoreDebugUnitTest --tests '*editormatrix*'

One case: `--tests '*EditorMatrixTest*enter-mid]*'`. The report is
`app/build/reports/editor-matrix/<test task>.json`.

Use JDK 20 or newer. On older JDKs the five joined-emoji cases are skipped, because Compose
asks the JVM where characters end and older ones cut a family emoji apart.

## Files

- `cases.json`: a copy. Never edit it here.
- `cases.lock.json`: the commit it came from, its sha256 and the number of cases. To update,
  copy the new `cases.json` and change all three.
- `platform-differences.json`: every case Android does not pass, with the reason and what
  it gives instead. The run fails when an unlisted case breaks, when a listed one starts
  passing, and when a listed one gives something else.
  - `app-bug`: ours to fix.
  - `platform`: Compose's own behavior.
  - `cannot-build`: Android cannot make the input. Skipped, after checking that is still true.

## What is compared

The text before the publish trim, as on the web. The report has the published text beside
it: what the app's own `publish` hands to the signer. Nothing is signed or sent.

## What is real and what is not

- Real: the composer, its view model, Compose's text field, key mapping, undo and layout.
- Typing and input methods go through the field's real `InputConnection`, but no keyboard
  app is involved: no autocorrect, prediction, swipe typing or keyboard quirks.
- Keys are hardware key events. A soft keyboard may send Enter and Backspace another way.
- The clipboard is Robolectric's. Drags are made-up events with no other app behind them.
- `Shadows.kt` corrects Robolectric's key map (Ctrl+V typed a "v") and blanks the drag loupe.
- The runner lets the editor settle after every character, so it cannot see races.
  `FastTypingTest` covers letters lost while typing fast.

Check input methods and drags on an emulator or a phone.
