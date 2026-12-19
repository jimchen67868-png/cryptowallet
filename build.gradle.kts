plugins {
    id("com.android.application") version "8.5.2" apply false
    // Kotlin 2.2.x: needed to read libraries built with Kotlin 2.2 (the WalletConnect / Reown SDK is one). From Kotlin 2.0 the Compose
    // compiler is a Gradle plugin that must have the same version as Kotlin; the old composeOptions { kotlinCompilerExtensionVersion } is gone.
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
