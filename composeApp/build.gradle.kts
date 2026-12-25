import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.androidx.room3)
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.composeHotReload)
    alias(libs.plugins.kotlinPluginSerialization)
    alias(libs.plugins.ksp)
    // No sqldelight plugin here on purpose. The fr.acinq.phoenix.db.sqldelight databases this
    // module used to generate are the same three lightning-kmp-app's :library generates from an
    // identical copy of the .sq sources, and nothing under mobi.giza touches them. Generating
    // them on both sides put every generated class in the apk twice, which debug tolerates and
    // mergeDexRelease rejects as duplicate types. The library's copies are the ones that count.
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }
    
    // Declared only on a mac, mirroring the gate lightning-kmp-app's :library applies to its own ios
    // targets. Down the composite chain secp256k1-kmp declares a libsecp256k1 cinterop, which makes
    // gradle switch off klib cross compilation for apple targets, so on a linux/windows host nothing
    // in the build tree offers an ios variant of fr.acinq.phoenix:lightning-kmp-app. Declaring these
    // targets anyway leaves every ios compilation unable to resolve it and fails the build outright.
    // Building an ios binary needs a mac regardless.
    if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
        listOf(
            iosArm64(),
            iosSimulatorArm64()
        ).forEach { iosTarget ->
            iosTarget.binaries.framework {
                baseName = "ComposeApp"
                isStatic = true
            }
            if (iosTarget.name == "iosSimulatorArm64") {
                val xcodeDevDir = runCatching {
                    ProcessBuilder("xcode-select", "-p")
                        .redirectErrorStream(true)
                        .start()
                        .let { proc ->
                            val out = proc.inputStream.bufferedReader().readText().trim()
                            if (proc.waitFor() == 0 && out.isNotEmpty()) out else null
                        }
                }.getOrNull() ?: System.getenv("DEVELOPER_DIR") ?: "/Applications/Xcode.app/Contents/Developer"
                val swiftSimLibDir = file("$xcodeDevDir/Toolchains/XcodeDefault.xctoolchain/usr/lib/swift/iphonesimulator")
                if (swiftSimLibDir.isDirectory) {
                    iosTarget.binaries.getTest("DEBUG").linkerOpts("-L${swiftSimLibDir.absolutePath}")
                }
            }
        }
    }
    
    jvm()
    
    sourceSets {
        androidMain.dependencies {
            // The android secp256k1 natives. Nothing pulls these in transitively: lightning-kmp-core
            // publishes no android variant, so the android target resolves it to the jvm one, which
            // asks for secp256k1-kmp-jni-jvm and gets desktop .so/.dylib/.dll files that cannot load
            // on a device. The app has to name the android artifact itself.
            //
            // Resolved from source via the composite build, not from Maven Central -- bitcoin-kmp's
            // settings.gradle.kts substitutes this coordinate for secp256k1-kmp's :jni:android. That
            // matters: the stock artifact has no ChillDKG module, so ChillDKG would compile and then
            // fail with UnsatisfiedLinkError. The version is never resolved; substitution matches on
            // group:name.
            implementation("fr.acinq.secp256k1:secp256k1-kmp-jni-android:0.24.0")

            implementation(libs.androidx.activity.compose)

            // The periodic background sync (docs/notifications-and-background-sync.md, Phase 10):
            // WorkManager reschedules itself across reboots and respects Doze, which a hand-made
            // alarm would have to relearn.
            implementation(libs.androidx.work.runtime)
            implementation(libs.compose.uiToolingPreview)

            implementation(libs.sqldelight.android.driver)
            implementation(libs.zxing.android.embedded)
        }
        commonMain.dependencies {
            implementation(libs.androidx.datastore)
            implementation(libs.androidx.datastore.preferences)

            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)

            implementation(libs.androidx.room3.runtime)
            implementation(libs.androidx.sqlite.bundled)

            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor3)

            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.material3.adaptive)
            implementation(libs.compose.material3.adaptive.navigation.suite)
            implementation (libs.compose.material.icons.core)
            implementation (libs.compose.material.icons.extended)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)


            implementation(libs.kermit)

            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.serialization.cbor)


            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.websockets)
            implementation(libs.filekit.dialogs.compose)
            implementation(libs.ktor.serialization.kotlinx.json)




            // resolved via the lightning-kmp-app composite build (see settings.gradle.kts)
            implementation("fr.acinq.phoenix:lightning-kmp-app:1.0.0")

            // resolved via the libtorrent-kmp composite build (see settings.gradle.kts):
            // files in chat over WebTorrent, docs/p2p-media-webtorrent.md
            implementation("ac.cinema.libtorrent:libtorrent-kmp:0.1.0")

            implementation(libs.navigation.compose)

            implementation(libs.okio)

            implementation(libs.qrose)

            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines.extensions)

            implementation(projects.gizaMarmotCore)
            implementation(libs.vitorpamplona.quartz)

            // The Marmot engine, which quartz 2.3.0 dropped: the three processors, the
            // MLS group manager and its store, convergence, the publish gate, the app
            // components and the KeyPackage managers. quartz keeps the event classes --
            // KeyPackageEvent, WelcomeEvent, GroupEvent, the MIP-05 push events -- and
            // marmot-kmp imports those from it, so the two halves are declared together.
            // docs/marmot-kmp.md.
            implementation(libs.vitorpamplona.marmot)

            // The RFC 9420 engine under it, which reads and writes the group state blob
            // in ChatRoom.mlsGroupState. Transitive through marmot's `api`, and named
            // here because MlsGroup, MlsGroupState and the TLS codec are the app's own
            // imports in 80 places.
            implementation(libs.vitorpamplona.mls)

            // The primitives under both. Transitive as well; named for the 27 places the
            // app reaches for Ed25519, X25519, RandomInstance and sha256 directly.
            implementation(libs.vitorpamplona.crypto)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            // runTest: the DAO, model and relay layers are all suspending, and there is no
            // runBlocking in a common source set — so anything worth asserting about them
            // needs a coroutine, and a scheduler, to assert it in.
            implementation(libs.kotlinx.coroutinesTest)
        }
        jvmTest.dependencies {
            // A layout modifier cannot be asserted by reading it. `readableContent()` is
            // three modifiers whose order decides whether the content is capped, centred,
            // both or neither, and every ordering compiles and renders something -- so the
            // check has to be a measurement of a real composition. Pinned to the same
            // version as the rest of Compose Multiplatform; test-only.
            implementation(compose.desktop.uiTestJUnit4)
            implementation(libs.kotlin.testJunit)
        }
        jvmMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutinesSwing)

            // Native Win32 Kernel32.MoveFileExW(MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)
            // for crash-durable atomic DEK and migration-anchor replacement on Windows desktop.
            implementation(libs.jna.platform)
            // Argon2id KDF matching pinned JvmKeyStore so DesktopKeyStoreBootstrap can durably
            // initialize keystore.properties (salt + wrapped keys) via no-follow atomic writes
            // before JvmKeyStore.unlock runs.
            implementation(libs.bouncycastle.prov)

            // The jvm counterpart to sqldelight-android-driver / -native-driver above.
            implementation(libs.sqldelight.sqlite.driver)
        }
        // Only exists when the ios targets above were declared; the default hierarchy template
        // creates this source set from them.
        if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
            iosMain.dependencies {
                implementation(libs.sqldelight.native.driver)

                // CIO has no TLS implementation on native ("TLS sessions are not
                // supported on Native platform"), so every wss/https call it makes on
                // a device fails at the handshake. Darwin (NSURLSession) is the engine
                // apple targets must use.
                implementation(libs.ktor.client.darwin)
            }
        }
        androidInstrumentedTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlin.testJunit)
            implementation(libs.androidx.test.runner)
            implementation(libs.androidx.test.ext.junit)
            implementation(libs.androidx.test.espresso.core)
            implementation(libs.compose.uiTestJunit4)
        }
    }
}

