plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Shared value types that BOTH :device:* and :ai:* need — PcmChunk, ImageRef and
// the residency/provenance tags. They live here rather than in :ai:api precisely
// so that :device:* never has to depend on :ai:*, which would invert the
// dependency direction the whole architecture rests on.
// The installed JDK is 21; emit 17 bytecode rather than requiring a 17 toolchain.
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
    api(libs.kotlinx.coroutines.core)
}
