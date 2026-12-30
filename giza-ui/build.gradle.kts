import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/**
 * The screens: view models, the navigation graph, the theme system and the string catalogue, over
 * giza-core (docs/giza-library.md, Phase 4). A host draws them under its own name and colours
 * (`GizaHost`, `GizaTheme`); nothing here names an app (`docs/scripts/brand-audit.sh`).
 */
plugins {
    `maven-publish`
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinPluginSerialization)
}


// The engine's immutable models are stable to this module's composables, so unchanged rows skip
// (docs/android-performance.md, Phase 3.2).
composeCompiler {
    stabilityConfigurationFiles.add(project.layout.projectDirectory.file("compose-stability.conf"))
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
        publishLibraryVariants("release")
    }

    // The public surface, dumped and checked (docs/giza-library.md, D13): a change to what a host can
    // call shows up in review as a diff of the dump under api/. `./gradlew :<module>:updateKotlinAbi`
    // after an intended change. The iOS klibs join the dump only from a mac build.
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation {}


    if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
        iosArm64()
        iosSimulatorArm64()
    }

    jvm()

    sourceSets {
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.zxing.android.embedded)
            implementation(libs.concentus)
        }
        commonMain.dependencies {
            api(projects.gizaCore)

            api(libs.androidx.lifecycle.viewmodelCompose)
            api(libs.androidx.lifecycle.runtimeCompose)

            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor3)

            api(libs.compose.runtime)
            api(libs.compose.foundation)
            api(libs.compose.material3)
            api(libs.compose.material3.adaptive)
            api(libs.compose.material3.adaptive.navigation.suite)
            implementation(libs.compose.material.icons.core)
            implementation(libs.compose.material.icons.extended)
            api(libs.compose.ui)
            api(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)

            implementation(libs.filekit.dialogs.compose)
            api(libs.navigation.compose)
            implementation(libs.navigationevent.compose)
            implementation(libs.qrose)
            implementation(libs.androidx.datastore.preferences)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutinesTest)
        }
        jvmTest {
            // The fixtures giza-core's tests share with these (docs/giza-library.md, Phase 4).
            kotlin.srcDir(rootProject.layout.projectDirectory.dir("giza-core/src/testFixtures/kotlin"))
            dependencies {
                // A layout modifier cannot be asserted by reading it: `readableContent()` is checked
                // by measuring a real composition.
                implementation(compose.desktop.uiTestJUnit4)
                implementation(compose.desktop.currentOs)
                implementation(libs.kotlin.testJunit)
            }
        }
        jvmMain.dependencies {
            implementation(libs.kotlinx.coroutinesSwing)
            implementation(libs.concentus)
        }
    }
}

// Local Android unit tests use the JVM loader; keep the custom ChillDKG fork's JVM native library.
afterEvaluate {
    configurations.matching { it.name.endsWith("UnitTestImplementation") }.forEach { config ->
        config.exclude(group = "fr.acinq.secp256k1", module = "secp256k1-kmp-jni-android")
        dependencies.add(config.name, "fr.acinq.secp256k1:secp256k1-kmp-jni-jvm:0.24.0")
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink>().configureEach {
    if (name.startsWith("linkRelease")) {
        toolOptions.freeCompilerArgs.add("-Xdisable-phases=RemoveRedundantCallsToStaticInitializersPhase")
    }
}

android {
    namespace = "mobi.giza.compose.ui"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    debugImplementation(libs.compose.uiTooling)
}

/**
 * Pinned, not derived (docs/giza-rebrand.md, D6): the package every screen imports `Res` from.
 * It is the library's catalogue now, and stays `mobi.giza.compose.resources` so that the move from
 * composeApp changes no import.
 */
compose.resources {
    packageOfResClass = "mobi.giza.compose.resources"
    publicResClass = true
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val defaultParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    maxParallelForks = providers.gradleProperty("giza.testMaxParallelForks")
        .map { it.toInt() }
        .orElse(defaultParallelForks)
        .get()
        .coerceAtLeast(1)
}

/**
 * giza-core's internals, for these tests only (docs/giza-library.md, Phase 4). The tests that drive
 * a view model against a real engine reach for the engine's `...ForTest` hooks, which are `internal`
 * so that a host cannot. Kotlin's friend paths let one compilation see another module's internals
 * without making them public API.
 */
val gizaCoreFriendPaths = provider {
    val core = project(":giza-core").layout.buildDirectory
    listOf(
        core.dir("classes/kotlin/jvm/main").get().asFile,
        // The jar is versioned since Phase 6 (giza.version); a friend path has to name it exactly.
        core.file("libs/giza-core-jvm-${providers.gradleProperty("giza.version").get()}.jar").get().asFile,
        core.file("libs/giza-core-jvm.jar").get().asFile,
    ).joinToString(",") { it.absolutePath }
}
kotlin.jvm().compilations.named("test") {
    compileTaskProvider.configure {
        compilerOptions.freeCompilerArgs.addAll(gizaCoreFriendPaths.map { listOf("-Xfriend-paths=$it") })
    }
}

/**
 * Publishing (docs/giza-library.md, Phase 6, and docs/library/adopting.md). Group `mobi.giza`, the
 * version from `giza.version`. No repository is named until the owners choose one (Q2): with
 * `-Pgiza.publish.url=…` (and `giza.publish.user`/`giza.publish.password`, or GIZA_PUBLISH_USER and
 * GIZA_PUBLISH_PASSWORD) it publishes there; without, `publishToMavenLocal` is what works.
 */
group = "mobi.giza"
version = providers.gradleProperty("giza.version").get()

publishing {
    repositories {
        providers.gradleProperty("giza.publish.url").orNull?.let { url ->
            maven {
                name = "gizaLibrary"
                this.url = uri(url)
                credentials {
                    username = providers.gradleProperty("giza.publish.user")
                        .orElse(providers.environmentVariable("GIZA_PUBLISH_USER")).orNull
                    password = providers.gradleProperty("giza.publish.password")
                        .orElse(providers.environmentVariable("GIZA_PUBLISH_PASSWORD")).orNull
                }
            }
        }
    }
}
