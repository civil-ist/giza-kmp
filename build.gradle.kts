plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.composeHotReload) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.ksp) apply false
}

/**
 * Empties compose-resources' Android asset directory before each copy.
 *
 * `copy<Variant>ComposeResourcesToAndroidAssets` copies into its output and never syncs it, so a
 * table under a package the module no longer uses stays there. composeApp's catalogue moved to
 * giza-ui when the library split, and checkouts built before that kept a December copy of
 * `mobi.giza.compose.resources/strings.commonMain.cvr` in composeApp's assets. App assets win the
 * merge over a library's, so the APK shipped the old table under giza-ui's new `Res` offsets, and
 * the first string read off the end of an entry crashed in Base64 decoding at launch.
 *
 * Gradle leaves out of its up-to-date check any file in an output directory that the task's last
 * run did not write, which is exactly what a stale table is, so the task is never up to date: the
 * copy is a few files, and the merge after it still compares by content.
 */
subprojects {
    tasks.matching { it.name.matches(Regex("copy\\w*ComposeResourcesToAndroidAssets")) }.configureEach {
        outputs.upToDateWhen { false }
        val outputDirectories = outputs.files
        doFirst {
            outputDirectories.forEach { directory -> directory.listFiles()?.forEach { it.deleteRecursively() } }
        }
    }
}