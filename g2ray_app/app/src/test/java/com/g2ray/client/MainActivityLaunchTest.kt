package com.g2ray.client

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

class MainActivityLaunchTest {
    /** Opened from the notification or the tile first and from its icon later, the app ran twice, with two route scans. */
    @Test
    fun theIconReturnsToTheOpenPageInsteadOfAddingAnother() {
        val activities = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml")).getElementsByTagName("activity")
        val main = (0 until activities.length).map { activities.item(it) as Element }
            .single { it.getAttribute("android:name") == ".MainActivity" }
        assertEquals("singleTop", main.getAttribute("android:launchMode"))
    }
}
