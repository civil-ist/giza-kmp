package mobi.giza.compose.ui.composable

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import mobi.giza.compose.ui.composable.widgets.UiTestTags
import kotlin.test.Test
import kotlin.test.assertFalse

/**
 * An open thread outlives the process (docs/thread-screen.md, Phase 1).
 *
 * A rotation keeps the view models and proves nothing, so this throws them away with the
 * composition, as a process death does, and the new ones have only what was saved to go
 * on. Done by hand: `StateRestorationTester` is not implemented on the desktop.
 */
@OptIn(ExperimentalTestApi::class)
class ChatThreadRestoreJvmTest {

    @Test
    fun `an open thread and its draft are back after the process is restored`() = runDesktopComposeUiTest(400, 900) {
        var registry = SaveableStateRegistry(restoredValues = null) { true }
        var store = ViewModelStore()
        var shown by mutableStateOf(true)
        setContent {
            // The same position both times, so every saved key matches on the way back.
            if (shown) {
                val owner = remember { object : ViewModelStoreOwner { override val viewModelStore = store } }
                CompositionLocalProvider(
                    LocalSaveableStateRegistry provides registry,
                    LocalViewModelStoreOwner provides owner,
                ) {
                    ThreadFixture.Room(onNavigateBack = {})
                }
            }
        }

        openFixtureThread()
        assertFalse(transcriptIsShown(), "on a phone the thread replaces the transcript")
        onNode(hasTestTag(UiTestTags.THREAD_COMPOSER_INPUT)).performTextInput("half a reply")

        val saved = runOnIdle { registry.performSave() }
        runOnIdle { shown = false }
        waitForIdle()
        store.clear()
        registry = SaveableStateRegistry(restoredValues = saved) { true }
        store = ViewModelStore()
        runOnIdle { shown = true }

        waitUntil(timeoutMillis = 5_000) { threadIsOpen() }
        assertFalse(transcriptIsShown())
        onNode(hasTestTag(UiTestTags.THREAD_COMPOSER_INPUT)).assertTextContains("half a reply")
    }
}
