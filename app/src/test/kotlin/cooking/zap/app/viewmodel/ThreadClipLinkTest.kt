package cooking.zap.app.viewmodel

import android.app.Application
import android.content.SharedPreferences
import androidx.lifecycle.viewModelScope
import cooking.zap.app.bites.BiteDeletion
import cooking.zap.app.bites.BitePage
import cooking.zap.app.bites.PoolBiteRelays
import cooking.zap.app.bites.PoolBiteSender
import cooking.zap.app.nostr.Keys
import cooking.zap.app.nostr.LocalSigner
import cooking.zap.app.nostr.NostrEvent
import cooking.zap.app.nostr.NostrUriData
import cooking.zap.app.relay.FakeRelays
import cooking.zap.app.relay.SubscriptionManager
import cooking.zap.app.repo.EventRepository
import cooking.zap.app.repo.MetadataFetcher
import cooking.zap.app.repo.MuteRepository
import cooking.zap.app.repo.ProfileRepository
import cooking.zap.app.toRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** A link to a kind 22 Bite, opened with nothing saved, on made-up relays and accounts. */
@OptIn(ExperimentalCoroutinesApi::class)
class ThreadClipLinkTest {
    private val ana = Keys.generate()
    private val now = System.currentTimeMillis() / 1000 - 1000
    private val hint = "wss://hint.example"

    private val files = HashMap<String, SharedPreferences>()
    private val dir: File = kotlin.io.path.createTempDirectory("clip-link").toFile()
    private val app = object : Application() {
        override fun getSharedPreferences(name: String, mode: Int) = files.getOrPut(name) { FakeSharedPreferences() }
        override fun getFilesDir(): File = dir
    }
    private val relays = FakeRelays()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val profiles = ProfileRepository(app)
    private val mutes = MuteRepository(app)
    private val repo = EventRepository(profiles, mutes)
    private val thread = ThreadViewModel()
    private val deletion = BiteDeletion(PoolBiteRelays(relays.pool, retry = true), PoolBiteSender(relays.pool))

    @Before fun up() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun down() {
        thread.viewModelScope.cancel()
        scope.cancel()
        relays.close()
        dir.deleteRecursively()
        Dispatchers.resetMain()
    }

    private fun event(kind: Int, tags: List<List<String>>, at: Long = now) =
        NostrEvent.create(ana.privkey, ana.pubkey, kind, "", tags, at)

    private fun clip() = event(22, listOf(listOf("imeta", "url https://v.example/1.mp4", "m video/mp4"), listOf("t", "foodstr")))

    private fun open(id: String, findClip: (suspend (String) -> NostrEvent?)?) {
        val router = relays.outboxRouter(LocalSigner(ana.privkey, ana.pubkey).pubkeyHex)
        val subs = SubscriptionManager(relays.pool)
        thread.loadThread(
            id, repo, relays.pool, router, subs,
            MetadataFetcher(relays.pool, router, subs, profiles, repo, scope, Dispatchers.Default), mutes,
            findClip = findClip,
        )
    }

    @Test fun `the clip opens from the relay its link names`() = runBlocking {
        val clip = clip()
        relays.events += "hint.example" to clip
        assertNull(repo.getEvent(clip.id))
        open(clip.id) { deletion.findClip(it, listOf(hint))?.clip }
        assertEquals(clip, withTimeout(20_000) { thread.rootEvent.first { it != null } })
        assertEquals(BitePage.SHOWN, withTimeout(20_000) { deletion.watch(clip, listOf(hint)).toList() }.last())
    }

    @Test fun `a deleted clip that a relay still serves is said to be deleted`() = runBlocking {
        val clip = clip()
        relays.events += listOf("hint.example" to clip, "nos.lol" to event(5, listOf(listOf("e", clip.id)), now + 5))
        open(clip.id) { deletion.findClip(it, listOf(hint))?.clip }
        val found = withTimeout(20_000) { thread.rootEvent.first { it != null } }!!
        assertEquals(BitePage.DELETED, withTimeout(20_000) { deletion.watch(found, listOf(hint)).toList() }.last())
    }

    @Test fun `a clip no relay has ends the wait`() = runBlocking {
        open(clip().id) { deletion.findClip(it, listOf(hint))?.clip }
        withTimeout(40_000) { thread.isLoading.first { !it } }
        assertNull(thread.rootEvent.value)
    }

    @Test fun `a saved post isn't looked for as a clip`() {
        val note = event(1, emptyList())
        repo.cacheEvent(note)
        var asked = false
        open(note.id) { asked = true; null }
        assertEquals(note, thread.rootEvent.value)
        assertTrue(!asked)
    }

    @Test fun `a link's relays go with it, and a link without any is as before`() {
        val id = "ab".repeat(32)
        assertEquals("thread/$id", NostrUriData.NoteRef(id).toRoute())
        assertEquals(
            "thread/$id?relays=wss%3A%2F%2Fhint.example%2Cwss%3A%2F%2Fnos.lol",
            NostrUriData.NoteRef(id, listOf(hint, "wss://nos.lol")).toRoute(),
        )
    }
}