/**
 * Kotlin 2.4.10's release backend crashes linking this module's ios binaries:
 *
 *     e: java.lang.IndexOutOfBoundsException: Index 0 out of bounds for length 0
 *         at org.jetbrains.kotlin.backend.konan.optimizations.StaticInitializersOptimization
 *            $InterproceduralAnalysis.getCalledInitializer(StaticInitializersOptimization.kt:244)
 *
 * `RemoveRedundantCallsToStaticInitializersPhase` -- an LTO pass, so only optimized links hit
 * it, which is why the debug test binary links fine -- assumes every function in the call
 * graph has at least one statement in its body, and something in this module's graph arrives
 * with an empty one. The pass is an optimization only; disabling it costs the redundant
 * initializer calls it would have removed and nothing else.
 *
 * Seen on 2.4.10. The app is on 2.5.0 now, which has not yet been linked on a mac without
 * this flag; remove it only once a release link passes there (docs/dependency-update.md, C5).
 */
// Local Android unit tests use the JVM loader, not the Android loader's System.loadLibrary
// fallback. This keeps the custom ChillDKG fork and its native test library intact.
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
    namespace = "mobi.giza.android"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        // The store identity and the namespace are one value. They were split when the app
        // was com.it.curated, and again for one commit of the Giza fork, when the store
        // identity moved ahead of the sources (docs/giza-rebrand.md, Phase 2). `BuildConfig`
        // and the manifest's relative `android:name=".GizaApplication"` resolve against it.
        applicationId = "mobi.giza.android"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        // Giza's own numbering, from the start (docs/giza-rebrand.md, D7). A new
        // applicationId has no versions in the store to stay above; Bennu's ran to 9, 0.1.5.
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val dmRelays = providers.gradleProperty("giza.dmRelays")
            .orElse(providers.environmentVariable("GIZA_DM_RELAYS"))
            .orElse("")
            .get()
            .trim()
        val escapedDmRelays = dmRelays
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "")
            .replace("\n", "")
        buildConfigField("String", "GIZA_DM_RELAYS", "\"$escapedDmRelays\"")
    }
    // The upload key, from outside the repository: gradle properties (~/.gradle/gradle.properties,
    // or -P on the command line) or the environment, under the names below. Without them a
    // release build is unsigned, as Bennu's always were from this script, and is signed by hand.
    //
    // Never Bennu's key. Two apps sharing a key is half of what Android needs to let one read
    // the other's data, and Giza must never be able to open Bennu's (giza-rebrand.md, Phase 0).
    val uploadStoreFile = providers.gradleProperty("giza.upload.storeFile")
        .orElse(providers.environmentVariable("GIZA_UPLOAD_STORE_FILE"))
    signingConfigs {
        if (uploadStoreFile.isPresent) {
            create("upload") {
                storeFile = file(uploadStoreFile.get())
                storePassword = providers.gradleProperty("giza.upload.storePassword")
                    .orElse(providers.environmentVariable("GIZA_UPLOAD_STORE_PASSWORD")).get()
                keyAlias = providers.gradleProperty("giza.upload.keyAlias")
                    .orElse(providers.environmentVariable("GIZA_UPLOAD_KEY_ALIAS")).get()
                keyPassword = providers.gradleProperty("giza.upload.keyPassword")
                    .orElse(providers.environmentVariable("GIZA_UPLOAD_KEY_PASSWORD")).get()
            }
        }
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfigs.findByName("upload")?.let { signingConfig = it }
        }
        getByName("debug") {
            // `-Pgiza.debugApplicationIdSuffix=.p2p` builds a debug app that installs beside the
            // usual one, with its own storage, so a test can run on a phone without touching the
            // build and data already there (docs/p2p-media-webtorrent.md, Phase 9).
            applicationIdSuffix = providers.gradleProperty("giza.debugApplicationIdSuffix").getOrElse(".debug")
            versionNameSuffix = "-DEBUG"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    testOptions {
        unitTests {
            // Quartz logs through android.util.Log on the error paths -- parsing a
            // malformed event, for one. Unmocked, those methods throw, so a test
            // covering such a path fails on the log line rather than on what it
            // came to check. Default values let the code under test carry on.
            isReturnDefaultValues = true
            // AGP 9.5 registers `generate<Variant>ComposePreviewRunfiles` on every variant with
            // Compose on, wires it under the unit tests, and refuses to configure it while they
            // exclude Android resources ("Compose Preview requires compiled Android resources").
            // Including them only adds the merged resources to the unit-test classpath; the
            // tests here read none (docs/dependency-update.md, Phase 5).
            isIncludeAndroidResources = true
        }
    }
}

