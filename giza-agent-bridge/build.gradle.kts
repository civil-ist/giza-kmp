import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    application
    alias(libs.plugins.kotlinPluginSerialization)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

application {
    mainClass.set("mobi.giza.bridge.MainKt")
}

dependencies {
    implementation(projects.gizaMarmotCore)
    // Resolved via the lightning-kmp-app -> lightning-kmp -> bitcoin-kmp -> secp256k1-kmp composite build
    // (carries ChillDKG and FROST modules).
    implementation("fr.acinq.bitcoin:bitcoin-kmp:0.29.0")
    runtimeOnly("fr.acinq.secp256k1:secp256k1-kmp-jni-jvm-linux:0.24.0")
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.datetime)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.websockets)
    implementation(libs.kermit)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlin.testJunit)
    testImplementation(libs.kotlinx.coroutinesTest)
}
