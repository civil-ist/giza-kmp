import java.net.URI
import java.security.MessageDigest
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

/**
 * The engine: database, identity storage, relays, sync, the managers, MLS, DKG/FROST, media and
 * WebTorrent, notification dispatch, `GizaRuntime`. No Compose (docs/giza-library.md, Phase 4).
 *
 * What a host runs without Giza's screens -- civil.ist, Curare, Mantra, the agent bridge. The line it
 * is cut along is the one `docs/scripts/layer-audit.sh` holds: nothing here names the screens, the
 * string catalogue or Compose.
 */
plugins {
    `maven-publish`
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.androidx.room3)
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinPluginSerialization)
    alias(libs.plugins.ksp)
}

/** The Skiko runtime for the machine running the tests: linux-x64, macos-arm64, windows-x64... */
val skikoHostTarget: String = run {
    val os = org.gradle.internal.os.OperatingSystem.current()
    val osName = when {
        os.isMacOsX -> "macos"
        os.isWindows -> "windows"
        else -> "linux"
    }
    val arch = when (System.getProperty("os.arch")) {
        "aarch64", "arm64" -> "arm64"
        else -> "x64"
    }
    "$osName-$arch"
}

/** webrtc-java's natives for the machine building: linux-x86_64, macos-aarch64, windows-x86_64... */
val webrtcJavaHostClassifier: String = run {
    val os = org.gradle.internal.os.OperatingSystem.current()
    val osName = when {
        os.isMacOsX -> "macos"
        os.isWindows -> "windows"
        else -> "linux"
    }
    val arch = when (System.getProperty("os.arch")) {
        "aarch64", "arm64" -> "aarch64"
        else -> "x86_64"
    }
    "$osName-$arch"
}

/**
 * iOS voice calls (docs/p2p-voice-calls.md, iOS): the binding to stasel/WebRTC's xcframework is
 * compiled only with `-Pgiza.ios.webrtc=true`, and only on a Mac. Off, iOS builds compile the
 * stand-in that offers no calls, so nothing changes for a build that does not ask.
 */
val iosWebRtc: Boolean = providers.gradleProperty("giza.ios.webrtc").orNull?.toBoolean() == true
val iosWebRtcDir = layout.buildDirectory.dir("webrtc-ios")
val iosWebRtcUrl = "https://github.com/stasel/WebRTC/releases/download/159.0.0/WebRTC-M159.xcframework.zip"
/** The checksum stasel's Package.swift pins for that zip. */
val iosWebRtcSha256 = "34c3be7fbb40818e1f56215d58998811771692c8324d4583a1237ecc6fbaffa7"

