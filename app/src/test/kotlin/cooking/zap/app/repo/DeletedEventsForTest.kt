package cooking.zap.app.repo

import android.app.Application
import android.content.SharedPreferences
import cooking.zap.app.viewmodel.PhoneStorage
import java.lang.reflect.Proxy

/** The app's own record of what was deleted, without the phone storage it's normally kept in. */
internal fun deletedEventsForTest(): DeletedEventsRepository {
    val unsafeType = Class.forName("sun.misc.Unsafe")
    val unsafe = unsafeType.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    val repo = unsafeType.getMethod("allocateInstance", Class::class.java)
        .invoke(unsafe, DeletedEventsRepository::class.java) as DeletedEventsRepository
    val loader = DeletedEventsRepository::class.java.classLoader
    val editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { self, method, _ ->
        if (method.returnType == SharedPreferences.Editor::class.java) self else null
    }
    val prefs = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, _ ->
        if (method.name == "edit") editor else null
    }
    fun set(name: String, value: Any) =
        DeletedEventsRepository::class.java.getDeclaredField(name).apply { isAccessible = true }.set(repo, value)
    set("prefs", prefs)
    set("deletedIds", HashSet<String>())
    set("deletedAddresses", HashMap<String, Long>())
    return repo
}

/** The same, read from and written to [storage], so it's still there after a restart. */
internal fun deletedEventsForTest(storage: PhoneStorage) = DeletedEventsRepository(
    object : Application() {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = storage.file(name)
    },
)
