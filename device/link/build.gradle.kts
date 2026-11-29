plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.cy01.link"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests.isIncludeAndroidResources = true }
}

dependencies {
    api(project(":core:link"))
    implementation(libs.kotlinx.coroutines.core)
    // ServiceCompat.startForeground, for the runtime foreground-type mask.
    implementation(libs.androidx.core)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    // Drives the whole session state machine from recorded traces, with no
    // Android and no hardware -- the payoff of keeping GattLink in a pure module.
    testImplementation(project(":core:fixtures"))
    testImplementation(libs.kotlinx.coroutines.test)
    // On-device only: SO_BINDTOIFINDEX must be measured against the real
    // kernel and OEM stack, which no JVM or Robolectric test can do.
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
