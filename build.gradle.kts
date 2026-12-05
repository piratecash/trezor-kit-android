// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.protobuf) apply false
    alias(libs.plugins.compose.compiler) apply false
}

// JitPack's multi-module form; shared so the Android POM refers to core under the same version.
subprojects {
    group = "com.github.piratecash.trezor-kit-android"
    version = System.getenv("JITPACK_VERSION")
        ?: System.getenv("VERSION")
        ?: System.getenv("VERSION_NAME")
        ?: System.getenv("PUBLISH_VERSION")
        ?: "local"
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}
