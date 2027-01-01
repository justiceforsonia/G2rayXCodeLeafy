package com.g2ray.client.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.g2ray.client.G2RayApplication
import com.g2ray.client.MainActivity
import com.g2ray.client.data.DirectTransfer
import com.g2ray.client.data.PortableSetup
import com.g2ray.client.model.ApiKeyKind
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.vpn.VpnEnginePreferences
import com.g2ray.client.vpn.VpnSettingsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Fills an empty app with made-up accounts. It never touches an app that has accounts. */
@RunWith(AndroidJUnit4::class)
class ShareSomeCodespacesDeviceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app = ApplicationProvider.getApplicationContext<G2RayApplication>()

    /** The app protects its windows against screenshots, so the dialog draws itself. */
    private fun picture(name: String) {
        val view = (compose.onNode(isDialog()).fetchSemanticsNode().root as ViewRootForTest).view.rootView
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(image))
            File(app.getExternalFilesDir(null), "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun received(): PortableSetup {
        compose.waitUntil(15_000L) { app.directSender.offer.value != null }
        return DirectTransfer.receiveOnThisPhone(app.directSender.offer.value!!.code)
    }

    private fun openSend() {
        compose.onNodeWithText("Send to another G2Ray").performScrollTo().performClick()
        compose.onNodeWithText("Who is it for?").assertIsDisplayed()
    }

    @Test fun theChosenCodespacesArriveAndNothingElse() {
        assumeTrue("Only for an app without accounts", app.accountRepository.accounts.value.isEmpty())
        val store = app.accountRepository
        val ids = listOf("Mine", "My standby", "Spare one", "Spare two").mapIndexed { i, name ->
            val host = "made-up-$i-443.app.github.dev"
            store.addAccount(name, "", "made-up-$i").id.also {
                store.importProfiles(it, listOf(VlessUriParser.parse(
                    "vless://11111111-1111-4111-8111-11111111111$i@$host:443?encryption=none&security=tls" +
                        "&sni=$host&host=$host&type=xhttp&path=/x$i&mode=packet-up&alpn=h2#C$i").getOrThrow()))
                if (i != 3) store.addApiKey(it, "API", "made-up-token-$i", kind = ApiKeyKind.GITHUB_TOKEN)
            }
        }
        store.selectAccount(ids[0])
        VpnEnginePreferences(app.secureStore).run { setStandbyAccountId(ids[1]); setDiagnosticsEnabled(true) }

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.onNodeWithContentDescription("Settings").performClick()
            openSend()
            picture("1-ask")
            assertNull("nothing is offered before the choice", app.directSender.offer.value)
            compose.onNodeWithText("For somebody else").performClick()
            compose.onNodeWithText("Continue").assertIsNotEnabled()
            compose.onNode(hasText("Spare two") and isToggleable()).performScrollTo().performClick()
            compose.onNode(hasText("Spare one") and isToggleable()).performScrollTo().performClick()
            compose.onNode(hasText("Main server there", substring = true)).assertExists()
            picture("2-choose")
            compose.onNodeWithText("Continue").performClick()
            val some = received()
            picture("3-send")
            compose.onNodeWithText("Send 2 Codespaces").assertIsDisplayed()
            assertEquals(listOf("Spare two", "Spare one"), some.accounts.map { it.displayName })
            assertEquals(listOf("made-up-token-2"), some.keys.map { it.encryptedValue })
            assertEquals(setOf(ids[2], ids[3]), some.profiles.map { it.accountId }.toSet())
            assertEquals(ids[3], some.selection.accountId)
            assertEquals(VpnSettingsSnapshot(standbyAccountId = ids[2]), some.settings)
            compose.onNodeWithText("Done").performClick()
            compose.waitUntil(5_000L) { app.directSender.offer.value == null }

            // The next time it asks again, and the full copy is still a full one.
            openSend()
            compose.onNodeWithText("For me: everything").performClick()
            val all = received()
            compose.onNodeWithText("Send everything").assertIsDisplayed()
            assertEquals(4, all.accounts.size)
            assertEquals(ids[1], all.settings.standbyAccountId)
            compose.onNodeWithText("Done").performClick()
        }
    }
}
