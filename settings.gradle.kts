pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Official sherpa-onnx release asset. This repository can resolve only this module.
        ivy {
            url = uri("https://github.com/k2-fsa/sherpa-onnx/releases/download")
            patternLayout { artifact("v[revision]/[artifact]-[revision].[ext]") }
            metadataSources { artifact() }
            content { includeModule("com.k2fsa.sherpa", "sherpa-onnx") }
        }
    }
}

rootProject.name = "CY01"

include(":core:protocol")
include(":core:model")
include(":core:link")
include(":core:fixtures")
include(":intelligence:api")
include(":intelligence:asr-ondevice")
include(":intelligence:tts")
include(":intelligence:llm-cloud")
include(":intelligence:vision-cloud")
include(":intelligence:openai-compat")
include(":data:persistence")
include(":data:settings")
include(":device:link")
include(":device:audio")
include(":app")
include(":probe")

// The diagnostic probe keeps its original directory; only its Gradle path changes.
project(":probe").projectDir = file("prototype-cy01-probe/app")

// The optional, debug-only recognizer benchmark is outside the public export.
// Only an opt-in build configures it and needs its separately fetched sherpa-onnx AAR.
if (providers.gradleProperty("asrBench").orNull == "true") {
    include(":asr-bench")
    project(":asr-bench").projectDir = file("tools/asr-bench-android")
}
