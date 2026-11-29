plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// Pure JVM on purpose. These talk HTTP and nothing else, so they need no Android
// and can be tested end to end against MockWebServer. Credentials are passed in
// rather than read here -- key storage is :data:settings' job.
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
    api(project(":intelligence:api"))
    // api, not implementation: OkHttpClient is in this module's public signatures, so a caller
    // can share one client (and its no-retry policy) across both vendors.
    api(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
