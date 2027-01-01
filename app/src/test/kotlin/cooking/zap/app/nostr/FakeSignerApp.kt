package cooking.zap.app.nostr

import android.content.Intent
import android.database.Cursor
import java.lang.reflect.Proxy

/**
 * A signer app for tests of [RemoteSigner]. It answers silently with the next of [silent], in
 * [column]; null, or none left, means it has to ask on its own page.
 */
internal class FakeSignerApp(private val column: String, vararg silent: String?) : SignerApp {
    private val answers = ArrayDeque(silent.toList())
    val asked = mutableListOf<String>()

    override fun query(method: String, args: Array<String>): Cursor? {
        asked += method
        return answers.removeFirstOrNull()?.let(::row)
    }

    override fun page(uri: String, type: String, extras: Map<String, String>): Intent = Page(type)

    /** A real one needs Android. */
    private class Page(private val type: String) : Intent() {
        override fun getStringExtra(name: String?): String? = if (name == "type") type else null
    }

    private fun row(answer: String) = Proxy.newProxyInstance(
        Cursor::class.java.classLoader, arrayOf(Cursor::class.java)
    ) { _, method, args ->
        when (method.name) {
            "moveToFirst" -> true
            "getColumnIndex" -> if (args[0] == column) 0 else -1
            "getString" -> answer
            "close" -> null
            else -> error(method.name)
        }
    } as Cursor
}
