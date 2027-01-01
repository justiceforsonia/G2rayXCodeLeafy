package com.g2ray.client.network

import com.g2ray.client.update.ProjectVersionsApi
import com.squareup.moshi.JsonDataException

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Path
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

interface GitHubCodespacesApiService {
    @GET("user/codespaces/{codespaceName}")
    suspend fun getCodespace(
        @Path("codespaceName") codespaceName: String,
        @Header("Authorization") authorization: String
    ): Response<GitHubCodespaceResponse>

    @POST("user/codespaces/{codespaceName}/start")
    suspend fun startCodespace(
        @Path("codespaceName") codespaceName: String,
        @Header("Authorization") authorization: String
    ): Response<GitHubCodespaceResponse>
}

interface GitHubCodespaceStopApiService {
    @POST("user/codespaces/{codespaceName}/stop")
    suspend fun stopCodespace(
        @Path("codespaceName") codespaceName: String,
        @Header("Authorization") authorization: String
    ): Response<GitHubCodespaceResponse>
}

data class GitHubCodespaceResponse(
    val name: String? = null,
    val state: String? = null,
    val pending_operation: Boolean? = null,
    val last_used_at: String? = null,
    val idle_timeout_minutes: Int? = null,
    val retention_period_minutes: Int? = null,
    val retention_expires_at: String? = null
)

internal fun GitHubCodespaceResponse?.confirmsStoppedCodespace(expectedName: String): Boolean =
    this != null && name == expectedName && pending_operation == false &&
        state?.trim()?.lowercase() in setOf("shutdown", "stopped")

private val githubTimestamp = Regex("""(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)(?:\.\d{1,9})?(Z|[+-]\d\d:\d\d)""")

internal fun GitHubCodespaceResponse.lastUsedEpochMs(): Long? {
    val match = last_used_at?.let(githubTimestamp::matchEntire) ?: return null
    val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).apply { isLenient = false }
    return runCatching { format.parse(match.groupValues[1] + match.groupValues[2])?.time }.getOrNull()
}

// GitHub can return HTTP 200 with a new last_used_at but the *old* Shutdown
// state. Only a later, matching Available session can complete this evidence.
private fun pendingStartSession(
    name: String,
    before: GitHubCodespaceResponse,
    reply: Response<GitHubCodespaceResponse>
): String? {
    if (reply.code() != 200 || !before.confirmsStoppedCodespace(name)) return null
    val body = reply.body() ?: return null
    if (body.name != name || body.state?.lowercase() !in setOf("shutdown", "stopped", "queued")) return null
    val previous = before.lastUsedEpochMs() ?: return null
    val started = body.lastUsedEpochMs() ?: return null
    val providerTime = reply.headers().getDate("Date")?.time ?: return null
    return body.last_used_at?.takeIf { started > previous && providerTime - started in -2_000L..15_000L }
}

internal fun GitHubCodespaceResponse?.confirmsRunningSession(name: String, session: String): Boolean =
    this != null && this.name == name && pending_operation == false && last_used_at == session &&
        state?.trim()?.lowercase() in setOf("available", "running")

private data class GitHubErrorResponse(
    val message: String? = null,
    val documentation_url: String? = null
)

object GitHubNetwork {
    private const val API_BASE_URL = "https://api.github.com/"
    private const val API_VERSION = "2022-11-28"
    private const val ACCEPT = "application/vnd.github+json"
    private const val USER_AGENT = "G2Ray-Android/1.0"

    fun createApiService(
        loggingEnabled: Boolean,
        protectSocket: ((Socket) -> Boolean)? = null,
        dnsLookup: ((String) -> List<InetAddress>)? = null
    ): GitHubCodespacesApiService = createApiService(
        WorkerNetwork.createHttpClient(loggingEnabled, protectSocket, dnsLookup)
    )

    internal fun createApiService(
        httpClient: OkHttpClient,
        baseUrl: String = API_BASE_URL
    ): GitHubCodespacesApiService = createRetrofit(httpClient, baseUrl)
        .create(GitHubCodespacesApiService::class.java)