dependencies {
    debugImplementation(libs.compose.uiTooling)
    debugImplementation(libs.compose.uiTestManifest)
    add("kspAndroid", libs.androidx.room3.compiler)
    // These configurations only exist when the ios targets are declared, which the kotlin block
    // above does only on a mac.
    if (org.gradle.internal.os.OperatingSystem.current().isMacOsX) {
        add("kspIosSimulatorArm64", libs.androidx.room3.compiler)
        add("kspIosArm64", libs.androidx.room3.compiler)
    }
    add("kspJvm", libs.androidx.room3.compiler)
    // Add any other platform target you use in your project, for example kspDesktop
}

/**
 * The package of the generated `Res` class, pinned rather than derived.
 *
 * Left alone, compose-resources builds it from the root project's name --
 * `bennu.composeapp.generated.resources` while the project was Bennu -- so renaming the
 * project rewrote every one of a thousand imports, and the docs/scripts extractors that
 * write them. Pinned under the app's own package, a later rename of the root project
 * changes nothing here (docs/giza-rebrand.md, D6).
 */
compose.resources {
    packageOfResClass = "mobi.giza.compose.resources"
}

room3 {
    schemaDirectory("$projectDir/schemas")
}

/**
 * The Material Design conformance audit, as a build task.
 *
 * `docs/scripts/m3-audit.sh --check` counts what the phases in
 * docs/material-design-conformance.md drove to zero -- hardcoded colours, dp literals in
 * spacing positions, bare `.clickable`, title case, untriaged `contentDescription = null`
 * -- and exits 1 when one of them has come back. It also holds two floors, for the
 * adaptive and navigation work, which regress by being *removed*.
 *
 * Wired into `check` rather than left as a script somebody remembers to run: the whole
 * point of a budget is that it is enforced at the moment the number moves, and a number
 * that is only checked when a person thinks to look is a number that drifts.
 *
 * It reads the source tree with grep and needs no gradle, no android SDK and no
 * submodules, so it is also the one part of this build that a bare CI runner can do.
 */
