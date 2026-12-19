pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google(); mavenCentral()
        // The Reown (WalletConnect) installation page asks for JitPack: its WebSocket library (WalletConnect's fork of Scarlet, group
        // com.walletconnect.Scarlet) is only published there. Limited to that group and com.github.*, so nothing else can come from JitPack.
        maven {
            url = uri("https://jitpack.io")
            content {
                includeGroup("com.walletconnect.Scarlet")
                includeGroupByRegex("com\\.github\\..*")
            }
        }
    }
}
rootProject.name = "CryptoWallet"
include(":app")