    internal fun createStopApiService(
        loggingEnabled: Boolean,
        protectSocket: ((Socket) -> Boolean)? = null,
        dnsLookup: ((String) -> List<InetAddress>)? = null
    ): GitHubCodespaceStopApiService = createRetrofit(
        WorkerNetwork.createHttpClient(loggingEnabled, protectSocket, dnsLookup), API_BASE_URL
    ).create(GitHubCodespaceStopApiService::class.java)

    internal fun createProjectVersionsApi(): ProjectVersionsApi =
        createRetrofit(WorkerNetwork.createHttpClient(false), API_BASE_URL).create(ProjectVersionsApi::class.java)

    private fun createRetrofit(httpClient: OkHttpClient, baseUrl: String): Retrofit {
        val client = httpClient.newBuilder()
            // GitHub lifecycle calls are short control-plane requests. Keep a
            // stalled API path from making a user wait for the route deadline.
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val original = chain.request()
                val request = original.newBuilder()
                    .header("Accept", ACCEPT)
                    .header("X-GitHub-Api-Version", API_VERSION)
                    .header("User-Agent", USER_AGENT)
                if (original.method == "POST") {
                    val body = checkNotNull(original.body)
                    // Resolve an uncertain lifecycle mutation with status reads, not HTTP replay.
                    request.post(object : RequestBody() {
                        override fun contentType() = body.contentType()
                        override fun contentLength() = body.contentLength()
                        override fun isDuplex() = body.isDuplex()
                        override fun isOneShot() = true
                        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
                    })
                }
                chain.proceed(request.build())
            }
            .build()
        val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(MoshiConverterFactory.create(moshi))
            .build()
    }
}

enum class GitHubCodespacePhase {
    CHECKING,
    STARTING,
    WAITING
}

data class GitHubCodespaceProgress(
    val phase: GitHubCodespacePhase,
    val message: String,
    val attempt: Int,
    val retryAfterMs: Long? = null
)

enum class GitHubStartProvenance {
    NO_START_SENT,
    START_SENT_ACKNOWLEDGED,
    START_OUTCOME_AMBIGUOUS
}

sealed interface GitHubCodespaceOutcome {
    val startProvenance: GitHubStartProvenance

    data class Ready(
        val response: GitHubCodespaceResponse,
        val alreadyAvailable: Boolean = false,
        override val startProvenance: GitHubStartProvenance = GitHubStartProvenance.NO_START_SENT
    ) : GitHubCodespaceOutcome

    data class Failed(
        val message: String,
        val controlPlaneUnavailable: Boolean = false,
        val httpCode: Int? = null,
        val response: GitHubCodespaceResponse? = null,
        val retryAllowed: Boolean = wakeHttpFailureRetryAllowed(httpCode),
        val retryAfterMs: Long? = null,
        override val startProvenance: GitHubStartProvenance = GitHubStartProvenance.NO_START_SENT
    ) : GitHubCodespaceOutcome

    data class TimedOut(
        val message: String,
        val idlePreflightOnly: Boolean = false,
        override val startProvenance: GitHubStartProvenance = GitHubStartProvenance.NO_START_SENT
    ) : GitHubCodespaceOutcome
}

