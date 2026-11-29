plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.cy01.ai.ondevice"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":intelligence:api"))
    implementation(libs.vosk.android)
    implementation("com.k2fsa.sherpa:sherpa-onnx:1.13.8@aar")
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
