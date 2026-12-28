package cooking.zap.app.relay

import android.content.Context
import android.content.SharedPreferences

/** Where the relays an account allowed a login to are kept: one file for each account. */
object LoginAnswersFile {
    private const val NAME = "relay_auth_prefs_"

    /** The file of [pubkey]. None without an account: the next one to sign in would inherit it. */
    fun of(context: Context, pubkey: String?): SharedPreferences? =
        pubkey?.let { context.getSharedPreferences(NAME + it, Context.MODE_PRIVATE) }

    /** Delete what was saved while no account was signed in. Nobody can tell whose answers those are. */
    fun deleteOwnerless(context: Context) {
        context.deleteSharedPreferences(NAME + "null")
    }
}
