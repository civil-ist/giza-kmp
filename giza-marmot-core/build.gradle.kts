import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `maven-publish`
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlinMultiplatform)
}

kotlin {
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
        commonMain.dependencies {
            api(libs.vitorpamplona.quartz)
            api(libs.vitorpamplona.marmot)
            api(libs.vitorpamplona.mls)
            api(libs.vitorpamplona.crypto)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutinesTest)
        }
    }
}

// Local Android unit tests run on the JVM. Keep the Android loader and its System.loadLibrary
// fallback off that classpath so quartz loads the custom fork's packaged JVM native library instead.
afterEvaluate {
    configurations.matching { it.name.endsWith("UnitTestImplementation") }.forEach { config ->
        config.exclude(group = "fr.acinq.secp256k1", module = "secp256k1-kmp-jni-android")
        dependencies.add(config.name, "fr.acinq.secp256k1:secp256k1-kmp-jni-jvm:0.24.0")
    }
}

android {
    namespace = "mobi.giza.marmot.core"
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
            // Quartz logs through android.util.Log on malformed-input error paths. Default values
            // let the assertions reach the behavior under test rather than fail on the log call.
            isReturnDefaultValues = true
        }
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
