package mobi.giza.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.w3c.dom.Element

class MainActivityManifestAndroidTest {

    @Test
    fun `MainActivity declares windowSoftInputMode adjustResize for edge-to-edge IME insets`() {
        val manifestFile = listOf(
            File("src/androidMain/AndroidManifest.xml"),
            File("composeApp/src/androidMain/AndroidManifest.xml"),
        ).firstOrNull { it.isFile }
        assertNotNull(manifestFile, "Expected AndroidManifest.xml in composeApp module")

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val doc = factory.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val activities = doc.getElementsByTagName("activity")

        var mainActivity: Element? = null
        for (i in 0 until activities.length) {
            val element = activities.item(i) as? Element ?: continue
            if (element.getAttributeNS(androidNs, "name") == "mobi.giza.android.MainActivity") {
                mainActivity = element
                break
            }
        }
        val activity = assertNotNull(mainActivity, "MainActivity entry missing from AndroidManifest.xml")

        val modes = activity.getAttributeNS(androidNs, "windowSoftInputMode")
            .split('|')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        assertTrue("adjustResize" in modes, "Expected adjustResize in windowSoftInputMode, was $modes")
        assertFalse("adjustPan" in modes, "adjustPan conflicts with enableEdgeToEdge() + Compose imePadding()")
        assertFalse("adjustNothing" in modes, "adjustNothing suppresses Compose IME insets")
    }
}