class GitHubCodespaceCoordinator(
    private val apiService: GitHubCodespacesApiService,
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) {
    private val errorAdapter = Moshi.Builder()
        .add(KotlinJsonAdapterFactory())
        .build()
        .adapter(GitHubErrorResponse::class.java)
    private val retryBoundaries = mutableMapOf<ByteString, WakeRetryCooldown>()

    /** When GitHub accepted the start of a Codespace that was not seen running since. */
    private val acceptedStarts = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @Synchronized
    private fun rememberRetryBoundary(credential: ByteString, delayMs: Long?) {
        if (delayMs == null || delayMs <= 0L) return
        retryBoundaries.entries.removeAll { (it.value.remainingMs() ?: 0L) <= 0L }
        retryBoundaries.getOrPut(credential) { WakeRetryCooldown(nowMs) }.record(delayMs)
    }

    @Synchronized
    private fun deferredByRetryBoundary(credential: ByteString): GitHubCodespaceOutcome.Failed? {
        val remainingMs = retryBoundaries[credential]?.remainingMs() ?: return null
        if (remainingMs <= 0L) {
            retryBoundaries.remove(credential)
            return null
        }
        return GitHubCodespaceOutcome.Failed(
            "Waiting for GitHub's requested retry delay.",
            retryAfterMs = remainingMs
        )
    }

    private fun rememberPrimaryLimit(credential: ByteString, response: Response<GitHubCodespaceResponse>) {
        if (response.headers()["X-RateLimit-Remaining"] != "0") return
        rememberRetryBoundary(credential, rateLimitRetryAfterMs(
            retryAfter = response.headers()["Retry-After"],
            resetEpochSeconds = response.headers()["X-RateLimit-Reset"],
            nowEpochMs = nowEpochMs()
        ))
    }

    /** One optional read of the effective idle setting, off the startup path. */
    internal suspend fun readIdleStatus(codespaceName: String, token: String): GitHubCodespaceResponse? =
        withTimeoutOrNull(IDLE_STATUS_TIMEOUT_MS) {
            val normalizedToken = token.trim()
            if (normalizedToken.isEmpty() || codespaceName.isBlank()) return@withTimeoutOrNull null
            val credential = normalizedToken.encodeUtf8().sha256()
            if (deferredByRetryBoundary(credential) != null) return@withTimeoutOrNull null
            try {
                val response = apiService.getCodespace(codespaceName, "Bearer $normalizedToken")
                if (response.isSuccessful) {
                    rememberPrimaryLimit(credential, response)
                    response.body()
                } else {
                    failureFrom(response, credential)
                    null
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
        }

    suspend fun ensureAvailable(
        codespaceName: String,
        token: String,
        maxWaitMs: Long = 3 * 60 * 1000L,
        maxAttempts: Int = 90,
        reconcileUncertainWorkerWake: Boolean = false,
        prioritizeIdleWake: Boolean = false,
        requireExactIdentity: Boolean = false,
        mayStart: suspend () -> Boolean = { true },
        onStartProvenance: (GitHubStartProvenance) -> Unit = {},
        onStartLikelyOurs: () -> Unit = {},
        onProgress: (GitHubCodespaceProgress) -> Unit = {}
    ): GitHubCodespaceOutcome {
        val normalizedName = codespaceName.trim()
        val normalizedToken = token.trim()
        if (normalizedName.isEmpty()) {
            return GitHubCodespaceOutcome.Failed("GitHub Codespace name is empty.", retryAllowed = false)
        }
        if (normalizedToken.isEmpty()) {
            return GitHubCodespaceOutcome.Failed("GitHub token is empty.", retryAllowed = false)
        }

        val authorization = "Bearer $normalizedToken"
        val credential = normalizedToken.encodeUtf8().sha256()
        val startedAt = nowMs()
        var attempts = 0
        var startRequested = reconcileUncertainWorkerWake
        var startProvenance = if (reconcileUncertainWorkerWake) {
            GitHubStartProvenance.START_OUTCOME_AMBIGUOUS
        } else {
            GitHubStartProvenance.NO_START_SENT
        }
        fun recordStartProvenance(provenance: GitHubStartProvenance) {
            startProvenance = provenance
            onStartProvenance(provenance)
        }
        if (reconcileUncertainWorkerWake) {
            onStartProvenance(startProvenance)
        }
        var uncertainStartFailure: String? = if (reconcileUncertainWorkerWake) "Worker wake response was lost" else null
        var uncertainStoppedChecks = 0
        var consecutiveServerErrors = 0
        var busyStartDelayMs = POLL_INTERVAL_MS
        var firstRegularPollAtMs: Long? = null
        var pendingSession: String? = null
        suspend fun sleepBeforePoll(requestedMs: Long) {
            val remainingMs = (maxWaitMs - (nowMs() - startedAt)).coerceAtLeast(0L)
            val delayMs = minOf(requestedMs, remainingMs)
            if (delayMs > 0) sleep(delayMs)
        }
        // After the last attempt nobody asks here again, so whoever goes on need not wait. Not for a lost
        // or refused start: the next one would follow at once, and GitHub refuses those.
        suspend fun sleepUnlessLast(requestedMs: Long) {
            if (attempts < maxAttempts) sleepBeforePoll(requestedMs)
        }

        while (attempts < maxAttempts && nowMs() - startedAt < maxWaitMs) {
            deferredByRetryBoundary(credential)?.let { return it.copy(startProvenance = startProvenance) }
            attempts++
            onProgress(
                GitHubCodespaceProgress(
                    phase = if (startRequested) GitHubCodespacePhase.WAITING else GitHubCodespacePhase.CHECKING,
                    message = if (startRequested) {
                        "Waiting for GitHub to make the Codespace available..."
                    } else {
                        "Checking Codespace state with GitHub..."
                    },
                    attempt = attempts
                )
            )

            val idlePreflight = prioritizeIdleWake && attempts == 1
            val statusResponse = try {
                if (idlePreflight) {
                    withTimeoutOrNull(IDLE_STATUS_TIMEOUT_MS) {
                        apiService.getCodespace(normalizedName, authorization)
                    } ?: return GitHubCodespaceOutcome.TimedOut(
                        "GitHub did not confirm the Codespace status promptly.",
                        idlePreflightOnly = true,
                        startProvenance = startProvenance
                    )
                } else {
                    apiService.getCodespace(normalizedName, authorization)
                }
            } catch (_: JsonDataException) {
                return GitHubCodespaceOutcome.Failed(
                    "GitHub returned an invalid Codespace status.",
                    controlPlaneUnavailable = true,
                    startProvenance = startProvenance
                )
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                return GitHubCodespaceOutcome.Failed(
                    message = "Could not reach GitHub: ${error.localizedMessage ?: "network unavailable"}",
                    controlPlaneUnavailable = true,
                    startProvenance = startProvenance
                )
            }

            if (!statusResponse.isSuccessful) {
                firstRegularPollAtMs = null
                if (statusResponse.code() in 500..599) {
                    consecutiveServerErrors++
                    if (idlePreflight || consecutiveServerErrors >= 3 || statusResponse.headers()["Retry-After"] != null) {
                        return failureFrom(statusResponse, credential, controlPlaneUnavailable = true)
                            .copy(startProvenance = startProvenance)
                    }
                    sleepBeforePoll((consecutiveServerErrors * 1_000L).coerceAtMost(3_000L))
                    continue
                }
                return failureFrom(statusResponse, credential).copy(startProvenance = startProvenance)
            }
            rememberPrimaryLimit(credential, statusResponse)
            consecutiveServerErrors = 0

            val codespace = statusResponse.body()
            if (codespace == null || !identifiesCodespace(codespace, normalizedName) ||
                ((prioritizeIdleWake || requireExactIdentity) && codespace.name != normalizedName)
            ) {
                return GitHubCodespaceOutcome.Failed(
                    "GitHub status did not identify the requested Codespace state.",
                    controlPlaneUnavailable = true,
                    startProvenance = startProvenance
                )
            }
            val state = codespace.state.orEmpty().trim().lowercase()
            pendingSession?.let { session ->
                if (codespace.confirmsRunningSession(normalizedName, session)) {
                    recordStartProvenance(GitHubStartProvenance.START_SENT_ACKNOWLEDGED)
                } else if (codespace.last_used_at != session) {
                    pendingSession = null
                }
            }
            if (uncertainStartFailure != null &&
                (codespace.pending_operation == true || state !in setOf("shutdown", "stopped"))
            ) uncertainStoppedChecks = 0
            if (state !in setOf("shutdown", "stopped")) {
                acceptedStarts.remove(normalizedName)
            } else if (!startRequested && acceptedStarts[normalizedName]?.let { nowMs() - it < OLD_STATE_MS } == true) {
                // The recovery follows the early start at once, and GitHub still shows the old state.
                // If that lasts, the start was lost and has to be sent again.
                sleepBeforePoll(TRANSITION_POLL_INTERVAL_MS)
                continue
            }
            when (state) {
                "available" -> if (codespace.pending_operation != true) {
                    return GitHubCodespaceOutcome.Ready(
                        codespace,
                        alreadyAvailable = attempts == 1,
                        startProvenance = startProvenance
                    )
                }
                "running" -> if (codespace.pending_operation != true) {
                    return GitHubCodespaceOutcome.Ready(
                        codespace,
                        alreadyAvailable = attempts == 1,
                        startProvenance = startProvenance
                    )
                }
                "deleted", "archived", "failed" -> {
                    return GitHubCodespaceOutcome.Failed(
                        message = "Codespace state is ${codespace.state}; GitHub cannot start it.",
                        response = codespace,
                        retryAllowed = false,
                        startProvenance = startProvenance
                    )
                }
                "shutdown", "stopped" -> {
                    if ((prioritizeIdleWake || requireExactIdentity) && !startRequested &&
                        !codespace.confirmsStoppedCodespace(normalizedName)
                    ) {
                        return GitHubCodespaceOutcome.TimedOut(
                            "GitHub did not confirm that the Codespace has finished stopping.",
                            idlePreflightOnly = true,
                            startProvenance = startProvenance
                        )
                    }
                    if (uncertainStartFailure != null && codespace.pending_operation != true) {
                        uncertainStoppedChecks++
                        if (uncertainStoppedChecks >= 2) {
                            return GitHubCodespaceOutcome.Failed(
                                message = "GitHub start response was lost and the Codespace is still stopped: $uncertainStartFailure",
                                controlPlaneUnavailable = true,
                                response = codespace,
                                retryAfterMs = POLL_INTERVAL_MS,
                                startProvenance = startProvenance
                            )
                        }
                    }
                    if (!startRequested && codespace.pending_operation != true) {
                        deferredByRetryBoundary(credential)?.let { return it.copy(startProvenance = startProvenance) }
                        if (!mayStart()) {
                            return GitHubCodespaceOutcome.TimedOut(
                                "The Codespace is stopped and was left so.",
                                idlePreflightOnly = true,
                                startProvenance = startProvenance
                            )
                        }
                        onProgress(
                            GitHubCodespaceProgress(
                                phase = GitHubCodespacePhase.STARTING,
                                message = "Starting Codespace through GitHub...",
                                attempt = attempts
                            )
                        )
                        // From here on a cancel can come too late to stop the start.
                        currentCoroutineContext().ensureActive()
                        val startResponse = try {
                            apiService.startCodespace(normalizedName, authorization)
                        } catch (cancelled: CancellationException) {
                            onStartLikelyOurs()
                            throw cancelled
                        } catch (_: JsonDataException) {
                            onStartLikelyOurs()
                            startRequested = true
                            recordStartProvenance(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS)
                            uncertainStartFailure = "GitHub returned an invalid start response"
                            sleepBeforePoll(POLL_INTERVAL_MS)
                            continue
                        } catch (error: IOException) {
                            if (!neverSent(error)) onStartLikelyOurs()
                            currentCoroutineContext().ensureActive()
                            // The server may have accepted the POST even if its response was lost.
                            // Check status before allowing a later recovery attempt to retry it.
                            uncertainStartFailure = error.localizedMessage ?: "network unavailable"
                            startRequested = true
                            recordStartProvenance(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS)
                            sleepBeforePoll(POLL_INTERVAL_MS)
                            continue
                        }
                        val startRetryAfter = startResponse.headers()["Retry-After"]
                        val retryAfterMs = retryAfterDelayMs(startRetryAfter, nowEpochMs())
                        if (startResponse.isSuccessful) {
                            acceptedStarts[normalizedName] = nowMs()
                            rememberPrimaryLimit(credential, startResponse)
                            startRequested = true
                            val started = startResponse.body()
                            val startedState = started?.state.orEmpty().trim().lowercase()
                            // GitHub took this start, often still showing the old state. Only a server
                            // that is already up may have been started by someone else.
                            if (startedState !in setOf("available", "running") &&
                                (started?.name ?: normalizedName) == normalizedName) onStartLikelyOurs()
                            pendingSession = if (requireExactIdentity) {
                                pendingStartSession(normalizedName, codespace, startResponse)
                            } else null
                            if (pendingSession != null) {
                                recordStartProvenance(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS)
                            } else if (started == null || !identifiesCodespace(started, normalizedName) ||
                                (requireExactIdentity && started.name != normalizedName) ||
                                startedState !in setOf("starting", "available", "running")
                            ) {
                                recordStartProvenance(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS)
                                uncertainStartFailure = "GitHub returned an unconfirmed start response"
                            } else {
                                // An already running workspace could have been started by someone else.
                                // It is usable, but the caller cannot claim it for automatic cleanup.
                                recordStartProvenance(
                                    if (started.name == normalizedName && startedState == "starting")
                                        GitHubStartProvenance.START_SENT_ACKNOWLEDGED
                                    else GitHubStartProvenance.START_OUTCOME_AMBIGUOUS
                                )
                                if ((startedState == "available" || startedState == "running") &&
                                    started.pending_operation != true
                                ) {
                                    rememberRetryBoundary(credential, retryAfterMs)
                                    return GitHubCodespaceOutcome.Ready(started, startProvenance = startProvenance)
                                }
                                if (startedState == "starting" && startRetryAfter == null) {
                                    // Check early once after an acknowledged start. Keep the
                                    // normal cadence for later polls and ambiguous POST replies.
                                    firstRegularPollAtMs = nowMs() + POLL_INTERVAL_MS
                                    sleepUnlessLast(FIRST_CONFIRMED_START_POLL_MS)
                                    continue
                                }
                            }
                        } else if (startResponse.code() in setOf(304, 409)) {
                            startRequested = true
                            // Another transition was already in progress; do not claim start ownership.
                            recordStartProvenance(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS)
                        } else if (startResponse.code() in 500..599) {
                            // A start POST can be accepted even when its
                            // response is a 5xx. Poll status and never retry
                            // the state-changing POST in this operation.
                            onStartLikelyOurs()
                            startRequested = true
                            recordStartProvenance(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS)
                            uncertainStartFailure = "GitHub start returned HTTP ${startResponse.code()}"
                            if (startRetryAfter != null && retryAfterMs != 0L) {
                                return failureFrom(startResponse, credential, controlPlaneUnavailable = true)
                                    .copy(startProvenance = startProvenance)
                            }
                            sleepBeforePoll(POLL_INTERVAL_MS)
                            continue
                        } else if (refusedBecauseOthersStart(startResponse)) {
                            // Nothing was started, so asking again later is safe. Usually this very
                            // Codespace is starting: every profile of a phone wakes it when it stops.
                            recordStartProvenance(GitHubStartProvenance.START_OUTCOME_AMBIGUOUS)
                            sleepBeforePoll(maxOf(busyStartDelayMs, retryAfterMs ?: 0L))
                            busyStartDelayMs = (2 * busyStartDelayMs).coerceAtMost(MAX_BUSY_START_DELAY_MS)
                            continue
                        } else {
                            return failureFrom(startResponse, credential).copy(startProvenance = startProvenance)
                        }
                        if (retryAfterMs != null && retryAfterMs > 0L) {
                            rememberRetryBoundary(credential, retryAfterMs)
                            onProgress(GitHubCodespaceProgress(
                                phase = GitHubCodespacePhase.WAITING,
                                message = "Waiting before the next GitHub Codespace status check...",
                                attempt = attempts,
                                retryAfterMs = retryAfterMs
                            ))
                            sleepBeforePoll(maxOf(POLL_INTERVAL_MS, retryAfterMs))
                            continue
                        }
                    }
                }
            }

            val pollDelay = firstRegularPollAtMs?.let { (it - nowMs()).coerceAtLeast(0L) }
                // A lost start reply keeps the slower pace: GitHub can show the old state for seconds.
                ?: if (uncertainStartFailure == null && (startRequested || state in TRANSITION_STATES)) {
                    TRANSITION_POLL_INTERVAL_MS
                } else POLL_INTERVAL_MS
            firstRegularPollAtMs = null
            sleepUnlessLast(pollDelay)
        }

        return GitHubCodespaceOutcome.TimedOut(
            "GitHub did not make the Codespace available within ${maxWaitMs / 1000}s.",
            startProvenance = startProvenance
        )
    }

    private fun identifiesCodespace(response: GitHubCodespaceResponse, expectedName: String): Boolean =
        !response.state.isNullOrBlank() && (response.name == null || response.name == expectedName)

    /**
     * Without a connection GitHub got nothing. If the server runs then, somebody else started it. OkHttp tries
     * again by itself and keeps what failed before, which can be a request that did arrive.
     */
    private fun neverSent(error: IOException): Boolean =
        (listOf<Throwable>(error) + error.suppressed).all { it is UnknownHostException || it is ConnectException }

    /** GitHub sends this as a 400, like a request that can never succeed. */
    private fun refusedBecauseOthersStart(response: Response<GitHubCodespaceResponse>): Boolean =
        response.code() == 400 && runCatching {
            response.errorBody()?.source()?.peek()?.readUtf8()
        }.getOrNull()?.contains("starting at the same time", ignoreCase = true) == true

    private fun failureFrom(
        response: Response<GitHubCodespaceResponse>,
        credential: ByteString,
        controlPlaneUnavailable: Boolean = false
    ): GitHubCodespaceOutcome.Failed {
        val bodyMessage = runCatching {
            response.errorBody()?.string()?.let(errorAdapter::fromJson)?.message
        }.getOrNull()?.takeIf { it.isNotBlank() }
        // Told apart first: it can come with an empty request limit, but waiting never lifts it.
        val suspended = response.code() == 403 &&
            bodyMessage?.contains("account was suspended", ignoreCase = true) == true
        val rateLimited = response.code() == 429 || (response.code() == 403 && !suspended && (
                response.headers()["X-RateLimit-Remaining"] == "0" ||
                bodyMessage?.contains("secondary rate limit", ignoreCase = true) == true ||
                bodyMessage?.contains("abuse detection", ignoreCase = true) == true ||
                response.headers()["Retry-After"] != null
            ))
        val message = when (response.code()) {
            400 -> "GitHub rejected the Codespace lifecycle request."
            401 -> "GitHub token is invalid or expired."
            402 -> "GitHub quota or billing blocked the Codespace."
            403 -> if (suspended) {
                "GitHub suspended this account, so its Codespace cannot be started. " +
                    "A new token does not change that; only GitHub Support can."
            } else if (response.headers()["X-RateLimit-Remaining"] == "0") {
                val reset = response.headers()["X-RateLimit-Reset"]
                "GitHub API rate limit is exhausted${reset?.let { " until Unix time $it" }.orEmpty()}."
            } else if (rateLimited) {
                "GitHub temporarily limited this request. Wait and retry instead of changing the token."
            } else {
                "GitHub token needs Codespaces read and Codespaces lifecycle admin write permission."
            }
            404 -> "Codespace was not found, or this GitHub token cannot access it."
            409 -> "GitHub is already changing the Codespace state. Retry shortly."
            429 -> "GitHub API rate limit is active. Retry later."
            in 500..599 -> "GitHub Codespaces API is temporarily unavailable."
            else -> "GitHub Codespaces request failed with HTTP ${response.code()}."
        }
        return GitHubCodespaceOutcome.Failed(
            message = if (bodyMessage == null || message.contains(bodyMessage, ignoreCase = true)) {
                message
            } else {
                "$message GitHub: $bodyMessage"
            },
            controlPlaneUnavailable = controlPlaneUnavailable || response.code() in 500..599,
            httpCode = response.code(),
            retryAllowed = rateLimited || wakeHttpFailureRetryAllowed(response.code()),
            retryAfterMs = if (rateLimited ||
                (wakeHttpFailureRetryAllowed(response.code()) && response.headers()["Retry-After"] != null)
            ) {
                rateLimitRetryAfterMs(
                    response.headers()["Retry-After"],
                    response.headers()["X-RateLimit-Reset"].takeIf {
                        response.headers()["X-RateLimit-Remaining"] == "0"
                    },
                    nowEpochMs = nowEpochMs()
                )
            } else null
        ).also { rememberRetryBoundary(credential, it.retryAfterMs) }
    }

    private companion object {
        const val IDLE_STATUS_TIMEOUT_MS = 3_000L
        const val FIRST_CONFIRMED_START_POLL_MS = 1_000L
        const val POLL_INTERVAL_MS = 3_000L
        const val MAX_BUSY_START_DELAY_MS = 24_000L
        const val OLD_STATE_MS = 10_000L
        const val TRANSITION_POLL_INTERVAL_MS = 1_500L // while it is known to stop or start
        val TRANSITION_STATES = setOf("shuttingdown", "queued", "starting") // one can also be started elsewhere
    }
}
