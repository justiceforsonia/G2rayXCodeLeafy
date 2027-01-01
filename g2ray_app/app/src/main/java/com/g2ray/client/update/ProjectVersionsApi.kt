package com.g2ray.client.update

import java.io.IOException
import retrofit2.Response
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path

internal class RepositoryName(val full_name: String? = null)
internal class CodespaceDocument(
    val name: String? = null, val state: String? = null, val repository: RepositoryName? = null
)
internal class CommitDocument(val sha: String? = null)
internal class RefDocument(val `object`: CommitDocument? = null)
internal class CompareDocument(val status: String? = null, val ahead_by: Int? = null)

internal interface ProjectVersionsApi {
    @GET("user/codespaces/{codespace}")
    suspend fun codespace(
        @Path("codespace") codespace: String, @Header("Authorization") auth: String
    ): Response<CodespaceDocument>

    @GET("repos/{owner}/{repo}/git/ref/heads/main")
    suspend fun main(
        @Path("owner") owner: String, @Path("repo") repo: String, @Header("Authorization") auth: String
    ): Response<RefDocument>

    // The second page has no file list, which would be several megabytes.
    @GET("repos/{owner}/{repo}/compare/{range}?per_page=1&page=2")
    suspend fun compare(
        @Path("owner") owner: String, @Path("repo") repo: String, @Path("range") range: String,
        @Header("Authorization") auth: String
    ): Response<CompareDocument>
}

internal data class ProjectVersion(val repository: String, val commit: String) {
    val short: String get() = commit.take(7)
}

/** Finds the newest published version. */
internal class NewestVersion(private val api: ProjectVersionsApi, private val publisher: String, appRevision: String) {
    // A build with uncommitted changes carries this mark. Its commit is still the right starting point.
    private val appCommit = appRevision.removeSuffix("-local").takeIf { COMMIT.matches(it) }

    /**
     * The publisher built into the app may be an account that the user has left. So every saved
     * account's repository counts too, but only if it continues the version from which this app was
     * built: an old account can have newer commits of its own that never became part of the project.
     * Anything else, the publisher's own version included, would be a step back and is refused.
     */
    suspend fun find(tokens: List<String>, repositories: Map<String, String>): ProjectVersion {
        val heads = linkedMapOf<String, ProjectVersion>()
        tokens.firstNotNullOfOrNull { head(publisher, it) }?.let { heads[it.commit] = it }
        val published = heads.values.firstOrNull()
        for ((repository, token) in repositories) {
            if (!repository.equals(publisher, ignoreCase = true)) {
                head(repository, token)?.let { heads.getOrPut(it.commit) { it } }
            }
        }
        val base = appCommit
        val newest = if (base == null) published else heads.values.mapNotNull { version ->
            // One of the accounts can be suspended, and GitHub then refuses its token everywhere, so any other may ask
            // about the publisher. An account's own repository is asked about only by itself: anything else would
            // tell GitHub which accounts belong together.
            val own = listOfNotNull(repositories[version.repository])
            val asking = if (version.repository.equals(publisher, ignoreCase = true)) (own + tokens).distinct() else own
            asking.firstNotNullOfOrNull { stepsAfter(base, version, it) }?.takeIf { it != BEHIND }?.let { version to it }
        }.maxByOrNull { it.second }?.first
        return newest ?: throw IOException(
            if (heads.isEmpty()) "The newest version could not be read from GitHub. Check the internet connection."
            else "GitHub shows no version that is as new as this app, so nothing was changed. Try again later."
        )
    }

    private suspend fun head(repository: String, token: String): ProjectVersion? {
        val (owner, name) = split(repository) ?: return null
        val commit = read { api.main(owner, name, bearer(token)) }?.`object`?.sha ?: return null
        return ProjectVersion(repository, commit).takeIf { COMMIT.matches(commit) }
    }

    /** Null without an answer, [BEHIND] if this version does not continue [base]. */
    private suspend fun stepsAfter(base: String, version: ProjectVersion, token: String): Int? {
        if (base == version.commit) return 0
        val (owner, name) = split(version.repository) ?: return null
        val answer = read { api.compare(owner, name, "$base...${version.commit}", bearer(token)) } ?: return null
        return answer.ahead_by?.takeIf { answer.status == "ahead" && it > 0 } ?: BEHIND
    }

    private suspend fun <T> read(request: suspend () -> Response<T>): T? = try {
        request().let { if (it.isSuccessful) it.body() else { it.errorBody()?.close(); null } }
    } catch (_: IOException) {
        null
    } catch (_: com.squareup.moshi.JsonDataException) {
        null
    }

    companion object {
        private const val BEHIND = -1
        private val COMMIT = Regex("[0-9a-f]{40}")
        private val REPOSITORY = Regex("([A-Za-z0-9][A-Za-z0-9-]{0,38})/([A-Za-z0-9._-]{1,100})")
        fun bearer(token: String) = "Bearer ${token.trim()}"
        fun split(repository: String): Pair<String, String>? =
            REPOSITORY.matchEntire(repository)?.destructured?.let { (owner, name) -> owner to name }
    }
}
