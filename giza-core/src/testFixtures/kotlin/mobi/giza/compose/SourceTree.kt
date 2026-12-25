package mobi.giza.compose

import java.io.File

/**
 * The repository's Kotlin sources, for the tests that read them: "the repositories are built in one
 * place", "no regex uses a JVM-only brace", "a ceremony is opened from three screens".
 *
 * Before the library split (docs/giza-library.md, Phase 4) each of those read `src/` and saw the
 * whole app. Now the app is three modules, and a test that still read only its own would pass for
 * the code it no longer sees. So they read every module through here.
 */
object SourceTree {
    /** The modules that ship Kotlin: the engine, the screens, and the Giza app. */
    val MODULES = listOf("giza-core", "giza-ui", "composeApp")
    val MAIN_SETS = listOf("commonMain", "androidMain", "jvmMain", "iosMain")

    /** Gradle runs tests from the module directory; an IDE may run them from the root. */
    val repository: File =
        File("").absoluteFile.let { if (it.resolve("giza-core").isDirectory) it else it.parentFile }

    /** Every `.kt` file under [sets] of every module. */
    fun kotlinFiles(sets: List<String> = MAIN_SETS): List<File> =
        MODULES.flatMap { module ->
            sets.flatMap { set ->
                repository.resolve("$module/src/$set/kotlin").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            }
        }
}
