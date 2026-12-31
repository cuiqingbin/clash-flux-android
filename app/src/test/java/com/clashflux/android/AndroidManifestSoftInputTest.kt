package com.clashflux.android

import androidx.compose.ui.unit.dp
import com.clashflux.android.ui.components.shouldStackResponsiveHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AndroidManifestSoftInputTest {
    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
    }

    private fun resolveManifestFile(): File {
        val candidates =
            listOf(
                File("src/main/AndroidManifest.xml"),
                File("app/src/main/AndroidManifest.xml"),
            )
        return candidates.firstOrNull { it.isFile }
            ?: error("AndroidManifest.xml not found in ${candidates.map { it.absolutePath }}")
    }

    @Test
    fun windowSoftInputModeAdjustResize_isDeclaredOnlyOnMainActivity() {
        val manifestFile = resolveManifestFile()
        val factory =
            DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
            }
        val document = factory.newDocumentBuilder().parse(manifestFile)

        val applications = document.getElementsByTagName("application")
        assertEquals("Expected exactly one <application> element", 1, applications.length)
        val application = applications.item(0) as Element
        assertFalse(
            "<application> must not declare android:windowSoftInputMode",
            application.hasAttributeNS(ANDROID_NS, "windowSoftInputMode"),
        )

        val activities = document.getElementsByTagName("activity")
        var mainActivity: Element? = null
        for (index in 0 until activities.length) {
            val activity = activities.item(index) as Element
            if (activity.getAttributeNS(ANDROID_NS, "name") == ".MainActivity") {
                mainActivity = activity
                break
            }
        }

        assertNotNull("Expected <activity android:name=\".MainActivity\">", mainActivity)
        assertEquals(
            "adjustResize",
            mainActivity!!.getAttributeNS(ANDROID_NS, "windowSoftInputMode"),
        )
    }

    @Test
    fun shouldStackResponsiveHeader_respectsWidthAndFontScaleThresholds() {
        assertFalse(
            shouldStackResponsiveHeader(
                availableWidth = 379.dp,
                stackThreshold = 300.dp,
                fontScale = 1.0f,
                fontScaleStackThreshold = 1.5f,
            ),
        )
        assertTrue(
            shouldStackResponsiveHeader(
                availableWidth = 288.dp,
                stackThreshold = 300.dp,
                fontScale = 1.0f,
                fontScaleStackThreshold = 1.5f,
            ),
        )
        assertTrue(
            shouldStackResponsiveHeader(
                availableWidth = 379.dp,
                stackThreshold = 300.dp,
                fontScale = 1.5f,
                fontScaleStackThreshold = 1.5f,
            ),
        )
        assertTrue(
            shouldStackResponsiveHeader(
                availableWidth = 379.dp,
                stackThreshold = 300.dp,
                fontScale = 2.0f,
                fontScaleStackThreshold = 1.5f,
            ),
        )
    }
}
