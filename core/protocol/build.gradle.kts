plugins {
    id("java-library")
}

// Deliberately `java-library`, not `com.android.library`: this keeps `android.*`
// physically off the compile classpath, so "the protocol stays pure" is a
// structural guarantee rather than a review convention. It also means these
// tests run on a bare JVM in about a second, with no SDK and no emulator.
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    testImplementation(libs.junit)
}
