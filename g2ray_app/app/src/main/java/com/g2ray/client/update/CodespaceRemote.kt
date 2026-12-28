package com.g2ray.client.update

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** What a script inside a Codespace answered. */
internal data class RemoteResult(
    /** The script's own exit code, or null if it did not run to its end. */
    val exitCode: Int?,
    val values: Map<String, String> = emptyMap(),
    val rebuilding: Boolean = false,
    val error: String? = null,
    /** HTTP status if GitHub refused the request. */
    val httpCode: Int? = null
)

internal fun interface CodespaceRemote {
    suspend fun run(
        token: String, codespace: String, script: String, timeoutSeconds: Int, onPhase: (String) -> Unit
    ): RemoteResult
}

/**
 * Runs scripts in a Codespace with the bundled helper program (scripts/remote-helper).
 * It is a process of its own, so nothing it does can touch a running VPN.
 */
internal class CodespaceRemoteProcess(private val program: File, private val tempDir: File) : CodespaceRemote {
    val isAvailable: Boolean get() = program.isFile

    override suspend fun run(
        token: String, codespace: String, script: String, timeoutSeconds: Int, onPhase: (String) -> Unit
    ): RemoteResult = withContext(Dispatchers.IO) {
        if (!isAvailable) return@withContext RemoteResult(null, error = "This app was built without the update helper.")
        val process = try {
            ProcessBuilder(program.path).redirectErrorStream(true).directory(tempDir).apply {
                environment()["TMPDIR"] = tempDir.path
            }.start()
        } catch (error: IOException) {
            return@withContext RemoteResult(null, error = "The update helper could not start: ${error.message}")
        }
        try {
            coroutineScope {
                // Reading from a process cannot be cancelled, but it ends with the process.
                val guard = launch { try { awaitCancellation() } finally { process.destroy() } }
                val request = JSONObject().put("token", token).put("codespace", codespace).put("script", script)
                    .put("timeoutSeconds", timeoutSeconds).put("tempDir", tempDir.path)
                val result = try {
                    // The stream stays open, because the helper stops as soon as it is closed.
                    process.outputStream.write(request.toString().toByteArray())
                    process.outputStream.flush()
                    process.inputStream.bufferedReader().useLines { readEvents(it, onPhase) }
                } catch (_: IOException) {
                    RemoteResult(null)
                }
                currentCoroutineContext().ensureActive()
                guard.cancel()
                if (result.exitCode == null && result.error == null) result.copy(error = "The connection to the Codespace was lost.")
                else result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            process.destroy()
        }
    }

    companion object {
        internal fun readEvents(lines: Sequence<String>, onPhase: (String) -> Unit): RemoteResult {
            val values = linkedMapOf<String, String>()
            var result = RemoteResult(null)
            for (line in lines) {
                val event = runCatching { JSONObject(line) }.getOrNull() ?: continue
                val text = event.optString("text")
                when (event.optString("event")) {
                    "phase" -> onPhase(text)
                    "line" -> text.indexOf('=').takeIf { it > 0 }?.let { at ->
                        val key = text.substring(0, at)
                        if (key.all { it in 'a'..'z' }) values[key] = text.substring(at + 1).take(300)
                    }
                    "rebuild" -> result = result.copy(rebuilding = true)
                    "exit" -> result = result.copy(exitCode = event.optInt("code", 0))
                    "error" -> result = result.copy(error = text.take(300),
                        httpCode = event.optInt("code", 0).takeIf { it > 0 })
                }
            }
            return result.copy(values = values)
        }
    }
}