val m3Audit = tasks.register("m3Audit") {
    group = "verification"
    description = "Checks the Material Design conformance budgets in docs/material-design-conformance.md."

    val script = rootProject.layout.projectDirectory.file("docs/scripts/m3-audit.sh").asFile
    val uiSources = rootProject.layout.projectDirectory
        .dir("composeApp/src/commonMain/kotlin/mobi/giza/compose/ui")
    val projectDirectory = rootProject.layout.projectDirectory.asFile

    inputs.file(script).withPropertyName("auditScript")
    inputs.dir(uiSources).withPropertyName("uiSources")
    // No outputs, so this would run every time. A marker file is what makes it
    // up-to-date-able, and it is the only thing the task writes.
    val marker = layout.buildDirectory.file("m3-audit/passed.txt")
    outputs.file(marker)

    doLast {
        // Windows has no bash unless somebody installed one. Skipping loudly beats
        // failing a build for a reason that has nothing to do with the change under it;
        // the CI runner and every developer machine here are unix.
        val bash = listOf("/bin/bash", "/usr/bin/bash").firstOrNull { File(it).canExecute() }
        if (bash == null) {
            logger.warn("m3Audit: no bash found, skipping. Run docs/scripts/m3-audit.sh --check by hand.")
            marker.get().asFile.apply { parentFile.mkdirs() }.writeText("skipped: no bash\n")
            return@doLast
        }

        val result = providers.exec {
            commandLine(bash, script.absolutePath, "--check")
            workingDir = projectDirectory
            isIgnoreExitValue = true
        }
        val text = result.standardOutput.asText.get()
        val exit = result.result.get().exitValue
        logger.lifecycle(text)
        if (exit != 0) {
            throw GradleException(
                "Material Design conformance budgets exceeded. See the report above and " +
                    "docs/material-design-conformance.md."
            )
        }
        marker.get().asFile.apply { parentFile.mkdirs() }.writeText(text)
    }
}

tasks.named("check") { dependsOn(m3Audit) }

