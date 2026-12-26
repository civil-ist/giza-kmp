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
    /** The modules that ship Kotlin: the Marmot core, the engine, the screens, and the Giza app. */
    val MODULES = listOf("giza-marmot-core", "giza-core", "giza-ui", "composeApp")
    val LIBRARY_MODULES = listOf("giza-marmot-core", "giza-core", "giza-ui")
    val MAIN_SETS = listOf("commonMain", "androidMain", "jvmMain", "iosMain")
    private val MULTIPLATFORM_MODULES = setOf("giza-core", "giza-ui", "composeApp")

    /** Gradle runs tests from the module directory; an IDE may run them from the root. */
    val repository: File =
        File("").absoluteFile.let { if (it.resolve("giza-core").isDirectory) it else it.parentFile }

    /** Every `.kt` file under [sets] of every module in [modules]. */
    fun kotlinFiles(sets: List<String> = MAIN_SETS, modules: List<String> = MODULES): List<File> =
        modules.flatMap { module ->
            val moduleDir = repository.resolve(module)
            require(moduleDir.isDirectory) {
                "missing module directory: $module under ${repository.absolutePath}"
            }
            require(moduleDir.resolve("src/commonMain/kotlin").isDirectory) {
                "missing commonMain/kotlin for $module under ${repository.absolutePath}"
            }
            sets.flatMap { set ->
                val dir = moduleDir.resolve("src/$set/kotlin")
                if (!dir.isDirectory) {
                    require(module !in MULTIPLATFORM_MODULES || set !in MAIN_SETS) {
                        "missing source directory: $module/src/$set/kotlin under ${repository.absolutePath}"
                    }
                    emptyList()
                } else {
                    dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
                }
            }
        }
}