val fetchIosWebRtc = tasks.register("fetchIosWebRtc") {
    description = "Downloads stasel/WebRTC M159 for iOS calls and checks its SHA-256."
    val out = iosWebRtcDir
    outputs.dir(out)
    doLast {
        fun sha256(file: File): String = MessageDigest.getInstance("SHA-256").let { digest ->
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        val dir = out.get().asFile.apply { mkdirs() }
        val zip = File(dir, "WebRTC-M159.xcframework.zip")
        if (!zip.isFile || sha256(zip) != iosWebRtcSha256) {
            URI(iosWebRtcUrl).toURL().openStream().use { input -> zip.outputStream().use { input.copyTo(it) } }
        }
        val actual = sha256(zip)
        check(actual == iosWebRtcSha256) { "WebRTC-M159.xcframework.zip has SHA-256 $actual, not $iosWebRtcSha256" }
        project.copy {
            from(project.zipTree(zip))
            into(dir)
        }
    }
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


    // The same mac-only gate as composeApp's: secp256k1-kmp's cinterop, down the composite chain,
    // leaves no ios variant of lightning-kmp-app on a linux or windows host.
    if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
        listOf(iosArm64(), iosSimulatorArm64()).forEach { target ->
            if (iosWebRtc) {
                val slice = if (target.name == "iosArm64") "ios-arm64" else "ios-x86_64_arm64-simulator"
                target.compilations.getByName("main").cinterops.create("webrtc") {
                    definitionFile.set(project.file("src/nativeInterop/cinterop/webrtc.def"))
                    compilerOpts("-F${iosWebRtcDir.get().asFile}/WebRTC.xcframework/$slice")
                }
            }
        }
    }

    jvm()

    sourceSets {
        androidMain.dependencies {
            // The android secp256k1 natives, from source through the composite build: see the long
            // note this line had in composeApp/build.gradle.kts before Phase 4.
            implementation("fr.acinq.secp256k1:secp256k1-kmp-jni-android:0.24.0")
            // NIP-55's activity-result bridge to an external signer.
            implementation(libs.androidx.activity)
            // The periodic background sync (docs/notifications-and-background-sync.md, Phase 10).
            implementation(libs.androidx.work.runtime)
            implementation(libs.sqldelight.android.driver)
            // libwebrtc for voice calls (docs/p2p-voice-calls.md, D2).
            implementation(libs.webrtc.sdk.android)
            implementation(libs.androidx.core.telecom)
        }
        commonMain.dependencies {
            api(projects.gizaMarmotCore)
            api(libs.vitorpamplona.quartz)
            api(libs.vitorpamplona.marmot)
            api(libs.vitorpamplona.mls)
            api(libs.vitorpamplona.crypto)

            implementation(libs.androidx.datastore)
            implementation(libs.androidx.datastore.preferences)

            api(libs.androidx.room3.runtime)
            implementation(libs.androidx.sqlite.bundled)

            api(libs.kermit)
            api(libs.kotlinx.datetime)
            api(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.serialization.cbor)

            api(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.websockets)
            implementation(libs.ktor.serialization.kotlinx.json)

            // resolved via the lightning-kmp-app composite build (see settings.gradle.kts). Identity
            // storage still comes from here until giza-library Phase 1 vendors it.
            api("fr.acinq.phoenix:lightning-kmp-app:1.0.0")
            // resolved via the libtorrent-kmp composite build: files in chat over WebTorrent.
            implementation("ac.cinema.libtorrent:libtorrent-kmp:0.1.0")

            api(libs.okio)
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines.extensions)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutinesTest)
        }
        jvmTest {
            // Fixtures the engine's, the screens' and the app's tests share (docs/giza-library.md,
            // Phase 4): a source directory each of the three test source sets includes, rather than
            // three copies that drift.
            kotlin.srcDir(rootProject.layout.projectDirectory.dir("giza-core/src/testFixtures/kotlin"))
            dependencies {
                implementation(libs.kotlin.testJunit)
                // Skia's natives, for the thumbnail tests: what the host's compose.desktop brings.
                implementation("org.jetbrains.skiko:skiko-awt-runtime-$skikoHostTarget:${libs.versions.skiko.get()}")
            }
        }
        jvmMain.dependencies {
            // Skia, for Thumbnails.jvm.kt. Its natives come with the host's compose.desktop runtime.
            implementation(libs.skiko.awt)
            // Dispatchers.Main on desktop: IdentityWriter hands its result back on it.
            implementation(libs.kotlinx.coroutinesSwing)
            // Win32 MoveFileExW for crash-durable atomic replacement on Windows desktop.
            implementation(libs.jna.platform)
            // Argon2id for the desktop keystore bootstrap.
            implementation(libs.bouncycastle.prov)
            implementation(libs.sqldelight.sqlite.driver)
            // libwebrtc for voice calls (docs/p2p-voice-calls.md, D2): the API, and the natives
            // for the OS a desktop package is built on, as each package is built on its own OS.
            implementation(libs.webrtc.java)
            implementation("dev.onvoid.webrtc:webrtc-java:${libs.versions.webrtcJava.get()}:$webrtcJavaHostClassifier")
        }
        if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
            // The WebRTC binding and CallKit, or the stand-in that offers no calls (see iosWebRtc).
            iosMain {
                kotlin.srcDir(if (iosWebRtc) "src/iosWebRtcMain/kotlin" else "src/iosNoWebRtcMain/kotlin")
            }
            iosMain.dependencies {
                implementation(libs.sqldelight.native.driver)
                // CIO has no TLS on native; Darwin (NSURLSession) is the engine apple targets use.
                implementation(libs.ktor.client.darwin)
            }
        }
        androidInstrumentedTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlin.testJunit)
            implementation(libs.androidx.test.runner)
            implementation(libs.androidx.test.ext.junit)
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

