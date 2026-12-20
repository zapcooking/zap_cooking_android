package cooking.zap.app.auth

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** An empty list starts a new account, so it must only ever mean an empty folder. */
class DriveBackupListTest {

    private val server = MockWebServer()
    private val drive by lazy { DriveBackupService(filesUrl = server.url("/files").toString()) }

    @After
    fun stop() = server.shutdown()

    private fun file(n: Int) = """{"id":"id$n","name":"wisp_bk_$n.bin"}"""

    @Test
    fun `every page of backups is read`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"nextPageToken":"p 2","files":[${file(1)}]}"""))
        server.enqueue(MockResponse().setBody("""{"files":[${file(2)}]}"""))
        assertEquals(listOf("id1", "id2"), drive.listBackups("token").map { it.fileId })
        assertNull(server.takeRequest().requestUrl!!.queryParameter("pageToken"))
        assertEquals("p 2", server.takeRequest().requestUrl!!.queryParameter("pageToken"))
    }

    @Test
    fun `an empty folder has no backups`() = runBlocking {
        for (body in listOf("""{"files":[]}""", "{}")) {
            server.enqueue(MockResponse().setBody(body))
            assertEquals(emptyList<DriveBackupService.BackupFile>(), drive.listBackups("token"))
        }
    }

    @Test
    fun `a reply that can't be read is an error, not an empty folder`() = runBlocking {
        for (body in listOf("", "<html>Sign in to Wi-Fi</html>", "[]")) {
            server.enqueue(MockResponse().setBody(body))
            try {
                drive.listBackups("token")
                fail("read as an empty folder: $body")
            } catch (_: IOException) {
            }
        }
    }
}
