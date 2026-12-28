package com.g2ray.client.vpn

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.g2ray.client.update.CodespaceRemoteProcess
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The bundled helper has to start from the installed app and reach GitHub. Needs internet, no account. */
@RunWith(AndroidJUnit4::class)
class UpdateHelperDeviceTest {
    @Test
    fun theHelperRunsInTheAppAndGitHubAnswersIt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val helper = CodespaceRemoteProcess(
            File(context.applicationInfo.nativeLibraryDir, "libg2ray_remote.so"), context.cacheDir)
        assertTrue(helper.isAvailable)
        val result = helper.run("not-a-real-token", "no-such-codespace", "true\n", 30) { }
        assertNull(result.exitCode)
        assertEquals(result.error, 401, result.httpCode)
    }
}