// See composeApp/build.gradle.kts: Kotlin's release backend crashes linking ios binaries without it.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinNativeLink>().configureEach {
    if (name.startsWith("linkRelease")) {
        toolOptions.freeCompilerArgs.add("-Xdisable-phases=RemoveRedundantCallsToStaticInitializersPhase")
    }
}

android {
    namespace = "mobi.giza.compose.core"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // A development knob, not identity: extra DM relays for a test build, from `-Pgiza.dmRelays`
        // or GIZA_DM_RELAYS. It used to be the app's BuildConfig, which a library cannot see.
        val dmRelays = providers.gradleProperty("giza.dmRelays")
            .orElse(providers.environmentVariable("GIZA_DM_RELAYS"))
            .orElse("")
            .get()
            .trim()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "")
            .replace("\n", "")
        buildConfigField("String", "GIZA_DM_RELAYS", "\"$dmRelays\"")
        // The relay a test build uses in place of every other -- see `Relays.testRelay`. Empty
        // here, so every build type that does not set it has none.
        buildConfigField("String", "GIZA_TEST_RELAY", "\"\"")
    }
    buildTypes {
        getByName("debug") {
            // `-Pgiza.testRelay=wss://relay.e2e.test` for a device run of the round-robin
            // regression. Debug only: release keeps the empty default above whatever the
            // property says.
            val testRelay = providers.gradleProperty("giza.testRelay").orNull.orEmpty().trim()
            require(testRelay.none { it == '"' || it == '\\' || it.isWhitespace() }) {
                "giza.testRelay must be a plain url"
            }
            buildConfigField("String", "GIZA_TEST_RELAY", "\"$testRelay\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    testOptions {
        unitTests {
            // Quartz logs through android.util.Log on its error paths; default values let a test
            // reach what it came to check rather than fail on the log line.
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    add("kspAndroid", libs.androidx.room3.compiler)
    if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
        add("kspIosSimulatorArm64", libs.androidx.room3.compiler)
        add("kspIosArm64", libs.androidx.room3.compiler)
    }
    add("kspJvm", libs.androidx.room3.compiler)
}

room3 {
    schemaDirectory("$projectDir/schemas")
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    // As composeApp's: half the cores, capped at 4, so SQLite pools and Dispatchers.IO don't
    // oversubscribe a CI runner.
    val defaultParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    maxParallelForks = providers.gradleProperty("giza.testMaxParallelForks")
        .map { it.toInt() }
        .orElse(defaultParallelForks)
        .get()
        .coerceAtLeast(1)
    // P2pDeviceDriverJvmTest runs against the devices these name (docs/p2p-media-webtorrent.md,
    // Phase 9). Declared as inputs, so a run against other devices is not taken for an earlier one.
    if (name == "jvmTest") {
        inputs.property("gizaP2pDevices", providers.environmentVariable("GIZA_P2P_DEVICES").orElse(""))
        inputs.property("gizaP2pTestPackage", providers.environmentVariable("GIZA_P2P_TEST_PACKAGE").orElse(""))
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

// The xcframework is there before cinterop reads its headers (iOS calls, opt-in).
tasks.matching { it.name.startsWith("cinteropWebrtc") }.configureEach { dependsOn(fetchIosWebRtc) }
