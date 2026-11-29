plugins {
    alias(libs.plugins.kotlin.jvm)
}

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
    api(project(":core:link"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
