plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Interfaces and value types only. No Android, no HTTP client, no serialization
// library — those belong to the provider implementations, never to the seam.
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
    api(project(":core:model"))
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}
