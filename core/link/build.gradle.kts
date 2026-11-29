plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Deliberately pure JVM. Every transport, session and capability interface lives
// here rather than in :device:link so that fixtures, fakes and the whole test
// suite above the transport can run without Android or an emulator. Putting
// these in the Android module would have quietly defeated the seam they exist
// to create.
//
// :device:link holds the Android *implementations* of these interfaces.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":core:protocol"))
    api(project(":core:model"))
    api(libs.kotlinx.coroutines.core)
    // Pure-Java Opus, so the real decoder stays in this JVM module and can be
    // tested against captured packets with no Android and no glasses.
    implementation(libs.concentus)
    testImplementation(libs.junit)
    // The encoder half, used only to generate known signals for round-trip tests.
    testImplementation(libs.concentus)
    testImplementation(libs.kotlinx.coroutines.test)
}
