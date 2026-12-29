plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// web3j 4.9.8 brings bcprov-jdk15on 1.70 and the Reown SDK brings bcprov-jdk18on 1.78.1: the same classes twice, which fails the build.
// Keep only the newer one (declared directly below, so the key code does not depend on the Reown SDK for it). The unit tests that derive
// keys and sign transactions are what show that web3j still works with it.
configurations.configureEach {
    exclude(group = "org.bouncycastle", module = "bcprov-jdk15on")
}

// jvmTarget through the compilerOptions DSL (the old kotlinOptions { } block is deprecated in Kotlin 2.x and removed from use here).
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

// The Across proxy (see proxy/README.md). Set as GitHub Actions variable/secret or as -P gradle properties; both default
// to empty, which leaves the bridge switched off. The Across API key itself is NEVER in the app: only the proxy URL and a
// revocable token that lets the app reach the proxy.
fun envOrProperty(name: String): String = (providers.gradleProperty(name).orNull ?: System.getenv(name) ?: "").trim()
fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.example.wallet"
    compileSdk = 36 // only what the code compiles against; targetSdk stays 34, so runtime behaviour does not change

    defaultConfig {
        applicationId = "com.example.wallet"
        minSdk = 30
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "ACROSS_PROXY_URL", quoted(envOrProperty("ACROSS_PROXY_URL")))
        buildConfigField("String", "ACROSS_PROXY_TOKEN", quoted(envOrProperty("ACROSS_PROXY_TOKEN")))
        // Optional NodeReal proxy (BNB Chain history and token list). Same rule: the NodeReal key is never in the app, only this URL + token.
        // Optional 0x proxy (extra swap venue next to ParaSwap). The 0x key is never in the app.
        buildConfigField("String", "ZEROX_PROXY_URL", quoted(envOrProperty("ZEROX_PROXY_URL")))
        buildConfigField("String", "ZEROX_PROXY_TOKEN", quoted(envOrProperty("ZEROX_PROXY_TOKEN")))
        // Optional SwapKit proxy (NEAR-only, native USDC Base/Arbitrum). The SwapKit key is never in the app.
        buildConfigField("String", "SWAPKIT_PROXY_URL", quoted(envOrProperty("SWAPKIT_PROXY_URL")))
        buildConfigField("String", "SWAPKIT_PROXY_TOKEN", quoted(envOrProperty("SWAPKIT_PROXY_TOKEN")))
        // WalletConnect (Reown) project id: an identifier every WalletConnect wallet ships in its APK, so it is public and not a secret. Empty = feature off.
        buildConfigField("String", "WALLETCONNECT_PROJECT_ID", quoted(envOrProperty("WALLETCONNECT_PROJECT_ID")))
        buildConfigField("String", "NODEREAL_PROXY_URL", quoted(envOrProperty("NODEREAL_PROXY_URL")))
        buildConfigField("String", "NODEREAL_PROXY_TOKEN", quoted(envOrProperty("NODEREAL_PROXY_TOKEN")))
    }

    buildTypes {
        release {
            isMinifyEnabled = false // enable only after testing web3j/BouncyCastle keep rules
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions { unitTests { isReturnDefaultValues = true } }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES", "META-INF/LICENSE", "META-INF/LICENSE.md",
                "META-INF/NOTICE", "META-INF/NOTICE.md", "META-INF/INDEX.LIST",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }
}

dependencies {
    // WalletConnect wallet SDK (Reown). Built with Kotlin 2.2, hence the toolchain upgrade. Connect only: see walletconnect/WalletConnect.kt.
    implementation(platform("com.reown:android-bom:1.6.12"))
    implementation("com.reown:android-core")
    implementation("com.reown:walletkit")
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.work:work-runtime-ktx:2.9.1") // price alerts
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.fragment:fragment-ktx:1.8.3")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1") // the only BouncyCastle provider on the classpath, see the exclude above
    implementation("org.web3j:core:4.9.8")      // BIP-39/32, secp256k1, Ethereum RPC + signing
    implementation("com.google.zxing:core:3.5.3") // QR codes
    // Live camera scan of a WalletConnect QR code (an activity of its own that asks for the camera permission only when you tap Scan). Reading a QR from a photo
    // needs no extra library and no permission: it uses zxing core above.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    testImplementation("junit:junit:4.13.2")
    // The Android SDK jar only has stubs for org.json (they return null in unit tests), so use the real implementation.
    testImplementation("org.json:json:20240303")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.2")
}
