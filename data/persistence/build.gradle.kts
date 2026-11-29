plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.cy01.data.db"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    // The v1 migration test reads the committed schema from test assets.
    sourceSets.getByName("test").assets.srcDirs("schemas")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Room schema JSON is exported and committed under schemas/ (see the KDoc on
// Cy01Database): a diffable schema history is the only way later migrations can
// be verified against what shipped, and fallbackToDestructiveMigration is never
// used against transcript data.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    api(project(":core:model"))
    api(project(":intelligence:api"))
    // For Cy01DomainEventMapper only: :core:link is pure JVM (see its own
    // build.gradle.kts), so this does not pull Android or device transports
    // into a data module that must stay testable on a bare JVM.
    implementation(project(":core:link"))
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    // Generate the frozen test-only v2 target so the v1→v2 regression remains independent of v3.
    add("kspTest", libs.room.compiler)
    implementation(libs.kotlinx.coroutines.core)
    // Production-only encrypted-database path -- see Cy01DatabaseFactory KDoc.
    implementation(libs.sqlcipher.android)
    implementation(libs.androidx.security.crypto)
    testImplementation(libs.junit)
    testImplementation(libs.room.testing)
    testImplementation(libs.kotlinx.coroutines.test)
    // Runs Room DAO tests against real SQLite on the host JVM -- no Context,
    // no Robolectric, no android-all download. See Cy01Database KDoc.
    testImplementation(libs.robolectric)
}
