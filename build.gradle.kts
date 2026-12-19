plugins {
    // 8.10.0 (was 8.5.2): the Reown SDK pulls in androidx core 1.17 / activity 1.10 / lifecycle 2.9, which need AGP 8.9.1+ and compileSdk 36. Needs Gradle 8.11.1.
    id("com.android.application") version "8.10.0" apply false
    // Kotlin 2.2.x: needed to read libraries built with Kotlin 2.2 (the WalletConnect / Reown SDK is one). From Kotlin 2.0 the Compose
    // compiler is a Gradle plugin that must have the same version as Kotlin; the old composeOptions { kotlinCompilerExtensionVersion } is gone.
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
