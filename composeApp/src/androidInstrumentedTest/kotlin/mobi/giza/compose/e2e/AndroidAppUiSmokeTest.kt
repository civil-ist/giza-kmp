package mobi.giza.compose.e2e

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import mobi.giza.android.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The full shipped app, launched and composed on the device -- not a runtime facade.
 * Uses the platform's Compose UI test rule against the real [MainActivity], so no debug
 * control surface has to exist in production for the harness to drive the UI.
 */
@RunWith(AndroidJUnit4::class)
class AndroidAppUiSmokeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun theShippedAppComposesAndRenders() {
        composeRule.waitForIdle()
        composeRule.onRoot().assertExists()
    }
}
