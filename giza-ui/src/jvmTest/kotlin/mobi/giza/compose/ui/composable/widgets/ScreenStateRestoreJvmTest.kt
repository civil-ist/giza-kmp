package mobi.giza.compose.ui.composable.widgets

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import mobi.giza.compose.ui.theme.GizaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** A screen's loaded state, loaded twice below as a new process would load it. */
internal class RestoredScreenState

/**
 * A value saved inside one of [ScreenStateTransition]'s branches is back after a process
 * death.
 *
 * What a process death changes, for this, is the identity of the state's class: the next
 * process loads the same class into a new `Class` object with a new identity hash. Keyed on
 * the `KClass`, the branch's composite key followed that hash and nothing saved inside it
 * was ever restored, while a rotation, which keeps the process, restored everything.
 *
 * One JVM cannot give a class a second identity hash, so this gives it a second class
 * instead: the same bytes defined again by another class loader, which is exactly what the
 * next process has. The save goes into a hand-made registry and the restore comes out of
 * it, because `StateRestorationTester` is not implemented on the desktop.
 */
@OptIn(ExperimentalTestApi::class)
class ScreenStateRestoreJvmTest {

    @Test
    fun `a value saved inside a branch is restored under a newly loaded state class`() =
        runDesktopComposeUiTest(400, 600) {
            val before = RestoredScreenState()
            val after = loadedAgain(RestoredScreenState::class.java).getDeclaredConstructor().newInstance()
            // Otherwise this would prove nothing: the old key would match as well.
            assertNotEquals<Any>(before::class, after::class)
            assertNotEquals(before::class.hashCode(), after::class.hashCode())

            var registry = SaveableStateRegistry(restoredValues = null) { true }
            var state by mutableStateOf<Any>(before)
            var shown by mutableStateOf(true)
            var draft: MutableState<String>? = null
            setContent {
                // The same position both times, so the only thing that can move a saved
                // key is the branch's own key.
                if (shown) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                        GizaTheme {
                            ScreenStateTransition(state) {
                                draft = rememberSaveable { mutableStateOf("") }
                            }
                        }
                    }
                }
            }

            runOnIdle { draft!!.value = "half a reply" }
            val saved = runOnIdle { registry.performSave() }
            runOnIdle { shown = false }
            waitForIdle()
            registry = SaveableStateRegistry(restoredValues = saved) { true }
            runOnIdle {
                draft = null
                state = after
                shown = true
            }

            waitForIdle()
            assertEquals("half a reply", draft?.value)
        }

    /** [type] defined anew from its own bytes, as a fresh process would define it. */
    private fun <T> loadedAgain(type: Class<T>): Class<*> {
        val parent = type.classLoader
        val loader = object : ClassLoader(parent) {
            override fun loadClass(name: String, resolve: Boolean): Class<*> {
                if (name != type.name) return super.loadClass(name, resolve)
                synchronized(getClassLoadingLock(name)) {
                    findLoadedClass(name)?.let { return it }
                    val bytes = parent.getResourceAsStream(name.replace('.', '/') + ".class")!!
                        .use { it.readBytes() }
                    return defineClass(name, bytes, 0, bytes.size)
                }
            }
        }
        return loader.loadClass(type.name)
    }
}
