package cooking.zap.app.repo

import android.content.SharedPreferences
import cooking.zap.app.viewmodel.FakeSharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.GeneralSecurityException
import kotlin.concurrent.thread

/**
 * What is kept until a relay has it, on a new phone that got a copy of the old one's files but not
 * its key (issue #574). The encryption itself needs a phone: here a file only opens with the key it
 * was made with.
 */
class KeptFilesNewPhoneTest {
    private class Stored(val key: String) { val prefs = FakeSharedPreferences(keepsNulls = true) }

    private class Phone(private val name: String, copyOf: Phone? = null) : PhoneFiles {
        private val dir = kotlin.io.path.createTempDirectory("phone").toFile()
        val saved = HashMap<String, Stored>()
        /** The key can't be used at the moment, as just after a restart. */
        @Volatile var keyFails = false
        /** Files that can't be read at the moment, though the key works. */
        val unreadable = HashSet<String>()

        init {
            copyOf?.saved?.forEach { (file, stored) ->
                saved[file] = Stored(stored.key).also { it.prefs.values.putAll(stored.prefs.values) }
            }
        }

        override fun id() = phoneId(dir)
        override fun exists(name: String) = name in saved
        override fun open(name: String): SharedPreferences {
            if (keyFails) throw GeneralSecurityException("the key store isn't there")
            val stored = saved.getOrPut(name) { Stored(this.name) }
            if (stored.key != this.name || name in unreadable) throw GeneralSecurityException("wrong key")
            return stored.prefs
        }
        override fun delete(name: String) { saved.remove(name) }

        fun app(file: String = "wisp_kept_posts") = EncryptedUnsentGroceryStore(this, file)

        /** What a version before this one kept. */
        fun keptEarlier(text: String, file: String = "wisp_kept_posts") {
            open("${file}_$cook").edit().putString("lists", text).commit()
        }
        fun clean() = dir.deleteRecursively()
    }

    private val phones = ArrayList<Phone>()
    private fun phone(name: String, copyOf: Phone? = null) = Phone(name, copyOf).also { phones += it }

    @After fun down() = phones.forEach { it.clean() }

    @Test fun `a new phone with a copy of the files keeps new things, and after a restart too`() {
        val old = phone("old")
        old.app().write(cook, "on the old phone")
        val new = phone("new", copyOf = old)
        assertNull(new.app().read(cook))
        new.app().write(cook, "on the new phone")
        assertEquals("on the new phone", new.app().read(cook))
        assertEquals("the old one has its own", "on the old phone", old.app().read(cook))
    }

    @Test fun `also when the copy is of an earlier version, and that copy stays as it is`() {
        val old = phone("old")
        old.keptEarlier("on the old phone")
        val new = phone("new", copyOf = old)
        assertNull(new.app().read(cook))
        new.app().write(cook, "on the new phone")
        assertEquals("on the new phone", new.app().read(cook))
        assertEquals("on the old phone", new.saved.getValue("wisp_kept_posts_$cook").prefs.getString("lists", null))
    }

    @Test fun `what an earlier version kept on this phone is still there after the update`() {
        val phone = phone("one")
        phone.keptEarlier("not sent yet")
        assertEquals("not sent yet", phone.app().read(cook))
        assertEquals("one file is left", 1, phone.saved.size)
        phone.app().write(cook, null)
        assertNull("nothing comes back", phone.app().read(cook))
    }

    @Test fun `while the key doesn't work nothing is thrown away, and reading says so`() {
        val phone = phone("one")
        phone.keptEarlier("not sent yet")
        phone.keyFails = true
        assertThrows(GeneralSecurityException::class.java) { phone.app().read(cook) }
        assertThrows(GeneralSecurityException::class.java) { phone.app().write(cook, "newer") }
        phone.keyFails = false
        val app = phone.app()
        assertEquals("not sent yet", app.read(cook))
        app.write(cook, "newer")
        phone.keyFails = true
        assertThrows(GeneralSecurityException::class.java) { phone.app().read(cook) }
        phone.keyFails = false
        assertEquals("newer", phone.app().read(cook))
    }

    @Test fun `an earlier file that couldn't be read once is found the next time`() {
        val phone = phone("one")
        phone.keptEarlier("not sent yet")
        phone.unreadable += "wisp_kept_posts_$cook"
        assertNull(phone.app().read(cook))
        phone.app().write(cook, null)
        phone.unreadable.clear()
        assertEquals("not sent yet", phone.app().read(cook))
    }

    @Test fun `it doesn't take the place of what was kept since, and isn't thrown away`() {
        val phone = phone("one")
        phone.keptEarlier("not sent yet")
        phone.unreadable += "wisp_kept_posts_$cook"
        phone.app().write(cook, "newer")
        phone.unreadable.clear()
        assertEquals("newer", phone.app().read(cook))
        assertTrue("wisp_kept_posts_$cook" in phone.saved)
    }

    @Test fun `when the app closes halfway through the move the change is there once`() {
        val phone = phone("one")
        phone.keptEarlier("not sent yet")
        val earlier = phone.saved.getValue("wisp_kept_posts_$cook")
        phone.app().read(cook)
        // Moved, but not deleted yet.
        phone.saved["wisp_kept_posts_$cook"] = earlier
        phone.app().write(cook, null)
        assertNull("sent in the meantime, so it isn't sent again", phone.app().read(cook))
        assertEquals(1, phone.saved.size)
    }

    @Test fun `accounts and kinds of things stay apart`() {
        val phone = phone("one")
        phone.keptEarlier("a list", file = "wisp_unsent_grocery")
        phone.app("wisp_unsent_grocery").write(other, "someone else's")
        phone.app("wisp_unsent_planner").write(cook, "a plan")
        assertEquals("a list", phone.app("wisp_unsent_grocery").read(cook))
        assertEquals("someone else's", phone.app("wisp_unsent_grocery").read(other))
        assertEquals("a plan", phone.app("wisp_unsent_planner").read(cook))
        assertNull(phone.app().read(cook))
    }

    @Test fun `a phone keeps one name, also when asked from many sides at once`() {
        val dir = kotlin.io.path.createTempDirectory("phone-id").toFile()
        try {
            val ids = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            List(16) { thread { repeat(20) { ids += phoneId(dir) } } }.forEach { it.join() }
            assertEquals(1, ids.size)
            assertTrue(ids.single().length == 32)
            assertEquals(ids.single(), phoneId(dir))
            File(dir, "phone_id").delete()
            assertNotEquals("another phone has another", ids.single(), phoneId(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun `a phone whose name was lost or only half written gets a new one, and keeps that`() {
        val dir = kotlin.io.path.createTempDirectory("phone-id").toFile()
        try {
            for (damaged in listOf("", "\n", "0123", "\u0000".repeat(32))) {
                File(dir, "phone_id").writeText(damaged)
                val id = phoneId(dir)
                assertEquals(32, id.trim { it <= ' ' }.length)
                assertEquals(id, phoneId(dir))
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        val cook = "c".repeat(64)
        val other = "d".repeat(64)
    }
}