/**
 * Bennu named only in comments (docs/giza-rebrand.md, Phase 6). The `bennu/` derivation tags
 * that were also allowed were all the wallets', and went with them (docs/giza-wallet-removal.md).
 * Anything else is a leftover of the fork, or a Bennu string that came in with a fix taken
 * from Bennu, and fails `check` before it ships.
 *
 * Reads tracked files with git grep, so it has no inputs gradle could track; it is cheap
 * enough to run every time.
 */
val brandAudit = tasks.register("brandAudit") {
    group = "verification"
    description = "Checks that the pre-fork name appears only in comments."

    val script = rootProject.layout.projectDirectory.file("docs/scripts/brand-audit.sh").asFile
    val projectDirectory = rootProject.layout.projectDirectory.asFile

    doLast {
        val bash = listOf("/bin/bash", "/usr/bin/bash").firstOrNull { File(it).canExecute() }
        if (bash == null) {
            logger.warn("brandAudit: no bash found, skipping. Run docs/scripts/brand-audit.sh --check by hand.")
            return@doLast
        }
        val result = providers.exec {
            commandLine(bash, script.absolutePath, "--check")
            workingDir = projectDirectory
            isIgnoreExitValue = true
        }
        logger.lifecycle(result.standardOutput.asText.get())
        if (result.result.get().exitValue != 0) {
            throw GradleException("The pre-fork name appears outside a comment. See the report above.")
        }
    }
}

tasks.named("check") { dependsOn(brandAudit) }

/**
 * That the wallets stay removed (docs/giza-wallet-removal.md, Phase 8): no retired wallet
 * kind in the app's code, no lightning-kmp import, no file named for a wallet's pieces, and
 * no amount in sats in the strings. A fix taken from Bennu that brings a wallet back fails
 * `check` before it ships, as a Bennu string does under [brandAudit].
 */
val walletAudit = tasks.register("walletAudit") {
    group = "verification"
    description = "Checks that no wallet has come back."

    val script = rootProject.layout.projectDirectory.file("docs/scripts/wallet-audit.sh").asFile
    val projectDirectory = rootProject.layout.projectDirectory.asFile

    doLast {
        val bash = listOf("/bin/bash", "/usr/bin/bash").firstOrNull { File(it).canExecute() }
        if (bash == null) {
            logger.warn("walletAudit: no bash found, skipping. Run docs/scripts/wallet-audit.sh --check by hand.")
            return@doLast
        }
        val result = providers.exec {
            commandLine(bash, script.absolutePath, "--check")
            workingDir = projectDirectory
            isIgnoreExitValue = true
        }
        logger.lifecycle(result.standardOutput.asText.get())
        if (result.result.get().exitValue != 0) {
            throw GradleException("A wallet has come back. See the report above.")
        }
    }
}

tasks.named("check") { dependsOn(walletAudit) }

/**
 * The engine/screen line (docs/giza-library.md, Phase 2): nothing outside `ui/` names the screens,
 * the string catalogue or Compose. It is the line `giza-core` and `giza-ui` are cut along, and a
 * host that runs the engine without Giza's screens depends on it holding, so it is checked at the
 * moment it moves rather than discovered at the split.
 */
val layerAudit = tasks.register("layerAudit") {
    group = "verification"
    description = "Checks that the engine names nothing from the screens."

    val script = rootProject.layout.projectDirectory.file("docs/scripts/layer-audit.sh").asFile
    val projectDirectory = rootProject.layout.projectDirectory.asFile

    doLast {
        val bash = listOf("/bin/bash", "/usr/bin/bash").firstOrNull { File(it).canExecute() }
        if (bash == null) {
            logger.warn("layerAudit: no bash found, skipping. Run docs/scripts/layer-audit.sh --check by hand.")
            return@doLast
        }
        val result = providers.exec {
            commandLine(bash, script.absolutePath, "--check")
            workingDir = projectDirectory
            isIgnoreExitValue = true
        }
        logger.lifecycle(result.standardOutput.asText.get())
        if (result.result.get().exitValue != 0) {
            throw GradleException("The engine names something from the screens. See the report above.")
        }
    }
}

tasks.named("check") { dependsOn(layerAudit) }

