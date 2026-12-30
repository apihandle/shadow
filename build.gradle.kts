// Top-level build file. Plugin versions are declared here and applied in
// the app module, so every module resolves the same toolchain.
plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21" apply false
    // KSP for Room (Nova Brain, v1.5.19); version tracks Kotlin.
    id("com.google.devtools.ksp") version "2.0.21-1.0.28" apply false
}
