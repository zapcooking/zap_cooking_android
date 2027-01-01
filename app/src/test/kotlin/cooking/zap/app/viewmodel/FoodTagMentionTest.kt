package cooking.zap.app.viewmodel

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.Nip19
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.ProfileData
import cooking.zap.app.nostr.toHex
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.RelayConfig
import cooking.zap.app.repo.InterfacePreferences
import cooking.zap.app.repo.MentionCandidate
import cooking.zap.app.repo.UnsentGroceryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** The food tag row next to mentions, checked on the post that goes out: its text and its `p` tags. */
@OptIn(ExperimentalCoroutinesApi::class)
class FoodTagMentionTest {
    @get:Rule val limit: Timeout = Timeout.seconds(120)

    private class Store : UnsentGroceryStore {
        private val files = ConcurrentHashMap<String, String>()
        override fun read(author: String): String? = files[author]
        override fun write(author: String, text: String?) {
            if (text == null) files.remove(author) else files[author] = text
        }
    }

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val relays = FakeRelays()
    private val dir = kotlin.io.path.createTempDirectory("food-tag-mentions").toFile()
    private val signer = Keys.generate().let { LocalSigner(it.privkey, it.pubkey) }
    private val people = listOf("Ben", "Ana").associateWith { Keys.generate().pubkey.toHex() }
    private lateinit var phone: OwnListsPhone
    private lateinit var vm: ComposeViewModel

    private suspend fun <T> ui(block: suspend () -> T): T = withContext(Dispatchers.Main) { block() }

    @Before fun setUp() = runBlocking<Unit> {
        Dispatchers.setMain(main)
        relays.takes = { _, _ -> true }
        relays.pool.updateRelays(RelayConfig.DEFAULTS)
        withTimeout(10_000) { relays.pool.connectedCount.first { it >= RelayConfig.DEFAULTS.size } }
        phone = OwnListsPhone(relays, signer, PhoneStorage(), dir)
        InterfacePreferences(phone.app).setPostUndoTimerEnabled(false)
        ui {
            vm = ComposeViewModel(phone.app, SavedStateHandle(), phone.keys, phone.blossom, Store(), 10_000) { id, detail -> "$id $detail" }
            vm.init(phone.profiles, phone.contacts, relays.pool, phone.events, relayListRepo = phone.relayLists)
            vm.keptPosts.ready(signer.pubkeyHex)
        }
    }

    @After fun tearDown() {
        vm.viewModelScope.cancel()
        phone.close()
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
        main.close()
    }

    private fun type(text: String) = vm.updateContent(TextFieldValue(text, TextRange(text.length)))

    /** Writes [text]; each `@Ben` and `@Ana` in it is picked from the suggestions. */
    private suspend fun write(text: String) = ui {
        vm.clear()
        val names = Regex("@(Ben|Ana)").findAll(text).toList()
        for (name in names) {
            type(text.substring(0, name.range.last))
            val who = name.groupValues[1]
            vm.selectMention(MentionCandidate(ProfileData(people.getValue(who), who, null, null, null, null, null, null, updatedAt = 1), isContact = true))
        }
        type(text)
        assertEquals("picked in \"$text\"", names.size, vm.mentions.value.size)
    }

    private suspend fun toggle(tag: String) = ui { assertTrue(vm.toggleFoodTag(tag)) }

    private fun posts() = relays.published.map { it.second }.filter { it.kind == 1 }.distinctBy { it.id }

    private suspend fun published(): NostrEvent {
        val before = posts().map { it.id }.toSet()
        ui { vm.publish(relays.pool, outboxRouter = phone.outbox, signer = signer) }
        withTimeout(20_000) { while (posts().none { it.id !in before }) delay(20) }
        return posts().single { it.id !in before }
    }

    /** The post reads [text], in which each `@Ben` and `@Ana` is a link, and tells exactly them. */
    private suspend fun assertPublished(name: String, text: String, tags: List<String> = emptyList()) {
        val post = published()
        val names = Regex("@(Ben|Ana)").findAll(text).map { it.groupValues[1] }.toList()
        val expected = names.fold(text) { t, who -> t.replace("@$who", "nostr:" + Nip19.nprofileEncode(people.getValue(who))) }
        assertEquals(name, expected, post.content)
        assertEquals(name, names.map(people::getValue).toSet(), post.tags.filter { it[0] == "p" }.map { it[1] }.toSet())
        assertEquals(name, tags, post.tags.filter { it[0] == "t" }.map { it[1] })
    }

    @Test fun `taking a tag out leaves every mention a mention`() = runBlocking {
        val notes = listOf(
            "#coffee @Ben soup #coffee end" to "@Ben soup end",
            "#coffee @Ben soup #coffee for @Ana #coffee" to "@Ben soup for @Ana",
            "@Ben likes #coffee and @Ana too, #coffee" to "@Ben likes and @Ana too,",
            "#coffee @Ben right after" to "@Ben right after",
            "right before @Ben #coffee" to "right before @Ben",
            "#coffee @Ben #coffee" to "@Ben",
            "First\n#COFFEE @Ben\n\n#coffee @Ana" to "First\n@Ben\n\n@Ana",
        )
        for ((before, after) in notes) {
            write(before)
            toggle("coffee")
            assertPublished(before, after)
        }
    }

    @Test fun `putting a tag in and typing on leaves every mention a mention`() = runBlocking {
        write("#coffee @Ben soup #coffee with @Ana")
        toggle("coffee")
        toggle("lunch")
        ui { type("Today: " + vm.content.value.text) }
        assertPublished("typed on", "Today: @Ben soup with @Ana #lunch", tags = listOf("lunch"))
    }

    @Test fun `a mention the member changes is plain text, the other one stays`() = runBlocking {
        write("#coffee @Ben and @Ana #coffee")
        ui { type(vm.content.value.text.replace("@Ben", "@Bn")) }
        toggle("coffee")
        assertPublished("changed", "@Bn and @Ana")
    }
}