/**
 * That the Marmot engine stays marmot-kmp's (docs/marmot-kmp.md, Phase 7): no import of a
 * class quartz 2.3.0 dropped. quartz keeps the event classes -- `KeyPackageEvent`,
 * `WelcomeEvent`, `GroupEvent`, the MIP-05 push events -- and those are not reported; the
 * engine around them is not quartz's at any version the app can resolve, so an import of
 * it does not compile here anyway.
 *
 * It is in `check` for the same reason [brandAudit] is: the fork cherry-picks from a
 * Bennu that is still on quartz 1.15.2 with the engine inside it, and every line this
 * guards is a line such a pick will conflict in. The audit is what turns "resolve it by
 * re-running the rule" from advice into a build failure if somebody doesn't.
 */
val marmotAudit = tasks.register("marmotAudit") {
    group = "verification"
    description = "Checks that the Marmot engine still comes from marmot-kmp."

    val script = rootProject.layout.projectDirectory.file("docs/scripts/marmot-kmp-imports.sh").asFile
    val projectDirectory = rootProject.layout.projectDirectory.asFile

    doLast {
        val bash = listOf("/bin/bash", "/usr/bin/bash").firstOrNull { File(it).canExecute() }
        if (bash == null) {
            logger.warn("marmotAudit: no bash found, skipping. Run docs/scripts/marmot-kmp-imports.sh --check by hand.")
            return@doLast
        }
        val result = providers.exec {
            commandLine(bash, script.absolutePath, "--check")
            workingDir = projectDirectory
            isIgnoreExitValue = true
        }
        logger.lifecycle(result.standardOutput.asText.get())
        if (result.result.get().exitValue != 0) {
            throw GradleException("quartz's Marmot engine is back. See the report above, and docs/marmot-kmp.md.")
        }
    }
}

tasks.named("check") { dependsOn(marmotAudit) }

/**
 * The catalogue and gradle/magpie.lock agree: every version of a group Magpie serves is
 * `strictly`, and has a lock line for each target. A frozen lock only notices at resolution
 * time, on the targets the machine resolves, so a bump made on Linux would leave the iOS lines
 * out and only a mac would find out. docs/quartz-mls-marmot-update.md, Phase 7.
 */
val magpieLockAudit = tasks.register("magpieLockAudit") {
    group = "verification"
    description = "Checks that every Magpie-served catalogue version is strict and in gradle/magpie.lock."

    val script = rootProject.layout.projectDirectory.file("docs/scripts/magpie-lock-audit.sh").asFile
    val projectDirectory = rootProject.layout.projectDirectory.asFile

    doLast {
        val bash = listOf("/bin/bash", "/usr/bin/bash").firstOrNull { File(it).canExecute() }
        if (bash == null) {
            logger.warn("magpieLockAudit: no bash found, skipping. Run docs/scripts/magpie-lock-audit.sh --check by hand.")
            return@doLast
        }
        val result = providers.exec {
            commandLine(bash, script.absolutePath, "--check")
            workingDir = projectDirectory
            isIgnoreExitValue = true
        }
        logger.lifecycle(result.standardOutput.asText.get())
        if (result.result.get().exitValue != 0) {
            throw GradleException("The catalogue and gradle/magpie.lock disagree. See the report above, and docs/quartz-mls-marmot-update.md.")
        }
    }
}

tasks.named("check") { dependsOn(magpieLockAudit) }

