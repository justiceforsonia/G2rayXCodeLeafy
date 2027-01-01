package com.g2ray.client.update

import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import retrofit2.Response

internal class FakeVersions(
    private val heads: Map<String, String> = emptyMap(),
    /** commits after the app's own version, or null if the histories went apart */
    private val ahead: Map<String, Int?> = emptyMap(),
    private val refusedToken: String? = null
) : ProjectVersionsApi {
    val codespaces = mutableMapOf<String, ArrayDeque<String>>()
    var repositories = mutableMapOf<String, String>()
    val reads = mutableListOf<String>()
    /** repository and token of every comparison */
    val compared = mutableListOf<String>()

    override suspend fun codespace(codespace: String, auth: String): Response<CodespaceDocument> {
        reads += codespace
        val states = codespaces[codespace]
        val state = states?.let { if (it.size > 1) it.removeFirst() else it.firstOrNull() } ?: "Available"
        return Response.success(CodespaceDocument(codespace, state, RepositoryName(repositories[codespace])))
    }

    override suspend fun main(owner: String, repo: String, auth: String): Response<RefDocument> =
        heads["$owner/$repo"]?.takeIf { auth != "Bearer $refusedToken" }?.let { Response.success(RefDocument(CommitDocument(it))) }
            ?: Response.error(404, "".toResponseBody())

    override suspend fun compare(owner: String, repo: String, range: String, auth: String): Response<CompareDocument> {
        compared += "$owner ${auth.removePrefix("Bearer ")}"
        val head = range.substringAfter("...")
        if (head !in ahead || auth == "Bearer $refusedToken") return Response.error(404, "".toResponseBody())
        val steps = ahead[head]
        return Response.success(if (steps == null) CompareDocument("diverged", 27) else
            CompareDocument(if (steps > 0) "ahead" else "behind", steps))
    }
}

class NewestVersionTest {
    private fun commit(letter: Char) = letter.toString().repeat(40)
    private val app = commit('a')

    @Test
    fun theVersionThatContinuesTheAppsOwnWins() = runTest {
        val api = FakeVersions(
            heads = mapOf("pub/G2" to app, "new/G2" to commit('b'), "old/G2" to commit('c'), "own/G2" to commit('d')),
            ahead = mapOf(commit('b') to 3, commit('c') to 0, commit('d') to null)
        )
        val found = NewestVersion(api, "pub/G2", app)
            .find(listOf("t"), mapOf("new/G2" to "t1", "old/G2" to "t2", "own/G2" to "t3"))
        assertEquals(ProjectVersion("new/G2", commit('b')), found)
    }

    @Test
    fun withoutANewerOneThePublishersVersionIsUsed() = runTest {
        val api = FakeVersions(heads = mapOf("pub/G2" to app, "own/G2" to commit('d')), ahead = mapOf(commit('d') to null))
        assertEquals(ProjectVersion("pub/G2", app),
            NewestVersion(api, "pub/G2", app).find(listOf("t"), mapOf("own/G2" to "t3")))
    }

    @Test
    fun anOlderVersionIsNeverInstalledOverANewerOne() = runTest {
        // The publisher is behind the app, or has gone another way. Either would be a step back.
        for (steps in listOf(0, null)) for (revision in listOf(app, "$app-local")) {
            val api = FakeVersions(heads = mapOf("pub/G2" to commit('b')), ahead = mapOf(commit('b') to steps))
            assertThrows(IOException::class.java) {
                kotlinx.coroutines.runBlocking { NewestVersion(api, "pub/G2", revision).find(listOf("t"), emptyMap()) }
            }
        }
    }

    @Test
    fun aLocalBuildStillFindsNewerVersions() = runTest {
        val api = FakeVersions(heads = mapOf("pub/G2" to app, "new/G2" to commit('b')), ahead = mapOf(commit('b') to 1))
        assertEquals("new/G2", NewestVersion(api, "pub/G2", "$app-local").find(listOf("t"), mapOf("new/G2" to "t1")).repository)
    }

    @Test
    fun aSuspendedAccountDoesNotHideThePublishersVersion() = runTest {
        val api = FakeVersions(heads = mapOf("pub/G2" to commit('b')), ahead = mapOf(commit('b') to 1), refusedToken = "suspended")
        assertEquals(ProjectVersion("pub/G2", commit('b')),
            NewestVersion(api, "pub/G2", app).find(listOf("suspended", "good"), emptyMap()))
    }

    /** Otherwise GitHub could tell from the tokens which accounts belong together. */
    @Test
    fun noAccountAsksAboutTheRepositoryOfAnotherOne() = runTest {
        val api = FakeVersions(
            heads = mapOf("pub/G2" to app, "old/G2" to commit('c'), "own/G2" to commit('d'), "lost/G2" to commit('e')),
            ahead = mapOf(commit('c') to 0, commit('d') to null))
        val accounts = mapOf("old/G2" to "t1", "own/G2" to "t2", "lost/G2" to "t3")
        assertEquals("pub/G2", NewestVersion(api, "pub/G2", app).find(accounts.values.toList(), accounts).repository)
        assertEquals(listOf("old t1", "own t2", "lost t3"), api.compared)
        // A clear answer about the publisher is not asked for again with the next token either.
        val behind = FakeVersions(heads = mapOf("pub/G2" to commit('b')), ahead = mapOf(commit('b') to 0))
        assertThrows(IOException::class.java) {
            kotlinx.coroutines.runBlocking { NewestVersion(behind, "pub/G2", app).find(listOf("t1", "t2"), emptyMap()) }
        }
        assertEquals(listOf("pub t1"), behind.compared)
    }

    @Test
    fun aLostPublisherAccountDoesNotStopUpdates() = runTest {
        val api = FakeVersions(heads = mapOf("new/G2" to commit('b')), ahead = mapOf(commit('b') to 1))
        assertEquals("new/G2", NewestVersion(api, "pub/G2", app).find(listOf("t"), mapOf("new/G2" to "t1")).repository)
        assertThrows(IOException::class.java) {
            kotlinx.coroutines.runBlocking { NewestVersion(FakeVersions(), "pub/G2", app).find(listOf("t"), emptyMap()) }
        }
    }
}
