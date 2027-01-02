package cooking.zap.app.ui.component

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import cooking.zap.app.repo.InterfacePreferences

/** Languages that quote “like this”. The others only get the apostrophe, which is the same in all of them. */
private val CURLY_QUOTE_LANGUAGES = setOf("en", "es", "hi", "id", "in", "it", "ko", "ms", "nl", "pt", "th", "tr", "vi", "zh")

/** Words that start with an apostrophe, and so not with an opening quote. */
private val ELISIONS = setOf("bout", "cause", "em", "n", "round", "til", "tis", "twas")

private val EMPHASIS = setOf('*', '_', '~')
private const val OPENERS = "([{<-/\u2013\u2014\u201C\u2018"

private fun isQuote(c: Char) = c == '"' || c == '\''

private fun straight(c: Char): Char = when (c) {
    '\u2018', '\u2019' -> '\''
    '\u201C', '\u201D' -> '"'
    else -> c
}

/** [text] with straight quotes, for matching against names typed on another keyboard. */
internal fun straightenQuotes(text: String): String = String(CharArray(text.length) { straight(text[it]) })

/** Whether [at] is in a link, a Nostr reference or code, where a quote has to stay as typed. */
private fun isLiteral(text: CharSequence, at: Int): Boolean {
    val token = text.substring(text.lastIndexOfWhitespace(at) + 1, at)
    val closesQuote = token.startsWith(if (text[at] == '"') '\u201C' else '\u2018')
    if (!closesQuote && ("://" in token || token.startsWith("www.", true) || token.startsWith("nostr:", true))) return true
    val before = text.substring(0, at)
    if (before.split("```").size % 2 == 0) return true
    return before.substringAfterLast("```").substringAfterLast('\n').count { it == '`' } % 2 == 1
}

private fun CharSequence.lastIndexOfWhitespace(before: Int): Int =
    (before - 1 downTo 0).firstOrNull { this[it].isWhitespace() } ?: -1

/** Whether [open] was typed on this line before [at] and not closed since. */
private fun isOpen(text: CharSequence, at: Int, open: Char, close: Char): Boolean {
    val line = text.substring(0, at).substringAfterLast('\n')
    return line.lastIndexOf(open) > line.lastIndexOf(close)
}

/** The curly form of the straight quote at [at], or null to leave it. */
private fun curly(text: CharSequence, at: Int, quoteMarks: Boolean): Char? {
    if (isLiteral(text, at)) return null
    var i = at - 1
    while (i >= 0 && text[i] in EMPHASIS) i--
    val before = text.getOrNull(i)
    val opens = before == null || before.isWhitespace() || before in OPENERS
    // 9" and 5' are measurements, unless there is a quote to close.
    val afterDigit = before?.isDigit() == true
    return if (text[at] == '"') when {
        !quoteMarks -> null
        opens -> '\u201C'
        afterDigit && !isOpen(text, at, '\u201C', '\u201D') -> null
        else -> '\u201D'
    } else when {
        // Rock-'n'-roll aside, a hyphen before a single quote is rare enough to read as an opening.
        opens -> if (quoteMarks) '\u2018' else null
        afterDigit && !isOpen(text, at, '\u2018', '\u2019') -> null
        else -> '\u2019'
    }
}

/**
 * The quotes to change in [text], by index, after a keyboard replaced [removed] with the text in
 * [start, end). Each is swapped for a single character, so nothing moves.
 *
 * Pasted text is left alone. A keyboard can also write a whole word at once ("dont" corrected to
 * "don't", or the word being typed sent again), so an apostrophe inside a single word still counts.
 */
internal fun smartQuotes(
    text: CharSequence,
    start: Int,
    end: Int,
    removed: CharSequence,
    quoteMarks: Boolean
): Map<Int, Char> {
    if (start >= end || (start until end - 1).any { text[it].isWhitespace() }) return emptyMap()
    val result = StringBuilder(text)

    // The keyboard remembers the straight quote it typed, and sends it again with the next letter.
    var kept = 0
    while (kept < removed.length && start + kept < end && straight(removed[kept]) == text[start + kept]) {
        result[start + kept] = removed[kept]
        kept++
    }
    for (i in start + kept until end) {
        if (!isQuote(result[i])) continue
        val inWord = result[i] == '\'' && result.getOrNull(i - 1)?.isLetter() == true &&
            i + 1 < end && result[i + 1].isLetter()
        if (i == end - 1 && i == start + kept || inWord) curly(result, i, quoteMarks)?.let { result[i] = it }
    }

    // What follows an apostrophe can show that it was one: '90s, 1990's, 'til.
    val last = end - 1
    val typed = result[last]
    val before = result.getOrNull(last - 1)
    if (typed.isDigit() && before == '\u2018') result[last - 1] = '\u2019'
    if (typed.isLetter() && before == '\'' && result.getOrNull(last - 2)?.isDigit() == true && !isLiteral(result, last - 1)) {
        result[last - 1] = '\u2019'
    }
    if (!typed.isLetterOrDigit()) {
        var word = last
        while (word > 0 && result[word - 1].isLetter()) word--
        val elided = result.substring(word, last).lowercase()
        val closes = typed == '\u2019'
        if (result.getOrNull(word - 1) == '\u2018' && elided in ELISIONS && (!closes || elided == "n")) {
            result[word - 1] = '\u2019'
        }
    }
    return text.indices.filter { result[it] != text[it] }.associateWith { result[it] }
}

/** Turns straight quotes and apostrophes into curly ones as they are typed. */
@OptIn(ExperimentalFoundationApi::class)
internal fun smartQuotesInputTransformation(quoteMarks: Boolean) = InputTransformation {
    if (changes.changeCount == 0) return@InputTransformation
    val old = originalText
    val new = asCharSequence().toString()
    // Only what differs: a keyboard often rewrites the whole word to add one letter.
    val shorter = minOf(old.length, new.length)
    val start = (0 until shorter).firstOrNull { old[it] != new[it] } ?: shorter
    var tail = 0
    while (tail < shorter - start && old[old.length - 1 - tail] == new[new.length - 1 - tail]) tail++

    val fixes = smartQuotes(new, start, new.length - tail, old.subSequence(start, old.length - tail), quoteMarks)
    if (fixes.isEmpty()) return@InputTransformation
    val cursor = selection
    for ((at, quote) in fixes) replace(at, at + 1, quote.toString())
    selection = cursor
}

/** [transformation], then curly quotes if they are on in Settings. */
@Composable
fun rememberWithSmartQuotes(transformation: InputTransformation? = null): InputTransformation? {
    val context = LocalContext.current
    val language = LocalConfiguration.current.locales[0].language
    return remember(transformation, language) {
        if (!InterfacePreferences(context).isSmartQuotesEnabled()) return@remember transformation
        val smart = smartQuotesInputTransformation(language in CURLY_QUOTE_LANGUAGES)
        if (transformation == null) return@remember smart
        InputTransformation {
            with(transformation) { transformInput() }
            with(smart) { transformInput() }
        }
    }
}