compose.desktop {
    application {
        mainClass = "mobi.giza.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            // The installers' product name, which is what the OS shows. It was the package
            // name, `com.machankura.bennu.desktop`, until the Giza fork.
            packageName = "Giza"
            packageVersion = "1.0.0"
            // The packaged app runs on a jlinked runtime holding only the modules named here
            // and the plugin's defaults, and nothing fails at build time when one is missing.
            // Without jdk.unsupported, protobuf-lite (under DataStore) cannot reach
            // sun.misc.Unsafe and every preference write throws, so creating a profile fails.
            // The rest are what `./gradlew :composeApp:suggestRuntimeModules` reports; rerun it
            // after adding a JVM dependency, and check a profile can be created in
            // `createDistributable`'s build, which is the only place a gap shows.
            modules("java.instrument", "java.management", "java.naming", "java.sql", "jdk.unsupported")
            // Generated from docs/brand/giza-sphinx.svg by docs/scripts/app-icons.py
            // (docs/giza-app-icon.md, Phase 4). Edit the master and rerun, not these.
            macOS {
                iconFile.set(project.file("desktop-icons/giza.icns"))
            }
            linux {
                packageName = "giza"
                iconFile.set(project.file("desktop-icons/giza.png"))
            }
            windows {
                iconFile.set(project.file("desktop-icons/giza.ico"))
                // Fixed, so one Giza MSI upgrades another, and its own, so it never upgrades
                // a Bennu MSI (docs/giza-rebrand.md, Phase 4). Never change it: a new value
                // makes the next release install beside the old one instead of over it.
                upgradeUuid = "43e5b023-66d9-4c8c-ad31-efe28a96286b"
            }
        }
    }
}

/**
 * Splits a shell-like argument string into tokens, preserving spaces inside `'...'` or `"..."`
 * and `\` escapes so paths such as `~/Library/Application Support/...` pass intact.
 */
private fun splitShellArgs(raw: String): List<String> {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var inSingle = false
    var inDouble = false
    var escaping = false
    var tokenStarted = false

    for (ch in raw.trim()) {
        when {
            escaping -> {
                current.append(ch)
                escaping = false
                tokenStarted = true
            }
            ch == '\\' && !inSingle -> {
                escaping = true
                tokenStarted = true
            }
            ch == '\'' && !inDouble -> {
                inSingle = !inSingle
                tokenStarted = true
            }
            ch == '"' && !inSingle -> {
                inDouble = !inDouble
                tokenStarted = true
            }
            ch.isWhitespace() && !inSingle && !inDouble -> {
                if (tokenStarted) {
                    tokens += current.toString()
                    current.setLength(0)
                    tokenStarted = false
                }
            }
            else -> {
                current.append(ch)
                tokenStarted = true
            }
        }
    }
    require(!escaping && !inSingle && !inDouble) {
        "Unterminated quote or escape in giza.uiDriverArgs"
    }
    if (tokenStarted) {
        tokens += current.toString()
    }
    return tokens
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    // Public GitHub Actions runners have 4 vCPUs / 16 GB RAM; private runners have 2 vCPUs / 7 GB RAM.
    // Halving availableProcessors() avoids CPU/IO oversubscription across concurrent Dispatchers.IO
    // and SQLite pools on 4-vCPU CI runners (2 forks on 4-vCPU runners, capped at 4 on 8+ core hosts).
    val defaultParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    maxParallelForks = providers.gradleProperty("giza.testMaxParallelForks")
        .map { it.toInt() }
        .orElse(defaultParallelForks)
        .get()
        .coerceAtLeast(1)
}

/**
 * Test-only desktop runner exposing the local Unix-socket UI driver (`jvmTest` source set,
 * never packaged in `jvmMain` or native distributions).
 */
tasks.register<JavaExec>("runUiDriver") {
    group = "verification"
    description = "Runs the test-only Giza desktop UI driver (windowed or --headless)."
    val jvmTestCompilation = kotlin.jvm().compilations.getByName("test")
    dependsOn(jvmTestCompilation.compileAllTaskName)
    classpath = files(jvmTestCompilation.output.allOutputs, jvmTestCompilation.runtimeDependencyFiles)
    mainClass.set("mobi.giza.desktop.driver.DesktopUiDriverMainKt")
    providers.gradleProperty("giza.uiDriverArgs").orNull?.let { raw ->
        args(splitShellArgs(raw))
    }
}

// P2pDeviceDriverJvmTest runs against the devices these name (docs/p2p-media-webtorrent.md,
// Phase 9). Declared as inputs, so a run against other devices is not taken for an earlier one.
tasks.withType<Test>().configureEach {
    if (name == "jvmTest") {
        inputs.property("gizaP2pDevices", providers.environmentVariable("GIZA_P2P_DEVICES").orElse(""))
        inputs.property("gizaP2pTestPackage", providers.environmentVariable("GIZA_P2P_TEST_PACKAGE").orElse(""))
    }
}
