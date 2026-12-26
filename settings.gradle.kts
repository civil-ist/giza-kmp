rootProject.name = "Giza"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    // quartz, mls-kmp, marmot-kmp and crypto-kmp are released on Nostr + Blossom, not Maven Central,
    // from quartz 2.19.0, mls 1.3.1, marmot 2.3.0 and crypto 2.1.1; the app is now on the
    // marmot 3.8.0 cohort. Magpie serves the groups below
    // and nothing else, trusting only the key vitorpamplona.com's nostr.json names as `releases`;
    // gradle/magpie.lock pins that key and the manifest of every module resolved. Needs a Java 21
    // daemon (gradle/gradle-daemon-jvm.properties). docs/quartz-mls-marmot-update.md
    id("com.vitorpamplona.magpie") version "0.2.3"
}

// Exclusive per group: none of these resolves from Maven Central any more, at any version.
// negentropy and schnorr256k1 come in under quartz and are on neither Central nor anywhere else.
// com.vitorpamplona.quic is marmot-quic's, which nothing here uses.
magpie {
    group("com.vitorpamplona.quartz")
    group("com.vitorpamplona.marmot")
    group("com.vitorpamplona.mls")
    group("com.vitorpamplona.crypto")
    group("com.vitorpamplona.negentropy")
    group("com.vitorpamplona.schnorr256k1")
}

include(":giza-marmot-core")
// The library (docs/giza-library.md): the engine, and the screens over it.
include(":giza-core")
include(":giza-ui")
include(":giza-agent-bridge")
include(":composeApp")

// Composite build: substitute the external module coordinate with the submodule's :library project.
includeBuild("lightning-kmp-app") {
    dependencySubstitution {
        // the submodule's project stays named :library (compose-resources derives the Res package
        // from it); only the coordinate consumers declare is renamed.
        substitute(module("fr.acinq.phoenix:lightning-kmp-app")).using(project(":library"))
    }
}

// Composite build: libtorrent, for files in chat over WebTorrent (docs/p2p-media-webtorrent.md, D14).
// Its native build -- OpenSSL, Boost's headers and libtorrent, from source -- runs inside this one.
includeBuild("libtorrent-kmp") {
    dependencySubstitution {
        substitute(module("ac.cinema.libtorrent:libtorrent-kmp")).using(project(":library"))
    }
}